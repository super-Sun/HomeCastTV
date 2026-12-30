package com.codelphi.airplay;

import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;
import androidx.media3.common.*;
import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.DecoderCounters;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter;
import androidx.media3.exoplayer.source.LoadEventInfo;
import androidx.media3.exoplayer.source.MediaLoadData;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.Locale;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

@OptIn(markerClass = UnstableApi.class)
final class MediaReceiver {
    interface Listener {
        void onStateChanged();
        void onSizeChanged(int width, int height);
    }

    static final class QualityOption {
        final String label;
        final TrackGroup group;
        final int index;
        QualityOption(String label, TrackGroup group, int index) {
            this.label = label;
            this.group = group;
            this.index = index;
        }
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final double[] STOPPED = {-1, -1, 0, 0, 0};
    private static volatile double[] snapshot = STOPPED;
    private static volatile boolean active;
    private static volatile boolean detached;
    private static volatile boolean dlna;
    private static float dlnaVolume = 1f;
    private static volatile String error;
    private static Listener listener;
    private static Surface surface;
    private static ExoPlayer player;
    private static DefaultTrackSelector selector;
    private static DefaultBandwidthMeter meter;
    private static VideoInputMetrics inputMetrics;
    private static String requestedUrl;
    private static volatile String activeSession;
    private static long playGeneration, playStartedAt;
    private static boolean switchingLive;
    private static float startSeconds;
    private static boolean shouldPlay, triedHls;
    private static DecoderCounters counters;
    private static long previousTime, previousRendered, archivedRendered, archivedDropped, lastLogTime;
    private static long segmentBytes, segmentDuration, measuredBitrate;
    private static StreamInfo streamInfo = new StreamInfo();

    private MediaReceiver() {}
    static boolean isActive() { return active; }
    static boolean isDlna() { return active && dlna; }
    static boolean ownsDlna(String session) { return isDlna() && session != null && session.equals(activeSession); }
    static String getError() { return error; }
    static double[] getInfo(String session) {
        return (detached || !matchesSession(session) ? STOPPED : snapshot).clone();
    }

    private static boolean matchesSession(String session) {
        String current = activeSession;
        return !dlna && (session == null || session.isEmpty() || current == null || current.isEmpty() || current.equals(session));
    }

    /** Diagnostic ID only; never log signed URLs or raw session identifiers. */
    private static String fingerprint(String value) {
        if (value == null || value.isEmpty()) return "—";
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return String.format(Locale.ROOT, "%02x%02x%02x%02x", digest[0], digest[1], digest[2], digest[3]);
        } catch (java.security.NoSuchAlgorithmException e) {
            return "—";
        }
    }
    static boolean isDetached() { return detached; }
    static boolean isLive() { return player != null && player.isCurrentMediaItemLive(); }

    static boolean keepLivePlaying() {
        return App.get().getSharedPreferences("live_playback", android.content.Context.MODE_PRIVATE)
                .getBoolean("keep_playing", false);
    }

    static void setKeepLivePlaying(boolean enabled) {
        App.get().getSharedPreferences("live_playback", android.content.Context.MODE_PRIVATE)
                .edit().putBoolean("keep_playing", enabled).apply();
        if (!enabled && detached) stopOnMain();
        else notifyState();
    }
    static StreamInfo streamInfo() { return streamInfo; }
    static void setListener(Listener value) { listener = value; }

    static void setSurface(Surface output) {
        surface = output;
        if (player != null) player.setVideoSurface(output);
        else if (active) startIfReady();
    }

    static boolean validMediaUri(String location) {
        if (location == null || location.length() > 16384) return false;
        Uri address = Uri.parse(location);
        String scheme = address.getScheme();
        return address.getHost() != null && ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme));
    }

    static void play(String location, float position, String session) {
        if (!validMediaUri(location)) return;
        MAIN.post(() -> beginPlayback(location, position, session, false, true));
    }

    // DLNA controls run on the player's main looper so SetURI/Play/Stop remain ordered.
    static void prepareDlna(String location, float position, String session, float volume, boolean autoPlay) {
        NativeBridge.prepareMediaSwitch();
        dlnaVolume = volume;
        beginPlayback(location, position, session, true, autoPlay);
    }

    static void setDlnaPlaying(String session, boolean playing) {
        if (!ownsDlna(session)) return;
        shouldPlay = playing;
        if (player != null) player.setPlayWhenReady(playing);
        refreshSnapshot();
    }

    static void seekDlna(String session, float seconds) {
        if (!ownsDlna(session)) return;
        startSeconds = Math.max(0, seconds);
        if (player != null) player.seekTo((long) (startSeconds * 1000));
        refreshSnapshot();
    }

    static void stopDlna(String session) {
        if (ownsDlna(session)) stopOnMain();
    }

    static void setDlnaVolume(float volume) {
        dlnaVolume = volume;
        if (isDlna() && player != null) player.setVolume(volume);
    }

    static double[] dlnaInfo(String session) {
        if (!ownsDlna(session)) return STOPPED.clone();
        refreshSnapshot();
        return snapshot.clone();
    }

    private static void beginPlayback(String location, float position, String session, boolean fromDlna, boolean autoPlay) {
        Uri address = Uri.parse(location);
        boolean sameAddress = location.equals(requestedUrl);
        switchingLive = !fromDlna && active && (isLive() || detached);
        playGeneration++;
        playStartedAt = SystemClock.elapsedRealtime();
        Log.i("MediaReceiver", (fromDlna ? "DLNA" : "AirPlay") + " 播放请求 #" + playGeneration
                + " 会话=" + fingerprint(session) + " 地址=" + fingerprint(location)
                + " 路径=" + fingerprint(address.getEncodedPath()) + " 重复地址=" + sameAddress);
        releasePlayer();
        detached = false;
        dlna = fromDlna;
        activeSession = session;
        requestedUrl = location;
        startSeconds = Math.max(0f, position);
        shouldPlay = autoPlay;
        triedHls = false;
        error = null;
        active = true;
        snapshot = new double[]{0, 0, 0, 0, 1};
        notifyState();
        startIfReady();
    }

    private static void startIfReady() {
        if (!active || requestedUrl == null || surface == null || !surface.isValid() || player != null) return;
        try {
            selector = new DefaultTrackSelector(App.get());
            selector.setParameters(selector.buildUponParameters()
                    .setMaxVideoSize(3840, 2160)
                    .setViewportSize(3840, 2160, false)
                    .setExceedVideoConstraintsIfNecessary(false));
            meter = new DefaultBandwidthMeter.Builder(App.get()).setInitialBitrateEstimate(20_000_000L).build();
            inputMetrics = new VideoInputMetrics();
            DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                    .setDefaultRequestProperties(Map.of("Cache-Control", "no-cache", "Pragma", "no-cache"));
            DefaultMediaSourceFactory sources = new DefaultMediaSourceFactory(new DefaultDataSource.Factory(App.get(), http));
            ExoPlayer instance = new ExoPlayer.Builder(App.get(), inputMetrics.renderers(App.get())).setTrackSelector(selector)
                    .setMediaSourceFactory(sources).setBandwidthMeter(meter).build();
            player = instance;
            if (dlna) instance.setVolume(dlnaVolume);
            instance.setAudioAttributes(new AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true);
            instance.setVideoSurface(surface);
            instance.addListener(new Player.Listener() {
                @Override public void onVideoSizeChanged(VideoSize size) {
                    if (instance == player && listener != null) listener.onSizeChanged(size.width, size.height);
                }
                @Override public void onPlaybackStateChanged(int state) {
                    if (instance != player) return;
                    if (state == Player.STATE_ENDED) stopOnMain();
                    else { refreshSnapshot(); notifyState(); }
                }
                @Override public void onTracksChanged(Tracks tracks) {
                    if (instance == player) Log.i("MediaReceiver", "可选视频轨道 " + qualityOptions().size()
                            + "（含自动模式），直播=" + instance.isCurrentMediaItemLive());
                }
                @Override public void onPlayerError(PlaybackException failure) {
                    if (instance != player) return;
                    // Extensionless AirPlay HLS URLs may be initially classified as progressive.
                    if (!triedHls && failure.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED) {
                        triedHls = true;
                        prepareMedia(instance, true);
                    } else fail("视频投屏播放失败（" + failure.getErrorCodeName() + "）");
                }
            });
            instance.addAnalyticsListener(new AnalyticsListener() {
                private boolean manifestLogged, segmentLogged;
                @Override public void onVideoEnabled(EventTime time, DecoderCounters value) {
                    if (instance == player) counters = value;
                }
                @Override public void onVideoDisabled(EventTime time, DecoderCounters value) {
                    if (instance != player) return;
                    value.ensureUpdated();
                    archivedRendered += value.renderedOutputBufferCount;
                    archivedDropped += value.droppedBufferCount;
                    counters = null;
                }
                @Override public void onLoadCompleted(EventTime time, LoadEventInfo load, MediaLoadData data) {
                    if (instance != player) return;
                    if (data.dataType == C.DATA_TYPE_MANIFEST && !manifestLogged) {
                        manifestLogged = true;
                        Log.i("MediaReceiver", "直播清单 #" + playGeneration + " 地址=" + fingerprint(load.uri.toString())
                                + " 路径=" + fingerprint(load.uri.getEncodedPath()));
                    }
                    if (data.dataType == C.DATA_TYPE_MEDIA && !segmentLogged) {
                        segmentLogged = true;
                        Log.i("MediaReceiver", "首个媒体分片 #" + playGeneration + " 路径=" + fingerprint(load.uri.getEncodedPath()));
                    }
                    if (data.dataType != C.DATA_TYPE_MEDIA
                            || data.trackType != C.TRACK_TYPE_VIDEO && data.trackType != C.TRACK_TYPE_DEFAULT
                            && data.trackType != C.TRACK_TYPE_UNKNOWN) return;
                    long duration = data.mediaEndTimeMs - data.mediaStartTimeMs;
                    if (data.mediaStartTimeMs == C.TIME_UNSET || data.mediaEndTimeMs == C.TIME_UNSET
                            || duration <= 0 || duration > 120_000) return;
                    segmentBytes += load.bytesLoaded;
                    segmentDuration += duration;
                    if (segmentDuration >= 3000) {
                        measuredBitrate = segmentBytes * 8000 / segmentDuration;
                        segmentBytes = segmentDuration = 0;
                    }
                }
            });
            String path = Uri.parse(requestedUrl).getPath();
            triedHls = path != null && path.toLowerCase(java.util.Locale.ROOT).endsWith(".m3u8");
            prepareMedia(instance, triedHls);
            MAIN.post(update);
            Log.i("MediaReceiver", "收到视频媒体播放请求");
        } catch (Exception e) {
            fail("无法打开手机发送的视频");
        }
    }

    private static void prepareMedia(ExoPlayer instance, boolean hls) {
        MediaItem.Builder item = new MediaItem.Builder().setUri(requestedUrl);
        if (hls) item.setMimeType(MimeTypes.APPLICATION_M3U8);
        instance.setMediaItem(item.build());
        if (startSeconds > 0) instance.seekTo((long) (startSeconds * 1000));
        instance.setPlayWhenReady(shouldPlay);
        instance.prepare();
    }

    static List<QualityOption> qualityOptions() {
        List<QualityOption> options = new ArrayList<>();
        options.add(new QualityOption("自动（最高画质优先）", null, -1));
        if (player == null) return options;
        List<QualityOption> variants = new ArrayList<>();
        for (Tracks.Group group : player.getCurrentTracks().getGroups()) {
            if (group.getType() != C.TRACK_TYPE_VIDEO) continue;
            for (int i = 0; i < group.length; i++) {
                if (!group.isTrackSupported(i)) continue;
                Format f = group.getTrackFormat(i);
                String label = (f.width > 0 && f.height > 0 ? f.width + "×" + f.height : "视频轨道 " + (i + 1))
                        + "  " + StreamInfo.fps(f.frameRate) + "  " + StreamInfo.rate(f.bitrate);
                variants.add(new QualityOption(label, group.getMediaTrackGroup(), i));
            }
        }
        variants.sort(Comparator.comparingLong((QualityOption o) -> {
            Format f = o.group.getFormat(o.index);
            return ((long) Math.max(0, f.height) << 32) + Math.max(0, f.bitrate);
        }).reversed());
        options.addAll(variants);
        return options;
    }

    static int selectedQuality(List<QualityOption> options) {
        if (selector == null) return 0;
        for (int i = 1; i < options.size(); i++) {
            QualityOption option = options.get(i);
            TrackSelectionOverride override = selector.getParameters().overrides.get(option.group);
            if (override != null && override.trackIndices.contains(option.index)) return i;
        }
        return 0;
    }

    static void selectQuality(QualityOption option) {
        if (player == null || selector == null) return;
        if (option.group != null && player.getCurrentTracks().getGroups().stream()
                .noneMatch(group -> group.getMediaTrackGroup().equals(option.group))) return;
        DefaultTrackSelector.Parameters.Builder parameters = selector.buildUponParameters()
                .clearOverridesOfType(C.TRACK_TYPE_VIDEO);
        if (option.group != null) parameters.setOverrideForType(new TrackSelectionOverride(option.group, option.index));
        selector.setParameters(parameters);
    }

    static void seek(float seconds, String session) {
        MAIN.post(() -> { if (matchesSession(session) && !detached && player != null && seconds >= 0) player.seekTo((long) (seconds * 1000)); });
    }

    static void rate(float rate, String session) {
        MAIN.post(() -> {
            if (detached || !matchesSession(session)) return;
            shouldPlay = rate > 0;
            if (player != null) player.setPlayWhenReady(shouldPlay);
        });
    }

    /** Sender stop is optional only for a live stream in independent playback mode. */
    static void stopFromSender(String session) {
        MAIN.post(() -> {
            if (!matchesSession(session)) {
                Log.i("MediaReceiver", "忽略旧会话停止请求 会话=" + fingerprint(session));
                return;
            }
            // WeChat can emit an old STOP just after a new PLAY. Wait for
            // the new live timeline to be discovered before deciding.
            if (active && switchingLive && keepLivePlaying() && !isLive()
                    && SystemClock.elapsedRealtime() - playStartedAt < 1500) {
                long generation = playGeneration;
                MAIN.postDelayed(() -> {
                    if (active && generation == playGeneration && matchesSession(session)) handleSenderStop(session);
                }, 1500);
                Log.i("MediaReceiver", "换台期间延迟停止请求 #" + generation);
                return;
            }
            handleSenderStop(session);
        });
    }

    private static void handleSenderStop(String session) {
        if (active && isLive() && keepLivePlaying()) {
            detached = true;
            shouldPlay = true;
            player.play();
            Log.i("MediaReceiver", "手机结束 AirPlay 会话，电视继续独立直播 会话=" + fingerprint(session));
            notifyState();
            return;
        }
        Log.i("MediaReceiver", "手机停止投屏 会话=" + fingerprint(session));
        stopOnMain();
    }

    /** Local stop, app lifecycle, or switching to mirroring always releases the player. */
    static void stop() { MAIN.post(MediaReceiver::stopOnMain); }

    private static final Runnable update = new Runnable() {
        @Override public void run() {
            if (!active) return;
            refreshSnapshot();
            refreshStreamInfo();
            MAIN.postDelayed(this, 1000);
        }
    };

    private static void refreshSnapshot() {
        if (player == null) return;
        snapshot = new double[]{Math.max(0, player.getDuration()) / 1000.0,
                Math.max(0, player.getCurrentPosition()) / 1000.0, player.isPlaying() ? 1 : 0,
                player.getPlaybackState() == Player.STATE_READY ? 1 : 0,
                player.getPlaybackState() == Player.STATE_BUFFERING ? 1 : 0};
    }

    private static void refreshStreamInfo() {
        if (player == null) return;
        StreamInfo info = new StreamInfo();
        Format format = player.getVideoFormat();
        if (format != null) {
            info.width = format.width;
            info.height = format.height;
            info.codec = format.sampleMimeType == null ? "—" : format.sampleMimeType;
            info.sourceFps = format.frameRate;
            info.bitrate = format.bitrate;
            info.bitrateLabel = "视频声明码率";
        }
        if (inputMetrics != null) {
            if (inputMetrics.frameRate > 0) info.sourceFps = inputMetrics.frameRate;
            if (inputMetrics.bitrate > 0) {
                info.bitrate = inputMetrics.bitrate;
                info.bitrateLabel = "视频实测码率";
            }
        }
        if (info.bitrate <= 0 && measuredBitrate > 0) {
            info.bitrate = measuredBitrate;
            info.bitrateLabel = "媒体分片估算码率";
        } else info.measuredBitrate = measuredBitrate;
        info.networkBitrate = meter.getBitrateEstimate();
        info.rendered = archivedRendered;
        info.dropped = archivedDropped;
        if (counters != null) {
            counters.ensureUpdated();
            info.rendered += counters.renderedOutputBufferCount;
            info.dropped += counters.droppedBufferCount;
        }
        long now = SystemClock.elapsedRealtime();
        if (previousTime > 0) info.outputFps = Math.max(0, info.rendered - previousRendered) * 1000.0 / Math.max(1, now - previousTime);
        previousTime = now;
        previousRendered = info.rendered;
        streamInfo = info;
        if (info.width > 0 && now - lastLogTime >= 5000) {
            Log.i("MediaReceiver", "流统计 " + info.describe().replace('\n', ' '));
            lastLogTime = now;
        }
    }

    private static void notifyState() { if (listener != null) listener.onStateChanged(); }

    private static void releasePlayer() {
        MAIN.removeCallbacks(update);
        ExoPlayer old = player;
        player = null;
        if (old != null) old.release();
        requestedUrl = null;
        selector = null;
        inputMetrics = null;
        counters = null;
        previousTime = previousRendered = archivedRendered = archivedDropped = lastLogTime = 0;
        segmentBytes = segmentDuration = measuredBitrate = 0;
        streamInfo = new StreamInfo();
    }

    private static void fail(String message) {
        Log.w("MediaReceiver", message);
        stopOnMain();
        error = message;
        notifyState();
    }

    private static void stopOnMain() {
        releasePlayer();
        active = false;
        activeSession = null;
        detached = false;
        dlna = false;
        snapshot = STOPPED;
        notifyState();
    }
}
