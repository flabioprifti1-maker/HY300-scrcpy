package com.hy300.scrcpy;

import android.app.Application;
import android.content.Context;

import com.hy300.scrcpy.adb.AdbKeys;
import com.hy300.scrcpy.adb.AdbLink;
import com.hy300.scrcpy.adb.AdbManager;

import org.conscrypt.Conscrypt;

import java.security.Security;

public class App extends Application {
    private static volatile AdbLink link;
    private static AdbKeys keys;
    private static AdbManager wireless;

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            Security.insertProviderAt(Conscrypt.newProvider(), 1);
        } catch (Throwable ignored) {
        }
    }

    public static synchronized AdbKeys keys(Context c) throws Exception {
        if (keys == null) keys = AdbKeys.loadOrCreate(c.getApplicationContext());
        return keys;
    }

    public static synchronized AdbManager wireless(Context c) throws Exception {
        if (wireless == null) wireless = new AdbManager(keys(c));
        return wireless;
    }

    public static AdbLink link() {
        AdbLink l = link;
        return (l != null && l.isAlive()) ? l : null;
    }

    public static synchronized void setLink(AdbLink l) {
        dropLink();
        link = l;
    }

    public static synchronized void dropLink() {
        AdbLink old = link;
        link = null;
        if (old != null) {
            try {
                old.close();
            } catch (Exception ignored) {
            }
        }
    }
}
