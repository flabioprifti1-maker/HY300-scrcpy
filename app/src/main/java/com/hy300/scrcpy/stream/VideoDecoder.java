package com.hy300.scrcpy.stream;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;

/** H.264 MediaCodec -> Surface tuned for Allwinner H713 (HY300) hardware OMX decoder. */
final class VideoDecoder {
    interface SizeListener {
        void onSize(int w, int h);
        void onFirstFrame();
    }

    private final Surface surface;
    private final int width, height;
    private final SizeListener listener;
    private MediaCodec codec;
    private Thread outThread;
    private volatile boolean running;
    private volatile boolean firstFrameRendered;
    private byte[] pendingConfig;

    VideoDecoder(Surface s, int w, int h, SizeListener l) {
        surface = s;
        width = w;
        height = h;
        listener = l;
    }

    void start() throws IOException {
        MediaFormat f = MediaFormat.createVideoFormat("video/avc", width, height);
        // Safe on Allwinner H713 OMX decoder: avoid strict low-latency keys that break older OMX HALs
        if (Build.VERSION.SDK_INT >= 30) {
            try { f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1); } catch (Throwable ignored) { }
        }
        codec = MediaCodec.createDecoderByType("video/avc");
        codec.configure(f, surface, null, 0);
        codec.setVideoScalingMode(MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT);
        codec.start();
        running = true;
        firstFrameRendered = false;
        outThread = new Thread(this::drain, "video-out");
        outThread.start();
    }

    private void drain() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        MediaCodec c = codec;
        while (running) {
            try {
                int i = c.dequeueOutputBuffer(info, 10_000);
                if (i >= 0) {
                    boolean render = info.size > 0;
                    c.releaseOutputBuffer(i, render);
                    if (render && !firstFrameRendered) {
                        firstFrameRendered = true;
                        listener.onFirstFrame();
                    }
                } else if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = c.getOutputFormat();
                    int w = of.getInteger(MediaFormat.KEY_WIDTH);
                    int h = of.getInteger(MediaFormat.KEY_HEIGHT);
                    if (of.containsKey("crop-left") && of.containsKey("crop-right")
                            && of.containsKey("crop-top") && of.containsKey("crop-bottom")) {
                        w = of.getInteger("crop-right") - of.getInteger("crop-left") + 1;
                        h = of.getInteger("crop-bottom") - of.getInteger("crop-top") + 1;
                    }
                    listener.onSize(w, h);
                }
            } catch (IllegalStateException e) {
                break;
            }
        }
    }

    synchronized void queue(byte[] data, int size, long ptsUs, int flags) throws IOException {
        if (!running || codec == null) return;
        try {
            // Save SPS/PPS config packet and also prepend it to the next frame so Allwinner OMX never misses it
            if ((flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                pendingConfig = new byte[size];
                System.arraycopy(data, 0, pendingConfig, 0, size);
                queueRaw(data, 0, size, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG);
                return;
            }
            if (pendingConfig != null) {
                byte[] combined = new byte[pendingConfig.length + size];
                System.arraycopy(pendingConfig, 0, combined, 0, pendingConfig.length);
                System.arraycopy(data, 0, combined, pendingConfig.length, size);
                pendingConfig = null;
                queueRaw(combined, 0, combined.length, ptsUs, flags);
            } else {
                queueRaw(data, 0, size, ptsUs, flags);
            }
        } catch (IllegalStateException e) {
            throw new IOException("decoder error: " + e.getMessage(), e);
        }
    }

    private void queueRaw(byte[] data, int off, int size, long ptsUs, int flags) {
        int idx;
        while ((idx = codec.dequeueInputBuffer(10_000)) < 0) {
            if (!running) return;
        }
        ByteBuffer b = codec.getInputBuffer(idx);
        if (b == null) return;
        b.clear();
        b.put(data, off, size);
        codec.queueInputBuffer(idx, 0, size, ptsUs, flags);
    }

    void restart() throws IOException {
        stop();
        start();
    }

    void stop() {
        running = false;
        synchronized (this) {
            try {
                if (outThread != null) outThread.join(400);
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
