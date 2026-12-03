package com.hy300.scrcpy.adb;

import java.io.Closeable;
import java.io.InputStream;
import java.io.OutputStream;

/** One open ADB service stream (shell:, sync:, localabstract:...). */
public interface AdbStreamIo extends Closeable {
    InputStream in();
    OutputStream out();
}
