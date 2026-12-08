package com.hy300.scrcpy.stream;

import java.io.ByteArrayOutputStream;

/** Reads the coded picture size from the SPS (NAL type 33) inside an Annex-B HEVC config packet. */
final class H265 {
    private H265() {}

    /** @return {width, height} or null. */
    static int[] parseSize(byte[] d, int len) {
        try {
            int s = -1, e = len;
            for (int i = 0; i + 3 < len; i++) {
                if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) {
                    int type = (d[i + 3] >> 1) & 0x3f;
                    if (s < 0 && type == 33) {
                        s = i + 5; // skip start code + 2-byte NAL header
                    } else if (s >= 0) {
                        e = i;
                        break;
                    }
                }
            }
            if (s < 0) return null;
            while (e > s && d[e - 1] == 0) e--;
            ByteArrayOutputStream rbsp = new ByteArrayOutputStream();
            int zeros = 0;
            for (int i = s; i < e; i++) {
                int b = d[i] & 0xff;
                if (zeros >= 2 && b == 3) { zeros = 0; continue; }
                rbsp.write(b);
                zeros = b == 0 ? zeros + 1 : 0;
            }
            Bits r = new Bits(rbsp.toByteArray());
            r.u(4);
            int maxSubLayersMinus1 = r.u(3);
            r.u(1);
            r.skip(88); // general profile/tier/compat/constraint flags
            r.u(8);     // general_level_idc
            boolean[] prof = new boolean[8], lvl = new boolean[8];
            for (int i = 0; i < maxSubLayersMinus1; i++) {
                prof[i] = r.u(1) == 1;
                lvl[i] = r.u(1) == 1;
            }
            if (maxSubLayersMinus1 > 0) {
                for (int i = maxSubLayersMinus1; i < 8; i++) r.u(2);
            }
            for (int i = 0; i < maxSubLayersMinus1; i++) {
                if (prof[i]) r.skip(88);
                if (lvl[i]) r.skip(8);
            }
            r.ue(); // sps_seq_parameter_set_id
            int chroma = r.ue();
            if (chroma == 3) r.u(1);
            int w = r.ue();
            int h = r.ue();
            if (r.u(1) == 1) {
                int l = r.ue(), rt = r.ue(), t = r.ue(), b = r.ue();
                int subW = (chroma == 1 || chroma == 2) ? 2 : 1;
                int subH = chroma == 1 ? 2 : 1;
                w -= subW * (l + rt);
                h -= subH * (t + b);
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
                int idx = pos >> 3;
                if (idx >= d.length) throw new IllegalStateException("eof");
                v = (v << 1) | ((d[idx] >> (7 - (pos & 7))) & 1);
                pos++;
            }
            return v;
        }

        void skip(int n) { pos += n; }

        int ue() {
            int zeros = 0;
            while (u(1) == 0) {
                if (++zeros > 31) throw new IllegalStateException("bad ue");
            }
            return zeros == 0 ? 0 : (int) ((1L << zeros) - 1 + u(zeros));
        }
    }
}
