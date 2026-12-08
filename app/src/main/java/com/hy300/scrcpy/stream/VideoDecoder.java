package com.hy300.scrcpy.stream;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;

/**
 * H.264 MediaCodec -> Surface tuned for Allwinner H713 (HY300, Android 11).
 *
 * - SPS and PPS are split out of the config packet and attached as csd-0 / csd-1 before configure().
 * - The SPS is parsed so the real picture size is known on every config packet (rotation included).
 * - Landscape (width >= height) uses the Allwinner hardware decoder; portrait (height > width) is
 *   routed to Android's software AVC decoder because the H713 OMX decoder rejects portrait sizes.
 * - If the hardware decoder outputs no frame after 40 packets, it falls back to software and replays
 *   the packets received since the last key frame so the picture appears immediately.
 * - Every decoded frame is released with render=true at once: no pacing, no jitter buffer.
 */
final class VideoDecoder {
    interface SizeListener {
        void onSize(int w, int h);
        default void onFirstFrame() {}
        default void onInfo(String s) {}
    }

    private static final int HW_NO_FRAME_PACKETS = 40;

    private static final class Pkt {
        final byte[] data;
        final long pts;
        final int flags;
        Pkt(byte[] d, long p, int f) { data = d; pts = p; flags = f; }
    }

    private final Surface surface;
    private int width, height;
    private final SizeListener sizeListener;
    private volatile MediaCodec codec;
    private Thread outThread;
    private volatile boolean running;
    private volatile boolean firstFrameNotified;
    private volatile int framesOut;

    private boolean usingHw;
    private boolean hwBroken;
    private byte[][] lastCsd;
    private int queuedSinceInit;
    private final ArrayList<Pkt> gop = new ArrayList<>();

    VideoDecoder(Surface s, int w, int h, SizeListener l) {
        surface = s;
        width = w;
        height = h;
        sizeListener = l;
    }

    /** Codec creation is deferred until the first SPS/PPS config packet. */
    void start() {
    }

    /** A config packet always (re)creates the codec: stream start, rotation, size change. */
    private synchronized void onConfig(byte[] data, int size) throws IOException {
        byte[] copy = new byte[size];
        System.arraycopy(data, 0, copy, 0, size);
        byte[][] csd = H264.splitConfig(copy, size);
        if (csd[0] == null) {
            // not splittable: hand the whole packet over as csd-0
            csd = new byte[][]{copy, null};
        } else {
            int[] wh = H264.parseSize(csd[0]);
            if (wh != null) {
                width = wh[0];
                height = wh[1];
                sizeListener.onSize(width, height);
            }
        }
        lastCsd = csd;
        gop.clear();
        boolean wantHw = !hwBroken && width >= height;
        initCodec(csd, wantHw);
    }

    private synchronized void initCodec(byte[][] csd, boolean wantHw) throws IOException {
        stop();
        framesOut = 0;
        queuedSinceInit = 0;
        IOException failure = null;
        if (wantHw) {
            try {
                openCodec(csd, true);
                return;
            } catch (Exception e) {
                hwBroken = true;
                releaseCodec();
                sizeListener.onInfo("Hardware decoder failed (" + e.getMessage() + ") - using software");
            }
        }
        try {
            openCodec(csd, false);
        } catch (Exception e) {
            failure = new IOException("decoder init failed: " + e.getMessage(), e);
        }
        if (failure != null) throw failure;
    }

    private void openCodec(byte[][] csd, boolean hw) throws IOException {
        String name = hw ? findAvcDecoder(true) : findAvcDecoder(false);
        MediaFormat f = MediaFormat.createVideoFormat("video/avc", width, height);
        if (csd != null) {
            if (csd[0] != null) f.setByteBuffer("csd-0", ByteBuffer.wrap(csd[0]));
            if (csd[1] != null) f.setByteBuffer("csd-1", ByteBuffer.wrap(csd[1]));
        }
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1 << 20);
        if (!hw && Build.VERSION.SDK_INT >= 30) f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        MediaCodec c;
        if (name != null) {
            c = MediaCodec.createByCodecName(name);
        } else {
            c = MediaCodec.createDecoderByType("video/avc");
        }
        codec = c;
        try {
            c.configure(f, surface, null, 0);
            c.start();
        } catch (RuntimeException e) {
            releaseCodec();
            throw e;
        }
        usingHw = hw && name != null;
        running = true;
        if (usingHw) startHwWatchdog(c);
        outThread = new Thread(this::drain, "video-out");
        outThread.start();
        sizeListener.onInfo((usingHw ? "HW decoder " : "SW decoder ") + (name != null ? name : "default")
                + " " + width + "x" + height);
    }

    /**
     * Time-based fallback. A static screen (virtual display) produces only a handful of packets, so
     * counting 40 packets is not enough: if the hardware decoder shows nothing 1.5 s after it got
     * its first frame data, switch to software.
     */
    private void startHwWatchdog(final MediaCodec c) {
        Thread t = new Thread(() -> {
            try { Thread.sleep(1500); } catch (InterruptedException e) { return; }
            synchronized (VideoDecoder.this) {
                if (codec == c && usingHw && framesOut == 0 && !gop.isEmpty()) {
                    try { fallbackToSoftware(); } catch (IOException ignored) { }
                }
            }
        }, "hw-watchdog");
        t.setDaemon(true);
        t.start();
    }

    String describe() {
        return (usingHw ? "HW" : "SW") + " decoder, " + width + "x" + height + ", frames shown: " + framesOut;
    }

    /** hw=true: first non-Google AVC decoder (Allwinner OMX); hw=false: Google software decoder. */
    private static String findAvcDecoder(boolean hw) {
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            String google = null;
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (info.isEncoder()) continue;
                boolean avc = false;
                for (String type : info.getSupportedTypes()) {
                    if ("video/avc".equalsIgnoreCase(type)) { avc = true; break; }
                }
                if (!avc) continue;
                String n = info.getName();
                String ln = n.toLowerCase();
                boolean isGoogle = ln.startsWith("omx.google.") || ln.startsWith("c2.android.");
                if (hw && !isGoogle) return n;
                if (!hw && isGoogle) {
                    if (ln.startsWith("c2.android.avc.decoder")) return n;
                    if (google == null) google = n;
                }
            }
            return hw ? null : google;
        } catch (Throwable t) {
            return null;
        }
    }

    private void drain() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running) {
            MediaCodec c = codec;
            if (c == null) break;
            try {
                int i = c.dequeueOutputBuffer(info, 5000);
                if (i >= 0) {
                    c.releaseOutputBuffer(i, true); // render now: no timestamp, no sleep
                    framesOut++;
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
                    sizeListener.onSize(w, h);
                }
            } catch (IllegalStateException e) {
                break;
            }
        }
    }

    synchronized void queue(byte[] data, int size, long ptsUs, int flags) throws IOException {
        if ((flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
            onConfig(data, size);
            return;
        }
        if (codec == null) {
            // stream without a preceding config packet: start from what we know
            initCodec(lastCsd, !hwBroken && width >= height);
            if (codec == null) return;
        }
        feed(data, size, ptsUs, flags);

        if (usingHw && framesOut == 0) {
            // remember packets since the last key frame so a software fallback can replay them
            if ((flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) gop.clear();
            byte[] copy = new byte[size];
            System.arraycopy(data, 0, copy, 0, size);
            gop.add(new Pkt(copy, ptsUs, flags));
            if (++queuedSinceInit >= HW_NO_FRAME_PACKETS) fallbackToSoftware();
        } else if (!gop.isEmpty()) {
            gop.clear();
        }
    }

    private void fallbackToSoftware() throws IOException {
        sizeListener.onInfo("Hardware decoder produced no frames - switching to software decoder");
        hwBroken = true;
        ArrayList<Pkt> replay = new ArrayList<>(gop);
        gop.clear();
        initCodec(lastCsd, false);
        for (Pkt p : replay) feed(p.data, p.data.length, p.pts, p.flags);
    }

    private void feed(byte[] data, int size, long ptsUs, int flags) throws IOException {
        MediaCodec c = codec;
        if (c == null) return;
        try {
            int idx;
            while ((idx = c.dequeueInputBuffer(10_000)) < 0) {
                if (!running) return;
            }
            ByteBuffer b = c.getInputBuffer(idx);
            if (b != null) {
                b.clear();
                b.put(data, 0, size);
                c.queueInputBuffer(idx, 0, size, ptsUs, flags);
            }
        } catch (IllegalStateException e) {
            throw new IOException("decoder error: " + e.getMessage(), e);
        }
    }

    void restart() {
        // handled by the next BUFFER_FLAG_CODEC_CONFIG packet
    }

    private void releaseCodec() {
        MediaCodec c = codec;
        codec = null;
        if (c != null) {
            try { c.stop(); } catch (Throwable ignored) { }
            try { c.release(); } catch (Throwable ignored) { }
        }
    }

    void stop() {
        running = false;
        Thread t = outThread;
        outThread = null;
        if (t != null) {
            try { t.join(300); } catch (InterruptedException ignored) { }
        }
        releaseCodec();
    }
}
