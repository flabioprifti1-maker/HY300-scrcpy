package com.hy300.scrcpy.stream;

import android.content.res.AssetManager;
import android.media.MediaCodec;
import android.view.Surface;

import com.hy300.scrcpy.Config;
import com.hy300.scrcpy.adb.Adb;
import com.hy300.scrcpy.adb.AdbLink;
import com.hy300.scrcpy.adb.AdbStreamIo;
import com.hy300.scrcpy.adb.Resolution;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * One mirroring run: (wm size) -> push read-only server -> start server -> connect sockets
 * (tunnel_forward) -> decode loop. Always restores the phone resolution on exit.
 */
public final class ScrcpySession {
    public interface Listener {
        void onStatus(String s);
        void onVideoSize(int w, int h);
        void onFirstFrame();
        void onEnded(String reason);
    }

    private static final long SOCKET_TIMEOUT_MS = 5000;

    private final AdbLink link;
    private final StreamConfig cfg;
    private final Surface surface;
    private final AssetManager assets;
    private final Listener ui;

    private volatile boolean stopped;
    private volatile boolean serverEnded;
    private final StringBuilder serverLog = new StringBuilder();
    private AdbStreamIo serverIo, videoIo, audioIo, ctrlIo;
    private VideoDecoder decoder;
    private volatile AudioPlayer audio;
    private volatile long packetCount;
    private volatile boolean firstFrame;

    public ScrcpySession(AdbLink link, StreamConfig cfg, Surface surface, AssetManager assets, Listener ui) {
        this.link = link;
        this.cfg = cfg;
        this.surface = surface;
        this.assets = assets;
        this.ui = ui;
    }

    public void start() {
        new Thread(this::run, "scrcpy-session").start();
    }

    /** Safe to call from UI thread without blocking. */
    public void stop() {
        stopped = true;
        new Thread(() -> {
            closeQuiet(videoIo);
            closeQuiet(audioIo);
            closeQuiet(ctrlIo);
            closeQuiet(serverIo);
        }, "scrcpy-stop").start();
    }

    private void run() {
        String reason = "Disconnected";
        try {
            if (cfg.matchProjector && !cfg.virtualDisplay) {
                ui.onStatus("Forcing phone to " + Config.PROJECTOR_SIZE + " ...");
                try {
                    ui.onStatus("Phone: " + Adb.shell(link, "wm size").replace('\n', ' '));
                } catch (IOException ignored) {
                }
                Resolution.apply(link);
            }
            check();
            ui.onStatus("Pushing scrcpy-server ...");
            // Android 14/15/16 requires DEX/JAR loaded by app_process to be read-only (0444 = 33060)
            Adb.push(link, readAsset(), Config.REMOTE_JAR, 33060);
            try {
                Adb.shell(link, "chmod 444 " + Config.REMOTE_JAR);
            } catch (IOException ignored) {
            }
            check();

            String scid = String.format(Locale.US, "%08x", new Random().nextInt() & 0x7FFFFFFF);
            String sock = "scrcpy_" + scid;
            startServer(scid);
            ui.onStatus("Starting scrcpy-server " + Config.SERVER_VERSION + " ...");

            Thread.sleep(350);
            if (serverEnded) {
                throw new IOException("scrcpy-server exited immediately.\nServer output:\n" + serverLogTail());
            }

            // The server accepts ALL its sockets (video, audio, control - in that order) before it
            // sends any header, so connect every socket first and only then read the headers.
            boolean needControl = cfg.screenOff || cfg.virtualDisplay;
            videoIo = openSocket(sock, true);
            if (cfg.audio) audioIo = openSocket(sock, false);
            if (needControl) ctrlIo = openSocket(sock, false);

            InputStream vin = videoIo.in();
            byte[] meta = new byte[64 + 12];
            readHeader(videoIo, meta, meta.length, 8000);
            ByteBuffer mb = ByteBuffer.wrap(meta); // big-endian
            int w = mb.getInt(68), h = mb.getInt(72);
            ui.onStatus("Connected (" + w + "x" + h + "), starting decoder ...");

            // Audio is fully asynchronous: it can never delay or block the video.
            if (audioIo != null) {
                final AdbStreamIo aio = audioIo;
                Thread at = new Thread(() -> {
                    try {
                        byte[] idb = new byte[4];
                        readHeader(aio, idb, 4, 4000);
                        int cid = ByteBuffer.wrap(idb).getInt();
                        if (cid > 1) {
                            AudioPlayer ap = new AudioPlayer();
                            audio = ap;
                            ap.run(aio.in());
                        } else {
                            ui.onStatus("Phone audio unavailable - continuing with video only");
                            closeQuiet(aio);
                        }
                    } catch (IOException e) {
                        if (!stopped) ui.onStatus("Audio skipped: " + e.getMessage());
                        closeQuiet(aio);
                    }
                }, "audio");
                at.setDaemon(true);
                at.start();
            }

            if (ctrlIo != null) {
                final InputStream cin = ctrlIo.in();
                Thread drain = new Thread(() -> {
                    byte[] b = new byte[1024];
                    try { while (cin.read(b) >= 0) { /* discard device messages */ } } catch (IOException ignored) { }
                }, "ctrl-drain");
                drain.setDaemon(true);
                drain.start();
                if (cfg.screenOff) {
                    try {
                        ctrlIo.out().write(new byte[]{10, 0}); // SET_DISPLAY_POWER(off)
                        ctrlIo.out().flush();
                    } catch (IOException ignored) {
                    }
                }
            }

            int codecId = mb.getInt(64);
            String mime = codecId == 0x68323635 ? Codecs.HEVC : Codecs.AVC; // "h265" / "h264"
            decoder = new VideoDecoder(surface, mime, w, h, new VideoDecoder.SizeListener() {
                @Override public void onSize(int nw, int nh) { ui.onVideoSize(nw, nh); }
                @Override public void onFirstFrame() { firstFrame = true; ui.onFirstFrame(); }
                @Override public void onInfo(String m) { ui.onStatus(m); }
            });
            decoder.start();
            ui.onVideoSize(w, h);
            ui.onStatus("Decoding video (" + w + "x" + h + ") ...");
            startDiagnostics();
            decodeLoop(vin);
        } catch (Exception e) {
            if (!stopped) {
                reason = "Stream ended: " + (e.getMessage() == null ? e.toString() : e.getMessage());
                if (!reason.contains("Server output:")) {
                    reason += "\nServer output:\n" + serverLogTail();
                }
            }
        } finally {
            stopped = true;
            if (decoder != null) decoder.stop();
            AudioPlayer ap0 = audio;
            if (ap0 != null) ap0.stop();
            closeQuiet(videoIo);
            closeQuiet(audioIo);
            closeQuiet(ctrlIo);
            closeQuiet(serverIo);
            String r = Resolution.reset(link.isAlive() ? link : null, false);
            if (r != null) ui.onStatus(r);
            ui.onEnded(reason);
        }
    }

    /** Until the first frame is shown: once a second, show packet count, decoder state and server output. */
    private void startDiagnostics() {
        Thread t = new Thread(() -> {
            while (!stopped && !firstFrame) {
                String log = serverLogTail();
                String[] lines = log.split("\n");
                StringBuilder tail = new StringBuilder();
                for (int i = Math.max(0, lines.length - 3); i < lines.length; i++) {
                    tail.append('\n').append(lines[i]);
                }
                VideoDecoder d = decoder;
                ui.onStatus("Packets received: " + packetCount + (d != null ? "\n" + d.describe() : "")
                        + "\nServer:" + tail);
                try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
            }
        }, "diagnostics");
        t.setDaemon(true);
        t.start();

        if (cfg.virtualDisplay && cfg.startApp != null && !cfg.startApp.trim().isEmpty()) {
            Thread la = new Thread(this::launchOnVirtualDisplay, "vd-launch");
            la.setDaemon(true);
            la.start();
        }
    }

    /** Fallback for start_app: find the virtual display id in the server output and `am start --display`. */
    private void launchOnVirtualDisplay() {
        try {
            Thread.sleep(2000);
            String log;
            synchronized (serverLog) { log = serverLog.toString(); }
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("(?i)display[^\\n]*?(?:id)?\\s*[=:]\\s*(\\d+)|\\(id=(\\d+)\\)").matcher(log);
            String id = null;
            while (m.find()) id = m.group(1) != null ? m.group(1) : m.group(2);
            if (id == null || "0".equals(id)) {
                ui.onStatus("Could not read the virtual display id from the server output");
                return;
            }
            String pkg = cfg.startApp.trim();
            String cmd = "am start --display " + id + " -n $(cmd package resolve-activity --brief"
                    + " -c android.intent.category.LAUNCHER " + pkg + " | tail -n 1)";
            ui.onStatus("am start on display " + id + ": " + Adb.shell(link, cmd).replace('\n', ' '));
        } catch (Exception ignored) {
        }
    }

    private void decodeLoop(InputStream in) throws IOException {
        byte[] hdr = new byte[12];
        byte[] buf = new byte[256 * 1024];
        boolean first = true;
        while (!stopped) {
            readFully(in, hdr, 12);
            ByteBuffer hb = ByteBuffer.wrap(hdr);
            long pf = hb.getLong();
            int size = hb.getInt();
            if (size < 0 || size > (16 << 20)) throw new IOException("bad packet size " + size);
            if (size > buf.length) buf = new byte[size];
            readFully(in, buf, size);
            boolean config = (pf & (1L << 63)) != 0;
            boolean key = (pf & (1L << 62)) != 0;
            long pts = pf & 0x3FFFFFFFFFFFFFFFL;
            if (config) {
                if (!first) decoder.restart(); // new SPS/PPS (rotation / size change)
                first = false;
                decoder.queue(buf, size, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG);
            } else {
                packetCount++;
                decoder.queue(buf, size, pts, key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
            }
        }
    }

    private void startServer(String scid) throws IOException {
        boolean needControl = cfg.screenOff || cfg.virtualDisplay;
        StringBuilder a = new StringBuilder();
        a.append("scid=").append(scid)
                .append(" log_level=info")
                .append(" video=true")
                .append(" control=").append(needControl)
                .append(" audio=").append(cfg.audio);
        if (cfg.audio) a.append(" audio_codec=raw audio_dup=false");
        a.append(" video_codec=").append(cfg.codec)
                .append(" video_bit_rate=").append(cfg.bitrateMbps * 1_000_000)
                .append(" max_size=").append(cfg.maxSize)
                .append(" max_fps=").append(cfg.maxFps)
                .append(" tunnel_forward=true send_dummy_byte=true send_device_meta=true")
                .append(" send_codec_meta=true send_frame_meta=true cleanup=true stay_awake=true")
                .append(" power_off_on_close=").append(cfg.screenOff);
        if (cfg.virtualDisplay) {
            a.append(" new_display=").append(Config.VIRTUAL_DISPLAY);
            String pkg = cfg.startApp == null ? "" : cfg.startApp.trim();
            if (!pkg.isEmpty() && pkg.matches("[A-Za-z0-9._]+")) {
                a.append(" start_app=").append(pkg);
                // HyperOS puts its own launcher/desktop UI on the virtual display, which wraps the app in a
                // floating phone-shaped window. With an app specified, render only the app.
                a.append(" vd_system_decorations=false");
            }
        }
        String cmd = "CLASSPATH=" + Config.REMOTE_JAR + " app_process / com.genymobile.scrcpy.Server "
                + Config.SERVER_VERSION + " " + a;
        serverIo = link.open("shell:" + cmd);
        final InputStream sin = serverIo.in();
        Thread t = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(sin, StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    synchronized (serverLog) { serverLog.append(line).append('\n'); }
                }
            } catch (IOException ignored) {
            }
            serverEnded = true;
        }, "server-log");
        t.setDaemon(true);
        t.start();
    }

    private String serverLogTail() {
        String log;
        synchronized (serverLog) { log = serverLog.toString().trim(); }
        if (log.isEmpty()) return "(no output from scrcpy-server)";
        return log.length() > 400 ? log.substring(log.length() - 400) : log;
    }

    private AdbStreamIo openSocket(String name, boolean first) throws IOException {
        final long deadline = System.currentTimeMillis() + SOCKET_TIMEOUT_MS;
        IOException last = null;
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            while (!stopped) {
                if (serverEnded) {
                    throw new IOException("scrcpy-server exited early.\nServer output:\n" + serverLogTail());
                }
                long rem = deadline - System.currentTimeMillis();
                if (rem <= 0) {
                    throw new IOException("Timed out waiting for scrcpy-server"
                            + (last != null ? " (" + last.getMessage() + ")" : "")
                            + ".\nServer output:\n" + serverLogTail());
                }
                AdbStreamIo io = null;
                try {
                    Future<AdbStreamIo> fut = exec.submit(() -> link.open("localabstract:" + name));
                    io = fut.get(Math.min(rem, 1200), TimeUnit.MILLISECONDS);
                    if (first) {
                        final AdbStreamIo f = io;
                        Future<Integer> byteFut = exec.submit(() -> f.in().read());
                        int b = byteFut.get(Math.max(200, deadline - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
                        if (b < 0) throw new EOFException("server closed the socket");
                    }
                    return io;
                } catch (TimeoutException te) {
                    last = new IOException("socket connect timeout");
                    closeQuiet(io);
                } catch (ExecutionException ee) {
                    last = (ee.getCause() instanceof IOException)
                            ? (IOException) ee.getCause()
                            : new IOException(ee.getCause());
                    closeQuiet(io);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted");
                }
                try {
                    Thread.sleep(150);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted");
                }
            }
            throw new IOException("stopped");
        } finally {
            exec.shutdownNow();
        }
    }

    /** readFully with a hard timeout (closes the stream on timeout so the reader thread ends). */
    private void readHeader(final AdbStreamIo io, final byte[] buf, final int len, long timeoutMs)
            throws IOException {
        final IOException[] err = new IOException[1];
        final boolean[] ok = new boolean[1];
        Thread t = new Thread(() -> {
            try {
                readFully(io.in(), buf, len);
                ok[0] = true;
            } catch (IOException e) {
                err[0] = e;
            }
        }, "header-read");
        t.setDaemon(true);
        t.start();
        try {
            t.join(timeoutMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        }
        if (t.isAlive()) {
            closeQuiet(io);
            if (serverEnded) {
                throw new IOException("scrcpy-server exited.\nServer output:\n" + serverLogTail());
            }
            throw new IOException("Timed out waiting for stream header.\nServer output:\n" + serverLogTail());
        }
        if (!ok[0]) throw err[0] != null ? err[0] : new IOException("header read failed");
    }

    private byte[] readAsset() throws IOException {
        try (InputStream in = assets.open(Config.ASSET_NAME)) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) o.write(b, 0, n);
            return o.toByteArray();
        } catch (IOException e) {
            throw new IOException("assets/scrcpy-server is missing - add the server binary and rebuild");
        }
    }

    private void check() throws IOException {
        if (stopped) throw new IOException("stopped");
    }

    private static void readFully(InputStream in, byte[] b, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(b, off, len - off);
            if (n < 0) throw new EOFException("socket closed");
            off += n;
        }
    }

    private static void closeQuiet(AdbStreamIo io) {
        if (io == null) return;
        try { io.close(); } catch (Throwable ignored) { }
    }
}
