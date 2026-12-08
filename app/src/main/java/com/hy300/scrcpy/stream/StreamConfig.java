package com.hy300.scrcpy.stream;

import android.content.Intent;

public final class StreamConfig {
    public boolean matchProjector = true;
    public boolean audio = false;
    public boolean screenOff = true;
    /** true = scrcpy --new-display (1280x720 virtual secondary display), false = mirror main screen. */
    public boolean virtualDisplay = false;
    /** package to launch on the virtual display ("" = none). */
    public String startApp = "";
    /** "h264" or "h265". */
    public String codec = "h264";
    public int maxSize = 1280;
    public int bitrateMbps = 2;
    public int maxFps = 60;

    public void putInto(Intent i) {
        i.putExtra("match", matchProjector).putExtra("audio", audio).putExtra("screenOff", screenOff)
                .putExtra("codec", codec).putExtra("virtual", virtualDisplay).putExtra("startApp", startApp)
                .putExtra("maxSize", maxSize).putExtra("bitrate", bitrateMbps).putExtra("fps", maxFps);
    }

    public static StreamConfig from(Intent i) {
        StreamConfig c = new StreamConfig();
        c.matchProjector = i.getBooleanExtra("match", true);
        c.audio = i.getBooleanExtra("audio", false);
        c.screenOff = i.getBooleanExtra("screenOff", true);
        String cd = i.getStringExtra("codec");
        c.codec = "h265".equals(cd) ? "h265" : "h264";
        c.virtualDisplay = i.getBooleanExtra("virtual", false);
        String a = i.getStringExtra("startApp");
        c.startApp = a == null ? "" : a;
        c.maxSize = i.getIntExtra("maxSize", 1280);
        c.bitrateMbps = i.getIntExtra("bitrate", 2);
        c.maxFps = i.getIntExtra("fps", 60);
        return c;
    }
}
