package top.imsyy.splayernext.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import top.imsyy.splayernext.data.AppDatabase
import top.imsyy.splayernext.util.Log
import java.io.File
import java.security.MessageDigest
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 听歌识曲
 *
 * 桌面端用 afp 原生指纹 + 网易云指纹库；安卓侧改为「采集 PCM → 计算 12 维音级
 * （chroma）指纹 → 与本地曲库逐帧滑动匹配」。识别范围是本地曲库，离线可用，
 * 不依赖任何原生扩展；采集、音量反馈、阶段事件与取消行为与桌面端一致。
 */
class RecognitionService(
    private val context: Context,
    private val database: AppDatabase,
    private val emit: (JSONObject) -> Unit,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    @Volatile
    private var cancelled = false

    /** 是否有采集/匹配任务在跑 */
    fun isBusy(): Boolean = job?.isActive == true

    /** 开始一次识别：先录音，再做指纹匹配 */
    fun start(durationMs: Long) {
        if (isBusy()) return
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            emitError("permission-denied", "没有麦克风权限，请在系统设置中允许录音")
            return
        }
        cancelled = false
        job = scope.launch {
            runCatching { captureAndMatch(durationMs.coerceIn(3000L, 15000L)) }
                .onFailure { error ->
                    Log.w("recognition", "识别失败: ${error.message}")
                    emitError("capture-failed", error.message ?: "录音失败")
                }
        }
    }

    /** 渲染层自行采集的 PCM（Float32，单声道）直接匹配 */
    fun submitPcm(samples: FloatArray, sampleRate: Int = 48000) {
        if (samples.isEmpty()) {
            emitError("silent-input", "没有采集到声音")
            return
        }
        cancel()
        cancelled = false
        job = scope.launch {
            runCatching { match(samples, sampleRate) }
                .onFailure { error ->
                    Log.w("recognition", "匹配失败: ${error.message}")
                    emitError("unknown", error.message ?: "识别失败")
                }
        }
    }

    /** 取消当前识别 */
    fun cancel() {
        cancelled = true
        job?.cancel()
        job = null
    }

    fun dispose() {
        cancel()
        scope.cancel()
    }

    // ------------------------------------------------------------------
    // 采集
    // ------------------------------------------------------------------

    private suspend fun captureAndMatch(durationMs: Long) {
        val sampleRate = 44100
        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) {
            emitError("capture-failed", "设备不支持单声道录音")
            return
        }
        val record = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuffer * 2,
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            emitError("capture-failed", "无法初始化麦克风")
            return
        }

        val totalSamples = (durationMs * sampleRate / 1000L).toInt()
        val samples = FloatArray(totalSamples)
        val buffer = ShortArray(minBuffer / 2)
        var offset = 0
        var lastLevelAt = 0L

        emit(event("capturing"))
        try {
            record.startRecording()
            while (!cancelled && offset < totalSamples) {
                val read = record.read(buffer, 0, minOf(buffer.size, totalSamples - offset))
                if (read <= 0) break
                var sum = 0.0
                for (index in 0 until read) {
                    val value = buffer[index] / 32768f
                    samples[offset + index] = value
                    sum += value * value
                }
                offset += read
                val now = System.currentTimeMillis()
                if (now - lastLevelAt > 100) {
                    lastLevelAt = now
                    val rms = sqrt(sum / read.coerceAtLeast(1)).toFloat()
                    emit(event("capturing").put("level", rms.coerceIn(0f, 1f)))
                }
            }
        } finally {
            runCatching { record.stop() }
            runCatching { record.release() }
        }

        if (cancelled) return
        if (offset < sampleRate / 2) {
            emitError("capture-failed", "录音时间太短")
            return
        }
        val actual = samples.copyOf(offset)
        var energy = 0.0
        for (value in actual) energy += value * value
        if (sqrt(energy / actual.size) < 0.0015) {
            emitError("silent-input", "没有检测到有效声音，请靠近音源重试")
            return
        }
        emit(event("fingerprinting"))
        match(actual, sampleRate)
    }

    // ------------------------------------------------------------------
    // 匹配
    // ------------------------------------------------------------------

    private suspend fun match(samples: FloatArray, sampleRate: Int) {
        val resampled = resample(samples, sampleRate, TARGET_RATE)
        val query = chromagram(resampled)
        if (query.isEmpty()) {
            emitError("silent-input", "音频特征不足")
            return
        }

        emit(event("matching"))
        val tracks = database.tracks().all()
        if (tracks.isEmpty()) {
            emitError("unknown", "本地曲库为空，无法匹配")
            return
        }

        data class Hit(val track: top.imsyy.splayernext.data.TrackEntity, val score: Float, val offset: Int)

        val hits = ArrayList<Hit>()
        for (track in tracks) {
            if (cancelled) return
            val source = track.cueAudioPath ?: track.mediaUri ?: track.path
            val fingerprint = trackFingerprint(track.id, source) ?: continue
            val result = bestMatch(query, fingerprint) ?: continue
            hits.add(Hit(track, result.first, result.second))
        }
        hits.sortByDescending { it.score }
        val best = hits.firstOrNull()
        if (best == null || best.score < 0.70f) {
            emit(event("done").put("candidates", JSONArray()).put("score", best?.score ?: 0f))
            return
        }

        val candidates = JSONArray()
        hits.take(3).forEach { hit ->
            val track = hit.track
            val item = JSONObject()
                .put("songId", track.id)
                .put("title", track.title)
            val artists = JSONArray()
            runCatching {
                val array = JSONArray(track.artists)
                for (index in 0 until array.length()) {
                    array.optJSONObject(index)?.optString("name")?.takeIf { it.isNotBlank() }
                        ?.let { artists.put(it) }
                }
            }
            item.put("artists", artists)
            track.album?.takeIf { it.isNotBlank() }?.let { item.put("album", it) }
            track.cover?.takeIf { it.isNotBlank() }?.let { item.put("cover", it) }
            item.put("startTime", hit.offset * HOP / TARGET_RATE.toDouble())
            item.put("score", hit.score)
            candidates.put(item)
        }
        emit(event("done").put("candidates", candidates))
    }

    /** 读取/生成曲目指纹（12 维 chroma 序列，float32 落盘缓存） */
    private fun trackFingerprint(id: String, source: String): FloatArray? {
        val cacheDir = File(context.cacheDir, "recognition").apply { mkdirs() }
        val cache = File(cacheDir, "${md5("$id|$source")}.f32")
        if (cache.exists() && cache.length() > 48) {
            return runCatching { readFloats(cache) }.getOrNull()
        }
        val wav = File(cacheDir, "${md5("$id|$source")}.wav")
        if (!wav.exists() || wav.length() < 1024) {
            val input = File(source.removePrefix("file://"))
            if (!input.exists()) return null
            val command = "-y -hide_banner -loglevel error -i \"${input.absolutePath}\" " +
                "-vn -ac 1 -ar $TARGET_RATE -acodec pcm_s16le \"${wav.absolutePath}\""
            val session = runCatching { FFmpegKit.execute(command) }.getOrNull() ?: return null
            if (!ReturnCode.isSuccess(session.returnCode) || !wav.exists()) {
                runCatching { wav.delete() }
                return null
            }
        }
        val pcm = readWavPcm(wav) ?: return null
        val chroma = chromagram(pcm)
        if (chroma.isNotEmpty()) runCatching { writeFloats(cache, chroma) }
        return chroma
    }

    /**
     * 在整首曲目的 chroma 序列上滑动查询窗口，返回最高平均余弦相似度与偏移帧
     */
    private fun bestMatch(query: FloatArray, track: FloatArray): Pair<Float, Int>? {
        val qFrames = query.size / 12
        val tFrames = track.size / 12
        if (qFrames < 4 || tFrames < qFrames) return null
        var bestScore = -1f
        var bestOffset = 0
        val step = 2
        var offset = 0
        while (offset + qFrames <= tFrames) {
            var sum = 0f
            var count = 0
            var qIndex = 0
            while (qIndex < qFrames) {
                var dot = 0f
                var qa = 0f
                var tb = 0f
                val qBase = qIndex * 12
                val tBase = (offset + qIndex) * 12
                for (dim in 0 until 12) {
                    val qv = query[qBase + dim]
                    val tv = track[tBase + dim]
                    dot += qv * tv
                    qa += qv * qv
                    tb += tv * tv
                }
                if (qa > 1e-6f && tb > 1e-6f) {
                    sum += dot / (sqrt(qa) * sqrt(tb))
                    count++
                }
                qIndex++
            }
            if (count > qFrames / 2) {
                val score = sum / count
                if (score > bestScore) {
                    bestScore = score
                    bestOffset = offset
                }
            }
            offset += step
        }
        return if (bestScore < 0f) null else bestScore to bestOffset
    }

    // ------------------------------------------------------------------
    // 信号处理
    // ------------------------------------------------------------------

    /** 12 维 chroma，每帧归一化；帧长 2048 / 跳 512 */
    private fun chromagram(samples: FloatArray): FloatArray {
        val frames = if (samples.size < WINDOW) 0 else (samples.size - WINDOW) / HOP + 1
        if (frames <= 0) return FloatArray(0)
        val result = FloatArray(frames * 12)
        val window = FloatArray(WINDOW) { index ->
            (0.5 - 0.5 * cos(2.0 * PI * index / (WINDOW - 1))).toFloat()
        }
        val re = DoubleArray(WINDOW)
        val im = DoubleArray(WINDOW)
        val binPitch = IntArray(WINDOW / 2 + 1) { bin ->
            val freq = bin.toDouble() * TARGET_RATE / WINDOW
            if (freq < 60.0 || freq > 4000.0) -1 else {
                val midi = 69.0 + 12.0 * log2(freq / 440.0)
                ((midi.roundToInt() % 12) + 12) % 12
            }
        }
        for (frame in 0 until frames) {
            val base = frame * HOP
            for (index in 0 until WINDOW) {
                re[index] = (samples[base + index] * window[index]).toDouble()
                im[index] = 0.0
            }
            fft(re, im)
            val chroma = FloatArray(12)
            for (bin in 1..WINDOW / 2) {
                val pitch = binPitch[bin]
                if (pitch < 0) continue
                val magnitude = sqrt(re[bin] * re[bin] + im[bin] * im[bin])
                chroma[pitch] += magnitude.toFloat()
            }
            var norm = 0f
            for (value in chroma) norm += value * value
            norm = sqrt(norm)
            val out = frame * 12
            if (norm > 1e-5f) {
                for (dim in 0 until 12) result[out + dim] = chroma[dim] / norm
            }
        }
        return result
    }

    /** 原地基 2 FFT */
    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var length = 2
        while (length <= n) {
            val angle = -2.0 * PI / length
            val wRe = cos(angle)
            val wIm = sin(angle)
            var start = 0
            while (start < n) {
                var curRe = 1.0
                var curIm = 0.0
                for (index in 0 until length / 2) {
                    val even = start + index
                    val odd = even + length / 2
                    val vRe = re[odd] * curRe - im[odd] * curIm
                    val vIm = re[odd] * curIm + im[odd] * curRe
                    re[odd] = re[even] - vRe
                    im[odd] = im[even] - vIm
                    re[even] += vRe
                    im[even] += vIm
                    val nextRe = curRe * wRe - curIm * wIm
                    curIm = curRe * wIm + curIm * wRe
                    curRe = nextRe
                }
                start += length
            }
            length = length shl 1
        }
    }

    /** 简单线性重采样 */
    private fun resample(input: FloatArray, from: Int, to: Int): FloatArray {
        if (from == to) return input
        val size = (input.size.toLong() * to / from).toInt().coerceAtLeast(1)
        val output = FloatArray(size)
        val ratio = from.toDouble() / to
        for (index in 0 until size) {
            val position = index * ratio
            val left = position.toInt().coerceIn(0, input.size - 1)
            val right = (left + 1).coerceAtMost(input.size - 1)
            val frac = (position - left).toFloat()
            output[index] = input[left] * (1 - frac) + input[right] * frac
        }
        return output
    }

    /** 读取 16bit PCM WAV 的 data 段 */
    private fun readWavPcm(file: File): FloatArray? = runCatching {
        val bytes = file.readBytes()
        if (bytes.size < 44) return null
        var offset = 12
        var dataStart = -1
        var dataSize = 0
        while (offset + 8 <= bytes.size) {
            val id = String(bytes, offset, 4, Charsets.US_ASCII)
            val size = (bytes[offset + 4].toInt() and 0xff) or
                ((bytes[offset + 5].toInt() and 0xff) shl 8) or
                ((bytes[offset + 6].toInt() and 0xff) shl 16) or
                ((bytes[offset + 7].toInt() and 0xff) shl 24)
            if (id == "data") {
                dataStart = offset + 8
                dataSize = size.coerceAtMost(bytes.size - dataStart)
                break
            }
            offset += 8 + size + (size and 1)
        }
        if (dataStart < 0) return null
        val count = dataSize / 2
        val samples = FloatArray(count)
        for (index in 0 until count) {
            val low = bytes[dataStart + index * 2].toInt() and 0xff
            val high = bytes[dataStart + index * 2 + 1].toInt()
            val value = (high shl 8) or low
            samples[index] = value / 32768f
        }
        samples
    }.getOrNull()

    private fun readFloats(file: File): FloatArray {
        val bytes = file.readBytes()
        val buffer = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val values = FloatArray(bytes.size / 4)
        buffer.asFloatBuffer().get(values)
        return values
    }

    private fun writeFloats(file: File, values: FloatArray) {
        val buffer = java.nio.ByteBuffer.allocate(values.size * 4)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buffer.asFloatBuffer().put(values)
        file.writeBytes(buffer.array())
    }

    private fun event(phase: String): JSONObject = JSONObject().put("phase", phase)

    private fun emitError(code: String, message: String) {
        emit(
            JSONObject()
                .put("phase", "error")
                .put("error", JSONObject().put("code", code).put("message", message)),
        )
    }

    private fun md5(value: String): String =
        MessageDigest.getInstance("MD5").digest(value.toByteArray())
            .joinToString("") { "%02x".format(it) }

    private companion object {
        const val TARGET_RATE = 8000
        const val WINDOW = 2048
        const val HOP = 512
    }
}
