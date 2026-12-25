/*
 * SPlayer 轻量音频解码：JNI 入口
 *
 * 对应 Kotlin 侧 playback/AudioDecoder.decode()。解码逻辑在 decoder.c，
 * 这里只负责参数转换和字符串编码。
 */

#include <jni.h>
#include <stdlib.h>

#include "decoder.h"

/*
 * jstring → 标准 UTF-8。
 * JNI 的 GetStringUTFChars 给的是 modified UTF-8，文件名里带增补平面字符
 * （如部分 emoji）时会被编成代理对两个三字节序列，系统调用会找不到文件。
 */
static char *jstring_to_utf8(JNIEnv *env, jstring jstr) {
    if (!jstr) return NULL;
    const jchar *utf16 = (*env)->GetStringChars(env, jstr, NULL);
    if (!utf16) return NULL;
    const jsize len = (*env)->GetStringLength(env, jstr);
    char *out = malloc((size_t)len * 4 + 1);
    if (!out) {
        (*env)->ReleaseStringChars(env, jstr, utf16);
        return NULL;
    }
    size_t o = 0;
    for (jsize i = 0; i < len; i++) {
        unsigned int cp = utf16[i];
        if (cp >= 0xD800 && cp <= 0xDBFF && i + 1 < len &&
            utf16[i + 1] >= 0xDC00 && utf16[i + 1] <= 0xDFFF) {
            cp = 0x10000 + ((cp - 0xD800) << 10) + (utf16[++i] - 0xDC00);
        }
        if (cp < 0x80) {
            out[o++] = (char)cp;
        } else if (cp < 0x800) {
            out[o++] = (char)(0xC0 | (cp >> 6));
            out[o++] = (char)(0x80 | (cp & 0x3F));
        } else if (cp < 0x10000) {
            out[o++] = (char)(0xE0 | (cp >> 12));
            out[o++] = (char)(0x80 | ((cp >> 6) & 0x3F));
            out[o++] = (char)(0x80 | (cp & 0x3F));
        } else {
            out[o++] = (char)(0xF0 | (cp >> 18));
            out[o++] = (char)(0x80 | ((cp >> 12) & 0x3F));
            out[o++] = (char)(0x80 | ((cp >> 6) & 0x3F));
            out[o++] = (char)(0x80 | (cp & 0x3F));
        }
    }
    out[o] = '\0';
    (*env)->ReleaseStringChars(env, jstr, utf16);
    return out;
}

JNIEXPORT jint JNICALL
Java_top_imsyy_splayernext_playback_AudioDecoder_decode(
        JNIEnv *env, jobject thiz,
        jstring j_input, jstring j_output,
        jint sample_rate, jint channels) {
    (void)thiz;
    char *in_path = jstring_to_utf8(env, j_input);
    char *out_path = jstring_to_utf8(env, j_output);
    if (!in_path || !out_path) {
        free(in_path);
        free(out_path);
        return SPAUDIO_ERR_MEMORY;
    }

    int rc = spaudio_decode_to_wav(in_path, out_path, sample_rate, channels);
    free(in_path);
    free(out_path);
    return rc;
}
