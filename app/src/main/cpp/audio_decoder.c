/* Independent AAC-ELD / ALAC decoder for Android TV. FFmpeg LGPL libraries. */
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <android/log.h>
#include <libavcodec/avcodec.h>
#include <libavutil/channel_layout.h>
#include <libavutil/samplefmt.h>

typedef struct {
    AVCodecContext *context;
    AVFrame *frame;
    AVPacket *packet;
    unsigned errors;
} audio_decoder;

static void destroy_decoder(audio_decoder *decoder) {
    if (!decoder) return;
    av_packet_free(&decoder->packet);
    av_frame_free(&decoder->frame);
    avcodec_free_context(&decoder->context);
    free(decoder);
}

JNIEXPORT jlong JNICALL
Java_com_codelphi_airplay_NativeAudioDecoder_open(JNIEnv *env, jclass cls, jint ct) {
    (void) env; (void) cls;
    static const uint8_t aac_config[] = {0xf8, 0xe8, 0x50, 0x00};
    static const uint8_t alac_config[] = {
        0,0,0,36, 'a','l','a','c', 0,0,0,0, 0,0,1,96,
        0,16,40,10,14,2,0,255, 0,0,0,0, 0,0,0,0, 0,0,172,68
    };
    if (ct != 8 && ct != 2) return 0;
    const AVCodec *codec = avcodec_find_decoder(ct == 8 ? AV_CODEC_ID_AAC : AV_CODEC_ID_ALAC);
    if (!codec) return 0;
    audio_decoder *decoder = calloc(1, sizeof(*decoder));
    if (!decoder) return 0;
    decoder->context = avcodec_alloc_context3(codec);
    decoder->frame = av_frame_alloc();
    decoder->packet = av_packet_alloc();
    if (!decoder->context || !decoder->frame || !decoder->packet) goto fail;
    AVCodecContext *ctx = decoder->context;
    ctx->sample_rate = 44100;
    av_channel_layout_default(&ctx->ch_layout, 2);
    ctx->thread_count = 1;
    const uint8_t *config = ct == 8 ? aac_config : alac_config;
    size_t config_size = ct == 8 ? sizeof(aac_config) : sizeof(alac_config);
    ctx->extradata = av_mallocz(config_size + AV_INPUT_BUFFER_PADDING_SIZE);
    if (!ctx->extradata) goto fail;
    memcpy(ctx->extradata, config, config_size);
    ctx->extradata_size = (int) config_size;
    if (avcodec_open2(ctx, codec, NULL) < 0) goto fail;
    __android_log_print(ANDROID_LOG_INFO, "AudioDecoder", "FFmpeg decoder opened: %s", codec->name);
    return (jlong)(intptr_t)decoder;
fail:
    destroy_decoder(decoder);
    return 0;
}

static int16_t to_pcm(float sample) {
    if (!isfinite(sample)) return 0;
    if (sample <= -1.0f) return -32768;
    if (sample >= 1.0f) return 32767;
    return (int16_t)lrintf(sample * 32767.0f);
}

static int16_t frame_sample(const AVFrame *frame, int sample, int channel) {
    const int channels = frame->ch_layout.nb_channels;
    switch (frame->format) {
        case AV_SAMPLE_FMT_FLTP:
            return to_pcm(((const float *)frame->extended_data[channel])[sample]);
        case AV_SAMPLE_FMT_FLT:
            return to_pcm(((const float *)frame->extended_data[0])[sample * channels + channel]);
        case AV_SAMPLE_FMT_S16P:
            return ((const int16_t *)frame->extended_data[channel])[sample];
        case AV_SAMPLE_FMT_S16:
            return ((const int16_t *)frame->extended_data[0])[sample * channels + channel];
        case AV_SAMPLE_FMT_S32P:
            return (int16_t)(((const int32_t *)frame->extended_data[channel])[sample] >> 16);
        case AV_SAMPLE_FMT_S32:
            return (int16_t)(((const int32_t *)frame->extended_data[0])[sample * channels + channel] >> 16);
        default:
            return 0;
    }
}

JNIEXPORT jbyteArray JNICALL
Java_com_codelphi_airplay_NativeAudioDecoder_decode(JNIEnv *env, jclass cls, jlong handle, jbyteArray input) {
    (void) cls;
    audio_decoder *decoder = (audio_decoder *)(intptr_t)handle;
    if (!decoder || !input) return NULL;
    int size = (*env)->GetArrayLength(env, input);
    if (size <= 0 || size > 65536) return NULL;
    av_packet_unref(decoder->packet);
    if (av_new_packet(decoder->packet, size) < 0) return NULL;
    (*env)->GetByteArrayRegion(env, input, 0, size, (jbyte *)decoder->packet->data);
    int ret = avcodec_send_packet(decoder->context, decoder->packet);
    av_packet_unref(decoder->packet);
    if (ret < 0) goto fail;
    av_frame_unref(decoder->frame);
    ret = avcodec_receive_frame(decoder->context, decoder->frame);
    if (ret == AVERROR(EAGAIN)) return NULL;
    if (ret < 0) goto fail;
    AVFrame *frame = decoder->frame;
    if (frame->sample_rate != 44100 || frame->ch_layout.nb_channels != 2
            || frame->nb_samples <= 0 || frame->nb_samples > 4096) goto fail;
    int16_t pcm[8192];
    for (int i = 0; i < frame->nb_samples; ++i) {
        pcm[i * 2] = frame_sample(frame, i, 0);
        pcm[i * 2 + 1] = frame_sample(frame, i, 1);
    }
    int bytes = frame->nb_samples * 4;
    jbyteArray result = (*env)->NewByteArray(env, bytes);
    if (result) (*env)->SetByteArrayRegion(env, result, 0, bytes, (const jbyte *)pcm);
    return result;
fail:
    if (++decoder->errors == 1 || decoder->errors % 100 == 0) {
        __android_log_print(ANDROID_LOG_WARN, "AudioDecoder", "decode error %d, count=%u", ret, decoder->errors);
    }
    return NULL;
}

JNIEXPORT void JNICALL
Java_com_codelphi_airplay_NativeAudioDecoder_close(JNIEnv *env, jclass cls, jlong handle) {
    (void) env; (void) cls;
    destroy_decoder((audio_decoder *)(intptr_t)handle);
}
