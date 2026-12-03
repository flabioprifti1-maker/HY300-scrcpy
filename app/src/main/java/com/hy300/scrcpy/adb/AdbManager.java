package com.hy300.scrcpy.adb;

import androidx.annotation.NonNull;

import java.security.PrivateKey;
import java.security.cert.Certificate;

import io.github.muntashirakon.adb.AbsAdbConnectionManager;

/** libadb-android connection manager backed by our persisted RSA key + certificate. */
public class AdbManager extends AbsAdbConnectionManager {
    private final AdbKeys keys;

    public AdbManager(AdbKeys keys) {
        this.keys = keys;
        setApi(34); // remote phone runs Android 11+ adbd -> use TLS
    }

    @NonNull
    @Override
    public PrivateKey getPrivateKey() {
        return keys.privateKey;
    }

    @NonNull
    @Override
    public Certificate getCertificate() {
        return keys.certificate;
    }

    @NonNull
    @Override
    public String getDeviceName() {
        return "HY300-scrcpy";
    }
}
