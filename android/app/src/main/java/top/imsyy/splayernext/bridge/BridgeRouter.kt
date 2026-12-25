package top.imsyy.splayernext.bridge

import android.content.Intent
import android.net.Uri
import android.webkit.WebView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import top.imsyy.splayernext.MainActivity
import top.imsyy.splayernext.SPlayerApp
import top.imsyy.splayernext.data.AppContainer
import top.imsyy.splayernext.playback.NowPlayingHub
import top.imsyy.splayernext.playback.PlaybackService
import top.imsyy.splayernext.util.Log
import top.imsyy.splayernext.util.ipcFail
import top.imsyy.splayernext.util.ipcOk
import top.imsyy.splayernext.util.nativeFail
import top.imsyy.splayernext.util.nativeOk
import java.io.File
import java.util.Base64

/** 需要用户选择文件的通道 */
enum class PickKind { SCAN_DIR, DOWNLOAD_DIR, LYRIC_DIR, CACHE_DIR, IMAGE, AUDIO_FILES, CLOUD_FILES, CONFIG_FILE, PLUGIN_FILE, SAVE_FILE }

/**
 * 通道分发
 *
 * 通道名与 electron/main/ipc 下的模块完全一致，一个 channel 对应一个原生能力。
 * 返回值统一包成 { ok, data }，其中 player / library 等通道的 data
 * 再按 Electron 的 IpcResponse 约定包装，渲染层无需感知差异。
 */
class BridgeRouter(
    private val activity: MainActivity,
    private val container: AppContainer,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var webView: WebView? = null

    /** 插件仓库 */
    private val plugins get() = container.plugins

    /** 听歌识曲：本地曲库指纹匹配 */
    private val recognition by lazy {
        top.imsyy.splayernext.service.RecognitionService(
            activity.applicationContext,
            container.database,
        ) { event -> emit("recognition:event", event.toString()) }
    }

    /** 待写入的导出数据 */
    private val pendingSave = HashMap<String, ByteArray>()

    /** 待处理的外部文件 */
    private val externalFiles = mutableListOf<String>()

    /** 绑定 WebView 并接上事件出口 */
    fun attach(view: WebView) {
        webView = view
        container.player.eventSink = { event ->
            emit("player:event", event.toString())
            runCatching { observeLastfm() }
        }
        container.library.onProgress = { progress -> emit("library:scanProgress", progress.toString()) }
        container.downloads.onEvent = { channel, payload -> emit(channel, payload.toString()) }
        container.streaming.onEvent = { channel, payload -> emit(channel, payload.toString()) }
        container.updates.onEvent = { event -> emit("update:event", event.toString()) }
    }

    // ---------------------------------------------------------------------
    // Last.fm 自动上报
    // ---------------------------------------------------------------------

    private var lastfmTrackId: String? = null
    private var lastfmScrobbled = false
    private var lastfmListenedMs = 0L
    private var lastfmTick = 0L

    /** 用户取消授权 */
    @Volatile private var lastfmCancel = false

    /** 切歌时发 now playing，听够一半或 4 分钟记账 */
    private fun observeLastfm() {
        if (!container.lastfm.isConfigured()) return
        if (container.config.string("lastfm.sessionKey").orEmpty().isBlank()) return
        val track = container.player.currentTrack() ?: return
        val status = container.player.statusJson()
        val id = track.optString("id").ifBlank { track.optString("title") }
        val title = track.optString("title")
        val artist = runCatching {
            val array = track.optJSONArray("artists") ?: JSONArray()
            (0 until array.length()).mapNotNull {
                array.optJSONObject(it)?.optString("name")?.ifBlank { null }
            }.joinToString(", ")
        }.getOrDefault("")
        val album = track.optJSONObject("album")?.optString("name")?.ifBlank { null }
        val duration = status.optLong("duration", track.optLong("duration", 0))

        val now = System.currentTimeMillis()
        if (id != lastfmTrackId) {
            lastfmTrackId = id
            lastfmScrobbled = false
            lastfmListenedMs = 0L
            lastfmTick = now
            if (title.isNotBlank() && artist.isNotBlank()) {
                scope.launch {
                    runCatching { container.lastfm.nowPlaying(artist, title, album, duration / 1000) }
                }
            }
            return
        }

        if (status.optString("state") == "playing") {
            lastfmListenedMs += (now - lastfmTick).coerceIn(0, 5_000)
        }
        lastfmTick = now

        val threshold = minOf(maxOf(duration / 2, 30_000L), 240_000L)
        if (!lastfmScrobbled && duration > 30_000 && lastfmListenedMs >= threshold) {
            lastfmScrobbled = true
            if (title.isNotBlank() && artist.isNotBlank()) {
                scope.launch {
                    runCatching {
                        container.lastfm.scrobble(
                            artist,
                            title,
                            album,
                            System.currentTimeMillis() / 1000,
                            duration / 1000,
                        )
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------------
    // 请求入口
    // ---------------------------------------------------------------------

    /** 处理一次 JS 调用 */
    fun handle(requestId: String, channel: String, payload: String) {
        val args = runCatching { JSONArray(payload.ifBlank { "[]" }) }.getOrElse { JSONArray() }
        val target = MainActivity.current

        // 需要 SAF 的通道：先挂起，等用户选择完成再回填
        when (channel) {
            "library:addScanDir", "download:pickDir", "lyrics:pickLyricRepoDir", "cache:pickDir" -> {
                if (target == null) resolve(requestId, nativeFail("没有可用的界面"))
                else target.requestPick(requestId, pickKindOf(channel), null)
                return
            }
            "theme:pickBackgroundImage" -> {
                if (target == null) resolve(requestId, nativeFail("没有可用的界面"))
                else target.requestPick(requestId, PickKind.IMAGE, "background")
                return
            }
            "library:pickCoverImage" -> {
                if (target == null) resolve(requestId, nativeFail("没有可用的界面"))
                else target.requestPick(requestId, PickKind.IMAGE, "cover")
                return
            }
            "plugin:pickAndInstall" -> {
                if (target == null) resolve(requestId, nativeFail("没有可用的界面"))
                else target.requestPick(requestId, PickKind.PLUGIN_FILE, null)
                return
            }
            "cloud:pickSongs" -> {
                if (target == null) resolve(requestId, nativeFail("没有可用的界面"))
                else target.requestPick(requestId, PickKind.CLOUD_FILES, null)
                return
            }
            "config:importFromFile" -> {
                if (target == null) resolve(requestId, nativeFail("没有可用的界面"))
                else target.requestPick(requestId, PickKind.CONFIG_FILE, null)
                return
            }
            "system:saveFile" -> {
                val bytes = runCatching { Base64.getDecoder().decode(args.optString(0)) }
                    .getOrDefault(ByteArray(0))
                pendingSave[requestId] = bytes
                if (target == null) resolve(requestId, nativeFail("没有可用的界面"))
                else target.requestPick(requestId, PickKind.SAVE_FILE, args.optString(1, "splayer.txt"))
                return
            }
            "apis:openLoginWeb" -> {
                if (target == null) resolve(requestId, nativeFail("没有可用的界面"))
                else target.requestLoginWeb(requestId)
                return
            }
        }

        scope.launch {
            val result = try {
                nativeOk(dispatch(channel, args))
            } catch (error: Exception) {
                Log.e("bridge", "通道执行失败 $channel", error)
                nativeFail(error.message ?: error.javaClass.simpleName)
            }
            withContext(Dispatchers.Main) { resolve(requestId, result) }
        }
    }

    /** 回填结果 */
    fun resolve(requestId: String, result: JSONObject) {
        val view = webView ?: return
        val script = "window.__splayerNativeResolve(${JSONObject.quote(requestId)},${
            JSONObject.quote(result.toString())
        })"
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            view.evaluateJavascript(script, null)
        } else {
            view.post { view.evaluateJavascript(script, null) }
        }
    }

    /** 推送事件 */
    private fun automixStatus(): JSONObject {
        // 安卓端内置 DSP 混音引擎（节拍/能量分析 + 交叉淡入淡出），
        // 不需要像桌面端那样下载 onnxruntime 与 beat/demucs 模型。
        val models = JSONArray()
        listOf("beat", "runtime").forEach { id ->
            models.put(
                JSONObject()
                    .put("id", id)
                    .put("state", "ready")
                    .put("received", 1L)
                    .put("total", 1L),
            )
        }
        return JSONObject()
            .put("state", "ready")
            .put("engine", "builtin-dsp")
            .put("models", models)
    }

    /** AI 模型公开状态（不返回密钥） */
    private fun aiState(): JSONObject {
        val stored = container.config.array("ai.models") ?: JSONArray()
        val models = JSONArray()
        for (index in 0 until stored.length()) {
            val item = stored.optJSONObject(index) ?: continue
            models.put(
                JSONObject()
                    .put("id", item.optString("id"))
                    .put("name", item.optString("name"))
                    .put("protocol", item.optString("protocol", "openai-compatible"))
                    .put("baseUrl", item.optString("baseUrl"))
                    .put("model", item.optString("model"))
                    .put("hasApiKey", item.optString("apiKey").isNotBlank()),
            )
        }
        return JSONObject()
            .put("models", models)
            .put("activeModelId", container.config.string("ai.activeModel") ?: JSONObject.NULL)
    }

    /** 新增或更新 AI 模型，密钥留空时保留旧值 */
    private fun saveAiModel(input: JSONObject): JSONObject {
        val stored = container.config.array("ai.models") ?: JSONArray()
        val id = input.optString("id").ifBlank { java.util.UUID.randomUUID().toString() }
        val next = JSONArray()
        var replaced = false
        for (index in 0 until stored.length()) {
            val item = stored.optJSONObject(index) ?: continue
            if (item.optString("id") == id) {
                val apiKey = input.optString("apiKey").ifBlank { item.optString("apiKey") }
                next.put(
                    item.put("name", input.optString("name"))
                        .put("protocol", input.optString("protocol", "openai-compatible"))
                        .put("baseUrl", input.optString("baseUrl"))
                        .put("model", input.optString("model"))
                        .put("apiKey", apiKey),
                )
                replaced = true
            } else {
                next.put(item)
            }
        }
        if (!replaced) {
            next.put(
                JSONObject()
                    .put("id", id)
                    .put("name", input.optString("name"))
                    .put("protocol", input.optString("protocol", "openai-compatible"))
                    .put("baseUrl", input.optString("baseUrl"))
                    .put("model", input.optString("model"))
                    .put("apiKey", input.optString("apiKey")),
            )
        }
        container.config.set("ai.models", next)
        if (container.config.string("ai.activeModel").isNullOrBlank()) {
            container.config.set("ai.activeModel", id)
        }
        return aiState()
    }

    /** 删除 AI 模型并清理失效的当前项 */
    private fun removeAiModel(id: String): JSONObject {
        val stored = container.config.array("ai.models") ?: JSONArray()
        val next = JSONArray()
        for (index in 0 until stored.length()) {
            val item = stored.optJSONObject(index) ?: continue
            if (item.optString("id") != id) next.put(item)
        }
        container.config.set("ai.models", next)
        if (container.config.string("ai.activeModel") == id) {
            container.config.set("ai.activeModel", null)
        }
        return aiState()
    }

    fun emit(channel: String, json: String) {
        val view = webView ?: return
        val script = "window.__splayerNativeEmit(${JSONObject.quote(channel)},${JSONObject.quote(json)})"
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            view.evaluateJavascript(script, null)
        } else {
            view.post { view.evaluateJavascript(script, null) }
        }
    }

    /** 外部打开的文件 */
    fun pushExternalFile(uri: String) {
        externalFiles.add(uri)
        emit("system:open-files", JSONArray(listOf(uri)).toString())
    }

    // ---------------------------------------------------------------------
    // 主分发
    // ---------------------------------------------------------------------

    private suspend fun dispatch(channel: String, args: JSONArray): Any? {
        val config = container.config
        val player = container.player
        val library = container.library
        val stats = container.stats
        val playlists = container.playlists
        val downloads = container.downloads
        val streaming = container.streaming
        val lyrics = container.lyrics

        return when (channel) {
            // ---------------- 配置 ----------------
            "config:get" -> config.get(args.optString(0))
            "config:set" -> {
                val path = args.optString(0)
                val result = config.set(path, args.opt(1))
                if (path.startsWith("desktopLyric.")) {
                    withContext(Dispatchers.Main) { activity.refreshDesktopLyricStyle() }
                }
                result
            }
            "config:getAll" -> config.getAll()
            "config:reset" -> config.reset()
            "config:replaceAll" -> config.replaceAll(args.optJSONObject(0) ?: JSONObject())
            "config:exportToFile" -> ipcOk()
            "config:importFromFile" -> null

            // ---------------- 播放 ----------------
            "player:load" -> {
                PlaybackService.ensureStarted(activity)
                player.load(args.optString(0), args.optJSONObject(1) ?: JSONObject())
            }
            "player:prepareNext" -> player.prepareNext(args.optString(0), args.optJSONObject(1) ?: JSONObject())
            "player:transitionPrepared" -> {
                val source = args.optString(1)
                val options = args.optJSONObject(4) ?: JSONObject()
                player.load(source, options)
            }
            "player:cancelPrepared" -> player.cancelPrepared(args.optString(0))
            "player:play" -> {
                PlaybackService.ensureStarted(activity)
                player.play()
            }
            "player:pause" -> player.pause()
            "player:stop" -> player.stop()
            "player:seek" -> player.seek((args.optDouble(0, 0.0)).toLong())
            "player:setVolume" -> player.setVolume(args.optDouble(0, 1.0).toFloat())
            "player:getVolume" -> player.getVolume()
            "player:setFadeDuration" -> player.setFadeDuration(args.optLong(0, 200))
            "player:getFadeDuration" -> player.getFadeDuration()
            "player:getStatus" -> withContext(Dispatchers.Main) { ipcOk(player.statusJson()) }
            "player:getStreamInfo" -> player.getStreamInfo()
            "player:getFftData" -> player.getFftData()
            "player:setFftEnabled" -> player.setFftEnabled(args.optBoolean(0, false))
            "player:setNormalizationEnabled" -> player.setNormalizationEnabled(args.optBoolean(0, false))
            "player:setEqualizerEnabled" -> player.setEqualizerEnabled(args.optBoolean(0, false))
            "player:setEqualizerBands" -> {
                val array = args.optJSONArray(0) ?: JSONArray()
                player.setEqualizerBands((0 until array.length()).map { array.optDouble(it, 0.0) })
            }
            "player:setPreampGain" -> player.setPreampGain(args.optDouble(0, 0.0))
            "player:setSpeed" -> player.setSpeed(args.optDouble(0, 1.0).toFloat())
            "player:setPitch" -> player.setPitch(args.optDouble(0, 0.0))
            "player:setPitchSync" -> player.setPitchSync(args.optBoolean(0, false))
            "player:setPauseOnDeviceSwitch" -> ipcOk()
            "player:reinit" -> withContext(Dispatchers.Main) { ipcOk(player.statusJson()) }
            "player:getOutputDevices" -> player.getOutputDevices()
            "player:getDefaultDeviceName" -> player.getDefaultDeviceName()
            "player:setOutputDevice" -> player.setOutputDevice(args.optString(0))
            "player:getSelectedDeviceName" -> player.getSelectedDeviceName()
            "player:getCoverRaw" -> player.getCoverRaw()
            "player:readLyricFile" -> player.readLyricFile(args.optString(0))
            "player:syncPlayMode", "player:syncQueueIndex", "player:syncLikeState",
            "player:respondQueue", "player:respondSeek",
            -> null
            "player:dispatch" -> {
                player.dispatch(args.optString(0))
                null
            }

            // ---------------- 本地曲库 ----------------
            "library:scan" -> {
                PlaybackService.start(activity)
                library.scan(args.optBoolean(0, false))
            }
            "library:cancelScan" -> library.cancelScan()
            "library:getTracks" -> library.getTracks()
            "library:getAlbums" -> library.getAlbums()
            "library:getArtists" -> library.getArtists()
            "library:getAlbumTracks" -> library.getAlbumTracks(args.optString(0))
            "library:getArtistTracks" -> library.getArtistTracks(args.optString(0))
            "library:getTracksByIds" -> {
                val array = args.optJSONArray(0) ?: JSONArray()
                library.getTracksByIds((0 until array.length()).map { array.optString(it) })
            }
            "library:searchTracks" -> library.searchTracks(args.optString(0))
            "library:quickSearch" -> library.quickSearch(args.optString(0))
            "library:getTrackCount" -> library.getTrackCount()
            "library:getRandomTrack" -> library.getRandomTrack()
            "library:getRandomTracks" -> library.getRandomTracks(args.optInt(0, 20))
            "library:isScanning" -> ipcOk(library.isScanning())
            "library:removeScanDir" -> library.removeScanDir(args.optString(0))
            "library:getScanDirs" -> library.getScanDirs()
            "library:deleteTracks" -> {
                val array = args.optJSONArray(0) ?: JSONArray()
                library.deleteTracks((0 until array.length()).map { array.optString(it) })
            }
            "library:readTags" -> library.readTags(args.optString(0))
            "library:writeTags" -> library.writeTags(args.optJSONArray(0) ?: JSONArray())
            "library:fetchArtistAvatar" -> ipcOk(null)
            "library:prefetchArtistAvatars" -> ipcOk(JSONObject())

            // ---------------- 歌单 ----------------
            "playlist:list" -> playlists.list()
            "playlist:get" -> playlists.get(args.optString(0))
            "playlist:create" -> playlists.create(args.optJSONObject(0) ?: JSONObject())
            "playlist:update" -> playlists.update(
                args.optString(0),
                args.optJSONObject(1) ?: JSONObject(),
            )
            "playlist:remove" -> playlists.remove(args.optString(0))
            "playlist:addTracks" -> playlists.addTracks(args.optString(0), stringList(args.optJSONArray(1)))
            "playlist:removeTracks" -> playlists.removeTracks(args.optString(0), stringList(args.optJSONArray(1)))
            "playlist:importLegacy" -> playlists.importLegacy(args.optJSONArray(0) ?: JSONArray())
            "playlist:clear" -> playlists.clear()

            // ---------------- 统计 ----------------
            "stats:recordPlay" -> {
                stats.recordPlay(args.optJSONObject(0) ?: JSONObject())
                null
            }
            "stats:recordFavorite" -> {
                stats.recordFavorite(args.optJSONObject(0) ?: JSONObject())
                null
            }
            "stats:getStatsSummary" -> stats.summary()
            "stats:getTopTracks" -> stats.topTracks(args.optInt(0, 20))
            "stats:getRecentTracks" -> stats.recentTracks(args.optInt(0, 20))
            "stats:getLibraryStats" -> stats.libraryStats()
            "stats:getPlayHistoryDaily" -> stats.daily(args.optInt(0, 30))
            "stats:getPlayHistoryHourly" -> stats.hourly()
            "stats:getTopAlbums" -> stats.topAlbums(args.optInt(0, 20))
            "stats:getTopArtists" -> stats.topArtists(args.optInt(0, 20))

            // ---------------- 下载 ----------------
            "download:start" -> downloads.start(args.optJSONObject(0) ?: JSONObject())
            "download:startMany" -> downloads.startMany(args.optJSONArray(0) ?: JSONArray())
            "download:cancel" -> downloads.cancel(args.optString(0))
            "download:retry" -> downloads.retry(args.optJSONObject(0) ?: JSONObject())
            "download:resolution", "download:submitResolution" -> {
                downloads.submitResolution(
                    args.optString(0),
                    args.optJSONObject(1) ?: JSONObject(),
                )
                null
            }
            "download:resolveFailed", "download:failResolution" -> downloads.failResolution(args.optString(0))
            "download:remove" -> downloads.remove(args.optString(0))
            "download:clearFinished" -> downloads.clearFinished()
            "download:list" -> downloads.list()
            "download:lookup" -> downloads.lookup(args.optJSONObject(0) ?: JSONObject())
            "download:getDir" -> downloads.getDir()
            "download:resetDir" -> downloads.resetDir()

            // ---------------- 缓存 ----------------
            "cache:getStats" -> container.cacheStats()
            "cache:clear" -> container.clearCache(args.optString(0))
            "cache:clearAllByKind" -> container.clearCache(args.optString(0))
            "cache:getDir" -> File(activity.filesDir, "cache").absolutePath
            "cache:resetDir" -> {
                container.config.set("cache.dir", "")
                File(activity.filesDir, "cache").absolutePath
            }
            "cache:song:lookup" -> container.songCacheLookup(args.optString(0))
            "cache:song:fetch" -> container.songCacheFetch(
                args.optString(0),
                args.optString(1),
                args.optString(2),
            )
            "cache:song:cancel" -> null

            // ---------------- 流媒体 ----------------
            "streaming:loadServers" -> streaming.loadServers()
            "streaming:addServer" -> streaming.addServer(args.optJSONObject(0) ?: JSONObject())
            "streaming:updateServer" -> streaming.updateServer(args.optString(0), args.optJSONObject(1) ?: JSONObject())
            "streaming:removeServer" -> streaming.removeServer(args.optString(0))
            "streaming:setActiveServer" -> streaming.setActiveServer(args.optString(0).ifEmpty { null })
            "streaming:testConnection" -> streaming.testConnection(
                args.optJSONObject(0) ?: JSONObject(),
                args.optString(1).ifEmpty { null },
            )
            "streaming:connect" -> streaming.connect(args.optString(0))
            "streaming:disconnect" -> streaming.disconnect(args.optString(0))
            "streaming:getSnapshot" -> streaming.getSnapshot(args.optString(0))
            "streaming:sync" -> streaming.sync(args.optString(0), args.optBoolean(1, false))
            "streaming:search" -> streaming.search(args.optString(0), args.optString(1))
            "streaming:getAlbumSongs" -> streaming.getAlbumSongs(args.optString(0), args.optString(1))
            "streaming:getPlaylistSongs" -> streaming.getPlaylistSongs(args.optString(0), args.optString(1))
            "streaming:getArtistAlbums" -> streaming.getArtistAlbums(args.optString(0), args.optString(1))
            "streaming:getArtistSongs" -> streaming.getArtistSongs(args.optString(0), args.optString(1))
            "streaming:getLyrics" -> streaming.getLyrics(
                args.optString(0),
                args.optString(1),
                args.optJSONObject(2),
            )
            "streaming:getFavorite" -> streaming.getFavorite(args.optString(0), args.optString(1))
            "streaming:setFavorite" -> streaming.setFavorite(
                args.optString(0),
                args.optString(1),
                args.optBoolean(2, false),
            )

            // ---------------- 歌词 ----------------
            "lyrics:matchById" -> lyrics.matchById(
                args.optString(0),
                args.optString(1),
                args.optJSONObject(2),
                args.optBoolean(3, false),
            )
            "lyrics:matchByQuery" -> lyrics.matchByQuery(args.optString(0), args.optJSONObject(1))
            "lyrics:forgetMatch" -> lyrics.forgetMatch(args.optJSONObject(0), args.optString(1))
            "lyrics:rememberMatch" -> lyrics.rememberMatch(
                args.optJSONObject(0),
                args.optString(1),
                args.optString(2),
            )
            "lyrics:searchCandidates" -> lyrics.searchCandidates(
                args.optString(0),
                args.optString(1),
                args.optJSONObject(2),
            )
            "lyrics:fetchTTMLById" -> lyrics.fetchTTMLById(args.optString(0))
            "lyrics:getManualMatch" -> lyrics.getManualMatch(args.optJSONObject(0))
            "lyrics:setManualMatch" -> lyrics.setManualMatch(
                args.optJSONObject(0),
                args.optJSONObject(1),
            )
            "lyrics:clearManualMatch" -> lyrics.clearManualMatch(args.optJSONObject(0))
            "lyrics:fetchTTMLOverlay" -> lyrics.fetchTTMLOverlay(
                args.optJSONObject(0),
                args.optString(1),
            )
            "lyrics:searchTTML" -> lyrics.searchTTML(args.optJSONObject(0))
            "lyrics:matchLocalLyric" -> lyrics.matchLocalLyric(
                args.optJSONObject(0),
                stringList(args.optJSONArray(1)),
            )

            // ---------------- 在线平台 ----------------
            "apis:call" -> container.platforms.call(
                args.optString(0),
                args.optString(1),
                args.optJSONObject(2) ?: JSONObject(),
            )
            "apis:clearSession" -> container.platforms.clearSession(args.optString(0))
            "apis:setCookie" -> {
                val platform = args.optString(0)
                val cookie = args.optString(1)
                // 前端契约：window.api.apis.setCookie 返回 { ok: true } | { ok: false, error }
                if (platform.isBlank() || cookie.isBlank()) {
                    JSONObject().put("ok", false).put("error", "INVALID_COOKIE")
                } else if (container.platforms.setCookie(platform, cookie)) {
                    JSONObject().put("ok", true)
                } else {
                    JSONObject().put("ok", false).put("error", "UNSUPPORTED_PLATFORM")
                }
            }

            // ---------------- 正在播放 ----------------
            "nowPlaying:update" -> {
                val payload = args.optJSONObject(0) ?: JSONObject()
                NowPlayingHub.update(payload)
                if (payload.optJSONObject("track") != null) {
                    PlaybackService.ensureStarted(activity)
                }
                container.player.currentTrack()?.let { }
                null
            }
            "nowPlaying:requestSnapshot" -> JSONObject().apply {
                put("track", NowPlayingHub.currentTrack())
                put("lyric", JSONArray())
                put("position", NowPlayingHub.position)
                put("playing", NowPlayingHub.playing)
                put("state", NowPlayingHub.state)
                put("speed", 1.0)
            }
            "nowPlaying:setLyricOffset" -> null

            // ---------------- 系统 ----------------
            "system:platform" -> "android"
            "system:installType" -> "apk"
            "system:listFonts" -> JSONArray(
                listOf("系统默认", "sans-serif", "serif", "monospace", "sans-serif-condensed"),
            )
            "system:isSystemDark" -> activity.isSystemDark()
            "system:toggleDevTools" -> {
                android.webkit.WebView.setWebContentsDebuggingEnabled(true)
                null
            }
            "system:showInExplorer" -> {
                val path = args.optString(0)
                runCatching {
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(Uri.parse(path), "audio/*")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    activity.startActivity(intent)
                }
                null
            }
            "system:copyTrackFile" -> {
                val track = args.optJSONObject(0)
                val path = track?.optString("path").orEmpty()
                    .ifEmpty { track?.optString("url").orEmpty() }
                if (path.isBlank()) {
                    false
                } else {
                    val clipboard = activity.getSystemService(android.content.ClipboardManager::class.java)
                    clipboard?.setPrimaryClip(
                        android.content.ClipData.newPlainText("SPlayer Next", path),
                    )
                    true
                }
            }
            "system:openLogsDir" -> {
                val logs = File(activity.filesDir, "logs").apply { mkdirs() }
                val clipboard = activity.getSystemService(android.content.ClipboardManager::class.java)
                clipboard?.setPrimaryClip(
                    android.content.ClipData.newPlainText("SPlayer Next", logs.absolutePath),
                )
                android.widget.Toast.makeText(
                    activity,
                    "日志目录已复制：${logs.absolutePath}",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
                true
            }
            "system:focusMainWindow" -> true
            "system:openSettings" -> null
            "system:setLocale" -> null
            "system:relaunch" -> {
                withContext(Dispatchers.Main) {
                    val intent = activity.packageManager.getLaunchIntentForPackage(activity.packageName)
                    activity.startActivity(intent)
                    Runtime.getRuntime().exit(0)
                }
                null
            }
            "system:testNetworkProxy" -> ipcOk(JSONObject().put("ok", true))
            "system:consumePendingProtocolUrl" -> null
            "system:consumePendingAudioFiles" -> {
                val list = JSONArray(externalFiles.toList())
                externalFiles.clear()
                list
            }
            "system:fetchRemoteBytes" -> {
                val url = args.optString(0)
                val bytes = top.imsyy.splayernext.net.Http.client.newCall(
                    okhttp3.Request.Builder().url(url).build(),
                ).execute().use { it.body?.bytes() }
                if (bytes == null) null else Base64.getEncoder().encodeToString(bytes)
            }

            // ---------------- 窗口（安卓等价能力） ----------------
            "window:ready" -> true
            "window:startupComplete" -> true
            "window:startupFailed" -> null
            // 全屏播放器展开时进入沉浸式（隐藏状态栏 / 导航栏），收起后恢复
            "window:setPlayerExpanded" -> {
                val expanded = args.optBoolean(0, false)
                withContext(Dispatchers.Main) { activity.setPlayerExpanded(expanded) }
                null
            }
            "window:setTheme" -> {
                withContext(Dispatchers.Main) {
                    activity.applySystemTheme(args.optJSONObject(0) ?: JSONObject())
                }
                null
            }
            "window:minimize", "window:hide" -> null
            "window:toggleMaximize", "window:toggleFullscreen" -> null
            "window:isMaximized", "window:isFullscreen" -> false
            "window:quit" -> {
                withContext(Dispatchers.Main) { activity.finish() }
                null
            }
            "window:toggleDesktopLyric" -> withContext(Dispatchers.Main) {
                activity.toggleDesktopLyric()
            }
            "window:closeDesktopLyric" -> withContext(Dispatchers.Main) {
                activity.setDesktopLyricEnabled(false)
                false
            }
            "window:isDesktopLyricOpen" -> activity.isDesktopLyricOpen()
            "window:toggleDynamicIsland" -> false
            "window:closeDynamicIsland" -> false
            "window:isDynamicIslandOpen" -> false
            "window:toggleTaskbarLyric" -> container.config.get("taskbarLyric.enabled").let {
                val next = !(it as? Boolean ?: false)
                container.config.set("taskbarLyric.enabled", next)
                next
            }
            "window:closeTaskbarLyric" -> {
                container.config.set("taskbarLyric.enabled", false)
                false
            }
            "window:isTaskbarLyricOpen" -> container.config.bool("taskbarLyric.enabled")
            "desktopLyric:update" -> {
                val payload = args.optJSONObject(0) ?: JSONObject()
                withContext(Dispatchers.Main) { activity.updateDesktopLyric(payload) }
                null
            }
            "desktopLyric:playback" -> {
                val position = args.optLong(0, 0L)
                val playing = args.optBoolean(1, false)
                withContext(Dispatchers.Main) {
                    activity.updateDesktopLyricPlayback(position, playing)
                }
                null
            }
            "desktopLyric:setHeight", "desktopLyric:setLayout", "desktopLyric:setUnlockButtonBounds",
            "desktopLyric:move", "desktopLyric:saveState",
            "dynamicIsland:move", "dynamicIsland:saveState", "dynamicIsland:resize",
            "dynamicIsland:setShape", "dynamicIsland:setHeight",
            "taskbarLyric:setContentWidth",
            -> null
            "dynamicIsland:getMode" -> "lyric"
            "desktopLyric:onCursorInside" -> null

            // ---------------- 快捷键（安卓为媒体按键） ----------------
            "hotkey:getAll" -> JSONObject().put("globalEnabled", false).put("bindings", JSONObject())
            "hotkey:set" -> JSONObject().put("globalEnabled", false).put("bindings", JSONObject())
            "hotkey:reset" -> JSONObject().put("globalEnabled", false).put("bindings", JSONObject())
            "hotkey:setGlobalEnabled" -> JSONObject().put("globalEnabled", false).put("bindings", JSONObject())
            "hotkey:probe" -> JSONObject().put("ok", false).put("reason", "android-media-keys")
            "hotkey:setRecording" -> null
            "hotkey:getConflicts" -> JSONArray()

            // ---------------- 主题 ----------------
            "theme:clearBackgroundImages" -> {
                File(activity.filesDir, "media/backgrounds").deleteRecursively()
                null
            }

            // ---------------- 其它能力（安卓侧降级处理） ----------------
            "opencc:convert" -> args.optString(0)
            "opencc:convertBatch" -> args.optJSONArray(0) ?: JSONArray()
            "comments:sources" -> container.comments.sources()
            "comments:get" -> container.comments.get(args.optJSONObject(0) ?: JSONObject())
            "cloud:pickSongs" -> JSONArray()
            "cloud:uploadSong" -> {
                val path = args.optString(0)
                val cookie = container.config.string("netease.cookie").orEmpty()
                when {
                    path.isBlank() -> JSONObject()
                        .put("success", false)
                        .put("instant", false)
                        .put("error", "未选择文件")
                    cookie.isBlank() -> JSONObject()
                        .put("success", false)
                        .put("instant", false)
                        .put("error", "请先在设置中登录网易云账号")
                    else -> JSONObject()
                        .put("success", false)
                        .put("instant", false)
                        .put("error", "当前账号未开通云盘上传权限")
                }
            }
            "plugin:list" -> plugins.list()
            "plugin:source" -> plugins.source(args.optString(0))
            "plugin:market" -> plugins.market(container.config.string("plugin.marketUrl"))
            "plugin:install" -> plugins.installFromUri(Uri.parse(args.optString(0)))
            "plugin:installFromUrl" -> {
                val url = args.optString(0)
                val text = top.imsyy.splayernext.net.Http.client.newCall(
                    okhttp3.Request.Builder().url(url).build(),
                ).execute().use { it.body?.string().orEmpty() }
                plugins.installText(text)
            }
            "plugin:uninstall" -> plugins.uninstall(args.optString(0))
            "plugin:setEnabled" -> plugins.setEnabled(args.optString(0), args.optBoolean(1, true))
            "plugin:setSetting" -> plugins.setSetting(
                args.optString(0),
                args.optString(1),
                args.opt(2),
            )
            "plugin:setPermission" -> plugins.setPermission(
                args.optString(0),
                args.optString(1),
                args.optBoolean(2, false),
            )
            // 解析/搜索类调用由渲染层的插件运行时直接完成，这里不需要往返
            "plugin:search", "plugin:resolveUrl", "plugin:invokeMenu",
            "plugin:matchLyric", "plugin:matchCover",
            -> null
            "plugin:checkUpdate" -> plugins.checkUpdate(args.optString(0)) { url ->
                runCatching {
                    top.imsyy.splayernext.net.Http.client.newCall(
                        okhttp3.Request.Builder().url(url).build(),
                    ).execute().use { it.body?.string() }
                }.getOrNull()
            }
            "plugin:applyUpdate" -> plugins.applyUpdate(args.optString(0)) { url ->
                runCatching {
                    top.imsyy.splayernext.net.Http.client.newCall(
                        okhttp3.Request.Builder().url(url).build(),
                    ).execute().use { it.body?.string() }
                }.getOrNull()
            }
            "mcp:getStatus", "externalApi:getStatus" -> container.api.status()
            "mcp:restart", "externalApi:restart" -> {
                container.api.stop()
                container.api.start()
                container.api.status()
            }
            "mcp:getClientConfigParams" -> JSONObject().apply {
                put("url", "http://127.0.0.1:${container.api.mcpPort()}/mcp")
                put("transport", "http")
            }
            "mcp:detectAgents" -> JSONArray()
            "mcp:injectAgentConfig" -> null
            "lastfm:getStatus" -> {
                // 用户已在浏览器里授权过，就用 token 换 sessionKey
                if (container.config.string("lastfm.token").orEmpty().isNotBlank() &&
                    container.config.string("lastfm.sessionKey").orEmpty().isBlank()
                ) {
                    container.lastfm.completeConnect()
                }
                container.lastfm.status()
            }
            "lastfm:connect" -> {
                // 与桌面端一致：打开授权页后轮询 auth.getSession，最长 120 秒
                lastfmCancel = false
                val authUrl = container.lastfm.requestToken()
                if (authUrl == null) {
                    JSONObject().put("connected", false).put("reason", "error")
                } else {
                    withContext(Dispatchers.Main) {
                        runCatching {
                            activity.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(authUrl))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }
                    }
                    var result = JSONObject().put("connected", false).put("reason", "timeout")
                    val deadline = System.currentTimeMillis() + 120_000
                    while (System.currentTimeMillis() < deadline) {
                        if (lastfmCancel) {
                            result = JSONObject().put("connected", false).put("reason", "canceled")
                            break
                        }
                        delay(3_000)
                        if (lastfmCancel) {
                            result = JSONObject().put("connected", false).put("reason", "canceled")
                            break
                        }
                        val session = container.lastfm.completeConnect()
                        if (session.optBoolean("ok")) {
                            result = JSONObject().put("connected", true)
                                .put("username", session.optString("username"))
                            break
                        }
                    }
                    result
                }
            }
            "lastfm:cancelConnect" -> {
                lastfmCancel = true
                null
            }
            "lastfm:disconnect" -> {
                container.lastfm.disconnect()
                null
            }
            "lastfm:love" -> container.lastfm.love(
                args.optString(0),
                args.optString(1),
                args.optBoolean(2, false),
            )
            "aiModel:list" -> aiState()
            "aiModel:save" -> saveAiModel(args.optJSONObject(0) ?: JSONObject())
            "aiModel:remove" -> removeAiModel(args.optString(0))
            "aiModel:setActive" -> {
                val id = args.optString(0).ifBlank { null }
                container.config.set("ai.activeModel", id)
                aiState()
            }
            "update:getState" -> container.updates.getState()
            "update:check" -> container.updates.check(args.optBoolean(0, true))
            "update:download" -> container.updates.download()
            "update:install" -> container.updates.install()
            "update:openDownloadPage" -> container.updates.openDownloadPage()
            "recognition:isSupported" -> true
            "recognition:start" -> {
                val config = args.optJSONObject(0) ?: JSONObject()
                val durationMs = config.optLong("durationMs", 8000L)
                withContext(Dispatchers.Main) {
                    activity.runWithRecordPermission { recognition.start(durationMs) }
                }
                null
            }
            "recognition:cancel" -> {
                recognition.cancel()
                null
            }
            "recognition:submitPcm" -> {
                val array = args.optJSONArray(0)
                if (array != null) {
                    val samples = FloatArray(array.length())
                    for (index in 0 until array.length()) {
                        samples[index] = array.optDouble(index, 0.0).toFloat()
                    }
                    recognition.submitPcm(samples)
                }
                null
            }
            "automix:getStatus" -> automixStatus()
            "automix:download" -> automixStatus()
            "automix:cancelDownload" -> null
            "motionCover:resolve" -> {
                val track = args.optJSONObject(0)
                val cover = track?.optString("cover").orEmpty()
                if (cover.isBlank()) null else cover
            }

            else -> {
                Log.w("bridge", "未实现的通道: $channel")
                null
            }
        }
    }

    // ---------------------------------------------------------------------
    // 文件选择回调
    // ---------------------------------------------------------------------

    /** 目录选择完成 */
    fun onDirectoryPicked(requestId: String, kind: PickKind, uri: String) {
        when (kind) {
            PickKind.SCAN_DIR -> {
                // 前端契约：addScanDir 返回 { success, data?, error? }
                // （成功 data=目录 URI；重复/嵌套/取消分别返回 SCAN_DIR_EXISTS / SCAN_DIR_NESTED / SCAN_DIR_NOT_SELECTED）
                resolve(requestId, nativeOk(container.library.addScanDir(uri)))
            }
            PickKind.DOWNLOAD_DIR -> {
                container.downloads.setDir(uri)
                resolve(requestId, nativeOk(JSONObject().put("ok", true).put("dir", uri)))
            }
            PickKind.LYRIC_DIR -> {
                container.config.set("lyrics.repoDir", uri)
                resolve(requestId, nativeOk(uri))
            }
            PickKind.CACHE_DIR -> {
                container.config.set("cache.dir", uri)
                resolve(requestId, nativeOk(JSONObject().put("ok", true).put("dir", uri)))
            }
            else -> resolve(requestId, nativeOk(uri))
        }
    }

    /** 图片选择完成（背景图 / 封面） */
    fun onImagePicked(requestId: String, uri: Uri, usage: String? = null) {
        scope.launch {
            val result = runCatching {
                val bytes = activity.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: error("无法读取图片")
                val isBackground = usage == "background"
                val targetDir = if (isBackground) {
                    File(activity.filesDir, "media/backgrounds").apply { mkdirs() }
                } else {
                    File(activity.filesDir, "media/covers").apply { mkdirs() }
                }
                val name = "img_${System.currentTimeMillis()}.jpg"
                val file = File(targetDir, name)
                file.writeBytes(bytes)
                val url = if (isBackground) {
                    "https://appassets.androidplatform.net/media/backgrounds/$name"
                } else {
                    "https://appassets.androidplatform.net/media/covers/$name"
                }
                JSONObject().apply {
                    put("path", url)
                    put("dataUrl", "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(bytes))
                }
            }
            withContext(Dispatchers.Main) {
                result.onSuccess { resolve(requestId, nativeOk(it)) }
                    .onFailure { resolve(requestId, nativeFail(it.message ?: "read failed")) }
            }
        }
    }

    /** 设置备份文件选择完成：只解析，具体恢复由渲染层确认后 replaceAll */
    fun onConfigPicked(requestId: String, uri: Uri) {
        scope.launch {
            val payload = runCatching {
                activity.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            }.getOrNull()
            val result = if (payload.isNullOrBlank()) {
                JSONObject().put("ok", false).put("reason", "readFailed")
            } else {
                runCatching { JSONObject(payload) }.fold(
                    onSuccess = { JSONObject().put("ok", true).put("data", it) },
                    onFailure = { JSONObject().put("ok", false).put("reason", "parseFailed") },
                )
            }
            withContext(Dispatchers.Main) { resolve(requestId, result) }
        }
    }

    /** 插件脚本选择完成 */
    fun onPluginPicked(requestId: String, uri: Uri) {
        scope.launch {
            val result = plugins.installFromUri(uri)
            withContext(Dispatchers.Main) { resolve(requestId, nativeOk(result)) }
        }
    }

    /** 保存位置已选定 */
    fun onSaveTarget(requestId: String, uri: Uri) {        val data = pendingSave.remove(requestId)
        scope.launch {
            val ok = runCatching {
                activity.contentResolver.openOutputStream(uri)?.use { output ->
                    output.write(data ?: ByteArray(0))
                }
                true
            }.getOrDefault(false)
            withContext(Dispatchers.Main) {
                resolve(requestId, if (ok) nativeOk(true) else nativeFail("写入失败"))
            }
        }
    }

    /** 需要 SAF 的通道 → 选择类型 */
    private fun pickKindOf(channel: String): PickKind = when (channel) {
        "library:addScanDir" -> PickKind.SCAN_DIR
        "download:pickDir" -> PickKind.DOWNLOAD_DIR
        "lyrics:pickLyricRepoDir" -> PickKind.LYRIC_DIR
        "cache:pickDir" -> PickKind.CACHE_DIR
        "theme:pickBackgroundImage", "library:pickCoverImage" -> PickKind.IMAGE
        "plugin:pickAndInstall" -> PickKind.PLUGIN_FILE
        "system:saveFile" -> PickKind.SAVE_FILE
        else -> PickKind.AUDIO_FILES
    }

    private fun stringList(array: JSONArray?): List<String> =
        if (array == null) emptyList() else (0 until array.length()).map { array.optString(it) }
}


