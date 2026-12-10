package top.imsyy.splayernext.streaming

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import top.imsyy.splayernext.data.ConfigRepository
import top.imsyy.splayernext.data.RemoteItemEntity
import top.imsyy.splayernext.util.nowMs
import java.net.URLEncoder
import java.util.UUID
import kotlin.math.max

/**
 * 流媒体服务
 *
 * 对齐桌面端 electron/main/services/streaming：
 * 支持 Subsonic 协议族（Navidrome / Airsonic / Gonic）与 Jellyfin / Emby。
 * 统一转成渲染层的 Track / Album / Artist / Playlist 结构，
 * 因此界面上的流媒体页面与本地曲库共用同一套组件。
 */
class StreamingRepository(
    private val context: Context,
    private val config: ConfigRepository,
    private val http: OkHttpClient,
) {

    var onEvent: ((String, JSONObject) -> Unit)? = null

    /** 读取服务列表 */
    fun loadServers(): JSONArray {
        val array = config.array("streaming.servers") ?: JSONArray()
        val result = JSONArray()
        for (index in 0 until array.length()) {
            val server = array.optJSONObject(index) ?: continue
            result.put(publicServer(server))
        }
        return result
    }

    /** 新增服务 */
    fun addServer(input: JSONObject): JSONObject {
        val array = config.array("streaming.servers") ?: JSONArray()
        val server = JSONObject(input.toString())
        server.put("id", "srv_${UUID.randomUUID()}")
        config.set("streaming.servers", append(array, server))
        return publicServer(server)
    }

    /** 更新服务 */
    fun updateServer(id: String, input: JSONObject): JSONObject? {
        val array = config.array("streaming.servers") ?: JSONArray()
        var updated: JSONObject? = null
        val next = JSONArray()
        for (index in 0 until array.length()) {
            val server = array.optJSONObject(index) ?: continue
            if (server.optString("id") == id) {
                val merged = JSONObject(server.toString())
                input.keys().forEach { key ->
                    if (key != "password" || input.optString(key).isNotEmpty()) {
                        merged.put(key, input.opt(key))
                    }
                }
                updated = merged
                next.put(merged)
            } else {
                next.put(server)
            }
        }
        config.set("streaming.servers", next)
        return updated?.let { publicServer(it) }
    }

    /** 删除服务 */
    fun removeServer(id: String): Boolean {
        val array = config.array("streaming.servers") ?: JSONArray()
        val next = JSONArray()
        for (index in 0 until array.length()) {
            val server = array.optJSONObject(index) ?: continue
            if (server.optString("id") != id) next.put(server)
        }
        config.set("streaming.servers", next)
        if (config.string("streaming.activeServer") == id) config.set("streaming.activeServer", null)
        return true
    }

    /** 设置当前服务 */
    fun setActiveServer(id: String?): Boolean {
        config.set("streaming.activeServer", id)
        return true
    }

    /** 测试连接 */
    suspend fun testConnection(input: JSONObject, serverId: String? = null): JSONObject =
        withContext(Dispatchers.IO) {
            val server = if (serverId != null) findServer(serverId) ?: input else input
            val type = server.optString("type", "subsonic")
            runCatching {
                when (type) {
                    "jellyfin", "emby" -> {
                        val token = authenticateJellyfin(server)
                        JSONObject().put("ok", true).put("userId", token.first).put("token", token.second)
                    }
                    else -> {
                        val body = subsonic(server, "ping.view", JSONObject())
                        JSONObject().put("ok", body.optJSONObject("subsonic-response")?.optString("status") == "ok")
                    }
                }
            }.getOrElse { error ->
                JSONObject().put("ok", false).put("error", error.message ?: "connect failed")
            }
        }

    /** 连接（持久化会话信息） */
    fun connect(id: String): JSONObject {
        config.set("streaming.activeServer", id)
        return JSONObject().put("ok", true).put("serverId", id)
    }

    /** 断开 */
    fun disconnect(id: String): JSONObject {
        if (config.string("streaming.activeServer") == id) config.set("streaming.activeServer", null)
        return JSONObject().put("ok", true)
    }

    /** 完整快照：歌单 / 专辑 / 歌手 / 歌曲 */
    suspend fun getSnapshot(id: String): JSONObject = withContext(Dispatchers.IO) {
        val server = findServer(id) ?: return@withContext JSONObject()
            .put("playlists", JSONArray()).put("albums", JSONArray())
            .put("artists", JSONArray()).put("tracks", JSONArray())
        runCatching {
            when (server.optString("type")) {
                "jellyfin", "emby" -> jellyfinSnapshot(server)
                else -> subsonicSnapshot(server)
            }
        }.getOrElse {
            JSONObject().put("playlists", JSONArray()).put("albums", JSONArray())
                .put("artists", JSONArray()).put("tracks", JSONArray())
                .put("error", it.message)
        }
    }

    /** 同步到本地缓存 */
    suspend fun sync(id: String, force: Boolean): JSONObject = withContext(Dispatchers.IO) {
        val snapshot = getSnapshot(id)
        JSONObject().put("ok", true).put("snapshot", snapshot).put("syncedAt", nowMs())
    }

    /** 搜索 */
    suspend fun search(id: String, query: String): JSONObject = withContext(Dispatchers.IO) {
        val server = findServer(id) ?: return@withContext JSONObject()
            .put("songs", JSONArray()).put("albums", JSONArray()).put("artists", JSONArray())
        runCatching {
            when (server.optString("type")) {
                "jellyfin", "emby" -> jellyfinSearch(server, query)
                else -> subsonicSearch(server, query)
            }
        }.getOrElse {
            JSONObject().put("songs", JSONArray()).put("albums", JSONArray())
                .put("artists", JSONArray()).put("error", it.message)
        }
    }

    /** 专辑曲目 */
    suspend fun getAlbumSongs(id: String, albumId: String): JSONArray = withContext(Dispatchers.IO) {
        val server = findServer(id) ?: return@withContext JSONArray()
        runCatching {
            when (server.optString("type")) {
                "jellyfin", "emby" -> jellyfinItems(server, mapOf("ParentId" to albumId, "IncludeItemTypes" to "Audio"))
                else -> {
                    val body = subsonic(server, "getAlbum.view", JSONObject().put("id", albumId))
                    val songs = body.optJSONObject("subsonic-response")
                        ?.optJSONObject("album")?.optJSONArray("song") ?: JSONArray()
                    mapSongs(server, songs)
                }
            }
        }.getOrElse { JSONArray() }
    }

    /** 歌单曲目 */
    suspend fun getPlaylistSongs(id: String, playlistId: String): JSONArray = withContext(Dispatchers.IO) {
        val server = findServer(id) ?: return@withContext JSONArray()
        runCatching {
            when (server.optString("type")) {
                "jellyfin", "emby" -> jellyfinItems(
                    server,
                    mapOf("ParentId" to playlistId, "IncludeItemTypes" to "Audio"),
                )
                else -> {
                    val body = subsonic(server, "getPlaylist.view", JSONObject().put("id", playlistId))
                    val songs = body.optJSONObject("subsonic-response")
                        ?.optJSONObject("playlist")?.optJSONArray("entry") ?: JSONArray()
                    mapSongs(server, songs)
                }
            }
        }.getOrElse { JSONArray() }
    }

    /** 歌手专辑 */
    suspend fun getArtistAlbums(id: String, artistId: String): JSONArray = withContext(Dispatchers.IO) {
        val server = findServer(id) ?: return@withContext JSONArray()
        runCatching {
            when (server.optString("type")) {
                "jellyfin", "emby" -> jellyfinItems(
                    server,
                    mapOf("ArtistIds" to artistId, "IncludeItemTypes" to "MusicAlbum"),
                ).let { items ->
                    JSONArray().also { array ->
                        for (index in 0 until items.length()) {
                            val item = items.optJSONObject(index) ?: continue
                            array.put(mapAlbum(server, item))
                        }
                    }
                }
                else -> {
                    val body = subsonic(server, "getArtist.view", JSONObject().put("id", artistId))
                    val albums = body.optJSONObject("subsonic-response")
                        ?.optJSONObject("artist")?.optJSONArray("album") ?: JSONArray()
                    JSONArray().also { array ->
                        for (index in 0 until albums.length()) {
                            array.put(mapAlbum(server, albums.optJSONObject(index) ?: continue))
                        }
                    }
                }
            }
        }.getOrElse { JSONArray() }
    }

    /** 歌手歌曲 */
    suspend fun getArtistSongs(id: String, artistId: String): JSONArray = withContext(Dispatchers.IO) {
        val server = findServer(id) ?: return@withContext JSONArray()
        runCatching {
            when (server.optString("type")) {
                "jellyfin", "emby" -> jellyfinItems(
                    server,
                    mapOf("ArtistIds" to artistId, "IncludeItemTypes" to "Audio"),
                )
                else -> {
                    val body = subsonic(server, "getArtist.view", JSONObject().put("id", artistId))
                    val albums = body.optJSONObject("subsonic-response")
                        ?.optJSONObject("artist")?.optJSONArray("album") ?: JSONArray()
                    val result = JSONArray()
                    for (index in 0 until albums.length()) {
                        val albumId = albums.optJSONObject(index)?.optString("id") ?: continue
                        val albumBody = subsonic(server, "getAlbum.view", JSONObject().put("id", albumId))
                        val songs = albumBody.optJSONObject("subsonic-response")
                            ?.optJSONObject("album")?.optJSONArray("song") ?: JSONArray()
                        mapSongs(server, songs).let { mapped ->
                            for (i in 0 until mapped.length()) result.put(mapped.opt(i))
                        }
                    }
                    result
                }
            }
        }.getOrElse { JSONArray() }
    }

    /** 歌词 */
    suspend fun getLyrics(id: String, trackId: String, hint: JSONObject?): JSONObject? =
        withContext(Dispatchers.IO) {
            val server = findServer(id) ?: return@withContext null
            runCatching {
                when (server.optString("type")) {
                    "jellyfin", "emby" -> null
                    else -> {
                        val body = subsonic(
                            server,
                            "getLyrics.view",
                            JSONObject().put("artist", hint?.optString("artist") ?: "")
                                .put("title", hint?.optString("title") ?: ""),
                        )
                        val lyrics = body.optJSONObject("subsonic-response")
                            ?.optJSONObject("lyrics")?.optString("value")
                        if (lyrics.isNullOrBlank()) null else JSONObject()
                            .put("content", lyrics).put("format", "lrc")
                    }
                }
            }.getOrNull()
        }

    /** 收藏状态 */
    suspend fun getFavorite(id: String, trackId: String): Boolean = withContext(Dispatchers.IO) {
        val server = findServer(id) ?: return@withContext false
        runCatching {
            val body = subsonic(server, "getStarred2.view", JSONObject())
            val starred = body.optJSONObject("subsonic-response")
                ?.optJSONObject("starred2")?.optJSONArray("song") ?: JSONArray()
            (0 until starred.length()).any { starred.optJSONObject(it)?.optString("id") == trackId }
        }.getOrDefault(false)
    }

    /** 设置收藏 */
    suspend fun setFavorite(id: String, trackId: String, favorite: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            val server = findServer(id) ?: return@withContext false
            runCatching {
                subsonic(
                    server,
                    if (favorite) "star.view" else "unstar.view",
                    JSONObject().put("id", trackId),
                )
                onEvent?.invoke(
                    "streaming:favoriteChanged",
                    JSONObject().put("serverId", id).put("trackId", trackId).put("favorite", favorite),
                )
                true
            }.getOrDefault(false)
        }

    // ---------------------------------------------------------------------
    // Subsonic
    // ---------------------------------------------------------------------

    private fun subsonicSnapshot(server: JSONObject): JSONObject {
        val body = subsonic(server, "getPlaylists.view", JSONObject())
        val playlists = body.optJSONObject("subsonic-response")
            ?.optJSONObject("playlists")?.optJSONArray("playlist") ?: JSONArray()
        val playlistArray = JSONArray()
        for (index in 0 until playlists.length()) {
            val item = playlists.optJSONObject(index) ?: continue
            playlistArray.put(
                JSONObject().apply {
                    put("id", item.optString("id"))
                    put("serverId", server.optString("id"))
                    put("name", item.optString("name"))
                    put("trackCount", item.optInt("songCount"))
                    put("description", item.optString("comment"))
                    item.optString("coverArt").takeIf { it.isNotBlank() }?.let {
                        put("cover", coverUrl(server, it))
                    }
                },
            )
        }
        val albumBody = subsonic(server, "getAlbumList2.view", JSONObject().put("type", "newest").put("size", 100))
        val albums = albumBody.optJSONObject("subsonic-response")
            ?.optJSONObject("albumList2")?.optJSONArray("album") ?: JSONArray()
        val albumArray = JSONArray()
        for (index in 0 until albums.length()) {
            albumArray.put(mapAlbum(server, albums.optJSONObject(index) ?: continue))
        }
        return JSONObject().apply {
            put("playlists", playlistArray)
            put("albums", albumArray)
            put("artists", JSONArray())
            put("tracks", JSONArray())
        }
    }

    private fun subsonicSearch(server: JSONObject, query: String): JSONObject {
        val body = subsonic(
            server,
            "search3.view",
            JSONObject().put("query", query).put("songCount", 50).put("albumCount", 20).put("artistCount", 20),
        )
        val result = body.optJSONObject("subsonic-response")?.optJSONObject("searchResult3") ?: JSONObject()
        return JSONObject().apply {
            put("songs", mapSongs(server, result.optJSONArray("song") ?: JSONArray()))
            put(
                "albums",
                JSONArray().also { array ->
                    val albums = result.optJSONArray("album") ?: JSONArray()
                    for (index in 0 until albums.length()) {
                        array.put(mapAlbum(server, albums.optJSONObject(index) ?: continue))
                    }
                },
            )
            put(
                "artists",
                JSONArray().also { array ->
                    val artists = result.optJSONArray("artist") ?: JSONArray()
                    for (index in 0 until artists.length()) {
                        val item = artists.optJSONObject(index) ?: continue
                        array.put(
                            JSONObject().put("id", item.optString("id"))
                                .put("name", item.optString("name"))
                                .put("serverId", server.optString("id")),
                        )
                    }
                },
            )
        }
    }

    /** 发送 Subsonic 请求（token 认证） */
    private fun subsonic(server: JSONObject, method: String, params: JSONObject): JSONObject {
        val base = server.optString("url").trimEnd('/')
        val user = server.optString("username")
        val password = server.optString("password")
        val salt = UUID.randomUUID().toString().replace("-", "").substring(0, 8)
        val token = md5(password + salt)
        val query = StringBuilder()
            .append("u=").append(enc(user))
            .append("&t=").append(token)
            .append("&s=").append(salt)
            .append("&v=1.16.1&c=SPlayer&f=json")
        params.keys().forEach { key ->
            query.append("&").append(key).append("=").append(enc(params.optString(key)))
        }
        val url = "$base/rest/$method?$query"
        val request = Request.Builder().url(url).header("User-Agent", "SPlayer-Next").build()
        return http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (text.isBlank()) JSONObject() else JSONObject(text)
        }
    }

    // ---------------------------------------------------------------------
    // Jellyfin / Emby
    // ---------------------------------------------------------------------

    private fun authenticateJellyfin(server: JSONObject): Pair<String, String> {
        val base = server.optString("url").trimEnd('/')
        val auth = """MediaBrowser Client="SPlayer", Device="Android", DeviceId="${deviceId()}", Version="1.2.1""""
        val payload = JSONObject()
            .put("Username", server.optString("username"))
            .put("Pw", server.optString("password"))
            .toString()
        val request = Request.Builder()
            .url("$base/Users/AuthenticateByName")
            .header("X-Emby-Authorization", auth)
            .post(payload.toRequestBody("application/json".toMediaType()))
            .build()
        return http.newCall(request).execute().use { response ->
            val body = JSONObject(response.body?.string().orEmpty())
            val userId = body.optJSONObject("User")?.optString("Id").orEmpty()
            val token = body.optString("AccessToken")
            userId to token
        }
    }

    private fun jellyfinSnapshot(server: JSONObject): JSONObject {
        val (userId, token) = authenticateJellyfin(server)
        val albums = jellyfinItems(server, mapOf("IncludeItemTypes" to "MusicAlbum"), userId, token)
        val tracks = jellyfinItems(server, mapOf("IncludeItemTypes" to "Audio"), userId, token)
        val playlists = jellyfinItems(server, mapOf("IncludeItemTypes" to "Playlist"), userId, token)
        return JSONObject().apply {
            put(
                "albums",
                JSONArray().also { array ->
                    for (index in 0 until albums.length()) {
                        array.put(mapAlbum(server, albums.optJSONObject(index) ?: continue))
                    }
                },
            )
            put("tracks", mapJellyfinSongs(server, tracks))
            put(
                "playlists",
                JSONArray().also { array ->
                    for (index in 0 until playlists.length()) {
                        val item = playlists.optJSONObject(index) ?: continue
                        array.put(
                            JSONObject().put("id", item.optString("Id"))
                                .put("serverId", server.optString("id"))
                                .put("name", item.optString("Name"))
                                .put("trackCount", item.optInt("ChildCount")),
                        )
                    }
                },
            )
            put("artists", JSONArray())
        }
    }

    private fun jellyfinSearch(server: JSONObject, query: String): JSONObject {
        val (userId, token) = authenticateJellyfin(server)
        val items = jellyfinItems(
            server,
            mapOf("SearchTerm" to query, "IncludeItemTypes" to "Audio,MusicAlbum,MusicArtist", "Limit" to "60"),
            userId,
            token,
        )
        val songs = JSONArray()
        val albums = JSONArray()
        val artists = JSONArray()
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index) ?: continue
            when (item.optString("Type")) {
                "Audio" -> songs.put(mapJellyfinSong(server, item))
                "MusicAlbum" -> albums.put(mapAlbum(server, item))
                "MusicArtist" -> artists.put(
                    JSONObject().put("id", item.optString("Id"))
                        .put("name", item.optString("Name"))
                        .put("serverId", server.optString("id")),
                )
            }
        }
        return JSONObject().put("songs", songs).put("albums", albums).put("artists", artists)
    }

    private fun jellyfinItems(
        server: JSONObject,
        params: Map<String, String>,
        userId: String? = null,
        token: String? = null,
    ): JSONArray {
        val base = server.optString("url").trimEnd('/')
        val (uid, key) = if (userId != null && token != null) {
            userId to token
        } else {
            authenticateJellyfin(server)
        }
        val query = StringBuilder("?Recursive=true&Limit=300")
        params.forEach { (name, value) -> query.append("&").append(name).append("=").append(enc(value)) }
        val request = Request.Builder()
            .url("$base/Users/$uid/Items$query")
            .header("X-Emby-Token", key)
            .build()
        return http.newCall(request).execute().use { response ->
            JSONObject(response.body?.string().orEmpty()).optJSONArray("Items") ?: JSONArray()
        }
    }

    // ---------------------------------------------------------------------
    // 映射
    // ---------------------------------------------------------------------

    private fun mapSongs(server: JSONObject, songs: JSONArray): JSONArray {
        val array = JSONArray()
        for (index in 0 until songs.length()) {
            array.put(mapSong(server, songs.optJSONObject(index) ?: continue))
        }
        return array
    }

    private fun mapSong(server: JSONObject, song: JSONObject): JSONObject {
        val serverId = server.optString("id")
        val songId = song.optString("id")
        val artists = JSONArray().apply {
            val name = song.optString("artist").ifBlank { "未知歌手" }
            name.split('&', ',', '/').map { it.trim() }.filter { it.isNotEmpty() }.forEach {
                put(JSONObject().put("name", it))
            }
        }
        return JSONObject().apply {
            put("id", "streaming:$serverId:$songId")
            put("source", "streaming")
            put("serverId", serverId)
            put("extId", songId)
            put("title", song.optString("title").ifBlank { song.optString("name") })
            put("artists", artists)
            val album = JSONObject().put("name", song.optString("album"))
            song.optString("albumId").takeIf { it.isNotBlank() }?.let { album.put("id", it) }
            song.optString("coverArt").takeIf { it.isNotBlank() }?.let { album.put("cover", coverUrl(server, it)) }
            put("album", album)
            put("duration", song.optLong("duration", 0) * 1000)
            song.optString("coverArt").takeIf { it.isNotBlank() }?.let { put("cover", coverUrl(server, it)) }
            put("mediaId", streamUrl(server, songId))
            put(
                "quality",
                JSONObject().put("codec", song.optString("suffix", "mp3").uppercase())
                    .put("bitRate", song.optInt("bitRate", 0))
                    .put("sampleRate", 0).put("channels", 2).put("bitsPerSample", 16),
            )
        }
    }

    private fun mapJellyfinSongs(server: JSONObject, items: JSONArray): JSONArray {
        val array = JSONArray()
        for (index in 0 until items.length()) {
            array.put(mapJellyfinSong(server, items.optJSONObject(index) ?: continue))
        }
        return array
    }

    private fun mapJellyfinSong(server: JSONObject, item: JSONObject): JSONObject {
        val serverId = server.optString("id")
        val id = item.optString("Id")
        val artists = JSONArray()
        item.optJSONArray("Artists")?.let { list ->
            for (index in 0 until list.length()) {
                artists.put(JSONObject().put("name", list.optString(index)))
            }
        }
        if (artists.length() == 0) {
            artists.put(JSONObject().put("name", item.optString("AlbumArtist").ifEmpty { "未知歌手" }))
        }
        return JSONObject().apply {
            put("id", "streaming:$serverId:$id")
            put("source", "streaming")
            put("serverId", serverId)
            put("extId", id)
            put("title", item.optString("Name"))
            put("artists", artists)
            put(
                "album",
                JSONObject().put("name", item.optString("Album"))
                    .put("id", item.optString("AlbumId")),
            )
            put("duration", (item.optLong("RunTimeTicks", 0) / 10_000))
            put("cover", jellyfinImage(server, item.optString("AlbumId")))
            put("mediaId", jellyfinStream(server, id))
            put(
                "quality",
                JSONObject().put("codec", item.optString("Container", "mp3").uppercase())
                    .put("bitRate", item.optInt("Bitrate", 0) / 1000)
                    .put("sampleRate", 0).put("channels", item.optInt("Channels", 2))
                    .put("bitsPerSample", 16),
            )
        }
    }

    private fun mapAlbum(server: JSONObject, album: JSONObject): JSONObject = JSONObject().apply {
        put("id", album.optString("id").ifEmpty { album.optString("Id") })
        put("serverId", server.optString("id"))
        put("name", album.optString("name").ifEmpty { album.optString("Name") })
        put("artist", album.optString("artist").ifEmpty { album.optString("AlbumArtist") })
        put("trackCount", album.optInt("songCount").takeIf { it > 0 } ?: album.optInt("ChildCount"))
        album.optString("year").takeIf { it.isNotBlank() }?.toIntOrNull()?.let { put("year", it) }
        album.optString("Year").takeIf { it.isNotBlank() }?.toIntOrNull()?.let { put("year", it) }
        val coverId = album.optString("coverArt").ifEmpty { album.optString("Id") }
        if (coverId.isNotBlank()) {
            put(
                "cover",
                if (album.has("Id")) jellyfinImage(server, coverId) else coverUrl(server, coverId),
            )
        }
    }

    private fun coverUrl(server: JSONObject, coverId: String): String {
        val base = server.optString("url").trimEnd('/')
        val user = enc(server.optString("username"))
        val salt = UUID.randomUUID().toString().replace("-", "").substring(0, 8)
        val token = md5(server.optString("password") + salt)
        return "$base/rest/getCoverArt.view?u=$user&t=$token&s=$salt&v=1.16.1&c=SPlayer&id=$coverId"
    }

    private fun streamUrl(server: JSONObject, songId: String): String {
        val base = server.optString("url").trimEnd('/')
        val user = enc(server.optString("username"))
        val salt = UUID.randomUUID().toString().replace("-", "").substring(0, 8)
        val token = md5(server.optString("password") + salt)
        return "$base/rest/stream.view?u=$user&t=$token&s=$salt&v=1.16.1&c=SPlayer&id=$songId"
    }

    private fun jellyfinImage(server: JSONObject, itemId: String): String {
        if (itemId.isBlank()) return ""
        val base = server.optString("url").trimEnd('/')
        return "$base/Items/$itemId/Images/Primary?maxHeight=600&quality=90"
    }

    private fun jellyfinStream(server: JSONObject, itemId: String): String {
        val base = server.optString("url").trimEnd('/')
        return "$base/Audio/$itemId/universal?MaxStreamingBitrate=140000000&Container=opus,mp3,aac,m4a,flac,wav&TranscodingContainer=ts&TranscodingProtocol=hls&AudioCodec=aac"
    }

    // ---------------------------------------------------------------------
    // 工具
    // ---------------------------------------------------------------------

    private fun findServer(id: String): JSONObject? {
        val array = config.array("streaming.servers") ?: return null
        for (index in 0 until array.length()) {
            val server = array.optJSONObject(index) ?: continue
            if (server.optString("id") == id) return server
        }
        return null
    }

    /** 对外隐藏密码 */
    private fun publicServer(server: JSONObject): JSONObject = JSONObject().apply {
        put("id", server.optString("id"))
        put("type", server.optString("type", "subsonic"))
        put("name", server.optString("name"))
        put("url", server.optString("url"))
        put("username", server.optString("username"))
        put("hasPassword", server.optString("password").isNotEmpty())
        put("active", config.string("streaming.activeServer") == server.optString("id"))
    }

    private fun append(array: JSONArray, item: JSONObject): JSONArray {
        val next = JSONArray()
        for (index in 0 until array.length()) next.put(array.opt(index))
        next.put(item)
        return next
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun md5(value: String): String =
        java.security.MessageDigest.getInstance("MD5").digest(value.toByteArray())
            .joinToString("") { "%02x".format(it) }

    private fun deviceId(): String =
        config.string("streaming.deviceId") ?: UUID.randomUUID().toString().also {
            config.set("streaming.deviceId", it)
        }
}
