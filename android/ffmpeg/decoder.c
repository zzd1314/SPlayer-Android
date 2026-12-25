/*
 * SPlayer 轻量音频解码：核心实现
 *
 * 任意受支持的音频文件 → 16bit PCM WAV（指定采样率 / 声道数），等价于
 *   ffmpeg -i 输入 -vn -acodec pcm_s16le -ar 采样率 -ac 声道数 输出.wav
 *
 * 只依赖 FFmpeg，不依赖 JNI / Android，因此可以在主机上编译并做功能测试
 * （测试壳见同目录 host-test/）。JNI 入口在 jni.c。
 */

#include "decoder.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <libavformat/avformat.h>
#include <libavcodec/avcodec.h>
#include <libswresample/swresample.h>
#include <libavutil/channel_layout.h>
#include <libavutil/error.h>
#include <libavutil/mem.h>
#include <libavutil/rational.h>
#include <libavutil/samplefmt.h>

#ifdef __ANDROID__
#include <android/log.h>
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "SPlayer", "[audio-decode] " __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, "SPlayer", "[audio-decode] " __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "SPlayer", "[audio-decode] " __VA_ARGS__)
#else
#define LOGE(...) fprintf(stderr, "[audio-decode] " __VA_ARGS__)
#define LOGW(...) fprintf(stderr, "[audio-decode] " __VA_ARGS__)
#define LOGI(...) fprintf(stderr, "[audio-decode] " __VA_ARGS__)
#endif

/* 解码可能并发进行（转码 + 听歌识曲），错误文案用线程局部缓冲 */
static _Thread_local char g_errbuf[AV_ERROR_MAX_STRING_SIZE];

static const char *errstr(int err) {
    av_strerror(err, g_errbuf, sizeof(g_errbuf));
    return g_errbuf;
}

/* FFmpeg 内部的错误日志转发出去，便于排查个别文件为何解不了 */
static void ffmpeg_log_cb(void *ptr, int level, const char *fmt, va_list vl) {
    if (level > AV_LOG_ERROR) return;
    char line[512];
    int prefix = 1;
    av_log_format_line2(ptr, level, fmt, vl, line, sizeof(line), &prefix);
    LOGE("%s", line);
}

/* 输出端：重采样到目标格式 + 写 WAV */
typedef struct {
    FILE *out;
    SwrContext *swr;
    uint8_t *buf;
    int buf_samples;
    int out_rate;
    int out_channels;
    /* swr 当前按什么输入参数初始化，流中途变更时重建 */
    int in_rate;
    int in_channels;
    int in_format;
    uint64_t in_mask;
    long long data_bytes;
} Writer;

static void writer_close(Writer *w) {
    if (w->swr) swr_free(&w->swr);
    free(w->buf);
    w->buf = NULL;
}

static int writer_reserve(Writer *w, int samples) {
    if (samples > w->buf_samples) {
        uint8_t *grown = realloc(w->buf, (size_t)samples * w->out_channels * 2);
        if (!grown) return SPAUDIO_ERR_MEMORY;
        w->buf = grown;
        w->buf_samples = samples;
    }
    return SPAUDIO_OK;
}

static int writer_emit(Writer *w, int samples) {
    if (samples <= 0) return SPAUDIO_OK;
    size_t bytes = (size_t)samples * w->out_channels * 2;
    if (fwrite(w->buf, 1, bytes, w->out) != bytes) return SPAUDIO_ERR_WRITE;
    w->data_bytes += (long long)bytes;
    return SPAUDIO_OK;
}

/* 首帧拿到真实格式后再建重采样器；DSD 解码器输出的是超采样率 float PCM，同样走这里 */
static int writer_ensure_swr(Writer *w, const AVFrame *frame, const AVCodecContext *dec) {
    int rate = frame->sample_rate ? frame->sample_rate : dec->sample_rate;
    uint64_t mask = frame->ch_layout.order == AV_CHANNEL_ORDER_NATIVE
                        ? frame->ch_layout.u.mask
                        : 0;

    if (!rate || !frame->ch_layout.nb_channels || frame->format < 0) return AVERROR(EINVAL);
    if (w->swr && w->in_rate == rate && w->in_channels == frame->ch_layout.nb_channels &&
        w->in_format == frame->format && w->in_mask == mask) {
        return 0;
    }

    swr_free(&w->swr);
    AVChannelLayout in_layout = {0};
    AVChannelLayout out_layout = {0};
    int ret = av_channel_layout_copy(&in_layout, &frame->ch_layout);
    if (ret < 0) return ret;
    av_channel_layout_default(&out_layout, w->out_channels);
    ret = swr_alloc_set_opts2(&w->swr, &out_layout, AV_SAMPLE_FMT_S16, w->out_rate,
                              &in_layout, frame->format, rate, 0, NULL);
    if (ret >= 0)
        ret = swr_init(w->swr);
    av_channel_layout_uninit(&in_layout);
    av_channel_layout_uninit(&out_layout);
    if (ret < 0) return ret;

    w->in_rate = rate;
    w->in_channels = frame->ch_layout.nb_channels;
    w->in_format = frame->format;
    w->in_mask = mask;
    return 0;
}

/* 解出一帧 → 转成目标 PCM 并写出。返回 SPAUDIO_* */
static int writer_write(Writer *w, const AVFrame *frame, const AVCodecContext *dec) {
    int ret = writer_ensure_swr(w, frame, dec);
    if (ret < 0) return SPAUDIO_ERR_INIT;

    int64_t cap = av_rescale_rnd((int64_t)frame->nb_samples + 1, w->out_rate, w->in_rate,
                                 AV_ROUND_UP) + 4096;
    int64_t hint = swr_get_out_samples(w->swr, frame->nb_samples);
    if (hint > cap) cap = hint;
    ret = writer_reserve(w, (int)cap);
    if (ret != SPAUDIO_OK) return ret;

    uint8_t *ptr = w->buf;
    int converted = swr_convert(w->swr, &ptr, (int)cap,
                                (const uint8_t **)frame->extended_data, frame->nb_samples);
    if (converted < 0) {
        /* 单帧重采样失败：与命令行行为一致，丢帧继续 */
        LOGW("swr_convert: %s", errstr(converted));
        return SPAUDIO_OK;
    }
    return writer_emit(w, converted);
}

static int writer_flush(Writer *w) {
    if (!w->swr) return SPAUDIO_OK;
    int ret = writer_reserve(w, 4096);
    if (ret != SPAUDIO_OK) return ret;
    for (;;) {
        uint8_t *ptr = w->buf;
        int converted = swr_convert(w->swr, &ptr, w->buf_samples, NULL, 0);
        if (converted <= 0) return SPAUDIO_OK;
        ret = writer_emit(w, converted);
        if (ret != SPAUDIO_OK) return ret;
    }
}

static void put_le16(unsigned char *p, unsigned v) {
    p[0] = (unsigned char)(v & 0xff);
    p[1] = (unsigned char)((v >> 8) & 0xff);
}

static void put_le32(unsigned char *p, unsigned v) {
    p[0] = (unsigned char)(v & 0xff);
    p[1] = (unsigned char)((v >> 8) & 0xff);
    p[2] = (unsigned char)((v >> 16) & 0xff);
    p[3] = (unsigned char)((v >> 24) & 0xff);
}

/* 44 字节标准 PCM WAV 头，长度字段先写 0，结束时回填 */
static int write_wav_header(FILE *f, int sample_rate, int channels) {
    const unsigned byte_rate = (unsigned)sample_rate * channels * 2;
    const unsigned block_align = (unsigned)channels * 2;
    unsigned char hdr[44] = {
        'R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'A', 'V', 'E',
        'f', 'm', 't', ' ', 16, 0, 0, 0,
        1, 0,                      /* PCM */
        0, 0,                      /* 声道数 */
        0, 0, 0, 0,                /* 采样率 */
        0, 0, 0, 0,                /* 字节率 */
        0, 0,                      /* 块对齐 */
        16, 0,                     /* 位深 */
        'd', 'a', 't', 'a', 0, 0, 0, 0,
    };
    put_le16(hdr + 22, (unsigned)channels);
    put_le32(hdr + 24, (unsigned)sample_rate);
    put_le32(hdr + 28, byte_rate);
    put_le16(hdr + 32, block_align);
    return fwrite(hdr, 1, sizeof(hdr), f) == sizeof(hdr) ? SPAUDIO_OK : SPAUDIO_ERR_WRITE;
}

static int patch_wav_sizes(FILE *f, long long data_bytes) {
    /* WAV 的 32 位长度字段上限约 4 GB，超出时钳到最大值 */
    const unsigned data = data_bytes > 0xFFFFFFFFLL ? 0xFFFFFFFFu : (unsigned)data_bytes;
    const unsigned riff = data > 0xFFFFFFFFu - 36 ? 0xFFFFFFFFu : data + 36;
    unsigned char riff_le[4], data_le[4];
    put_le32(riff_le, riff);
    put_le32(data_le, data);
    if (fseek(f, 4, SEEK_SET) != 0 || fwrite(riff_le, 1, 4, f) != 4 ||
        fseek(f, 40, SEEK_SET) != 0 || fwrite(data_le, 1, 4, f) != 4) {
        return SPAUDIO_ERR_WRITE;
    }
    return SPAUDIO_OK;
}

int spaudio_decode_to_wav(const char *in_path, const char *out_path,
                          int out_rate, int out_channels) {
    AVFormatContext *fmt = NULL;
    AVCodecContext *dec = NULL;
    AVPacket *pkt = NULL;
    AVFrame *frame = NULL;
    Writer w = {0};
    int audio_index;
    int rc = SPAUDIO_ERR_OPEN;

    if (!in_path || !out_path || out_rate <= 0 || out_channels <= 0) return SPAUDIO_ERR_OPEN;

    av_log_set_callback(ffmpeg_log_cb);
    av_log_set_level(AV_LOG_ERROR);

    if (avformat_open_input(&fmt, in_path, NULL, NULL) < 0) {
        LOGE("cannot open %s", in_path);
        goto done;
    }
    if (avformat_find_stream_info(fmt, NULL) < 0) {
        LOGE("probe failed: %s", in_path);
        goto done;
    }

    audio_index = av_find_best_stream(fmt, AVMEDIA_TYPE_AUDIO, -1, -1, NULL, 0);
    const AVCodec *codec =
        audio_index >= 0 ? avcodec_find_decoder(fmt->streams[audio_index]->codecpar->codec_id)
                         : NULL;
    if (!codec) {
        LOGE("no decodable audio stream: %s", in_path);
        rc = SPAUDIO_ERR_NO_AUDIO;
        goto done;
    }

    dec = avcodec_alloc_context3(codec);
    pkt = av_packet_alloc();
    frame = av_frame_alloc();
    if (!dec || !pkt || !frame) {
        rc = SPAUDIO_ERR_MEMORY;
        goto done;
    }

    rc = SPAUDIO_ERR_INIT;
    if (avcodec_parameters_to_context(dec, fmt->streams[audio_index]->codecpar) < 0 ||
        avcodec_open2(dec, codec, NULL) < 0) {
        LOGE("decoder %s init failed: %s", codec->name, in_path);
        goto done;
    }

    w.out = fopen(out_path, "wb");
    if (!w.out) {
        LOGE("cannot create %s", out_path);
        rc = SPAUDIO_ERR_WRITE;
        goto done;
    }
    w.out_rate = out_rate;
    w.out_channels = out_channels;
    rc = write_wav_header(w.out, out_rate, out_channels);
    if (rc != SPAUDIO_OK) goto done;

    /* 标准 send/receive 解码循环；坏包只丢当前包，不中断整首 */
    rc = SPAUDIO_OK;
    for (;;) {
        int ret = av_read_frame(fmt, pkt);
        if (ret == AVERROR_EOF || ret == AVERROR_EXIT) break;
        if (ret < 0) {
            /* 与命令行一致：读取错误时保留已解出的部分 */
            LOGW("read error: %s", errstr(ret));
            break;
        }
        if (pkt->stream_index != audio_index) {
            av_packet_unref(pkt);
            continue;
        }
        ret = avcodec_send_packet(dec, pkt);
        av_packet_unref(pkt);
        if (ret < 0 && ret != AVERROR(EAGAIN)) {
            LOGW("send_packet: %s", errstr(ret));
            continue;
        }
        while (ret >= 0) {
            ret = avcodec_receive_frame(dec, frame);
            if (ret == AVERROR(EAGAIN) || ret == AVERROR_EOF) break;
            if (ret < 0) {
                LOGW("decode: %s", errstr(ret));
                break;
            }
            rc = writer_write(&w, frame, dec);
            av_frame_unref(frame);
            if (rc != SPAUDIO_OK) goto done;
        }
    }

    /* 冲刷解码器与重采样器里残留的样本 */
    if (avcodec_send_packet(dec, NULL) >= 0) {
        while (avcodec_receive_frame(dec, frame) >= 0) {
            rc = writer_write(&w, frame, dec);
            av_frame_unref(frame);
            if (rc != SPAUDIO_OK) goto done;
        }
    }
    rc = writer_flush(&w);
    if (rc != SPAUDIO_OK) goto done;

    if (w.data_bytes == 0) {
        LOGE("no audio decoded: %s", in_path);
        rc = SPAUDIO_ERR_EMPTY;
        goto done;
    }
    rc = patch_wav_sizes(w.out, w.data_bytes);

done:
    if (w.out) {
        /* 先落盘再判断：fclose 自身也可能失败 */
        if (fclose(w.out) != 0 && rc == SPAUDIO_OK) rc = SPAUDIO_ERR_WRITE;
        w.out = NULL;
        /* 失败的残缺文件不能留下，调用方会按「存在即复用」处理缓存 */
        if (rc != SPAUDIO_OK) remove(out_path);
    }
    writer_close(&w);
    av_frame_free(&frame);
    av_packet_free(&pkt);
    avcodec_free_context(&dec);
    avformat_close_input(&fmt);
    if (rc == SPAUDIO_OK) LOGI("%s -> %lld bytes PCM", in_path, w.data_bytes);
    return rc;
}
