package com.codelphi.airplay;

import android.content.Context;
import android.os.Handler;
import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.decoder.DecoderInputBuffer;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer;
import androidx.media3.exoplayer.video.VideoRendererEventListener;
import java.util.ArrayList;

/** Measures compressed video access units against their own presentation timestamps. */
@OptIn(markerClass = UnstableApi.class)
final class VideoInputMetrics {
    private long minimumPts, maximumPts, previousPts, bytes;
    private int frames;
    volatile long bitrate;
    volatile double frameRate;

    private void record(DecoderInputBuffer buffer) {
        if (buffer.data == null || !buffer.data.hasRemaining()) return;
        long pts = buffer.timeUs;
        if (frames == 0 || Math.abs(pts - previousPts) > 3_000_000) {
            minimumPts = maximumPts = pts;
            frames = 0;
            bytes = 0;
        }
        previousPts = pts;
        minimumPts = Math.min(minimumPts, pts);
        maximumPts = Math.max(maximumPts, pts);
        frames++;
        bytes += buffer.data.remaining();
        long span = maximumPts - minimumPts;
        if (span >= 2_000_000 && frames > 1) {
            frameRate = (frames - 1) * 1_000_000.0 / span;
            bitrate = (long) (bytes * 8.0 * frameRate / frames);
            frames = 0;
        }
    }

    DefaultRenderersFactory renderers(Context context) {
        return new DefaultRenderersFactory(context) {
            @Override protected void buildVideoRenderers(Context context, int extensionRendererMode,
                    MediaCodecSelector selector, boolean enableDecoderFallback, Handler handler,
                    VideoRendererEventListener listener, long allowedJoiningTimeMs, ArrayList<Renderer> out) {
                out.add(new MediaCodecVideoRenderer(context, getCodecAdapterFactory(), selector,
                        allowedJoiningTimeMs, enableDecoderFallback, handler, listener, 50) {
                    @Override protected void onQueueInputBuffer(DecoderInputBuffer buffer) throws ExoPlaybackException {
                        record(buffer);
                        super.onQueueInputBuffer(buffer);
                    }
                });
            }
        };
    }
}
