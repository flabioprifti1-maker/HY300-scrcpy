package com.hy300.scrcpy;

public final class Config {
    private Config() {}
    /** Must match the scrcpy-server binary placed in assets/scrcpy-server. */
    public static final String SERVER_VERSION = "3.1";
    public static final String ASSET_NAME = "scrcpy-server";
    public static final String REMOTE_JAR = "/data/local/tmp/scrcpy-server.jar";
    public static final String PROJECTOR_SIZE = "720x1280";
    /** scrcpy v3.1 new_display argument: 1280x720 at 160 dpi. */
    public static final String VIRTUAL_DISPLAY = "1280x720/160";
}
