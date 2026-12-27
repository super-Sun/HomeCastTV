package com.codelphi.airplay;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.AudioTimestamp;
import android.media.PlaybackParams;
import android.os.SystemClock;
import android.util.Log;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** 用独立软件解码器解析 AirPlay AAC-ELD/ALAC，通过 PCM AudioTrack 播放。 */
public class AudioSink {
    private static final String TAG = "AudioSink";
    private static final int SAMPLE_RATE = 44100;
    private static final int PREBUFFER_BYTES = SAMPLE_RATE * 4 * 90 / 1000;
    private static final int QUEUE_CAPACITY = 36;
    private static final int NORMAL_BUFFER_MS = 125;
    private static final int MAX_EXTRA_BUFFER_MS = 45;

    private static final class Frame {
        final byte[] data;
        final long ptsUs;
        Frame(byte[] data, long ptsUs) { this.data = data; this.ptsUs = ptsUs; }
    }

    private final LinkedBlockingQueue<Frame> queue = new LinkedBlockingQueue<>(QUEUE_CAPACITY);
    private final Object trackLock = new Object();
    private AudioTrack track;
    private Thread thread;
    private volatile boolean running;
    private volatile float gain = 1.0f;
    private int compressionType;
    private long decoder;
    private long invalidFrames;
    private float playbackSpeed = 1.0f;
    private boolean speedControlAvailable = true;
    private int targetBufferMs = NORMAL_BUFFER_MS;
    private volatile long droppedFrames;
    private volatile long receivedFrames;

    public synchronized boolean isRunningFor(int ct) {
        return running && compressionType == ct;
    }

    public synchronized void start(int ct) {
        stop();
        compressionType = ct;
        decoder = NativeAudioDecoder.open(ct);
        if (decoder == 0) {
            Log.e(TAG, "无法初始化音频解码器 ct=" + ct);
            return;
        }
        try {
            int minimum = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT);
            int bytes = Math.max(minimum, SAMPLE_RATE * 4 * 150 / 1000);
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(SAMPLE_RATE)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                    .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(bytes).build();
            if (android.os.Build.VERSION.SDK_INT >= 31) track.setStartThresholdInFrames(PREBUFFER_BYTES / 4);
            if (track.getState() != AudioTrack.STATE_INITIALIZED) throw new IllegalStateException("AudioTrack");
            track.setVolume(gain);
            playbackSpeed = 1.0f;
            speedControlAvailable = true;
            targetBufferMs = NORMAL_BUFFER_MS;
            running = true;
            droppedFrames = receivedFrames = invalidFrames = 0;
            final long handle = decoder;
            thread = new Thread(() -> loop(handle), "audiosink");
            thread.start();
            Log.i(TAG, "软件解码启动 ct=" + ct + " 缓冲=" + bytes / 176 + "ms");
        } catch (Exception e) {
            Log.e(TAG, "音频启动失败", e);
            stop();
        }
    }

    public void noteInvalidFrame() {
        invalidFrames++;
        if (invalidFrames == 1 || invalidFrames % 100 == 0)
            Log.w(TAG, "丢弃无效音频帧，累计 " + invalidFrames);
    }

    public void push(byte[] data, long ptsUs) {
        Frame frame = new Frame(data, ptsUs);
        if (!running) return;
        receivedFrames++;
        if (!queue.offer(frame)) {
            // 避免积压长期增长；优先保留最新音频。
            queue.poll();
            if (!queue.offer(frame)) droppedFrames++;
            droppedFrames++;
        }
    }

    private void playTrack() {
        synchronized (trackLock) {
            if (track != null && track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) track.play();
        }
    }

    public void setVolume(float db) {
        gain = (float)Math.max(0, Math.min(1, Math.pow(10, db / 20.0)));
        synchronized (trackLock) {
            if (track != null) track.setVolume(gain);
        }
    }

    public synchronized void flush() {
        if (running) start(compressionType);
    }

    public synchronized void stop() {
        running = false;
        PlaybackClock.clearAudio();
        WorkerThread.stop(thread);
        thread = null;
        if (decoder != 0) {
            NativeAudioDecoder.close(decoder);
            decoder = 0;
        }
        synchronized (trackLock) {
            if (track != null) {
                try { track.pause(); } catch (Exception ignored) { }
                track.flush();
                track.release();
                track = null;
            }
        }
        queue.clear();
    }

    private void write(byte[] bytes) throws InterruptedException {
        int offset = 0;
        while (running && offset < bytes.length && !Thread.currentThread().isInterrupted()) {
            int written;
            synchronized (trackLock) {
                if (track == null) return;
                written = track.write(bytes, offset, bytes.length - offset, AudioTrack.WRITE_NON_BLOCKING);
            }
            if (written < 0) {
                Log.w(TAG, "PCM 写入错误 " + written);
                return;
            }
            if (written == 0) Thread.sleep(2);
            else offset += written;
        }
    }

    private void publishClock(long framePtsUs, long firstWrittenFrame, long writtenFrames) {
        if (framePtsUs <= 0) return;
        synchronized (trackLock) {
            if (track == null) return;
            AudioTimestamp stamp = new AudioTimestamp();
            long now = System.nanoTime();
            long position;
            long time;
            if (track.getTimestamp(stamp) && stamp.nanoTime > 0 && Math.abs(now - stamp.nanoTime) < 500_000_000L) {
                position = stamp.framePosition;
                time = stamp.nanoTime;
            } else {
                position = track.getPlaybackHeadPosition() & 0xffffffffL;
                time = now;
            }
            if (position > writtenFrames || writtenFrames - position > SAMPLE_RATE / 2) return;
            long playedPtsUs = framePtsUs + (position - firstWrittenFrame) * 1_000_000L / SAMPLE_RATE;
            PlaybackClock.updateAudio(playedPtsUs, time, now, playbackSpeed);
        }
    }

    private int queueDurationMs() {
        int samplesPerFrame = compressionType == 2 ? 352 : 480;
        return queue.size() * samplesPerFrame * 1000 / SAMPLE_RATE;
    }

    private int bufferedTrackMs(long writtenFrames, long playedFrames) {
        return (int) Math.max(0, writtenFrames - playedFrames) * 1000 / SAMPLE_RATE;
    }

    /** 用 AudioTrack 变速保调消化积压；欠载时立即降回正常速度。 */
    private void adjustPlaybackSpeed(long writtenFrames, boolean underrunIncreased) {
        synchronized (trackLock) {
            if (track == null || !speedControlAvailable) return;
            long played = track.getPlaybackHeadPosition() & 0xffffffffL;
            int backlogMs = queueDurationMs() + bufferedTrackMs(writtenFrames, played);
            if (underrunIncreased) targetBufferMs = Math.min(NORMAL_BUFFER_MS + MAX_EXTRA_BUFFER_MS, targetBufferMs + 15);
            float desired = 1.0f;
            if (!underrunIncreased) {
                int excess = backlogMs - targetBufferMs;
                if (excess > 100) desired = 1.05f;
                else if (excess > 60) desired = 1.04f;
                else if (excess > 30) desired = 1.02f;
                else if (excess > 15 && playbackSpeed > 1.0f) desired = 1.01f;
            }
            float next = underrunIncreased ? 1.0f :
                    Math.max(playbackSpeed - 0.01f, Math.min(playbackSpeed + 0.01f, desired));
            if (Math.abs(next - playbackSpeed) < 0.004f) return;
            try {
                track.setPlaybackParams(new PlaybackParams().setSpeed(next).setPitch(1.0f));
                playbackSpeed = track.getPlaybackParams().getSpeed();
                Log.i(TAG, "自适应音频速率=" + playbackSpeed + " 缓冲合计=" + backlogMs + "ms 目标=" + targetBufferMs);
            } catch (Exception e) {
                speedControlAvailable = false;
                playbackSpeed = 1.0f;
                Log.w(TAG, "设备不支持动态音频变速", e);
            }
        }
    }

    private void loop(long handle) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
        int prebuffered = 0;
        int peak = 0;
        long samples = 0, clipped = 0, previousHead = 0;
        long lastStat = SystemClock.elapsedRealtime();
        boolean playing = false;
        long writtenFrames = 0;
        long lastClockUpdate = 0;
        long lastRateUpdate = 0;
        int observedUnderruns = 0;
        long lastUnderrunAt = 0;
        try {
            while (running && !Thread.currentThread().isInterrupted()) {
                Frame frame = queue.poll(50, TimeUnit.MILLISECONDS);
                if (frame != null) {
                    byte[] pcm = NativeAudioDecoder.decode(handle, frame.data);
                    if (pcm == null) continue;
                    for (int i = 0; i + 1 < pcm.length; i += 2) {
                        int value = (short)((pcm[i] & 255) | (pcm[i + 1] << 8));
                        int absolute = Math.abs(value);
                        peak = Math.max(absolute, peak);
                        if (absolute >= 32767) clipped++;
                        samples++;
                    }
                    long firstWrittenFrame = writtenFrames;
                    write(pcm);
                    writtenFrames += pcm.length / 4;
                    if (!playing) {
                        prebuffered += pcm.length;
                        if (prebuffered >= PREBUFFER_BYTES) {
                            playTrack();
                            playing = true;
                            Log.i(TAG, "预缓冲完成，开始播放");
                        }
                    }
                    long clockNow = System.nanoTime();
                    if (playing && clockNow - lastRateUpdate >= 500_000_000L) {
                        int underruns;
                        synchronized (trackLock) {
                            underruns = track == null ? observedUnderruns : track.getUnderrunCount();
                        }
                        boolean increased = underruns > observedUnderruns;
                        if (increased) lastUnderrunAt = clockNow;
                        if (!increased && clockNow - lastUnderrunAt > 15_000_000_000L && targetBufferMs > NORMAL_BUFFER_MS) {
                            targetBufferMs = Math.max(NORMAL_BUFFER_MS, targetBufferMs - 5);
                            lastUnderrunAt = clockNow;
                        }
                        adjustPlaybackSpeed(writtenFrames, increased);
                        observedUnderruns = underruns;
                        lastRateUpdate = clockNow;
                    }
                    if (playing && clockNow - lastClockUpdate >= 50_000_000L) {
                        publishClock(frame.ptsUs, firstWrittenFrame, writtenFrames);
                        lastClockUpdate = clockNow;
                    }
                }
                long now = SystemClock.elapsedRealtime();
                if (now - lastStat >= 5000 && playing) {
                    int underrun;
                    long head;
                    synchronized (trackLock) {
                        if (track == null) return;
                        underrun = track.getUnderrunCount();
                        head = track.getPlaybackHeadPosition() & 0xffffffffL;
                    }
                    Log.i(TAG, "5s 收=" + receivedFrames + " 队列=" + queue.size()
                            + " 解码前缓冲ms=" + queueDurationMs() + " 播放缓冲ms=" + bufferedTrackMs(writtenFrames, head)
                            + " 速率=" + playbackSpeed + " 丢帧=" + droppedFrames + " 欠载=" + underrun
                            + " 播放采样=" + (head - previousHead) + " 峰值=" + peak
                            + " 削波采样=" + clipped + "/" + samples);
                    previousHead = head;
                    lastStat = now;
                    peak = 0;
                    samples = clipped = 0;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            if (running) Log.e(TAG, "音频处理异常", e);
            running = false;
        }
    }
}
