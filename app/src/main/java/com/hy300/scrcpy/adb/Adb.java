package com.hy300.scrcpy.adb;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/** Transport-independent helpers on top of AdbLink. */
public final class Adb {
    private Adb() {}

    public static String shell(AdbLink link, String cmd) throws IOException {
        AdbStreamIo io = link.open("shell:" + cmd);
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            try {
                int n;
                while ((n = io.in().read(b)) >= 0) bo.write(b, 0, n);
            } catch (IOException ignored) {
                // some stacks signal end-of-output with an exception
            }
            return new String(bo.toByteArray(), StandardCharsets.UTF_8).trim();
        } finally {
            try { io.close(); } catch (IOException ignored) { }
        }
    }

    private static byte[] syncHdr(String id, int arg) {
        ByteBuffer b = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        b.put(id.getBytes(StandardCharsets.US_ASCII)).putInt(arg);
        return b.array();
    }

    /** adb push via the sync: service. mode is decimal (e.g. 33188 = 0100644). */
    public static void push(AdbLink link, byte[] data, String remotePath, int mode) throws IOException {
        AdbStreamIo io = link.open("sync:");
        try {
            OutputStream o = io.out();
            byte[] spec = (remotePath + "," + mode).getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream first = new ByteArrayOutputStream();
            first.write(syncHdr("SEND", spec.length));
            first.write(spec);
            o.write(first.toByteArray());
            int off = 0;
            while (off < data.length) {
                int n = Math.min(32 * 1024, data.length - off);
                ByteBuffer chunk = ByteBuffer.allocate(8 + n).order(ByteOrder.LITTLE_ENDIAN);
                chunk.put("DATA".getBytes(StandardCharsets.US_ASCII)).putInt(n).put(data, off, n);
                o.write(chunk.array());
                off += n;
            }
            o.write(syncHdr("DONE", (int) (System.currentTimeMillis() / 1000)));
            o.flush();

            DataInputStream in = new DataInputStream(io.in());
            byte[] id = new byte[4];
            in.readFully(id);
            int len = Integer.reverseBytes(in.readInt());
            String tag = new String(id, StandardCharsets.US_ASCII);
            if (!"OKAY".equals(tag)) {
                String msg = "";
                if (len > 0 && len < 4096) {
                    byte[] m = new byte[len];
                    in.readFully(m);
                    msg = new String(m, StandardCharsets.UTF_8);
                }
                throw new IOException("push failed: " + tag + " " + msg);
            }
            try { o.write(syncHdr("QUIT", 0)); } catch (IOException ignored) { }
        } finally {
            try { io.close(); } catch (IOException ignored) { }
        }
    }
}
