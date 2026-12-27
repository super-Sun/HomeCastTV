package com.codelphi.airplay;

import java.util.Locale;

/** A sample of the active video path. Unknown values are displayed explicitly. */
final class StreamInfo {
    int width, height;
    String codec = "—";
    double sourceFps, outputFps;
    long bitrate, measuredBitrate, networkBitrate, rendered, dropped;
    String bitrateLabel = "视频码率";

    String describe() {
        long total = rendered + dropped;
        return String.format(Locale.CHINA,
                "分辨率    %s\n编码格式    %s\n源帧率    %s\n输出帧率    %s\n%s    %s\n丢帧率    %s%s%s",
                width > 0 && height > 0 ? width + " × " + height : "—",
                codec, fps(sourceFps), fps(outputFps), bitrateLabel, rate(bitrate),
                total > 0 ? String.format(Locale.CHINA, "%.2f%%（%d / %d）", dropped * 100.0 / total, dropped, total) : "—",
                measuredBitrate > 0 ? "\n媒体分片估算码率    " + rate(measuredBitrate) : "",
                networkBitrate > 0 ? "\n网络带宽估算    " + rate(networkBitrate) : "");
    }

    static String rate(long bits) {
        return bits > 0 ? String.format(Locale.CHINA, "%.2f Mbps", bits / 1_000_000.0) : "—";
    }

    static String fps(double value) {
        return value > 0 ? String.format(Locale.CHINA, "%.1f fps", value) : "—";
    }
}
