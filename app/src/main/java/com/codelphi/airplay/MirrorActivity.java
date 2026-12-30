package com.codelphi.airplay;

import android.app.Activity;
import android.app.AlertDialog;
import android.widget.EditText;
import android.widget.Button;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.view.Gravity;
import android.view.KeyEvent;

import java.util.List;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

public class MirrorActivity extends Activity {

    private SurfaceView surfaceView;
    private SurfaceView mediaSurface;
    private TextView status;
    private View waitingPanel;
    private TextView receiverName;
    private View retry;
    private Button quality, streamQuality, streamKeep, streamStop;
    private View streamLiveControls;
    private TextView streamLiveHint;
    private View streamPanel;
    private TextView streamTitle, streamStats;
    private int surfaceBufferWidth, surfaceBufferHeight;
    private final Handler uiHandler = new Handler();
    private final NativeBridge.SessionEndListener sessionEndListener = this::endMirroringSession;
    private long lastBack;
    private int panelOpeningKey = KeyEvent.KEYCODE_UNKNOWN;
    private StreamInfo mirrorInfo = new StreamInfo();

    /* 有帧时隐藏等待层；无帧时按服务状态显示"初始化/等待连接/失败"，只有 conn_destroy 才回到等待界面 */
    private final Runnable uiTick = new Runnable() {
        @Override public void run() {
            boolean active = NativeBridge.isSessionActive() || MediaReceiver.isActive();
            updateMediaView();
            waitingPanel.setVisibility(active ? View.GONE : View.VISIBLE);
            int state = NativeBridge.getServiceState();
            status.setText(state == NativeBridge.STATE_FAILED ? R.string.start_failed
                    : state == NativeBridge.STATE_READY ? R.string.waiting_for_connection : R.string.initializing);
            if (state == NativeBridge.STATE_READY) {
                status.setText(AirPlayService.isDlnaReady() ? "AirPlay / DLNA 已就绪 · 等待连接" : "AirPlay 已就绪 · DLNA 启动中");
            } else if (AirPlayService.isDlnaReady()) {
                status.setText(state == NativeBridge.STATE_FAILED ? "DLNA 已就绪 · AirPlay 连接失败" : "DLNA 已就绪 · AirPlay 启动中");
            }
            if (!active && state == NativeBridge.STATE_READY && NativeBridge.isAudioConnected())
                status.setText(R.string.waiting_video);
            boolean mediaError = !active && MediaReceiver.getError() != null;
            if (mediaError) status.setText(MediaReceiver.getError());
            boolean failed = state == NativeBridge.STATE_FAILED || mediaError;
            status.setTextColor(failed ? 0xFFFFD0BC : state == NativeBridge.STATE_READY ? 0xFFA4E8D4 : 0xFFFFD89D);
            status.getBackground().mutate().setTint(failed ? 0xFF50343A
                    : state == NativeBridge.STATE_READY ? 0xFF193C42 : 0xFF4A3C2E);
            retry.setVisibility(state == NativeBridge.STATE_FAILED ? View.VISIBLE : View.GONE);
            mirrorInfo = NativeBridge.getVideoSink().sampleStreamInfo();
            if (!active) streamPanel.setVisibility(View.GONE);
            else if (streamPanel.getVisibility() == View.VISIBLE) updateStreamPanel(mirrorInfo);
            uiHandler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.mirror);

        surfaceView = findViewById(R.id.surface);
        mediaSurface = findViewById(R.id.media_surface);
        mediaSurface.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) { MediaReceiver.setSurface(holder.getSurface()); }
            @Override public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) { }
            @Override public void surfaceDestroyed(SurfaceHolder holder) { MediaReceiver.setSurface(null); }
        });
        MediaReceiver.setListener(new MediaReceiver.Listener() {
            @Override public void onStateChanged() { updateMediaView(); }
            @Override public void onSizeChanged(int width, int height) { applyLetterbox(mediaSurface, width, height); }
        });
        status = findViewById(R.id.status);
        waitingPanel = findViewById(R.id.waiting_panel);
        receiverName = findViewById(R.id.receiver_name);
        retry = findViewById(R.id.retry);
        quality = findViewById(R.id.quality);
        streamPanel = findViewById(R.id.stream_panel);
        streamTitle = findViewById(R.id.stream_title);
        streamStats = findViewById(R.id.stream_stats);
        streamQuality = findViewById(R.id.stream_quality);
        streamLiveControls = findViewById(R.id.stream_live_controls);
        streamLiveHint = findViewById(R.id.stream_live_hint);
        streamKeep = findViewById(R.id.stream_keep);
        streamStop = findViewById(R.id.stream_stop);
        streamKeep.setOnClickListener(v -> {
            MediaReceiver.setKeepLivePlaying(!MediaReceiver.keepLivePlaying());
            if (MediaReceiver.isActive()) updateStreamPanel(mirrorInfo);
        });
        streamStop.setOnClickListener(v -> {
            streamPanel.setVisibility(View.GONE);
            MediaReceiver.stop();
        });
        streamQuality.setOnClickListener(v -> showStreamQualityDialog());
        findViewById(R.id.stream_hide).setOnClickListener(v -> streamPanel.setVisibility(View.GONE));
        updateQualityLabel();
        quality.setOnClickListener(v -> showQualityDialog());
        receiverName.setText(AirPlayService.getReceiverName(this));
        findViewById(R.id.rename).setOnClickListener(v -> showRenameDialog());
        findViewById(R.id.rename).requestFocus();
        retry.setOnClickListener(v -> {
            AirPlayService.start(this);
        });

        NativeBridge.setSessionEndListener(sessionEndListener);
        /* 解码器报出真实分辨率后按比例重排 SurfaceView：保持宽高比居中，多余部分留黑边，绝不拉伸 */
        VideoSink.setVideoSizeListener((w, h) -> runOnUiThread(() -> applyLetterbox(w, h)));

        setProfileSurfaceSize(AirPlayService.getVideoProfile(this));
        surfaceView.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) {
                NativeBridge.setSurface(holder.getSurface());
                NativeBridge.nativeConnectSurface(holder.getSurface());
                VideoSink sink = NativeBridge.getVideoSink();
                if (!sink.isRunning()) sink.start(NativeBridge.isVideoH265(), holder.getSurface());
            }
            @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) { }
            @Override public void surfaceDestroyed(SurfaceHolder h) {
                NativeBridge.nativeDisconnectSurface();
                NativeBridge.setSurface(null);
                VideoSink sink = NativeBridge.getVideoSink();
                sink.stop();
                sink.clearSurface();
                NativeBridge.getAudioSink().stop();
            }
        });

        uiHandler.postDelayed(uiTick, 1200);
    }

    @Override
    protected void onStart() {
        super.onStart();
        AirPlayService.start(this);
    }

    @Override
    protected void onStop() {
        MediaReceiver.stop();
        stopService(new Intent(this, AirPlayService.class));
        super.onStop();
    }

    private void updateQualityLabel() {
        quality.setText(getString(R.string.quality) + "  /  " + AirPlayService.getVideoProfile(this).label);
    }

    private void showQualityDialog() {
        VideoProfile[] options = VideoSink.supportedProfiles();
        String[] labels = new String[options.length];
        int selected = 0;
        VideoProfile current = AirPlayService.getVideoProfile(this);
        for (int i = 0; i < options.length; i++) {
            labels[i] = options[i].label;
            if (options[i] == current) selected = i;
        }
        new AlertDialog.Builder(this).setTitle("投屏画质")
                .setSingleChoiceItems(labels, selected, (dialog, which) -> {
                    if (options[which] != current) {
                        NativeBridge.setServiceState(NativeBridge.STATE_STARTING);
                        setProfileSurfaceSize(options[which]);
                        AirPlayService.setVideoProfile(this, options[which]);
                        updateQualityLabel();
                    }
                    dialog.dismiss();
                })
                .setNegativeButton("取消", null).show();
    }

    private void showRenameDialog() {
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setText(AirPlayService.getReceiverName(this));
        input.selectAll();
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("修改投屏设备名称")
                .setView(input)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", null)
                .create();
        dialog.setOnShowListener(v -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
            String name = input.getText().toString().trim();
            if (name.isEmpty() || name.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 48
                    || name.codePoints().anyMatch(c -> Character.isISOControl(c) || c > 0xffff)) {
                input.setError("请输入 1–48 字节的名称，支持中英文和数字");
                return;
            }
            if (!name.equals(AirPlayService.getReceiverName(this))) {
                NativeBridge.setServiceState(NativeBridge.STATE_STARTING);
                AirPlayService.rename(this, name);
                receiverName.setText(name);
            }
            dialog.dismiss();
        }));
        dialog.show();
    }

    private void updateStreamPanel(StreamInfo mirror) {
        boolean direct = MediaReceiver.isActive();
        streamTitle.setText(direct
                ? MediaReceiver.isDlna() ? "DLNA 视频直投 · 流信息"
                : MediaReceiver.isDetached() ? "AirPlay 视频直投 · 独立直播" : "AirPlay 视频直投 · 流信息"
                : "屏幕镜像 · 流信息");
        streamLiveControls.setVisibility(direct ? View.VISIBLE : View.GONE);
        boolean live = direct && !MediaReceiver.isDlna() && MediaReceiver.isLive();
        streamKeep.setVisibility(live ? View.VISIBLE : View.GONE);
        boolean keep = live && MediaReceiver.keepLivePlaying();
        streamKeep.setText(keep ? "独立直播：开" : "独立直播：关");
        streamLiveHint.setVisibility(live ? View.VISIBLE : View.GONE);
        streamLiveHint.setText(keep ? "退出手机直播页后继续播放，可在电视停止。" : "开启独立直播可在退出手机直播页后继续播放。");
        streamStats.setText((direct ? MediaReceiver.streamInfo() : mirror).describe());
        if (direct) {
            List<MediaReceiver.QualityOption> options = MediaReceiver.qualityOptions();
            int selected = MediaReceiver.selectedQuality(options);
            streamQuality.setText(selected == 0 ? "清晰度：自动" : "清晰度：手动");
        } else streamQuality.setText("镜像画质");
    }

    private void showStreamQualityDialog() {
        if (!MediaReceiver.isActive()) {
            Toast.makeText(this, "镜像画质请在断开投屏后调整", Toast.LENGTH_LONG).show();
            return;
        }
        List<MediaReceiver.QualityOption> options = MediaReceiver.qualityOptions();
        String[] labels = new String[options.size()];
        for (int i = 0; i < options.size(); i++) labels[i] = options.get(i).label;
        new AlertDialog.Builder(this).setTitle("视频清晰度")
                .setSingleChoiceItems(labels, MediaReceiver.selectedQuality(options), (dialog, which) -> {
                    MediaReceiver.selectQuality(options.get(which));
                    dialog.dismiss();
                }).setNegativeButton("取消", null).show();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getKeyCode() == panelOpeningKey) {
            if (event.getAction() == KeyEvent.ACTION_UP) panelOpeningKey = KeyEvent.KEYCODE_UNKNOWN;
            return true;
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN
                && (NativeBridge.isSessionActive() || MediaReceiver.isActive())) {
            int key = event.getKeyCode();
            boolean toggle = key == KeyEvent.KEYCODE_MENU || key == KeyEvent.KEYCODE_INFO;
            boolean enter = key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER;
            if (streamPanel.getVisibility() != View.VISIBLE && (toggle || enter)) {
                streamPanel.setVisibility(View.VISIBLE);
                updateStreamPanel(mirrorInfo);
                panelOpeningKey = key;
                streamQuality.requestFocus();
                return true;
            }
            if (toggle) {
                panelOpeningKey = key;
                streamPanel.setVisibility(View.GONE);
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public void onBackPressed() {
        if (streamPanel.getVisibility() == View.VISIBLE) {
            streamPanel.setVisibility(View.GONE);
            return;
        }
        if (System.currentTimeMillis() - lastBack < 2000) {
            stopService(new Intent(this, AirPlayService.class));
            finish();
        } else {
            lastBack = System.currentTimeMillis();
            Toast.makeText(this, R.string.press_back_again_to_exit, Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onDestroy() {
        uiHandler.removeCallbacksAndMessages(null);
        NativeBridge.clearSessionEndListener(sessionEndListener);   /* 静态槽位持 Activity 引用，销毁时清掉防泄漏 */
        MediaReceiver.setListener(null);
        VideoSink.setVideoSizeListener(null);   /* Activity 可重建，避免持着旧实例泄漏 */
        super.onDestroy();
    }

    /** letterbox 等比缩放：视频比例与屏幕一致时恢复满屏；不一致时居中 + 黑边（更宽→上下黑边，更窄→左右黑边） */
    private void applyLetterbox(int vw, int vh) {
        applyLetterbox(surfaceView, vw, vh);
    }

    private void applyLetterbox(SurfaceView output, int vw, int vh) {
        if (vw <= 0 || vh <= 0 || output == null) return;
        View parent = (View) output.getParent();
        int sw = parent.getWidth(), sh = parent.getHeight();
        if (sw <= 0 || sh <= 0) return;
        double videoAr = (double) vw / vh;
        double screenAr = (double) sw / sh;
        int w, h;
        if (videoAr > screenAr) {
            w = sw;
            h = (int) Math.round(sw / videoAr);
        } else {
            h = sh;
            w = (int) Math.round(sh * videoAr);
        }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h);
        lp.gravity = Gravity.CENTER;
        output.setLayoutParams(lp);
        android.util.Log.i("MirrorActivity", "letterbox: 视频 " + vw + "x" + vh + " → 显示 " + w + "x" + h + " (屏 " + sw + "x" + sh + ")");
    }

    private void updateMediaView() {
        boolean active = MediaReceiver.isActive();
        mediaSurface.setVisibility(active ? View.VISIBLE : View.GONE);
        surfaceView.setVisibility(active ? View.INVISIBLE : View.VISIBLE);
        waitingPanel.setVisibility(active || NativeBridge.isSessionActive() ? View.GONE : View.VISIBLE);
    }

    private void setProfileSurfaceSize(VideoProfile profile) {
        // 在会话开始前设置一次，避免解码器正在输出时触发 Surface 重新分配。
        if (surfaceBufferWidth == profile.width && surfaceBufferHeight == profile.height) return;
        surfaceBufferWidth = profile.width;
        surfaceBufferHeight = profile.height;
        surfaceView.getHolder().setFixedSize(profile.width, profile.height);
    }

    /** 真正断开时才清参数集并显示等待层 */
    private void endMirroringSession() {
        NativeBridge.getVideoSink().endSession();
        runOnUiThread(() -> {
            status.setText(R.string.waiting_for_connection);
            waitingPanel.setVisibility(MediaReceiver.isActive() ? View.GONE : View.VISIBLE);
        });
    }
}
