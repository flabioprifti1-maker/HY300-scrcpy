package com.hy300.scrcpy.stream;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * H.264 MediaCodec -> Surface tuned for Allwinner H713 (HY300 Android 11).
 * Waits for the first SPS/PPS config packet to attach csd-0 to MediaFormat before configuring
 * the hardware decoder, then renders every decoded frame immediately with zero pacing sleep.
 */
final class VideoDecoder {
    interface SizeListener {
        void onSize(int w, int h);
        default void onFirstFrame() {}
    }

    private final Surface surface;
    private int width, height;
    private final SizeListener sizeListener;
    private MediaCodec codec;
    private Thread outThread;
    private volatile boolean running;
    private volatile boolean firstFrameNotified;

    VideoDecoder(Surface s, int w, int h, SizeListener l) {
        surface = s;
        width = w;
        height = h;
        sizeListener = l;
    }

    void start() {
        // Defer MediaCodec.configure() until the first SPS/PPS config packet arrives
        // so csd-0 is attached cleanly for Allwinner OMX hardware decoders.
    }

    private synchronized void initCodec(byte[] csd0, int csdLen) throws IOException {
        stop();
        MediaFormat f = MediaFormat.createVideoFormat("video/avc", width, height);
        if (csd0 != null && csdLen > 0) {
            ByteBuffer csdBuf = ByteBuffer.allocate(csdLen);
            csdBuf.put(csd0, 0, csdLen);
            csdBuf.flip();
            f.setByteBuffer("csd-0", csdBuf);
        }
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1 << 20);

        String hwName = findHardwareAvcDecoder();
        if (hwName != null) {
            try {
                codec = MediaCodec.createByCodecName(hwName);
            } catch (Exception e) {
                codec = MediaCodec.createDecoderByType("video/avc");
            }
        } else {
            codec = MediaCodec.createDecoderByType("video/avc");
        }

        codec.configure(f, surface, null, 0);
        codec.start();
        running = true;
        outThread = new Thread(this::drain, "video-out");
        outThread.start();
    }

    private static String findHardwareAvcDecoder() {
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (info.isEncoder()) continue;
                String name = info.getName().toLowerCase();
                if (name.startsWith("omx.google.") || name.startsWith("c2.android.")) continue;
                for (String type : info.getSupportedTypes()) {
                    if ("video/avc".equalsIgnoreCase(type)) return info.getName();
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private void drain() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running) {
            MediaCodec c = codec;
            if (c == null) break;
            try {
                int i = c.dequeueOutputBuffer(info, 5000);
                if (i >= 0) {
                    c.releaseOutputBuffer(i, true);
                    if (!firstFrameNotified) {
                        firstFrameNotified = true;
                        sizeListener.onFirstFrame();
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
                    width = w;
                    height = h;
                    sizeListener.onSize(w, h);
                }
            } catch (IllegalStateException e) {
                break;
            }
        }
    }

    synchronized void queue(byte[] data, int size, long ptsUs, int flags) throws IOException {
        boolean isConfig = (flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
        if (isConfig) {
            // Re-configure decoder cleanly whenever new SPS/PPS arrives (start or rotation)
            initCodec(data, size);
            return;
        }
        if (codec == null) {
            // Fallback if stream started without a separate config packet
            initCodec(null, 0);
        }
        try {
            int idx;
            while ((idx = codec.dequeueInputBuffer(10_000)) < 0) {
                if (!running) return;
            }
            ByteBuffer b = codec.getInputBuffer(idx);
            if (b != null) {
                b.clear();
                b.put(data, 0, size);
                codec.queueInputBuffer(idx, 0, size, ptsUs, flags);
            }
        } catch (IllegalStateException e) {
            throw new IOException("decoder error: " + e.getMessage(), e);
        }
    }

    void restart() {
        // Handled automatically when the next BUFFER_FLAG_CODEC_CONFIG packet arrives
    }

    void stop() {
        running = false;
        Thread t = outThread;
        outThread = null;
        if (t != null) {
            try { t.join(300); } catch (InterruptedException ignored) { }
        }
        MediaCodec c = codec;
        codec = null;
        if (c != null) {
            try { c.stop(); } catch (Throwable ignored) { }
            try { c.release(); } catch (Throwable ignored) { }
        }
    }
}
