package io.github.lengsukq.opaldesk.net;

import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.os.Build;
import java.util.ArrayList;
import java.util.List;

/** Shared receiver hardware policy. Only queried during negotiation/configuration. */
public final class Av1DecoderCapabilities {
    public static final String MIME = "video/av01";
    public static final int CODEC_ID = 3;
    public static final int DOWNGRADE_FLAG = 1;
    private Av1DecoderCapabilities() {}

    public static final class Candidate {
        public final String name;
        public final boolean lowLatency;
        Candidate(String name, boolean lowLatency) { this.name = name; this.lowLatency = lowLatency; }
    }

    public static List<Candidate> candidates(int width, int height, int fps) {
        List<Candidate> preferred = new ArrayList<>(), normal = new ArrayList<>();
        if (Build.VERSION.SDK_INT < 29) return preferred;
        try {
            for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                try {
                    if (info.isEncoder() || !info.isHardwareAccelerated() || info.isSoftwareOnly()) continue;
                    String type = null;
                    for (String value : info.getSupportedTypes()) if (MIME.equalsIgnoreCase(value)) { type = value; break; }
                    if (type == null) continue;
                    MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(type);
                    boolean main8 = false;
                    for (MediaCodecInfo.CodecProfileLevel pl : caps.profileLevels) {
                        if (pl.profile == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain8) main8 = true;
                    }
                    // Surface output need not be listed explicitly by all decoder vendors.
                    if (!main8 && caps.profileLevels.length > 0) continue;
                    MediaCodecInfo.VideoCapabilities video = caps.getVideoCapabilities();
                    if (width > 0 && (video == null || !video.areSizeAndRateSupported(width, height, fps))) continue;
                    boolean low = Build.VERSION.SDK_INT >= 30 && caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency);
                    Candidate c = new Candidate(info.getName(), low);
                    (low ? preferred : normal).add(c);
                } catch (RuntimeException ignored) { /* try the next advertised codec */ }
            }
        } catch (RuntimeException ignored) {}
        preferred.addAll(normal);
        return preferred;
    }
}
