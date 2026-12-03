package com.hy300.scrcpy.adb;

import com.hy300.scrcpy.Config;

import java.io.IOException;

/** Tracks and restores the phone's wm size override. */
public final class Resolution {
    private static boolean changed;

    private Resolution() {}

    public static synchronized void apply(AdbLink link) throws IOException {
        changed = true; // mark first: restore even if the command half-fails
        Adb.shell(link, "wm size " + Config.PROJECTOR_SIZE);
    }

    /** @return null if nothing to do, otherwise a short status string. */
    public static synchronized String reset(AdbLink link, boolean force) {
        if (!force && !changed) return null;
        if (link == null) return "No ADB connection - cannot reset (changed=" + changed + ")";
        try {
            Adb.shell(link, "wm size reset");
            changed = false;
            return "Phone resolution reset (wm size reset)";
        } catch (IOException e) {
            return "wm size reset failed: " + e.getMessage();
        }
    }
}
