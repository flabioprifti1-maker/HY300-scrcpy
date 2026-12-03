package com.hy300.scrcpy.adb;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * ADB over USB host (OTG). Classic ADB transport (CNXN/AUTH/OPEN/WRTE/OKAY/CLSE) with a
 * small stream multiplexer. TLS is not used on the USB transport, so no crypto beyond RSA AUTH.
 */
public final class UsbAdbLink implements AdbLink {
    private static final int A_CNXN = 0x4e584e43, A_AUTH = 0x48545541, A_OPEN = 0x4e45504f,
            A_OKAY = 0x59414b4f, A_CLSE = 0x45534c43, A_WRTE = 0x45545257;
    private static final byte[] EOF = new byte[0];

    private final UsbManager um;
    private final UsbDevice dev;
    private final AdbKeys keys;
    private UsbDeviceConnection conn;
    private UsbInterface iface;
    private UsbEndpoint epIn, epOut;
    private final Object wLock = new Object();
    private final ConcurrentHashMap<Integer, S> streams = new ConcurrentHashMap<>();
    private final AtomicInteger ids = new AtomicInteger(1);
    private volatile boolean closed;
    private volatile int maxData = 4096;

    private UsbAdbLink(UsbManager um, UsbDevice dev, AdbKeys keys) {
        this.um = um;
        this.dev = dev;
        this.keys = keys;
    }

    public static UsbInterface findAdbInterface(UsbDevice d) {
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface f = d.getInterface(i);
            if (f.getInterfaceClass() == 255 && f.getInterfaceSubclass() == 66
                    && f.getInterfaceProtocol() == 1) return f;
        }
        return null;
    }

    public static UsbAdbLink connect(UsbManager um, UsbDevice d, AdbKeys keys) throws IOException {
        UsbInterface ifc = findAdbInterface(d);
        if (ifc == null) throw new IOException("Device has no ADB interface (enable USB debugging)");
        UsbAdbLink l = new UsbAdbLink(um, d, keys);
        l.iface = ifc;
        l.conn = um.openDevice(d);
        if (l.conn == null) throw new IOException("openDevice failed (USB permission?)");
        if (!l.conn.claimInterface(ifc, true)) {
            l.conn.close();
            throw new IOException("claimInterface failed");
        }
        for (int i = 0; i < ifc.getEndpointCount(); i++) {
            UsbEndpoint ep = ifc.getEndpoint(i);
            if (ep.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
            if (ep.getDirection() == UsbConstants.USB_DIR_IN) l.epIn = ep;
            else l.epOut = ep;
        }
        if (l.epIn == null || l.epOut == null) {
            l.close();
            throw new IOException("ADB bulk endpoints not found");
        }
        try {
            l.handshake();
        } catch (IOException e) {
            l.close();
            throw e;
        }
        Thread t = new Thread(l::readerLoop, "usb-adb-reader");
        t.setDaemon(true);
        t.start();
        return l;
    }

    // ---------- framing ----------

    private static final class Msg {
        int cmd, a0, a1;
        byte[] data;
    }

    private void readFully(byte[] buf, int len, long deadline) throws IOException {
        int off = 0;
        while (off < len) {
            if (closed) throw new IOException("USB link closed");
            int r = conn.bulkTransfer(epIn, buf, off, Math.min(len - off, 16384), 1000);
            if (r > 0) {
                off += r;
            } else {
                if (deadline > 0 && System.currentTimeMillis() > deadline)
                    throw new IOException("USB read timeout (did you accept the prompt on the phone?)");
                if (!um.getDeviceList().containsKey(dev.getDeviceName()))
                    throw new IOException("USB device removed");
            }
        }
    }

    private Msg readMsg(long deadline) throws IOException {
        byte[] h = new byte[24];
        readFully(h, 24, deadline);
        ByteBuffer b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
        Msg m = new Msg();
        m.cmd = b.getInt();
        m.a0 = b.getInt();
        m.a1 = b.getInt();
        int len = b.getInt();
        b.getInt(); // data checksum (ignored for protocol >= 0x01000001)
        int magic = b.getInt();
        if ((m.cmd ^ magic) != -1) throw new IOException("Bad ADB packet magic");
        if (len < 0 || len > (1 << 20)) throw new IOException("Bad ADB payload length " + len);
        m.data = new byte[len];
        if (len > 0) readFully(m.data, len, deadline);
        return m;
    }

    private void writeAll(byte[] d, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = Math.min(len - off, 16384);
            int r = conn.bulkTransfer(epOut, d, off, n, 5000);
            if (r < 0) throw new IOException("USB write failed");
            off += r;
        }
    }

    private void send(int cmd, int a0, int a1, byte[] data) throws IOException {
        synchronized (wLock) {
            if (closed) throw new IOException("USB link closed");
            int len = data == null ? 0 : data.length;
            ByteBuffer b = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
            b.putInt(cmd).putInt(a0).putInt(a1).putInt(len).putInt(0).putInt(cmd ^ -1);
            writeAll(b.array(), 24);
            if (len > 0) writeAll(data, len);
        }
    }

    private void handshake() throws IOException {
        send(A_CNXN, 0x01000001, 256 * 1024, "host::\0".getBytes(StandardCharsets.US_ASCII));
        long deadline = System.currentTimeMillis() + 90_000;
        boolean signed = false;
        while (true) {
            Msg m = readMsg(deadline);
            if (m.cmd == A_CNXN) {
                maxData = Math.max(4096, Math.min(m.a1, 1 << 20));
                return;
            }
            if (m.cmd == A_AUTH && m.a0 == 1) {
                try {
                    if (!signed) {
                        send(A_AUTH, 2, 0, keys.signToken(m.data));
                        signed = true;
                    } else {
                        send(A_AUTH, 3, 0, keys.androidPublicKey("HY300-scrcpy@projector"));
                    }
                } catch (IOException e) {
                    throw e;
                } catch (Exception e) {
                    throw new IOException("AUTH failed: " + e.getMessage(), e);
                }
            }
        }
    }

    private void readerLoop() {
        try {
            while (!closed) {
                Msg m = readMsg(0);
                switch (m.cmd) {
                    case A_OKAY: {
                        S s = streams.get(m.a1);
                        if (s != null) {
                            if (s.remoteId == 0) {
                                s.remoteId = m.a0;
                                s.opened.countDown();
                            }
                            s.credit.release();
                        }
                        break;
                    }
                    case A_WRTE: {
                        S s = streams.get(m.a1);
                        if (s != null) {
                            if (m.data.length > 0) s.q.offer(m.data);
                            send(A_OKAY, m.a1, m.a0, null);
                        }
                        break;
                    }
                    case A_CLSE: {
                        S s = streams.remove(m.a1);
                        if (s != null) s.onRemoteClose();
                        break;
                    }
                    default:
                        break;
                }
            }
        } catch (IOException ignored) {
        } finally {
            shutdown();
        }
    }

    private void shutdown() {
        if (closed) return;
        closed = true;
        for (S s : streams.values()) s.onRemoteClose();
        streams.clear();
        try { conn.releaseInterface(iface); } catch (Throwable ignored) { }
        try { conn.close(); } catch (Throwable ignored) { }
    }

    // ---------- AdbLink ----------

    @Override
    public AdbStreamIo open(String destination) throws IOException {
        if (closed) throw new IOException("USB link closed");
        S s = new S(ids.getAndIncrement());
        streams.put(s.localId, s);
        send(A_OPEN, s.localId, 0, (destination + "\0").getBytes(StandardCharsets.UTF_8));
        try {
            if (!s.opened.await(10, TimeUnit.SECONDS)) {
                streams.remove(s.localId);
                throw new IOException("ADB open timeout: " + destination);
            }
        } catch (InterruptedException e) {
            throw new InterruptedIOException();
        }
        if (s.remoteClosed) throw new IOException("ADB service refused: " + destination);
        return s;
    }

    @Override
    public boolean isAlive() {
        return !closed;
    }

    @Override
    public String describe() {
        return "USB " + dev.getDeviceName();
    }

    @Override
    public void close() {
        shutdown();
    }

    private final class S implements AdbStreamIo {
        final int localId;
        volatile int remoteId;
        final CountDownLatch opened = new CountDownLatch(1);
        final LinkedBlockingQueue<byte[]> q = new LinkedBlockingQueue<>();
        final Semaphore credit = new Semaphore(0);
        volatile boolean remoteClosed, localClosed;
        private byte[] cur;
        private int pos;

        S(int id) {
            localId = id;
        }

        void onRemoteClose() {
            remoteClosed = true;
            opened.countDown();
            q.offer(EOF);
            credit.release(1000);
        }

        private final InputStream is = new InputStream() {
            @Override
            public int read() throws IOException {
                byte[] b = new byte[1];
                int n = read(b, 0, 1);
                return n < 0 ? -1 : (b[0] & 0xff);
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                if (len == 0) return 0;
                if (cur == null || pos >= cur.length) {
                    byte[] x;
                    try {
                        x = q.take();
                    } catch (InterruptedException e) {
                        throw new InterruptedIOException();
                    }
                    if (x == EOF) {
                        q.offer(EOF);
                        cur = null;
                        return -1;
                    }
                    cur = x;
                    pos = 0;
                }
                int n = Math.min(len, cur.length - pos);
                System.arraycopy(cur, pos, b, off, n);
                pos += n;
                return n;
            }
        };

        private final OutputStream os = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                write(new byte[]{(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                int chunk = Math.max(1, Math.min(maxData, 65536));
                while (len > 0) {
                    int n = Math.min(len, chunk);
                    try {
                        if (!credit.tryAcquire(15, TimeUnit.SECONDS))
                            throw new IOException("ADB write timeout");
                    } catch (InterruptedException e) {
                        throw new InterruptedIOException();
                    }
                    if (remoteClosed || localClosed) throw new IOException("ADB stream closed");
                    send(A_WRTE, localId, remoteId, Arrays.copyOfRange(b, off, off + n));
                    off += n;
                    len -= n;
                }
            }
        };

        @Override public InputStream in() { return is; }
        @Override public OutputStream out() { return os; }

        @Override
        public void close() {
            if (localClosed) return;
            localClosed = true;
            streams.remove(localId);
            if (!remoteClosed && !closed) {
                try { send(A_CLSE, localId, remoteId, null); } catch (IOException ignored) { }
            }
            q.offer(EOF);
            credit.release(1000);
        }
    }
}
