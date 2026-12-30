package com.codelphi.airplay;

import android.view.Surface;

/** C ↔ Java 桥：C 侧回调推流数据，Java 侧驱动 MediaCodec/AudioTrack/NsdManager。 */
public class NativeBridge {

    public interface Listener {
        void onRegister(String name, int port, String deviceId, String pk, boolean airplay);
    }

    /** 新镜像会话开始（首帧视频到达）时回调，用于后台自动唤起画面 */
    public interface SessionListener { void onSessionStart(); }

    /** 镜像会话结束（客户端断开连接）时回调，用于清除残留画面回到等待界面 */
    public interface SessionEndListener { void onSessionEnd(); }

    /** 前台服务生命周期状态：等待界面据此区分"初始化中 / 已就绪 / 启动失败" */
    public static final int STATE_STARTING = 0;
    public static final int STATE_READY = 1;
    public static final int STATE_FAILED = 2;

    private static volatile Listener listener;
    private static volatile SessionListener sessionListener;
    private static volatile SessionEndListener sessionEndListener;
    private static volatile int serviceState = STATE_STARTING;
    private static volatile Surface surface;
    private static final VideoSink videoSink = new VideoSink();
    private static final AudioSink audioSink = new AudioSink();
    private static volatile long lastVideoFrame = 0;
    private static volatile boolean sessionActive;
    private static volatile boolean audioConnected;
    private static volatile boolean videoH265;

    public static void setListener(Listener l) { listener = l; }
    public static void setServiceState(int state) { serviceState = state; }
    public static int getServiceState() { return serviceState; }
    public static void setSessionListener(SessionListener l) { sessionListener = l; }
    public static void setSessionEndListener(SessionEndListener l) { sessionEndListener = l; }
    public static void clearSessionEndListener(SessionEndListener l) {
        if (sessionEndListener == l) sessionEndListener = null;
    }
    public static void setSurface(Surface s) { surface = s; }

    // ---- C 回调入口 ----
    public static void cRegisterAirplay(String name, String type, String deviceId, int port, String pk) {
        cRegister(name, type, deviceId, port, pk, true);
    }

    public static void cRegisterRaop(String name, String type, String deviceId, int port, String pk) {
        cRegister(name, type, deviceId, port, pk, false);
    }

    private static void cRegister(String name, String type, String deviceId, int port, String pk, boolean airplay) {
        android.util.Log.i("NativeBridge", "注册 " + type + " " + name + ":" + port);
        if (listener != null) listener.onRegister(name, port, deviceId, pk, airplay);
    }

    public static void cPushVideo(byte[] nal, int len, boolean h265, long ptsUs) {
        if (!sessionActive) audioConnected = false;
        if (MediaReceiver.isActive()) MediaReceiver.stop();
        videoH265 = h265;
        boolean wasIdle = !sessionActive;
        sessionActive = true;
        lastVideoFrame = System.currentTimeMillis();
        if (wasIdle && sessionListener != null) {
            try { sessionListener.onSessionStart(); } catch (Exception ignored) { }
        }
        byte[] data = len == nal.length ? nal : java.util.Arrays.copyOf(nal, len);
        videoSink.push(data, h265, ptsUs);
    }

    public static void cSessionEnd() {
        android.util.Log.i("NativeBridge", "镜像会话结束");
        audioConnected = false;
        lastVideoFrame = 0;
        sessionActive = false;
        audioSink.stop();
        if (sessionEndListener != null) {
            try { sessionEndListener.onSessionEnd(); } catch (Exception ignored) { }
        }
    }

    /** 距最后一帧视频的时间（毫秒）；0 表示从未收到 */
    public static boolean isSessionActive() { return sessionActive; }

    public static boolean isAudioConnected() { return audioConnected; }

    public static long videoIdleMs() {
        return lastVideoFrame == 0 ? Long.MAX_VALUE : System.currentTimeMillis() - lastVideoFrame;
    }

    public static void cVideoSize(int width, int height) {
        videoSink.setStreamSize(width, height);
    }

    public static void cAudioFormat(int ct, int samplesPerFrame) {
        android.util.Log.i("AudioSink", "音频格式 ct=" + ct + " spf=" + samplesPerFrame);
        audioSink.stop();
        if (MediaReceiver.isActive()) {
            if (ct != 8) return;
            MediaReceiver.stop();
        }
        if ((ct == 8 || ct == 2) && surface != null) audioSink.start(ct);
        if (ct == 2 && !MediaReceiver.isActive() && !sessionActive) audioConnected = true;
    }

    public static void cPushAudio(byte[] frame, int len, byte ct, long ptsUs) {
        if (MediaReceiver.isActive() || surface == null || (ct != 8 && ct != 2) || len <= 0) return;
        int header = frame[0] & 0xff;
        if ((ct == 2 && header != 0x20) || (ct == 8 && header != 0x8c && header != 0x8d && header != 0x8e
                && header != 0x80 && header != 0x81 && header != 0x82)) {
            audioSink.noteInvalidFrame();
            return;
        }
        if (!audioSink.isRunningFor(ct)) audioSink.start(ct);
        audioSink.push(frame, ptsUs);
    }

    public static void cSetVolume(float volume) { audioSink.setVolume(volume); }

    /** C 侧 audio_flush（FLUSH 事件/会话重置）：丢弃未播的音频残留 */
    public static void cAudioFlush() {
        try { audioSink.flush(); } catch (Exception e) {
            android.util.Log.e("AudioSink", "flush 失败", e);
        }
    }

    static void prepareMediaSwitch() {
        audioConnected = false;
        audioSink.stop();
        videoSink.endSession();
        sessionActive = false;
    }

    public static void cMediaPlay(String location, float seconds, String session) {
        prepareMediaSwitch();
        MediaReceiver.play(location, seconds, session);
    }

    public static void cMediaSeek(float seconds, String session) { MediaReceiver.seek(seconds, session); }
    public static void cMediaRate(float rate, String session) { MediaReceiver.rate(rate, session); }
    public static void cMediaStop(String session) { MediaReceiver.stopFromSender(session); }
    public static double[] cMediaInfo(String session) { return MediaReceiver.getInfo(session); }

    public static Surface getSurface() { return surface; }
    public static boolean isVideoH265() { return videoH265; }
    public static VideoSink getVideoSink() { return videoSink; }
    public static AudioSink getAudioSink() { return audioSink; }

    static { System.loadLibrary("airplay-jni"); }

    public static native void nativeSetInfo(String name, String mac, boolean h265Supported, int width, int height, int fps);
    public static native void nativeSetFilesDir(String dir);
    public static native int nativeStart();
    public static native void nativeStop();
    public static native void nativeConnectSurface(Surface surface);
    public static native void nativeDisconnectSurface();
}
