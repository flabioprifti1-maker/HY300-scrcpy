package com.hy300.scrcpy.stream;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;

/** H.264 MediaCodec -> Surface. No pacing: every decoded frame is rendered immediately. */
final class VideoDecoder {
    interface SizeListener {
        void onSize(int w, int h);
    }

    private final Surface surface;
    private final int width, height;
    private final SizeListener sizeListener;
    private MediaCodec codec;
    private Thread outThread;
    private volatile boolean running;

    VideoDecoder(Surface s, int w, int h, SizeListener l) {
        surface = s;
        width = w;
        height = h;
        sizeListener = l;
    }

    void start() throws IOException {
        MediaFormat f = MediaFormat.createVideoFormat("video/avc", width, height);
        if (Build.VERSION.SDK_INT >= 30) f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        f.setInteger(MediaFormat.KEY_PRIORITY, 0); // real-time
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1 << 20);
        codec = MediaCodec.createDecoderByType("video/avc");
        codec.configure(f, surface, null, 0);
        codec.start();
        running = true;
        outThread = new Thread(this::drain, "video-out");
        outThread.start();
    }

    private void drain() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        MediaCodec c = codec;
        while (running) {
            try {
                int i = c.dequeueOutputBuffer(info, 5000);
                if (i >= 0) {
                    c.releaseOutputBuffer(i, true); // render now, no timestamp / no sleep
                } else if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = c.getOutputFormat();
                    int w = of.getInteger(MediaFormat.KEY_WIDTH);
                    int h = of.getInteger(MediaFormat.KEY_HEIGHT);
                    if (of.containsKey("crop-left") && of.containsKey("crop-right")
                            && of.containsKey("crop-top") && of.containsKey("crop-bottom")) {
                        w = of.getInteger("crop-right") - of.getInteger("crop-left") + 1;
                        h = of.getInteger("crop-bottom") - of.getInteger("crop-top") + 1;
                    }
                    sizeListener.onSize(w, h);
                }
            } catch (IllegalStateException e) {
                break;
            }
        }
    }

    synchronized void queue(byte[] data, int size, long ptsUs, int flags) throws IOException {
        try {
            int idx;
            while ((idx = codec.dequeueInputBuffer(10_000)) < 0) {
                if (!running) return;
            }
            ByteBuffer b = codec.getInputBuffer(idx);
            b.clear();
            b.put(data, 0, size);
            codec.queueInputBuffer(idx, 0, size, ptsUs, flags);
        } catch (IllegalStateException e) {
            throw new IOException("decoder error: " + e.getMessage(), e);
        }
    }

    void restart() throws IOException {
        stop();
        start();
    }

    void stop() {
        running = false;
        synchronized (this) {
            try {
                if (outThread != null) outThread.join(500);
            } catch (InterruptedException ignored) {
            }
            outThread = null;
            if (codec != null) {
                try { codec.stop(); } catch (Throwable ignored) { }
                try { codec.release(); } catch (Throwable ignored) { }
                codec = null;
            }
        }
    }
}
