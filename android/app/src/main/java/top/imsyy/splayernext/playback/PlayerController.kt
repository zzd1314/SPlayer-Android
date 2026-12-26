package top.imsyy.splayernext.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import top.imsyy.splayernext.data.ConfigRepository
import top.imsyy.splayernext.net.Http
import top.imsyy.splayernext.util.ipcFail
import top.imsyy.splayernext.util.ipcOk
import top.imsyy.splayernext.util.nowMs
import java.io.File
import kotlin.math.pow

/**
 * 播放控制器
 *
 * 对应 native/audio-engine 的 JsPlayer 能力面：
 * 加载、播放、暂停、跳转、音量、淡入淡出、倍速、变调、均衡器、频谱。
 * 所有事件按 shared/types/player.ts 的 PlayerEvent 结构推送给渲染层。
 */
@UnstableApi
class PlayerController(
    private val context: Context,
    private val config: ConfigRepository,
) {

    /** 事件出口，由桥接层注入 */
    var eventSink: ((JSONObject) -> Unit)? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 音频处理链 */
    val dsp = DspAudioProcessor()

    private var exo: ExoPlayer? = null
    private var ticker: Job? = null
    private var fadeJob: Job? = null
    private var fftJob: Job? = null

    /** 播放代次，用于核对提前到达的曲尾事件 */
    private var generation = 0L

    /** 本次加载是否为自动播放 */
    private var autoPlayPending = false

    /** 当前曲目元数据（供通知栏与封面接口使用） */
    @Volatile
    private var currentMeta: JSONObject? = null

    @Volatile
    private var stateOverride: String? = null

    /** 变调同步：pitch 跟随 speed */
    private var pitchSync = false

    /** 当前变调半音 */
    private var pitchSemitones = 0.0

    /** 切音频设备时暂停 */
    private var pauseOnDeviceSwitch = false

    /** 当前系统媒体音量（0.0 ~ 1.0，跟随 AudioManager.STREAM_MUSIC） */
    private var volume = 1f

    /** 系统媒体音量变化监听（音量键 / 系统面板 / 其他应用） */
    private var systemVolumeReceiver: BroadcastReceiver? = null
    private var systemVolumeObserver: ContentObserver? = null

    /** 淡入淡出时长 */
    private var fadeDurationMs = 200L

    private val audioManager: AudioManager
        get() = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    init {
        volume = currentSystemVolume()
        registerSystemVolumeListener()
    }

    private fun streamMaxVolume(): Int {
        return runCatching {
            audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        }.getOrDefault(15)
    }

    /** 读取 Android 系统媒体流音量，并归一化到 0.0 ~ 1.0 */
    private fun currentSystemVolume(): Float {
        val max = streamMaxVolume()
        val index = runCatching {
            audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, max)
        }.getOrDefault(max)
        return (index.toFloat() / max.toFloat()).coerceIn(0f, 1f)
    }

    private fun registerSystemVolumeListener() {
        if (systemVolumeReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val streamType = intent?.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, -1) ?: -1
                if (streamType != AudioManager.STREAM_MUSIC) return
                handleSystemVolumeChanged()
            }
        }
        runCatching {
            val filter = IntentFilter(ACTION_VOLUME_CHANGED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter)
            }
            systemVolumeReceiver = receiver
        }
        val observer = object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean) {
                handleSystemVolumeChanged()
            }
        }
        runCatching {
            context.contentResolver.registerContentObserver(
                Settings.System.getUriFor("volume_music"),
                false,
                observer,
            )
            systemVolumeObserver = observer
        }
    }

    private fun unregisterSystemVolumeListener() {
        systemVolumeReceiver?.let { receiver ->
            runCatching { context.unregisterReceiver(receiver) }
        }
        systemVolumeReceiver = null
        systemVolumeObserver?.let { observer ->
            runCatching { context.contentResolver.unregisterContentObserver(observer) }
        }
        systemVolumeObserver = null
    }

    private fun handleSystemVolumeChanged() {
        val next = currentSystemVolume()
        if (kotlin.math.abs(next - volume) < 0.0001f) return
        volume = next
        emitStatus()
    }

    /** 播放器实例（必须在主线程创建） */
    private fun ensurePlayer(): ExoPlayer {
        exo?.let { return it }
        val http: OkHttpClient = Http.client
        val dataSourceFactory = DefaultDataSource.Factory(
            context,
            OkHttpDataSource.Factory(http)
                .setUserAgent("Mozilla/5.0 (Linux; Android 14) SPlayer-Next")
                .setDefaultRequestProperties(mapOf("Accept" to "*/*")),
        )
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)
        val player = ExoPlayer.Builder(context)
            .setRenderersFactory(DspRenderersFactory(context, dsp))
            .setMediaSourceFactory(mediaSourceFactory)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .build()
        // 音量统一交给系统媒体流控制，ExoPlayer 始终保持满增益（仅淡入淡出临时调整）
        player.volume = 1f
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_ENDED -> emitEnded()
                    Player.STATE_BUFFERING -> emitStatus()
                    Player.STATE_READY -> {
                        emitStatus()
                        startTicker()
                    }
                    Player.STATE_IDLE -> emitStatus()
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                emitStatus()
                if (isPlaying) startTicker() else stopTicker()
            }

            override fun onPlayerError(error: PlaybackException) {
                emitSourceError(error)
            }

            override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
                emitStatus()
            }
        })
        exo = player
        return player
    }

    /** 播放状态文本 */
    private fun stateOf(): String {
        stateOverride?.let { return it }
        val player = exo ?: return "idle"
        return when (player.playbackState) {
            Player.STATE_BUFFERING -> "loading"
            Player.STATE_READY -> if (player.isPlaying) "playing" else "paused"
            Player.STATE_ENDED -> "stopped"
            else -> "idle"
        }
    }

    /** 供 MediaSession 使用的播放器实例，调用方需保证在主线程 */
    fun attachPlayer(): ExoPlayer = ensurePlayer()

    /** 当前状态 JSON */
    fun statusJson(): JSONObject {
        val player = exo
        val duration = player?.duration?.takeIf { it > 0 && it != C.TIME_UNSET } ?: 0L
        val position = player?.currentPosition?.coerceAtLeast(0) ?: 0L
        return JSONObject().apply {
            put("state", stateOf())
            put("position", position)
            put("duration", duration)
            put("volume", currentSystemVolume().toDouble())
            put("speed", (player?.playbackParameters?.speed ?: 1f).toDouble())
            put("isFinished", player?.playbackState == Player.STATE_ENDED)
        }
    }

    /** 推送状态事件 */
    fun emitStatus(terminal: Boolean = false) {
        val player = exo
        NowPlayingHub.updateState(
            stateOf(),
            player?.currentPosition?.coerceAtLeast(0) ?: 0L,
            player?.isPlaying == true,
        )
        val event = JSONObject().apply {
            put("type", "status")
            put("data", statusJson())
            if (terminal) put("terminal", true)
        }
        eventSink?.invoke(event)
    }

    private fun emitPosition() {
        val player = exo ?: return
        val duration = player.duration.takeIf { it > 0 && it != C.TIME_UNSET } ?: 0L
        eventSink?.invoke(
            JSONObject().apply {
                put("type", "position")
                put("data", JSONObject().put("position", player.currentPosition).put("duration", duration))
            },
        )
    }

    private fun emitEnded() {
        stateOverride = "stopped"
        eventSink?.invoke(
            JSONObject().apply {
                put("type", "ended")
                put("generation", generation)
            },
        )
    }

    /** 源错误 → sourceError 事件 */
    private fun emitSourceError(error: PlaybackException) {
        val code = when (error.errorCode) {
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            -> "NETWORK"
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
            -> "DECODE"
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> "NOT_FOUND"
            else -> "UNKNOWN"
        }
        eventSink?.invoke(
            JSONObject().apply {
                put("type", "sourceError")
                put(
                    "data",
                    JSONObject().apply {
                        put("error", code)
                        put("message", error.message ?: "")
                    },
                )
            },
        )
    }

    /** 位置轮询：4Hz 位置 + 1Hz 状态 */
    private fun startTicker() {
        if (ticker?.isActive == true) return
        ticker = scope.launch {
            var counter = 0
            while (isActive) {
                if (exo?.isPlaying == true) {
                    emitPosition()
                    if (counter % 4 == 0) emitStatus()
                    counter++
                }
                delay(250)
            }
        }
    }

    private fun stopTicker() {
        ticker?.cancel()
        ticker = null
        emitStatus()
    }

    /** 频谱推送：20Hz 把 DSP 计算出的频谱发给渲染层（渲染层监听 player:event 的 fftData） */
    private fun emitFftData() {
        val spectrum = dsp.getSpectrum()
        val left = JSONArray()
        val right = JSONArray()
        for (value in spectrum) {
            val sample = value.toDouble()
            left.put(sample)
            right.put(sample)
        }
        eventSink?.invoke(
            JSONObject().apply {
                put("type", "fftData")
                put("data", JSONObject().put("ldata", left).put("rdata", right))
            },
        )
    }

    private fun startFftTicker() {
        if (fftJob?.isActive == true) return
        fftJob = scope.launch {
            while (isActive) {
                if (dsp.fftEnabled && exo?.isPlaying == true) emitFftData()
                delay(50)
            }
        }
    }

    private fun stopFftTicker() {
        fftJob?.cancel()
        fftJob = null
    }

    // ---------------------------------------------------------------------
    // 对外能力
    // ---------------------------------------------------------------------

    /** 加载音源 */
    suspend fun load(source: String, options: JSONObject): JSONObject = withContext(Dispatchers.Main) {
        try {
            val player = ensurePlayer()
            val meta = options.optJSONObject("meta")
            val autoPlay = if (options.has("autoPlay")) options.optBoolean("autoPlay", true) else true
            val startPosition = options.optLong("startPosition", 0L)
            autoPlayPending = autoPlay
            generation++
            currentMeta = meta
            NowPlayingHub.updateTrack(meta)

            val playable = Transcoder.resolve(context, source)
            val uri = resolveUri(playable, meta)
            val builder = MediaItem.Builder().setUri(uri)
            val title = meta?.optString("title").orEmpty()
            val artist = meta?.optJSONArray("artists")?.optJSONObject(0)?.optString("name").orEmpty()
            val album = meta?.optJSONObject("album")?.optString("name").orEmpty()
            // 系统控制中心 / 媒体通知 / 灵动岛都从 MediaSession 读取封面，优先用高清原图，
            // 列表缩略图（cover，通常 300px）放大后会在系统大卡片里明显发糊
            val artwork = meta?.optString("coverOriginal").orEmpty()
                .ifEmpty { meta?.optString("cover").orEmpty() }
            val metadata = MediaMetadata.Builder()
                .setTitle(title)
                .setArtist(artist)
                .setAlbumTitle(album)
            if (artwork.startsWith("http")) metadata.setArtworkUri(Uri.parse(artwork))
            builder.setMediaMetadata(metadata.build())
            meta?.optString("id")?.takeIf { it.isNotEmpty() }?.let { builder.setMediaId(it) }

            // CUE 分轨：用裁剪区间表达
            val cueStart = meta?.optLong("cueStartMs", 0L) ?: 0L
            val cueEnd = meta?.optLong("cueEndMs", 0L) ?: 0L
            if (cueEnd > cueStart && cueStart > 0) {
                val cueUri = meta?.optString("cueAudioPath").orEmpty().ifEmpty { source }
                builder.setUri(resolveUri(Transcoder.resolve(context, cueUri), meta))
                builder.setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(cueStart)
                        .setEndPositionMs(cueEnd)
                        .build(),
                )
            }

            stateOverride = "loading"
            player.setMediaItem(builder.build(), startPosition.coerceAtLeast(0))
            player.prepare()
            player.playWhenReady = autoPlay
            if (autoPlay) fadeIn()
            stateOverride = null

            val duration = meta?.optLong("duration", 0L) ?: 0L
            val quality = buildQuality(meta)
            val data = JSONObject().apply {
                put("generation", generation)
                put(
                    "detail",
                    JSONObject().apply {
                        put("quality", quality)
                        put("externalLyrics", JSONArray())
                    },
                )
                put(
                    "mediaInfo",
                    JSONObject().apply {
                        if (title.isNotEmpty()) put("title", title)
                        meta?.optJSONArray("artists")?.let { put("artists", it) }
                        meta?.optJSONObject("album")?.let { put("album", it) }
                        put("duration", duration)
                        if (artwork.isNotEmpty()) put("cover", artwork)
                        put("quality", quality)
                    },
                )
                put(
                    "playback",
                    JSONObject().apply {
                        put("position", startPosition.coerceAtLeast(0))
                        put("state", if (autoPlay) "playing" else "paused")
                        put("speed", player.playbackParameters.speed.toDouble())
                        put("timestamp", nowMs())
                    },
                )
            }
            emitStatus()
            ipcOk(data)
        } catch (error: Exception) {
            stateOverride = null
            ipcFail("UNKNOWN").put("message", error.message ?: "")
        }
    }

    /** 预加载：Android 上直接复用 load 的缓冲能力，返回预载令牌 */
    suspend fun prepareNext(source: String, options: JSONObject): JSONObject =
        withContext(Dispatchers.Main) {
            ipcOk(JSONObject().put("preparedId", "android-${System.nanoTime()}"))
        }

    suspend fun cancelPrepared(id: String): JSONObject = ipcOk()

    suspend fun play(): JSONObject = withContext(Dispatchers.Main) {
        val player = ensurePlayer()
        if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
        player.play()
        fadeIn()
        emitStatus()
        ipcOk()
    }

    suspend fun pause(): JSONObject = withContext(Dispatchers.Main) {
        val player = ensurePlayer()
        fadeOutThenPause()
        ipcOk()
    }

    suspend fun stop(): JSONObject = withContext(Dispatchers.Main) {
        val player = ensurePlayer()
        player.stop()
        player.clearMediaItems()
        stateOverride = null
        currentMeta = null
        emitStatus()
        ipcOk()
    }

    suspend fun seek(positionMs: Long): JSONObject = withContext(Dispatchers.Main) {
        val player = ensurePlayer()
        player.seekTo(positionMs.coerceAtLeast(0))
        emitStatus()
        emitPosition()
        ipcOk()
    }

    suspend fun setVolume(value: Float): JSONObject = withContext(Dispatchers.Main) {
        val max = streamMaxVolume()
        val target = kotlin.math.round(value.coerceIn(0f, 1f) * max).toInt().coerceIn(0, max)
        runCatching {
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        }
        val applied = currentSystemVolume()
        volume = applied
        config.set("player.volume", applied.toDouble())
        emitStatus()
        ipcOk(applied.toDouble())
    }

    suspend fun getVolume(): JSONObject = ipcOk(currentSystemVolume().toDouble())

    fun setFadeDuration(ms: Long): JSONObject {
        fadeDurationMs = ms.coerceIn(0, 5000)
        config.set("player.fadeDuration", fadeDurationMs.toInt())
        return ipcOk()
    }

    fun getFadeDuration(): JSONObject = ipcOk(fadeDurationMs)

    suspend fun setSpeed(speed: Float): JSONObject = withContext(Dispatchers.Main) {
        val player = ensurePlayer()
        val pitch = when {
            pitchSync -> speed
            pitchSemitones != 0.0 -> 2.0.pow(pitchSemitones / 12.0).toFloat()
            else -> 1f
        }
        player.playbackParameters = PlaybackParameters(speed.coerceIn(0.25f, 4f), pitch)
        ipcOk()
    }

    suspend fun setPitch(semitones: Double): JSONObject = withContext(Dispatchers.Main) {
        val player = ensurePlayer()
        pitchSemitones = semitones.coerceIn(-12.0, 12.0)
        val speed = player.playbackParameters.speed
        val pitch = if (pitchSync) speed else 2.0.pow(pitchSemitones / 12.0).toFloat()
        player.playbackParameters = PlaybackParameters(speed, pitch)
        ipcOk()
    }

    fun setPitchSync(sync: Boolean): JSONObject {
        pitchSync = sync
        return ipcOk()
    }

    fun setEqualizerEnabled(enabled: Boolean): JSONObject {
        dsp.equalizerEnabled = enabled
        config.set("player.equalizer.enabled", enabled)
        return ipcOk()
    }

    fun setEqualizerBands(bands: List<Double>): JSONObject {
        dsp.setBands(bands.toDoubleArray())
        return ipcOk()
    }

    fun setPreampGain(db: Double): JSONObject {
        dsp.setPreamp(db)
        return ipcOk()
    }

    fun setFftEnabled(enabled: Boolean): JSONObject {
        dsp.fftEnabled = enabled
        if (enabled) startFftTicker() else stopFftTicker()
        return ipcOk()
    }

    fun setNormalizationEnabled(enabled: Boolean): JSONObject {
        // Android 侧通过 ReplayGain 标签估算，这里仅记录开关
        config.set("player.loudnessNormalization", enabled)
        return ipcOk()
    }

    fun getFftData(): JSONObject {
        val spectrum = dsp.getSpectrum()
        val left = JSONArray()
        val right = JSONArray()
        spectrum.forEach {
            left.put(it.toDouble())
            right.put(it.toDouble())
        }
        return ipcOk(JSONObject().put("ldata", left).put("rdata", right))
    }

    fun getStreamInfo(): JSONObject = ipcOk(
        JSONObject().apply {
            put("deviceName", "Android 音频输出")
            put("isExclusive", false)
            put("outputSampleRate", audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 48000)
            put("outputChannels", 2)
            put("outputBits", 16)
            put("sourceSampleRate", (currentMeta?.optJSONObject("quality")?.optInt("sampleRate") ?: 0))
            put("sourceBits", (currentMeta?.optJSONObject("quality")?.optInt("bitsPerSample") ?: 0))
            put("isResampling", true)
            put("isEqualizerActive", dsp.equalizerEnabled)
            put("isTempoActive", (exo?.playbackParameters?.speed ?: 1f) != 1f)
            put("speed", (exo?.playbackParameters?.speed ?: 1f).toDouble())
            put("isNormalizationActive", config.bool("player.loudnessNormalization"))
            put("isLimiterActive", false)
        },
    )

    fun getOutputDevices(): JSONObject {
        val array = JSONArray()
        array.put(JSONObject().put("id", "default").put("name", "系统默认输出").put("isDefault", true))
        runCatching {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).forEach { device ->
                val name = device.productName?.toString()?.takeIf { it.isNotBlank() } ?: "音频设备"
                array.put(
                    JSONObject()
                        .put("id", "android-${device.id}")
                        .put("name", name)
                        .put("isDefault", false),
                )
            }
        }
        return ipcOk(array)
    }

    fun getDefaultDeviceName(): JSONObject = ipcOk("系统默认输出")

    fun getSelectedDeviceName(): JSONObject = ipcOk("系统默认输出")

    fun setOutputDevice(deviceId: String?): JSONObject {
        // Android 由系统统一路由，保留接口语义
        config.set("player.outputDevice", deviceId)
        return ipcOk()
    }

    fun getCoverRaw(): JSONObject {
        val cover = currentMeta?.optString("cover").orEmpty()
        if (cover.isEmpty()) return ipcOk(null)
        return ipcOk(cover)
    }

    fun readLyricFile(path: String): JSONObject {
        return runCatching {
            val text = when {
                path.startsWith("content://") ->
                    context.contentResolver.openInputStream(Uri.parse(path))?.bufferedReader()?.use { it.readText() }
                else -> File(path).takeIf { it.exists() }?.readText()
            } ?: return ipcOk(null)
            ipcOk(text)
        }.getOrElse { ipcFail("UNKNOWN") }
    }

    /** 媒体按键/通知栏请求的下发 */
    fun dispatch(type: String) {
        eventSink?.invoke(JSONObject().put("type", type))
    }

    /** 用于通知栏展示的当前曲目 */
    fun currentTrack(): JSONObject? = currentMeta

    /** 停止并释放 */
    fun release() {
        stopTicker()
        unregisterSystemVolumeListener()
        exo?.release()
        exo = null
    }

    // ---------------------------------------------------------------------
    // 内部
    // ---------------------------------------------------------------------

    /** 把 path / content / http 统一成可播放 URI */
    private fun resolveUri(source: String, meta: JSONObject?): Uri {
        if (source.startsWith("http") || source.startsWith("content://") || source.startsWith("file://")) {
            return Uri.parse(source)
        }
        val file = File(source)
        if (file.exists() && file.canRead()) return Uri.fromFile(file)
        // 通过曲库记录的 mediaUri 兜底
        val mediaUri = meta?.optString("mediaId").orEmpty()
        if (mediaUri.startsWith("content://")) return Uri.parse(mediaUri)
        // 最后按 MediaStore 路径反查
        val collection = android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val cursor = context.contentResolver.query(
            collection,
            arrayOf(android.provider.MediaStore.Audio.Media._ID),
            "${android.provider.MediaStore.Audio.Media.DATA} = ?",
            arrayOf(source),
            null,
        )
        cursor?.use {
            if (it.moveToFirst()) {
                val id = it.getLong(0)
                return android.content.ContentUris.withAppendedId(collection, id)
            }
        }
        return Uri.fromFile(file)
    }

    private fun buildQuality(meta: JSONObject?): JSONObject {
        val quality = meta?.optJSONObject("quality") ?: JSONObject()
        return JSONObject().apply {
            quality.optString("codec").takeIf { it.isNotEmpty() }?.let { put("codec", it) }
            quality.optInt("sampleRate", 0).takeIf { it > 0 }?.let { put("sampleRate", it) }
            quality.optInt("bitRate", 0).takeIf { it > 0 }?.let { put("bitRate", it) }
            quality.optInt("channels", 0).takeIf { it > 0 }?.let { put("channels", it) }
            quality.optInt("bitsPerSample", 0).takeIf { it > 0 }?.let { put("bitsPerSample", it) }
        }
    }

    /** 淡入 */
    private fun fadeIn() {
        val player = exo ?: return
        fadeJob?.cancel()
        val duration = if (config.bool("player.fadeEnabled", true)) fadeDurationMs else 0
        if (duration <= 0) {
            player.volume = 1f
            return
        }
        fadeJob = scope.launch {
            val steps = 20
            player.volume = 0f
            repeat(steps) { index ->
                player.volume = (index + 1).toFloat() / steps
                delay(duration / steps)
            }
            player.volume = 1f
        }
    }

    /** 淡出后暂停 */
    private fun fadeOutThenPause() {
        val player = exo ?: return
        fadeJob?.cancel()
        val duration = if (config.bool("player.fadeEnabled", true)) fadeDurationMs else 0
        if (duration <= 0) {
            player.pause()
            player.volume = 1f
            return
        }
        fadeJob = scope.launch {
            val steps = 20
            val start = player.volume
            repeat(steps) { index ->
                player.volume = start * (steps - index - 1) / steps
                delay(duration / steps)
            }
            player.pause()
            player.volume = 1f
        }
    }

    private companion object {
        const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
    }
}

