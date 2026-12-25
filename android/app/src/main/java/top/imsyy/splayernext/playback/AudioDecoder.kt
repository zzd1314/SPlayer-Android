package top.imsyy.splayernext.playback

/**
 * 轻量 FFmpeg 解码（JNI）
 *
 * 只打包音频解码所需的组件（demuxer/decoder/parser/swresample），
 * 静态链接为单个 libsplayer_audio.so，替代原 ffmpeg-kit-audio
 * （约 17 MB/ABI）。源码、构建脚本与版本信息见仓库 android/ffmpeg/。
 */
object AudioDecoder {
    private val loadResult = runCatching { System.loadLibrary("splayer_audio") }

    /** 原生库是否可用；加载失败时调用方应直接回退原文件 */
    val isAvailable: Boolean get() = loadResult.isSuccess

    /**
     * 把 FFmpeg 支持的音频文件解码为 16bit PCM WAV
     * @param input 输入文件绝对路径
     * @param output 输出 WAV 绝对路径
     * @param sampleRate 输出采样率
     * @param channels 输出声道数（1 单声道 / 2 立体声）
     * @return 0 成功；负数失败（错误码见 android/ffmpeg/decoder.h）
     */
    external fun decode(input: String, output: String, sampleRate: Int, channels: Int): Int
}
