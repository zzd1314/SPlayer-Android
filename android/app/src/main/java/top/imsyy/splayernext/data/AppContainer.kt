package top.imsyy.splayernext.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import top.imsyy.splayernext.api.NeteaseClient
import top.imsyy.splayernext.api.PlatformRegistry
import top.imsyy.splayernext.library.LibraryRepository
import top.imsyy.splayernext.lyrics.LyricRepository
import top.imsyy.splayernext.net.Http
import top.imsyy.splayernext.playback.PlayerController
import top.imsyy.splayernext.service.ApiServer
import top.imsyy.splayernext.service.CommentsService
import top.imsyy.splayernext.service.LastfmClient
import top.imsyy.splayernext.service.PluginManager
import top.imsyy.splayernext.service.UpdateManager
import top.imsyy.splayernext.streaming.StreamingRepository
import java.io.File

/**
 * 依赖容器
 *
 * 对标 Electron 主进程的全局单例集合，全部懒加载，
 * 避免启动时就构建播放器、扫描器和数据库。
 */
class AppContainer(private val context: Context) {

    init {
        // Cookie 需要尽早绑定，登录态依赖它持久化
        Http.attach(File(context.filesDir, "cookies.json"))
    }

    /** 配置仓库，对应 Electron 的 electron-store */
    val config: ConfigRepository by lazy { ConfigRepository(context) }

    /** 数据库，对应 better-sqlite3 的 library.db */
    val database: AppDatabase by lazy { AppDatabase.create(context) }

    /** 本地曲库 */
    val library: LibraryRepository by lazy { LibraryRepository(context, database, config) }

    /** 自建歌单 */
    val playlists: PlaylistRepository by lazy { PlaylistRepository(database, library) }

    /** 播放统计 */
    val stats: StatsRepository by lazy { StatsRepository(database, library) }

    /** 下载 */
    val downloads: DownloadRepository by lazy { DownloadRepository(context, database, config) }

    /** 流媒体（Subsonic / Navidrome / Jellyfin / Emby） */
    val streaming: StreamingRepository by lazy {
        StreamingRepository(context, config, Http.client)
    }

    /** 歌词 */
    val lyrics: LyricRepository by lazy { LyricRepository(context, database, config) }

    /** 在线平台接口 */
    val platforms: PlatformRegistry by lazy {
        PlatformRegistry(context, config, NeteaseClient(config))
    }

    /** 缓存管理 */
    val cache: CacheRepository by lazy { CacheRepository(context, database) }

    /** 播放器（Media3） */
    val player: PlayerController by lazy { PlayerController(context, config) }

    /** Last.fm */
    val lastfm: LastfmClient by lazy { LastfmClient(context, config) }

    /** 插件仓库 */
    val plugins: PluginManager by lazy { PluginManager(context) }

    /** 歌曲评论 */
    val comments: CommentsService by lazy { CommentsService() }

    /** 应用更新 */
    val updates: UpdateManager by lazy { UpdateManager(context, config) }

    /** 本机 HTTP 服务：外部 API + MCP */
    val api: ApiServer by lazy {
        ApiServer(
            context,
            config,
            object : ApiServer.Hooks {
                override fun nowPlaying(): JSONObject = runBlocking(Dispatchers.Main) {
                    JSONObject().apply {
                        val state = player.statusJson()
                        put("track", player.currentTrack())
                        put("state", state.optString("state", "idle"))
                        put("playing", state.optString("state") == "playing")
                        put("position", state.optLong("position", 0))
                        put("duration", state.optLong("duration", 0))
                        put("volume", state.optDouble("volume", 1.0))
                    }
                }

                override fun control(action: String, value: String?): Boolean = runCatching {
                    runBlocking(Dispatchers.Main) {
                        when (action.lowercase()) {
                            "play" -> player.play()
                            "pause" -> player.pause()
                            "toggle" -> if (player.statusJson().optString("state") == "playing") {
                                player.pause()
                            } else {
                                player.play()
                            }
                            "next" -> {
                                player.dispatch("next")
                                null
                            }
                            "prev" -> {
                                player.dispatch("prev")
                                null
                            }
                            "stop" -> player.stop()
                            "seek" -> player.seek(value?.toLongOrNull() ?: 0L)
                            "volume" -> player.setVolume(value?.toFloatOrNull() ?: 1f)
                            "play-track" -> playTrack(value.orEmpty())
                            else -> null
                        }
                    }
                    true
                }.onFailure {
                    top.imsyy.splayernext.util.Log.w("api", "控制失败 $action: ${it.message}")
                }.getOrDefault(false)

                override fun search(query: String): JSONArray = runBlocking {
                    JSONArray().also { array ->
                        database.tracks().search(query).forEach { array.put(it.toTrackJson()) }
                    }
                }

                override fun tracks(limit: Int): JSONArray = runBlocking {
                    JSONArray().also { array ->
                        database.tracks().all().take(limit.coerceIn(1, 500)).forEach {
                            array.put(it.toTrackJson())
                        }
                    }
                }

                override fun stats(): JSONObject = runBlocking { stats.summary() }
            },
        )
    }

    /** 供 API 服务按 ID 播放 */
    private suspend fun playTrack(id: String) {
        if (id.isBlank()) return
        val entity = database.tracks().byIds(listOf(id)).firstOrNull() ?: return
        player.load(entity.path, JSONObject().put("meta", entity.toTrackJson()))
    }

    // ---------------------------------------------------------------------
    // 桥接层直接调用的聚合方法
    // ---------------------------------------------------------------------

    suspend fun cacheStats() = cache.stats()

    suspend fun clearCache(id: String) = cache.clear(id)

    suspend fun songCacheLookup(key: String) = cache.lookup(key)

    suspend fun songCacheFetch(key: String, source: String, url: String) =
        cache.fetch(key, source, url)
}

