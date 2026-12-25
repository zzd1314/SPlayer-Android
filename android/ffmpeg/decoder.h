/*
 * SPlayer 轻量音频解码：核心接口（实现在 decoder.c，JNI 入口在 jni.c）
 */

#ifndef SPLAYER_AUDIO_DECODER_H
#define SPLAYER_AUDIO_DECODER_H

/*
 * 把音频文件解码成 16bit PCM WAV。
 *
 * in_path / out_path 是 UTF-8 编码的文件路径；out_rate / out_channels 是输出格式。
 * 流式写盘，内存占用与曲目长度无关。失败时不会留下输出文件。
 *
 * 返回 SPAUDIO_OK 或下面的 SPAUDIO_ERR_*：
 *   OPEN       参数无效，或输入文件打不开 / 探测不到流信息
 *   NO_AUDIO   没有音频轨，或找不到对应解码器
 *   INIT       解码器或重采样器初始化失败
 *   WRITE      WAV 写出失败（磁盘满等）
 *   MEMORY     内存不足
 *   EMPTY      没有解出任何 PCM
 */
enum {
    SPAUDIO_OK = 0,
    SPAUDIO_ERR_OPEN = -1,
    SPAUDIO_ERR_NO_AUDIO = -2,
    SPAUDIO_ERR_INIT = -3,
    SPAUDIO_ERR_WRITE = -4,
    SPAUDIO_ERR_MEMORY = -5,
    SPAUDIO_ERR_EMPTY = -6,
};

int spaudio_decode_to_wav(const char *in_path, const char *out_path,
                          int out_rate, int out_channels);

#endif
