package com.hy300.scrcpy.adb;

import java.io.Closeable;
import java.io.IOException;

/** An authenticated ADB connection (Wi-Fi or USB). */
public interface AdbLink extends Closeable {
    AdbStreamIo open(String destination) throws IOException;
    boolean isAlive();
    String describe();
}
