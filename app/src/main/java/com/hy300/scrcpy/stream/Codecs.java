package com.hy300.scrcpy.stream;

import android.media.MediaCodecInfo;
import android.media.MediaCodecList;

public final class Codecs {
    private Codecs() {}

    public static final String AVC = "video/avc";
    public static final String HEVC = "video/hevc";

    /** True if this device has a decoder for mime that is not Google's software one. */
    public static boolean hasHardwareDecoder(String mime) {
        return findDecoder(mime, true) != null;
    }

    /** hw=true: first non-Google decoder; hw=false: Google software decoder (c2.android.* preferred). */
    static String findDecoder(String mime, boolean hw) {
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            String google = null;
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (info.isEncoder()) continue;
                boolean match = false;
                for (String type : info.getSupportedTypes()) {
                    if (mime.equalsIgnoreCase(type)) { match = true; break; }
                }
                if (!match) continue;
                String n = info.getName();
                String ln = n.toLowerCase();
                boolean isGoogle = ln.startsWith("omx.google.") || ln.startsWith("c2.android.");
                if (hw && !isGoogle) return n;
                if (!hw && isGoogle) {
                    if (ln.startsWith("c2.android.")) return n;
                    if (google == null) google = n;
                }
            }
            return hw ? null : google;
        } catch (Throwable t) {
            return null;
        }
    }
}
