package com.hy300.scrcpy.adb;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

import io.github.muntashirakon.adb.AdbStream;

/** ADB over Wi-Fi (TLS) via libadb-android. */
public final class WirelessLink implements AdbLink {
    private final AdbManager mgr;
    private final String desc;

    public WirelessLink(AdbManager mgr, String desc) {
        this.mgr = mgr;
        this.desc = desc;
    }

    @Override
    public AdbStreamIo open(String destination) throws IOException {
        try {
            final AdbStream s = mgr.openStream(destination);
            final InputStream in = s.openInputStream();
            final OutputStream out = s.openOutputStream();
            return new AdbStreamIo() {
                @Override public InputStream in() { return in; }
                @Override public OutputStream out() { return out; }
                @Override public void close() throws IOException { s.close(); }
            };
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    @Override
    public boolean isAlive() {
        try {
            return mgr.isConnected();
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public String describe() {
        return "Wi-Fi " + desc;
    }

    @Override
    public void close() {
        try {
            mgr.disconnect();
        } catch (Throwable ignored) {
        }
    }
}
