package com.codelphi.airplay;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.EnumSet;

/** 保持压缩视频参考链完整，控制解码提前量以及解码后的呈现时间。 */
public class VideoSink {
    public interface VideoSizeListener { void onVideoSize(int width, int height); }

    private static final String TAG = "VideoSink";
    private static final int MAX_QUEUE = 64;
    private static final long MAX_QUEUE_BYTES = 20L * 1024 * 1024;
    private static final long MAX_ENQUEUE_WAIT_MS = 1000;
    private static final int PRESSURE_FRAMES = 12;
    private static final long DECODE_LEAD_NS = 45_000_000L;
    private static final long PRESSURE_RENDER_LEAD_NS = 25_000_000L;
    private static final boolean H265_SUPPORTED = detectH265Support();
    private static final EnumSet<VideoProfile> SUPPORTED_PROFILES = detectProfiles();
    private static volatile VideoSizeListener sizeListener;

    private static final class Frame {
        final byte[] bytes;
        final long ptsUs;
        Frame(byte[] bytes, long ptsUs) { this.bytes = bytes; this.ptsUs = ptsUs; }
    }

    /** TCP 背压吸收连接或切换分辨率的瞬时突发，内存由帧数和字节数双重限制。 */
    private static final class FrameQueue {
        private final ArrayDeque<Frame> frames = new ArrayDeque<>();
        private long bytes;
        private boolean closed;

        synchronized boolean offer(Frame frame) throws InterruptedException {
            long deadline = SystemClock.elapsedRealtime() + MAX_ENQUEUE_WAIT_MS;
            while (!closed && (frames.size() >= MAX_QUEUE || bytes + frame.bytes.length > MAX_QUEUE_BYTES)) {
                long remaining = deadline - SystemClock.elapsedRealtime();
                if (remaining <= 0) return false;
                wait(remaining);
            }
            if (closed) return false;
            frames.addLast(frame);
            bytes += frame.bytes.length;
            notifyAll();
            return true;
        }

        synchronized Frame poll() {
            Frame frame = frames.pollFirst();
            if (frame != null) {
                bytes -= frame.bytes.length;
                notifyAll();
            }
            return frame;
        }

        synchronized int size() { return frames.size(); }
        synchronized boolean isClosed() { return closed; }

        synchronized void close() {
            closed = true;
            frames.clear();
            bytes = 0;
            notifyAll();
        }
    }

    private FrameQueue queue;
    private MediaCodec codec;
    private Thread thread;
    private volatile boolean running;
    private Surface surface;
    private volatile boolean h265;
    private boolean adaptive;
    private boolean awaitingKeyFrame = true;
    private byte[] vps, sps, pps;
    private int width = 1920, height = 1080;
    private volatile VideoProfile profile = VideoProfile.UHD60;
    private volatile int lastReportedW, lastReportedH;
    private volatile long receivedBytes, totalRendered, totalLate;
    private long sampleTime, sampleBytes, sampleReceived, sampleRendered;
    private volatile long droppedFrames;
    private volatile long recoverySkipped;
    private volatile long receivedFrames;
    private volatile long lastSourcePtsUs;
    private volatile long pressureEvents;

    public static boolean supportsProfile(VideoProfile profile) { return SUPPORTED_PROFILES.contains(profile); }
    public static VideoProfile[] supportedProfiles() { return SUPPORTED_PROFILES.toArray(new VideoProfile[0]); }
    public static boolean isH265Supported() { return H265_SUPPORTED; }
    public static void setVideoSizeListener(VideoSizeListener listener) { sizeListener = listener; }

    private static boolean detectH265Support() {
        try {
            for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (info.isEncoder()) continue;
                for (String type : info.getSupportedTypes())
                    if (MediaFormat.MIMETYPE_VIDEO_HEVC.equalsIgnoreCase(type)) return true;
            }
        } catch (Exception e) { Log.w(TAG, "HEVC capability check failed", e); }
        return false;
    }

    private static EnumSet<VideoProfile> detectProfiles() {
        EnumSet<VideoProfile> result = EnumSet.noneOf(VideoProfile.class);
        try {
            for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (info.isEncoder()) continue;
                if (Build.VERSION.SDK_INT >= 29 && !info.isHardwareAccelerated()) continue;
                for (String type : info.getSupportedTypes()) {
                    boolean hevc = MediaFormat.MIMETYPE_VIDEO_HEVC.equalsIgnoreCase(type);
                    if (!hevc && !MediaFormat.MIMETYPE_VIDEO_AVC.equalsIgnoreCase(type)) continue;
                    MediaCodecInfo.VideoCapabilities caps = info.getCapabilitiesForType(type).getVideoCapabilities();
                    if (caps == null) continue;
                    for (VideoProfile option : VideoProfile.values()) {
                        if (result.contains(option) || (!hevc && option.width > 1920)) continue;
                        if (caps.areSizeAndRateSupported(option.width, option.height, option.fps)) {
                            result.add(option);
                            Log.i(TAG, option.label + " supported by " + info.getName());
                        }
                    }
                }
            }
        } catch (Exception e) { Log.w(TAG, "视频能力检测失败", e); }
        if (result.isEmpty()) result.add(VideoProfile.FHD);
        return result;
    }

    public void setProfile(VideoProfile target) { profile = target; }
    public synchronized boolean isRunning() { return running; }

    public synchronized void start(boolean hevc, Surface output) {
        stopDecoder();
        if (h265 != hevc) clearParameterSets();
        h265 = hevc;
        surface = output;
    }

    public synchronized void setStreamSize(int w, int h) {
        if (w < 16 || h < 16 || w > 4096 || h > 4096 || (w == width && h == height)) return;
        width = w;
        height = h;
        awaitingKeyFrame = true;
        clearParameterSets();
        if (running && !canAdaptToSize()) stopDecoder();
        Log.i(TAG, "发送端视频尺寸 " + width + "x" + height + " 连续解码=" + (running && adaptive));
    }

    private boolean canAdaptToSize() {
        return adaptive && width <= profile.width && height <= profile.height;
    }

    private void clearParameterSets() { vps = sps = pps = null; }

    private boolean hasParameterSets() {
        return sps != null && pps != null && (!h265 || vps != null);
    }

    private byte[] joinedParameterSets() {
        int vpsLength = h265 ? vps.length : 0;
        byte[] result = new byte[vpsLength + sps.length + pps.length];
        if (h265) System.arraycopy(vps, 0, result, 0, vpsLength);
        System.arraycopy(sps, 0, result, vpsLength, sps.length);
        System.arraycopy(pps, 0, result, vpsLength + sps.length, pps.length);
        return result;
    }

    private void configureDecoder(boolean allowAdaptive) throws Exception {
        String mime = h265 ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
        MediaFormat fmt = MediaFormat.createVideoFormat(mime, width, height);
        fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 * 1024 * 1024);
        if (h265) fmt.setByteBuffer("csd-0", ByteBuffer.wrap(joinedParameterSets()));
        else {
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(sps));
            fmt.setByteBuffer("csd-1", ByteBuffer.wrap(pps));
        }
        codec = MediaCodec.createDecoderByType(mime);
        MediaCodecInfo.CodecCapabilities caps = codec.getCodecInfo().getCapabilitiesForType(mime);
        adaptive = allowAdaptive && caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_AdaptivePlayback)
                && width <= profile.width && height <= profile.height;
        if (adaptive) {
            fmt.setInteger(MediaFormat.KEY_MAX_WIDTH, profile.width);
            fmt.setInteger(MediaFormat.KEY_MAX_HEIGHT, profile.height);
        }
        if (allowAdaptive && Build.VERSION.SDK_INT >= 30
                && caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)) {
            fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        }
        if (allowAdaptive && width > 1920) {
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, profile.fps);
            fmt.setFloat(MediaFormat.KEY_OPERATING_RATE, profile.fps);
        }
        codec.configure(fmt, surface, null, 0);
        codec.start();
    }

    private boolean createDecoder(long firstPtsUs) {
        try {
            try {
                configureDecoder(true);
            } catch (Exception e) {
                Log.w(TAG, "硬解增强配置失败，使用基础配置", e);
                releaseCodec();
                configureDecoder(false);
            }
            FrameQueue input = new FrameQueue();
            queue = input;
            running = true;
            MediaCodec decoder = codec;
            thread = new Thread(() -> loop(decoder, input, firstPtsUs), "videosink");
            thread.start();
            Log.i(TAG, "启动 " + decoder.getName() + " " + width + "x" + height
                    + " 目标帧率=" + profile.fps + " 自适应=" + adaptive);
            return true;
        } catch (Exception e) {
            Log.e(TAG, "解码器启动失败", e);
            stopDecoder();
            return false;
        }
    }

    public void push(byte[] bytes, boolean hevc, long ptsUs) {
        FrameQueue input;
        Frame frame;
        synchronized (this) {
            if (surface == null || !surface.isValid() || bytes.length < 5) return;
            if (h265 != hevc) {
                stopDecoder();
                clearParameterSets();
                h265 = hevc;
            }

            boolean changed = false;
            boolean keyFrame = false;
            boolean hasPicture = false;
            int start = findStartCode(bytes, 0);
            if (start != 0) return;
            while (start >= 0) {
                int header = start + startCodeLength(bytes, start);
                if (header >= bytes.length) break;
                int type = h265 ? (bytes[header] >> 1) & 63 : bytes[header] & 31;
                if (h265 ? type < 32 : type >= 1 && type <= 5) {
                    hasPicture = true;
                    keyFrame = h265 ? type >= 16 && type <= 21 : type == 5;
                    // 参数集位于首个 VCL NAL 之前；避免逐字节扫描整个 4K 图像。
                    break;
                }
                int next = findStartCode(bytes, header + 1);
                int end = next < 0 ? bytes.length : next;
                if (h265 && type == 32) {
                    byte[] value = parameterSet(bytes, header, end);
                    changed |= !Arrays.equals(vps, value);
                    vps = value;
                } else if (type == (h265 ? 33 : 7)) {
                    byte[] value = parameterSet(bytes, header, end);
                    changed |= !Arrays.equals(sps, value);
                    sps = value;
                } else if (type == (h265 ? 34 : 8)) {
                    byte[] value = parameterSet(bytes, header, end);
                    changed |= !Arrays.equals(pps, value);
                    pps = value;
                }
                start = next;
            }
            if (changed && running) {
                awaitingKeyFrame = true;
                if (!canAdaptToSize()) stopDecoder();
            }
            if (!hasPicture) return;
            lastSourcePtsUs = ptsUs;
            receivedFrames++;
            receivedBytes += bytes.length;
            if (!hasParameterSets() || (awaitingKeyFrame && !keyFrame)) {
                recoverySkipped++;
                return;
            }
            if (!running) {
                if (codec != null) stopDecoder();
                if (!keyFrame || !createDecoder(ptsUs)) {
                    recoverySkipped++;
                    return;
                }
            } else if (awaitingKeyFrame) {
                // 自适应解码器要求新参数集与关键帧处于同一个输入 access unit。
                byte[] csd = joinedParameterSets();
                byte[] joined = new byte[csd.length + bytes.length];
                System.arraycopy(csd, 0, joined, 0, csd.length);
                System.arraycopy(bytes, 0, joined, csd.length, bytes.length);
                bytes = joined;
            }
            awaitingKeyFrame = false;
            input = queue;
            frame = new Frame(bytes, ptsUs);
        }

        // 等待队列空位时不持有 VideoSink 锁，允许 UI 销毁和原生会话停止。
        try {
            if (input.size() >= PRESSURE_FRAMES) pressureEvents++;
            if (!input.offer(frame)) {
                synchronized (this) {
                    if (queue == input && running) {
                        droppedFrames += input.size() + 1;
                        Log.w(TAG, "视频解码长期无进展，等待关键帧恢复，累计丢弃 " + droppedFrames);
                        stopDecoder();
                    }
                }
            }
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static int startCodeLength(byte[] bytes, int at) { return bytes[at + 2] == 1 ? 3 : 4; }

    private static int findStartCode(byte[] bytes, int from) {
        for (int i = from; i + 2 < bytes.length; i++) {
            if (bytes[i] == 0 && bytes[i + 1] == 0
                    && (bytes[i + 2] == 1 || (i + 3 < bytes.length && bytes[i + 2] == 0 && bytes[i + 3] == 1))) return i;
        }
        return -1;
    }

    private static byte[] parameterSet(byte[] data, int header, int end) {
        byte[] nal = new byte[end - header + 4];
        nal[3] = 1;
        System.arraycopy(data, header, nal, 4, end - header);
        return nal;
    }

    private void releaseCodec() {
        if (codec == null) return;
        try { codec.stop(); } catch (Exception ignored) { }
        try { codec.release(); } catch (Exception ignored) { }
        codec = null;
        adaptive = false;
    }

    private void stopDecoder() {
        running = false;
        FrameQueue input = queue;
        if (input != null) input.close();
        WorkerThread.stop(thread);
        thread = null;
        releaseCodec();
        queue = null;
        awaitingKeyFrame = true;
        lastReportedW = lastReportedH = 0;
    }

    public synchronized void stop() { stopDecoder(); }

    public synchronized void endSession() {
        stopDecoder();
        clearParameterSets();
        droppedFrames = recoverySkipped = receivedFrames = pressureEvents = lastSourcePtsUs = 0;
        receivedBytes = totalRendered = totalLate = 0;
    }

    StreamInfo sampleStreamInfo() {
        StreamInfo info = new StreamInfo();
        info.width = lastReportedW;
        info.height = lastReportedH;
        info.codec = h265 ? "H.265 / HEVC" : "H.264 / AVC";
        info.rendered = totalRendered;
        info.dropped = droppedFrames + recoverySkipped + totalLate;
        long now = SystemClock.elapsedRealtime();
        long bytes = receivedBytes, received = receivedFrames;
        if (sampleTime > 0 && bytes >= sampleBytes && received >= sampleReceived && info.rendered >= sampleRendered) {
            double elapsed = Math.max(1, now - sampleTime) / 1000.0;
            info.bitrate = (long) ((bytes - sampleBytes) * 8 / elapsed);
            info.sourceFps = (received - sampleReceived) / elapsed;
            info.outputFps = (info.rendered - sampleRendered) / elapsed;
        }
        sampleTime = now;
        sampleBytes = bytes;
        sampleReceived = received;
        sampleRendered = info.rendered;
        return info;
    }

    public synchronized void clearSurface() { surface = null; }

    private static int displayDimension(MediaFormat fmt, String dimension, String start, String end) {
        if (fmt.containsKey(start) && fmt.containsKey(end)) return fmt.getInteger(end) - fmt.getInteger(start) + 1;
        return fmt.getInteger(dimension);
    }

    private void reportVideoSize(MediaFormat fmt) {
        int w = displayDimension(fmt, "width", "crop-left", "crop-right");
        int h = displayDimension(fmt, "height", "crop-top", "crop-bottom");
        if (w <= 0 || h <= 0 || (w == lastReportedW && h == lastReportedH)) return;
        lastReportedW = w;
        lastReportedH = h;
        Log.i(TAG, "解码输出 " + w + "x" + h);
        VideoSizeListener listener = sizeListener;
        if (listener != null) listener.onVideoSize(w, h);
    }

    private void loop(MediaCodec decoder, FrameQueue input, long firstPtsUs) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY);
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        Frame pending = null;
        int rendered = 0, late = 0, maximumQueued = 0;
        long previousReceived = receivedFrames;
        long previousSourcePtsUs = lastSourcePtsUs;
        long syncOffsetMs = Long.MIN_VALUE;
        long lastStat = SystemClock.elapsedRealtime();
        try {
            while (!input.isClosed() && !Thread.currentThread().isInterrupted()) {
                boolean progressed = false;
                int count = input.size();
                maximumQueued = Math.max(maximumQueued, count);

                // 先释放已解码输出，避免输出缓冲耗尽使输入也无法继续。
                int index = decoder.dequeueOutputBuffer(info, 0);
                while (index >= 0 || index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    progressed = true;
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        reportVideoSize(decoder.getOutputFormat());
                    } else {
                        long sourcePtsUs = firstPtsUs + info.presentationTimeUs;
                        long nowNs = System.nanoTime();
                        long target = PlaybackClock.renderTime(sourcePtsUs, nowNs);
                        syncOffsetMs = PlaybackClock.offsetMillis(sourcePtsUs, nowNs);
                        if (target < 0 && (input.size() > 0 || pending != null)) {
                            // 仅跳过已解码的画面，参考帧仍然完整进入解码器。
                            decoder.releaseOutputBuffer(index, false);
                            late++;
                            totalLate++;
                        } else {
                            if (input.size() >= PRESSURE_FRAMES)
                                target = Math.min(target, nowNs + PRESSURE_RENDER_LEAD_NS);
                            decoder.releaseOutputBuffer(index, Math.max(nowNs, target));
                            rendered++;
                            totalRendered++;
                        }
                    }
                    if (input.isClosed()) break;
                    index = decoder.dequeueOutputBuffer(info, 0);
                }
                if (input.isClosed()) break;

                if (pending == null) pending = input.poll();
                if (pending != null) {
                    long nowNs = System.nanoTime();
                    long target = PlaybackClock.renderTime(pending.ptsUs, nowNs);
                    // 尚未到达合适的解码提前量时，暂存在低内存占用的压缩队列中，
                    // 避免过多 4K 解码完成的缓冲被 Surface 持有。
                    if (target <= nowNs + DECODE_LEAD_NS || input.size() >= PRESSURE_FRAMES) {
                        int inIndex = decoder.dequeueInputBuffer(0);
                        if (inIndex >= 0) {
                            ByteBuffer buffer = decoder.getInputBuffer(inIndex);
                            if (buffer == null || buffer.capacity() < pending.bytes.length)
                                throw new IllegalStateException("视频输入缓冲区不足");
                            buffer.clear();
                            buffer.put(pending.bytes);
                            decoder.queueInputBuffer(inIndex, 0, pending.bytes.length,
                                    Math.max(0, pending.ptsUs - firstPtsUs), 0);
                            pending = null;
                            progressed = true;
                        }
                    }
                }

                long now = SystemClock.elapsedRealtime();
                if (now - lastStat >= 5000) {
                    long sourceSpan = lastSourcePtsUs - previousSourcePtsUs;
                    long incoming = receivedFrames - previousReceived;
                    double sourceFps = sourceSpan > 0 && sourceSpan < 10_000_000L ? incoming * 1_000_000.0 / sourceSpan : 0;
                    Log.i(TAG, "5s 接收帧=" + incoming + " 提交显示=" + rendered
                            + " 源时间戳fps=" + Math.round(sourceFps * 10.0) / 10.0
                            + " 队列=" + input.size() + " 峰值队列=" + maximumQueued + " 背压=" + pressureEvents
                            + " 压缩帧丢弃=" + droppedFrames + " 等待关键帧丢弃=" + recoverySkipped
                            + " 过期显示=" + late + " 音频时钟偏差ms="
                            + (syncOffsetMs == Long.MIN_VALUE ? "无" : syncOffsetMs));
                    previousReceived = receivedFrames;
                    previousSourcePtsUs = lastSourcePtsUs;
                    rendered = late = maximumQueued = 0;
                    lastStat = now;
                }
                if (!progressed) Thread.sleep(1);
            }
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        catch (Exception e) {
            if (!input.isClosed()) {
                Log.e(TAG, "视频解码异常", e);
                running = false;
            }
            input.close();
        }
    }
}
