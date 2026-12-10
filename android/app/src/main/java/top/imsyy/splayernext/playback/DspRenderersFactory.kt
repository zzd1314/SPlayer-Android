package top.imsyy.splayernext.playback

import android.content.Context
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink

/**
 * 渲染器工厂
 *
 * 把 [DspAudioProcessor] 挂到 AudioSink 上，实现均衡器与频谱。
 * 同时优先使用扩展解码器（如随包集成的 FFmpeg 扩展），
 * 以覆盖 APE / WMA / ALAC 等平台原生不支持的格式。
 */
@UnstableApi
class DspRenderersFactory(
    context: Context,
    private val processor: DspAudioProcessor,
) : DefaultRenderersFactory(context) {

    init {
        setExtensionRendererMode(EXTENSION_RENDERER_MODE_PREFER)
        setEnableDecoderFallback(true)
    }

    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink = DefaultAudioSink.Builder(context)
        .setEnableFloatOutput(false)
        .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
        .setAudioProcessors(arrayOf<AudioProcessor>(processor))
        .build()
}
