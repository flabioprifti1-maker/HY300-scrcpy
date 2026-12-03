package com.hy300.scrcpy.stream;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;

/** Plays scrcpy raw PCM (48 kHz, stereo, s16le) with a low-latency AudioTrack. */
final class AudioPlayer {
    private AudioTrack track;
    private volatile boolean stopped;

    void run(InputStream in) throws IOException {
        int min = AudioTrack.getMinBufferSize(48000, AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT);
        track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(48000)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                .setBufferSizeInBytes(Math.max(min, 7680))
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build();
        track.play();
        byte[] hdr = new byte[12];
        byte[] buf = new byte[16384];
        while (!stopped) {
            readFully(in, hdr, 12);
            int size = ByteBuffer.wrap(hdr).getInt(8);
            if (size < 0 || size > (4 << 20)) throw new IOException("bad audio packet");
            if (size > buf.length) buf = new byte[size];
            readFully(in, buf, size);
            track.write(buf, 0, size);
        }
    }

    void stop() {
        stopped = true;
        try {
            if (track != null) {
                track.pause();
                track.flush();
                track.release();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void readFully(InputStream in, byte[] b, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(b, off, len - off);
            if (n < 0) throw new IOException("audio stream ended");
            off += n;
        }
    }
}
