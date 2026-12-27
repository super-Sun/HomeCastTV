package com.codelphi.airplay;

/** 把同一 AirPlay 会话的媒体时间轴映射到 AudioTrack 的实际播放时钟。 */
final class PlaybackClock {
    private static final long MAX_AUDIO_AGE_NS = 350_000_000L;
    private static final long MAX_COMPARABLE_OFFSET_NS = 700_000_000L;
    private static final long MAX_VIDEO_WAIT_NS = 160_000_000L;
    private static final long MAX_LATE_NS = 80_000_000L;
    private static final long MAX_SLEW_NS = 4_000_000L;

    private static long sourceUs;
    private static long presentationNs;
    private static long updatedNs;
    private static boolean valid;
    private static float playbackRate = 1.0f;

    private PlaybackClock() { }

    static synchronized void updateAudio(long ptsUs, long playedAtNs, long nowNs, float speed) {
        if (ptsUs <= 0 || playedAtNs <= 0) return;
        if (valid && nowNs - updatedNs <= MAX_AUDIO_AGE_NS) {
            long predicted = presentationNs + Math.round((ptsUs - sourceUs) * 1000.0 / playbackRate);
            long error = playedAtNs - predicted;
            if (Math.abs(error) <= 120_000_000L) {
                playedAtNs = predicted + Math.max(-MAX_SLEW_NS, Math.min(MAX_SLEW_NS, error));
            }
        }
        sourceUs = ptsUs;
        presentationNs = playedAtNs;
        updatedNs = nowNs;
        playbackRate = Math.max(0.95f, Math.min(1.10f, speed));
        valid = true;
    }

    static synchronized void clearAudio() {
        valid = false;
        playbackRate = 1.0f;
    }

    /**
     * 正值是 Surface 应呈现的单调时钟时间，-1 表示视频帧已明显落后，
     * 应只丢弃显示以保留解码参考链。无音频时立即呈现。
     */
    static synchronized long renderTime(long videoPtsUs, long nowNs) {
        long ahead = comparableOffsetNs(videoPtsUs, nowNs);
        if (ahead == Long.MIN_VALUE) return nowNs;
        if (ahead < -MAX_LATE_NS) return -1;
        return nowNs + Math.max(0, Math.min(MAX_VIDEO_WAIT_NS, ahead));
    }

    private static long comparableOffsetNs(long videoPtsUs, long nowNs) {
        if (!valid || videoPtsUs <= 0 || nowNs - updatedNs > MAX_AUDIO_AGE_NS) return Long.MIN_VALUE;
        long diffUs = videoPtsUs - sourceUs;
        if (Math.abs(diffUs) > 2_000_000L) return Long.MIN_VALUE;
        long target = presentationNs + Math.round(diffUs * 1000.0 / playbackRate);
        long ahead = target - nowNs;
        return Math.abs(ahead) > MAX_COMPARABLE_OFFSET_NS ? Long.MIN_VALUE : ahead;
    }

    static synchronized long offsetMillis(long videoPtsUs, long nowNs) {
        long ahead = comparableOffsetNs(videoPtsUs, nowNs);
        return ahead == Long.MIN_VALUE ? ahead : ahead / 1_000_000L;
    }
}
