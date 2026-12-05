package com.hy300.scrcpy.stream;

import java.io.ByteArrayOutputStream;

/** Minimal H.264 Annex-B helpers: split SPS/PPS and read the coded picture size from an SPS. */
final class H264 {
    private H264() {}

    private static final byte[] START = {0, 0, 0, 1};

    /** @return {sps, pps} each prefixed with a 4-byte start code; entries are null when absent. */
    static byte[][] splitConfig(byte[] d, int len) {
        byte[][] out = new byte[2][];
        int n = 0;
        int[] starts = new int[16];
        for (int i = 0; i + 2 < len && n < 16; i++) {
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) {
                starts[n++] = i + 3;
                i += 2;
            }
        }
        for (int k = 0; k < n; k++) {
            int s = starts[k];
            int e = (k + 1 < n) ? starts[k + 1] - 3 : len;
            while (e > s && d[e - 1] == 0) e--;
            if (e <= s) continue;
            int type = d[s] & 0x1f;
            int idx = type == 7 ? 0 : type == 8 ? 1 : -1;
            if (idx < 0 || out[idx] != null) continue;
            byte[] nal = new byte[4 + e - s];
            System.arraycopy(START, 0, nal, 0, 4);
            System.arraycopy(d, s, nal, 4, e - s);
            out[idx] = nal;
        }
        return out;
    }

    /** @param sps SPS NAL including the 4-byte start code. @return {width, height} or null. */
    static int[] parseSize(byte[] sps) {
        try {
            // strip start code + NAL header, remove emulation-prevention bytes
            ByteArrayOutputStream rbsp = new ByteArrayOutputStream();
            int zeros = 0;
            for (int i = 5; i < sps.length; i++) {
                int b = sps[i] & 0xff;
                if (zeros >= 2 && b == 3) { zeros = 0; continue; }
                rbsp.write(b);
                zeros = b == 0 ? zeros + 1 : 0;
            }
            Bits r = new Bits(rbsp.toByteArray());
            int profile = r.u(8);
            r.u(8);
            r.u(8);
            r.ue();
            int chroma = 1;
            if (profile == 100 || profile == 110 || profile == 122 || profile == 244 || profile == 44
                    || profile == 83 || profile == 86 || profile == 118 || profile == 128
                    || profile == 138 || profile == 139 || profile == 134 || profile == 135) {
                chroma = r.ue();
                if (chroma == 3) r.u(1);
                r.ue();
                r.ue();
                r.u(1);
                if (r.u(1) == 1) {
                    int lists = chroma != 3 ? 8 : 12;
                    for (int i = 0; i < lists; i++) {
                        if (r.u(1) == 1) {
                            int size = i < 6 ? 16 : 64, last = 8, next = 8;
                            for (int j = 0; j < size; j++) {
                                if (next != 0) next = (last + r.se() + 256) % 256;
                                last = next == 0 ? last : next;
                            }
                        }
                    }
                }
            }
            r.ue();
            int pocType = r.ue();
            if (pocType == 0) {
                r.ue();
            } else if (pocType == 1) {
                r.u(1);
                r.se();
                r.se();
                int cnt = r.ue();
                for (int i = 0; i < cnt; i++) r.se();
            }
            r.ue();
            r.u(1);
            int wMbs = r.ue() + 1;
            int hMap = r.ue() + 1;
            int frameMbsOnly = r.u(1);
            if (frameMbsOnly == 0) r.u(1);
            r.u(1);
            int w = wMbs * 16, h = hMap * 16 * (2 - frameMbsOnly);
            if (r.u(1) == 1) {
                int l = r.ue(), rt = r.ue(), t = r.ue(), b = r.ue();
                int cx = (chroma == 0 || chroma == 3) ? 1 : 2;
                int cy = (chroma == 1 ? 2 : 1) * (2 - frameMbsOnly);
                if (chroma == 0) cy = 2 - frameMbsOnly;
                w -= (l + rt) * cx;
                h -= (t + b) * cy;
            }
            return (w > 0 && h > 0) ? new int[]{w, h} : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static final class Bits {
        private final byte[] d;
        private int pos;

        Bits(byte[] d) { this.d = d; }

        int u(int n) {
            int v = 0;
            for (int i = 0; i < n; i++) {
                int byteIdx = pos >> 3;
                if (byteIdx >= d.length) throw new IllegalStateException("eof");
                v = (v << 1) | ((d[byteIdx] >> (7 - (pos & 7))) & 1);
                pos++;
            }
            return v;
        }

        int ue() {
            int zeros = 0;
            while (u(1) == 0) {
                if (++zeros > 31) throw new IllegalStateException("bad ue");
            }
            return zeros == 0 ? 0 : (int) ((1L << zeros) - 1 + u(zeros));
        }

        int se() {
            int k = ue();
            return (k & 1) == 1 ? (k + 1) / 2 : -(k / 2);
        }
    }
}
