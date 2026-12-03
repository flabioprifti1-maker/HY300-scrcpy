package com.hy300.scrcpy.stream;

import android.content.Intent;

public final class StreamConfig {
    public boolean matchProjector = true;
    public boolean audio = false;
    public boolean screenOff = true;
    public int maxSize = 1280;
    public int bitrateMbps = 2;
    public int maxFps = 60;

    public void putInto(Intent i) {
        i.putExtra("match", matchProjector).putExtra("audio", audio).putExtra("screenOff", screenOff)
                .putExtra("maxSize", maxSize).putExtra("bitrate", bitrateMbps).putExtra("fps", maxFps);
    }

    public static StreamConfig from(Intent i) {
        StreamConfig c = new StreamConfig();
        c.matchProjector = i.getBooleanExtra("match", true);
        c.audio = i.getBooleanExtra("audio", false);
        c.screenOff = i.getBooleanExtra("screenOff", true);
        c.maxSize = i.getIntExtra("maxSize", 1280);
        c.bitrateMbps = i.getIntExtra("bitrate", 2);
        c.maxFps = i.getIntExtra("fps", 60);
        return c;
    }
}
