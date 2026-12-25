/*
 * 解码核心的主机侧功能测试壳
 *
 * 用法: spaudio-test <输入文件> <输出.wav> <采样率> <声道数> [参考.wav] [参考.s16]
 *
 * 调用 spaudio_decode_to_wav()，然后不依赖被测代码、独立校验输出：
 *   - WAV 头字段与请求一致，RIFF / data 长度字段与实际文件大小相符
 *   - 时长与输入相符，信号不是全静音
 *   - 给了参考 WAV（同一段音频的无损原始文件）时，两者的 100ms RMS 包络要相似
 *   - 给了参考 PCM（参考实现 ffmpeg 的裸 s16le 输出）时，逐样本比对
 * 环境（由 run.sh 设置）：SPAUDIO_TEST_TRUNCATED / SPAUDIO_TEST_NO_DURATION 不比时长，
 * SPAUDIO_TEST_SILENT 允许输出为静音。
 * 退出码：0 通过；1 校验失败；2 解码失败（stderr 里有解码器的错误日志）。
 * 批量运行见 run.sh。
 */

#include <math.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <libavformat/avformat.h>

#include "decoder.h"

/* 与参考实现允许的最大样本差（LSB）：参考实现通常带 SIMD 优化，与纯 C 构建在重采样、
 * 浮点转定点上有 1~3 LSB 的舍入出入；解码器选型不同之类的实质差异会远大于这个数 */
#define REF_MAX_DIFF 16

/* 探测输入文件的音频时长（秒）；探测不到返回负数 */
static double probe_duration(const char *path) {
    AVFormatContext *fmt = NULL;
    double duration = -1;
    if (avformat_open_input(&fmt, path, NULL, NULL) >= 0) {
        if (avformat_find_stream_info(fmt, NULL) >= 0) {
            int index = av_find_best_stream(fmt, AVMEDIA_TYPE_AUDIO, -1, -1, NULL, 0);
            if (index >= 0) {
                AVStream *st = fmt->streams[index];
                if (st->duration != AV_NOPTS_VALUE && st->time_base.den)
                    duration = st->duration * av_q2d(st->time_base);
                else if (fmt->duration != AV_NOPTS_VALUE)
                    duration = fmt->duration / (double)AV_TIME_BASE;
            }
        }
    }
    avformat_close_input(&fmt);
    return duration;
}

static unsigned rd32(const unsigned char *p) {
    return (unsigned)p[0] | ((unsigned)p[1] << 8) | ((unsigned)p[2] << 16) | ((unsigned)p[3] << 24);
}

static unsigned rd16(const unsigned char *p) {
    return (unsigned)p[0] | ((unsigned)p[1] << 8);
}

/* 把 16bit PCM WAV 读成归一化 float 样本；返回样本数（含全部声道），失败返回负数 */
static long long read_wav(const char *path, int *rate, int *channels, float **out) {
    FILE *f = fopen(path, "rb");
    if (!f) return -1;
    unsigned char hdr[44];
    if (fread(hdr, 1, sizeof(hdr), f) != sizeof(hdr) || memcmp(hdr, "RIFF", 4) ||
        memcmp(hdr + 8, "WAVE", 4) || memcmp(hdr + 12, "fmt ", 4) || memcmp(hdr + 36, "data", 4) ||
        rd16(hdr + 20) != 1 || rd16(hdr + 34) != 16) {
        fclose(f);
        return -1;
    }
    *channels = (int)rd16(hdr + 22);
    *rate = (int)rd32(hdr + 24);
    long long count = (long long)rd32(hdr + 40) / 2;
    if (*channels <= 0 || *rate <= 0 || count <= 0) {
        fclose(f);
        return -1;
    }
    float *samples = malloc((size_t)count * sizeof(float));
    if (!samples) {
        fclose(f);
        return -1;
    }
    unsigned char buf[4096];
    long long n = 0;
    size_t got;
    while (n < count && (got = fread(buf, 1, sizeof(buf), f)) > 0) {
        for (size_t i = 0; i + 1 < got && n < count; i += 2) {
            int v = (short)(buf[i] | (buf[i + 1] << 8));
            samples[n++] = v / 32768.0f;
        }
    }
    fclose(f);
    *out = samples;
    return n;
}

/* 读裸的 16bit 小端 PCM（参考实现的 -f s16le 输出）；返回样本数，失败返回负数 */
static long long read_pcm_s16(const char *path, int16_t **out) {
    FILE *f = fopen(path, "rb");
    if (!f) return -1;
    long size = 0;
    if (fseek(f, 0, SEEK_END) == 0) size = ftell(f);
    if (size <= 0 || fseek(f, 0, SEEK_SET) != 0) {
        fclose(f);
        return -1;
    }
    int16_t *samples = malloc((size_t)size);
    if (!samples) {
        fclose(f);
        return -1;
    }
    size_t got = fread(samples, 1, (size_t)size, f);
    fclose(f);
    *out = samples;
    return (long long)(got / 2);
}

/* 每 100ms 一格的 RMS 包络，与采样率 / 声道数无关，用于粗略比对两段同源音频 */
static double *envelope(const float *s, long long count, int rate, int channels, int *bins) {
    long long step = (long long)(rate / 10) * channels;
    if (step <= 0) return NULL;
    *bins = (int)(count / step) + 1;
    double *env = calloc((size_t)*bins, sizeof(double));
    if (!env) return NULL;
    for (long long i = 0; i < count; i++) {
        int b = (int)(i / step);
        if (b >= *bins) break;
        env[b] += s[i] * s[i];
    }
    for (int b = 0; b < *bins; b++) env[b] = sqrt(env[b] / (double)step);
    return env;
}

/* 两个包络的归一化互相关，容许 ±300ms 的偏移，取最大值；范围 0..1 */
static double envelope_similarity(const double *a, int na, const double *b, int nb) {
    int n = na < nb ? na : nb;
    double best = 0;
    for (int shift = -3; shift <= 3; shift++) {
        double dot = 0, aa = 0, bb = 0;
        for (int i = 0; i < n; i++) {
            int j = i + shift;
            if (j < 0 || j >= n) continue;
            dot += a[i] * b[j];
            aa += a[i] * a[i];
            bb += b[j] * b[j];
        }
        if (aa > 0 && bb > 0) {
            double c = dot / (sqrt(aa) * sqrt(bb));
            if (c > best) best = c;
        }
    }
    return best;
}

int main(int argc, char **argv) {
    if (argc < 5) {
        fprintf(stderr, "用法: %s <输入> <输出.wav> <采样率> <声道数> [参考.wav] [参考.s16]\n", argv[0]);
        return 1;
    }
    const char *in = argv[1];
    const char *out = argv[2];
    const char *ref = argc > 5 && argv[5][0] ? argv[5] : NULL;
    const char *ref_raw = argc > 6 && argv[6][0] ? argv[6] : NULL;
    int rate = atoi(argv[3]);
    int channels = atoi(argv[4]);
    /* 由 run.sh 按样本名设置 */
    int skip_duration = getenv("SPAUDIO_TEST_TRUNCATED") != NULL ||
                        getenv("SPAUDIO_TEST_NO_DURATION") != NULL;
    int expect_silent = getenv("SPAUDIO_TEST_SILENT") != NULL;

    double in_dur = probe_duration(in);
    remove(out);
    int rc = spaudio_decode_to_wav(in, out, rate, channels);
    if (rc != SPAUDIO_OK) {
        printf("FAIL\t%s\t%d\tdecode rc=%d\n", in, rate, rc);
        return 2;
    }

    const char *why = NULL;
    double peak = 0;
    double out_dur = 0;
    float *samples = NULL;
    long long count = 0;
    int out_rate = 0, out_channels = 0;
    unsigned char hdr[44] = {0};
    long size = 0;

    FILE *f = fopen(out, "rb");
    if (!f) {
        why = "output file missing";
    } else {
        size_t got = fread(hdr, 1, sizeof(hdr), f);
        if (got == sizeof(hdr) && fseek(f, 0, SEEK_END) == 0) size = ftell(f);
        fclose(f);
        if (got != sizeof(hdr)) {
            why = "output shorter than WAV header";
        }
    }

    if (!why && (memcmp(hdr, "RIFF", 4) || memcmp(hdr + 8, "WAVE", 4) ||
                 memcmp(hdr + 12, "fmt ", 4) || memcmp(hdr + 36, "data", 4) ||
                 rd32(hdr + 16) != 16 || rd16(hdr + 20) != 1 || rd16(hdr + 34) != 16)) {
        why = "WAV header is malformed";
    }
    if (!why && ((long)rd32(hdr + 4) != size - 8 || (long)rd32(hdr + 40) != size - 44)) {
        why = "RIFF/data size fields do not match file size";
    }
    if (!why && ((int)rd16(hdr + 22) != channels || (int)rd32(hdr + 24) != rate ||
                 (int)rd32(hdr + 28) != rate * channels * 2 || (int)rd16(hdr + 32) != channels * 2)) {
        why = "WAV format fields do not match request";
    }

    if (!why) {
        count = read_wav(out, &out_rate, &out_channels, &samples);
        if (count <= 0) {
            why = "cannot read back PCM";
        } else {
            for (long long i = 0; i < count; i++) {
                double a = fabs(samples[i]);
                if (a > peak) peak = a;
            }
            out_dur = (double)count / channels / rate;
            if (peak < 32.0 / 32768.0 && !expect_silent) why = "output is silent";
        }
    }
    /* 有编码器延迟 / 补白的格式会有几十毫秒出入，取 3% 与 150ms 中的较大者；
     * 截断的样本（文件名含 partial / cut）只能解出前半段，不比时长 */
    if (!why && !skip_duration && in_dur > 0.2 &&
        fabs(out_dur - in_dur) > (in_dur * 0.03 > 0.15 ? in_dur * 0.03 : 0.15)) {
        static char msg[96];
        snprintf(msg, sizeof(msg), "duration differs from input (%.3fs vs %.3fs)", out_dur, in_dur);
        why = msg;
    }

    double similarity = -1;
    if (!why && ref) {
        int ref_rate = 0, ref_channels = 0, n1 = 0, n2 = 0;
        float *ref_samples = NULL;
        long long ref_count = read_wav(ref, &ref_rate, &ref_channels, &ref_samples);
        double *e1 = NULL, *e2 = NULL;
        if (ref_count > 0) e1 = envelope(samples, count, rate, channels, &n1);
        if (ref_count > 0 && e1) e2 = envelope(ref_samples, ref_count, ref_rate, ref_channels, &n2);
        if (!e2) {
            why = "cannot read reference";
        } else {
            similarity = envelope_similarity(e1, n1, e2, n2);
            if (similarity < 0.8) why = "envelope differs from reference";
        }
        free(e1);
        free(e2);
        free(ref_samples);
    }

    int max_diff = -1;
    if (!why && ref_raw) {
        long long ref_count = 0;
        int16_t *ref_samples = NULL;
        ref_count = read_pcm_s16(ref_raw, &ref_samples);
        if (ref_count < 0) {
            why = "cannot read reference PCM";
        } else if (ref_count != count) {
            static char msg[96];
            snprintf(msg, sizeof(msg), "length differs from reference (%lld vs %lld samples)", count, ref_count);
            why = msg;
        } else {
            for (long long i = 0; i < count; i++) {
                int mine = (int)lrintf(samples[i] * 32768.0f);
                int diff = abs(mine - ref_samples[i]);
                if (diff > max_diff) max_diff = diff;
            }
            if (max_diff > REF_MAX_DIFF) {
                static char msg[64];
                snprintf(msg, sizeof(msg), "differs from reference (max %d LSB)", max_diff);
                why = msg;
            }
        }
        free(ref_samples);
    }

    if (why) {
        printf("FAIL\t%s\t%d\t%s\n", in, rate, why);
    } else if (max_diff >= 0) {
        printf("PASS\t%s\t%d\t%.3fs\tpeak %.3f\tenvelope %.2f\tref max diff %d LSB\n", in, rate, out_dur, peak,
               similarity, max_diff);
    } else if (similarity >= 0) {
        printf("PASS\t%s\t%d\t%.3fs\tpeak %.3f\tenvelope %.2f\n", in, rate, out_dur, peak, similarity);
    } else {
        printf("PASS\t%s\t%d\t%.3fs\tpeak %.3f\n", in, rate, out_dur, peak);
    }
    free(samples);
    return why ? 1 : 0;
}
