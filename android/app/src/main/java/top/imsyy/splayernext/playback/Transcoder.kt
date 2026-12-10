package top.imsyy.splayernext.playback

import android.content.Context
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.imsyy.splayernext.util.Log
import java.io.File
import java.security.MessageDigest

/**
 * 兜底解码
 *
 * Media3 内置解码器覆盖 MP3/AAC/FLAC/Opus/Vorbis/WAV 等常见格式，
 * 但 APE、WMA、DSD（dsf/dff）、TAK、WavPack 这类格式在 Android 上没有系统解码器。
 * 桌面端靠 Rust 侧 symphonia + ffmpeg 解决，这里用打包进 APK 的 FFmpeg 先把它们
 * 转成 PCM WAV 缓存到应用目录，再交给 ExoPlayer 播放，行为上等价。
 */
object Transcoder {

    /** 需要转码的扩展名 */
    private val UNSUPPORTED = setOf(
        "ape", "wma", "dsf", "dff", "tak", "wv", "tta", "mka", "mpc", "aif", "aiff",
    )

    /** 判断本地文件是否需要转码 */
    fun needsTranscode(source: String): Boolean {
        if (!source.startsWith("file://") && !source.startsWith("/")) return false
        val path = source.removePrefix("file://")
        val ext = path.substringAfterLast('.', "").lowercase()
        return ext in UNSUPPORTED
    }

    /**
     * 确保拿到可播放的 PCM 文件
     * @returns 转码后的绝对路径；失败返回 null
     */
    suspend fun ensureDecoded(context: Context, source: String): String? = withContext(Dispatchers.IO) {
        val input = File(source.removePrefix("file://"))
        if (!input.exists()) return@withContext null
        val cacheDir = File(context.cacheDir, "decoded").apply { mkdirs() }
        val key = md5("${input.absolutePath}:${input.length()}:${input.lastModified()}")
        val output = File(cacheDir, "$key.wav")
        if (output.exists() && output.length() > 44) return@withContext output.absolutePath

        val command = buildString {
            append("-y -hide_banner -loglevel error ")
            append("-i ")
            append(quote(input.absolutePath))
            append(" -vn -acodec pcm_s16le -ar 44100 -ac 2 ")
            append(quote(output.absolutePath))
        }
        val session = runCatching { FFmpegKit.execute(command) }.getOrElse { error ->
            Log.w("transcode", "FFmpeg 启动失败: ${error.message}")
            return@withContext null
        }
        if (ReturnCode.isSuccess(session.returnCode) && output.exists()) {
            Log.i("transcode", "已解码 ${input.name} → ${output.name}")
            output.absolutePath
        } else {
            Log.w("transcode", "解码失败 ${input.name}: ${session.failStackTrace ?: session.output}")
            runCatching { output.delete() }
            null
        }
    }

    /** 播放器加载前调用：需要时返回转码结果，否则原样返回 */
    suspend fun resolve(context: Context, source: String): String {
        if (!needsTranscode(source)) return source
        return ensureDecoded(context, source) ?: source
    }

    private fun quote(path: String): String = "\"" + path.replace("\"", "\\\"") + "\""

    private fun md5(value: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(value.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }
}
