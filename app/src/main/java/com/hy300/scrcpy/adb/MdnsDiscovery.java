package com.hy300.scrcpy.adb;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;

import java.util.ArrayDeque;

/** NsdManager discovery of Wireless-debugging pairing and connect services. */
public final class MdnsDiscovery {
    public interface Listener {
        void onPairing(String host, int port);
        void onConnect(String host, int port);
    }

    private static final String T_PAIR = "_adb-tls-pairing._tcp";
    private static final String T_CONN = "_adb-tls-connect._tcp";

    private static final class Item {
        final NsdServiceInfo info;
        final boolean pairing;
        Item(NsdServiceInfo i, boolean p) { info = i; pairing = p; }
    }

    private final NsdManager nsd;
    private final Listener listener;
    private final ArrayDeque<Item> queue = new ArrayDeque<>();
    private boolean resolving;
    private NsdManager.DiscoveryListener pairDl, connDl;

    public MdnsDiscovery(Context ctx, Listener l) {
        nsd = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
        listener = l;
    }

    public void start() {
        stop();
        try {
            pairDl = make(true);
            connDl = make(false);
            nsd.discoverServices(T_PAIR, NsdManager.PROTOCOL_DNS_SD, pairDl);
            nsd.discoverServices(T_CONN, NsdManager.PROTOCOL_DNS_SD, connDl);
        } catch (Throwable ignored) {
        }
    }

    public void stop() {
        try { if (pairDl != null) nsd.stopServiceDiscovery(pairDl); } catch (Throwable ignored) { }
        try { if (connDl != null) nsd.stopServiceDiscovery(connDl); } catch (Throwable ignored) { }
        pairDl = null;
        connDl = null;
        synchronized (this) { queue.clear(); resolving = false; }
    }

    private NsdManager.DiscoveryListener make(final boolean pairing) {
        return new NsdManager.DiscoveryListener() {
            @Override public void onStartDiscoveryFailed(String t, int e) { }
            @Override public void onStopDiscoveryFailed(String t, int e) { }
            @Override public void onDiscoveryStarted(String t) { }
            @Override public void onDiscoveryStopped(String t) { }
            @Override public void onServiceLost(NsdServiceInfo s) { }
            @Override public void onServiceFound(NsdServiceInfo s) {
                synchronized (MdnsDiscovery.this) { queue.add(new Item(s, pairing)); }
                next();
            }
        };
    }

    private void next() {
        final Item it;
        synchronized (this) {
            if (resolving || queue.isEmpty()) return;
            it = queue.poll();
            resolving = true;
        }
        try {
            nsd.resolveService(it.info, new NsdManager.ResolveListener() {
                @Override public void onResolveFailed(NsdServiceInfo s, int e) { done(); }
                @Override public void onServiceResolved(NsdServiceInfo s) {
                    try {
                        if (s.getHost() != null) {
                            String h = s.getHost().getHostAddress();
                            if (it.pairing) listener.onPairing(h, s.getPort());
                            else listener.onConnect(h, s.getPort());
                        }
                    } finally {
                        done();
                    }
                }
            });
        } catch (Throwable t) {
            done();
        }
    }

    private void done() {
        synchronized (this) { resolving = false; }
        next();
    }
}
