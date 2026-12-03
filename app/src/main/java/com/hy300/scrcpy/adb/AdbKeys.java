package com.hy300.scrcpy.adb;

import android.content.Context;
import android.util.Base64;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Persistent RSA-2048 ADB identity (private key + self-signed cert) kept in internal storage.
 * The same key is used for TLS (wireless) and for legacy AUTH (USB).
 */
public final class AdbKeys {
    public final PrivateKey privateKey;
    public final X509Certificate certificate;

    private AdbKeys(PrivateKey k, X509Certificate c) {
        privateKey = k;
        certificate = c;
    }

    public static AdbKeys loadOrCreate(Context ctx) throws Exception {
        File kf = new File(ctx.getFilesDir(), "adb_key.pk8");
        File cf = new File(ctx.getFilesDir(), "adb_cert.der");
        if (kf.exists() && cf.exists()) {
            try {
                PrivateKey pk = KeyFactory.getInstance("RSA")
                        .generatePrivate(new PKCS8EncodedKeySpec(readAll(kf)));
                X509Certificate cert = (X509Certificate) CertificateFactory.getInstance("X.509")
                        .generateCertificate(new ByteArrayInputStream(readAll(cf)));
                return new AdbKeys(pk, cert);
            } catch (Exception ignored) {
                // fall through and regenerate
            }
        }
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        KeyPair kp = g.generateKeyPair();
        byte[] der = selfSigned(kp);
        writeAll(kf, kp.getPrivate().getEncoded());
        writeAll(cf, der);
        X509Certificate cert = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(der));
        return new AdbKeys(kp.getPrivate(), cert);
    }

    public RSAPublicKey publicKey() {
        return (RSAPublicKey) certificate.getPublicKey();
    }

    // ---------- legacy ADB AUTH helpers (USB) ----------

    private static final byte[] SHA1_PREFIX = {
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14};

    /** Signs the 20-byte AUTH token the way adbd expects (RSA PKCS#1 v1.5 + SHA-1 DigestInfo, no re-hash). */
    public byte[] signToken(byte[] token) throws Exception {
        Signature s = Signature.getInstance("NONEwithRSA");
        s.initSign(privateKey);
        s.update(SHA1_PREFIX);
        s.update(token);
        return s.sign();
    }

    /** Public key in Android's adb_keys format (base64 struct + " name\0"). */
    public byte[] androidPublicKey(String name) {
        RSAPublicKey k = publicKey();
        BigInteger n = k.getModulus();
        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        long n0inv = r32.subtract(n.mod(r32).modInverse(r32)).longValue() & 0xFFFFFFFFL;
        BigInteger rr = BigInteger.ONE.shiftLeft(2048 * 2).mod(n);
        ByteBuffer b = ByteBuffer.allocate(4 + 4 + 256 + 256 + 4).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(64);
        b.putInt((int) n0inv);
        b.put(le(n, 256));
        b.put(le(rr, 256));
        b.putInt(k.getPublicExponent().intValue());
        String s = Base64.encodeToString(b.array(), Base64.NO_WRAP) + " " + name + "\0";
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] le(BigInteger v, int len) {
        byte[] be = v.toByteArray();
        byte[] out = new byte[len];
        for (int i = 0; i < len; i++) {
            int idx = be.length - 1 - i;
            out[i] = idx >= 0 ? be[idx] : 0;
        }
        return out;
    }

    // ---------- tiny DER builder for a self-signed X.509 cert ----------

    private static byte[] tlv(int tag, byte[]... parts) {
        int len = 0;
        for (byte[] p : parts) len += p.length;
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(tag);
        if (len < 128) {
            o.write(len);
        } else if (len < 256) {
            o.write(0x81);
            o.write(len);
        } else {
            o.write(0x82);
            o.write(len >> 8);
            o.write(len & 0xff);
        }
        for (byte[] p : parts) o.write(p, 0, p.length);
        return o.toByteArray();
    }

    private static byte[] utcTime(long ms) {
        SimpleDateFormat f = new SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return tlv(0x17, f.format(new Date(ms)).getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] selfSigned(KeyPair kp) throws Exception {
        byte[] sigAlg = new byte[]{0x30, 0x0D, 0x06, 0x09, 0x2A, (byte) 0x86, 0x48, (byte) 0x86,
                (byte) 0xF7, 0x0D, 0x01, 0x01, 0x0B, 0x05, 0x00}; // sha256WithRSAEncryption
        byte[] name = tlv(0x30, tlv(0x31, tlv(0x30,
                tlv(0x06, new byte[]{0x55, 0x04, 0x03}),
                tlv(0x0C, "HY300 scrcpy".getBytes(StandardCharsets.UTF_8)))));
        byte[] serialBytes = new byte[8];
        new SecureRandom().nextBytes(serialBytes);
        serialBytes[0] = (byte) ((serialBytes[0] & 0x7f) | 0x10);
        long now = System.currentTimeMillis();
        long end = now + 20L * 365L * 24L * 3600L * 1000L;
        byte[] tbs = tlv(0x30,
                new byte[]{(byte) 0xA0, 0x03, 0x02, 0x01, 0x02},
                tlv(0x02, serialBytes),
                sigAlg,
                name,
                tlv(0x30, utcTime(now - 86400000L), utcTime(end)),
                name,
                kp.getPublic().getEncoded());
        Signature s = Signature.getInstance("SHA256withRSA");
        s.initSign(kp.getPrivate());
        s.update(tbs);
        byte[] sig = s.sign();
        byte[] bits = new byte[sig.length + 1];
        System.arraycopy(sig, 0, bits, 1, sig.length);
        return tlv(0x30, tbs, sigAlg, tlv(0x03, bits));
    }

    private static byte[] readAll(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) > 0) o.write(b, 0, n);
            return o.toByteArray();
        }
    }

    private static void writeAll(File f, byte[] d) throws Exception {
        try (FileOutputStream o = new FileOutputStream(f)) {
            o.write(d);
        }
    }
}
