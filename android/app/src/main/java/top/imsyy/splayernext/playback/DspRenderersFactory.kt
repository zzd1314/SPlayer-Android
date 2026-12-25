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
 * APE / WMA 等平台不支持格式的兜底解码由 [Transcoder] 转码后交给 ExoPlayer；
 * 保留扩展解码器优先与解码器回退开关，便于将来接入扩展解码库。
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
