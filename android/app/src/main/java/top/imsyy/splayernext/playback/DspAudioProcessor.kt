package top.imsyy.splayernext.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 音频处理链
 *
 * 对齐原生引擎 native/audio-engine 的两项能力：
 * 1. 10 段参数均衡器（31Hz–16kHz，Q=1.41）与前置增益
 * 2. FFT 频谱采样，供渲染层绘制频谱
 *
 * 直接挂在 Media3 的 AudioSink 上，不需要 RECORD_AUDIO 权限（区别于 Visualizer）。
 */
@UnstableApi
class DspAudioProcessor : BaseAudioProcessor() {

    /** 10 段中心频率，与桌面端均衡器一致 */
    private val bandFrequencies = doubleArrayOf(
        31.0, 62.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0,
    )

    /** 每段增益（dB） */
    @Volatile
    private var gains = DoubleArray(BAND_COUNT)

    /** 前置增益（dB） */
    @Volatile
    private var preampDb = 0.0

    /** 均衡器开关 */
    @Volatile
    var equalizerEnabled = false

    /** 频谱开关 */
    @Volatile
    var fftEnabled = false

    private var sampleRate = 44_100
    private var channelCount = 2

    /** [band][channel] */
    private var filters: Array<Array<Biquad>> = emptyArray()

    /** 单声道化后的采样窗口，用于 FFT */
    private val window = FloatArray(FFT_SIZE)
    private var windowPosition = 0

    /** 频谱缓存 */
    private val spectrum = FloatArray(FFT_BINS)

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        require(inputAudioFormat.encoding == C.ENCODING_PCM_16BIT) {
            "DspAudioProcessor 仅支持 16bit PCM"
        }
        sampleRate = inputAudioFormat.sampleRate
        channelCount = inputAudioFormat.channelCount
        rebuildFilters()
        windowPosition = 0
        return inputAudioFormat
    }

    override fun onFlush() {
        windowPosition = 0
        filters.forEach { perChannel -> perChannel.forEach { it.reset() } }
    }

    override fun onReset() {
        windowPosition = 0
        filters = emptyArray()
    }

    /** 更新某一段增益 */
    fun setBandGain(index: Int, gainDb: Double) {
        if (index !in 0 until BAND_COUNT) return
        gains[index] = gainDb
        rebuildFilters()
    }

    /** 批量更新增益 */
    fun setBands(next: DoubleArray) {
        if (next.size != BAND_COUNT) return
        gains = next.copyOf()
        rebuildFilters()
    }

    /** 设置前置增益 */
    fun setPreamp(db: Double) {
        preampDb = db.coerceIn(-24.0, 24.0)
    }

    /** 重建滤波器系数 */
    private fun rebuildFilters() {
        if (sampleRate <= 0) return
        val q = 1.41
        val built = Array(BAND_COUNT) { band ->
            Array(channelCount) {
                Biquad(
                    peakingCoefficients(bandFrequencies[band], gains[band], q, sampleRate.toDouble()),
                )
            }
        }
        // 保留既有状态，避免调参时爆音
        if (filters.size == built.size) {
            for (band in built.indices) {
                for (channel in built[band].indices) {
                    if (channel < filters[band].size) built[band][channel].copyStateFrom(filters[band][channel])
                }
            }
        }
        filters = built
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val size = inputBuffer.remaining()
        val output = replaceOutputBuffer(size)
        val shorts = size / 2
        val preamp = if (equalizerEnabled) 10.0.pow(preampDb / 20.0).toFloat() else 1f
        val eq = equalizerEnabled && filters.isNotEmpty()

        for (index in 0 until shorts) {
            var sample = inputBuffer.short.toFloat()
            if (preamp != 1f) sample *= preamp
            if (eq) {
                val channel = index % channelCount
                var value = sample
                for (band in 0 until BAND_COUNT) {
                    val filter = filters.getOrNull(band)?.getOrNull(channel)
                    if (filter != null) value = filter.process(value)
                }
                sample = value
            }
            val clipped = sample.coerceIn(-32768f, 32767f)
            output.putShort(clipped.toInt().toShort())
            if (fftEnabled && index % channelCount == 0) {
                window[windowPosition] = clipped / 32768f
                windowPosition = (windowPosition + 1) % FFT_SIZE
            }
        }
        output.flip()
    }

    /**
     * 取一帧频谱
     * @returns 0..1 归一化的对数幅度，长度 FFT_BINS
     */
    fun getSpectrum(): FloatArray {
        if (windowPosition == 0 && window.all { it == 0f }) return spectrum
        // 按环形缓冲重新排序
        val samples = FloatArray(FFT_SIZE)
        for (index in 0 until FFT_SIZE) {
            samples[index] = window[(windowPosition + index) % FFT_SIZE]
        }
        // Hann 窗
        for (index in 0 until FFT_SIZE) {
            samples[index] *= (0.5 - 0.5 * cos(2.0 * PI * index / (FFT_SIZE - 1))).toFloat()
        }
        val real = samples.copyOf()
        val imag = FloatArray(FFT_SIZE)
        fft(real, imag)

        val binsPerBand = FFT_SIZE / 2 / FFT_BINS
        for (bin in 0 until FFT_BINS) {
            var sum = 0.0
            for (offset in 0 until binsPerBand) {
                val index = bin * binsPerBand + offset
                sum += sqrt(real[index] * real[index] + imag[index] * imag[index]).toDouble()
            }
            val magnitude = sum / binsPerBand
            val db = 20.0 * ln(magnitude.coerceAtLeast(1e-7)) / ln(10.0)
            spectrum[bin] = ((db + 70.0) / 70.0).coerceIn(0.0, 1.0).toFloat()
        }
        return spectrum
    }

    /** 原地基 2 FFT */
    private fun fft(real: FloatArray, imag: FloatArray) {
        val n = real.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            if (i < j) {
                val tr = real[i]; real[i] = real[j]; real[j] = tr
                val ti = imag[i]; imag[i] = imag[j]; imag[j] = ti
            }
        }
        var length = 2
        while (length <= n) {
            val angle = -2.0 * PI / length
            val wReal = cos(angle).toFloat()
            val wImag = sin(angle).toFloat()
            var start = 0
            while (start < n) {
                var curReal = 1f
                var curImag = 0f
                for (k in 0 until length / 2) {
                    val evenIndex = start + k
                    val oddIndex = evenIndex + length / 2
                    val oddReal = real[oddIndex] * curReal - imag[oddIndex] * curImag
                    val oddImag = real[oddIndex] * curImag + imag[oddIndex] * curReal
                    real[oddIndex] = real[evenIndex] - oddReal
                    imag[oddIndex] = imag[evenIndex] - oddImag
                    real[evenIndex] += oddReal
                    imag[evenIndex] += oddImag
                    val nextReal = curReal * wReal - curImag * wImag
                    curImag = curReal * wImag + curImag * wReal
                    curReal = nextReal
                }
                start += length
            }
            length = length shl 1
        }
    }

    /** 二阶 IIR（直接I型） */
    private class Biquad(private val coefficients: DoubleArray) {
        private var x1 = 0.0
        private var x2 = 0.0
        private var y1 = 0.0
        private var y2 = 0.0

        fun process(input: Float): Float {
            val x = input.toDouble()
            val y = coefficients[0] * x + coefficients[1] * x1 + coefficients[2] * x2 -
                coefficients[3] * y1 - coefficients[4] * y2
            x2 = x1; x1 = x
            y2 = y1; y1 = y
            return y.toFloat()
        }

        fun reset() {
            x1 = 0.0; x2 = 0.0; y1 = 0.0; y2 = 0.0
        }

        fun copyStateFrom(other: Biquad?) {
            if (other == null) return
            x1 = other.x1; x2 = other.x2; y1 = other.y1; y2 = other.y2
        }
    }

    companion object {
        const val BAND_COUNT = 10
        private const val FFT_SIZE = 1024
        /** 与渲染层 BottomSpectrum 约定一致：128 段 */
        private const val FFT_BINS = 128

        /** 峰值滤波系数（RBJ cookbook），返回 [b0,b1,b2,a1,a2]，已按 a0 归一 */
        private fun peakingCoefficients(
            frequency: Double,
            gainDb: Double,
            q: Double,
            sampleRate: Double,
        ): DoubleArray {
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * (frequency.coerceAtMost(sampleRate / 2.0 - 1)) / sampleRate
            val alpha = sin(w0) / (2.0 * q)
            val cosW0 = cos(w0)
            val b0 = 1 + alpha * a
            val b1 = -2 * cosW0
            val b2 = 1 - alpha * a
            val a0 = 1 + alpha / a
            val a1 = -2 * cosW0
            val a2 = 1 - alpha / a
            if (abs(gainDb) < 1e-6) return doubleArrayOf(1.0, 0.0, 0.0, 0.0, 0.0)
            return doubleArrayOf(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
        }
    }
}
