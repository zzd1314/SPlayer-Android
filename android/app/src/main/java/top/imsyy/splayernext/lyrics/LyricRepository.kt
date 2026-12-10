package top.imsyy.splayernext.lyrics

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import top.imsyy.splayernext.data.AppDatabase
import top.imsyy.splayernext.data.ConfigRepository
import top.imsyy.splayernext.data.LyricCacheEntity
import top.imsyy.splayernext.data.LyricManualMatchEntity
import top.imsyy.splayernext.data.LyricMatchEntity
import top.imsyy.splayernext.data.lyricFingerprint
import top.imsyy.splayernext.net.Http
import top.imsyy.splayernext.util.nowMs
import top.imsyy.splayernext.data.trackAlbumName
import top.imsyy.splayernext.data.trackArtistName
import top.imsyy.splayernext.data.trackDuration
import top.imsyy.splayernext.data.trackTitle
import java.io.File
import java.net.URLEncoder
import java.util.Base64

/**
 * 歌词仓库
 *
 * 对应 electron/main/apis 下各平台的 lyric 实现与 database/lyricCache：
 * 负责在线歌词抓取（网易云 / QQ 音乐 / 酷狗）、本地歌词匹配、手动匹配持久化。
 * 解析仍由渲染层的 lyric-kit 完成，这里只提供原文与格式。
 */
class LyricRepository(
    private val context: Context,
    private val db: AppDatabase,
    private val config: ConfigRepository,
) {

    /** 按平台 ID 取歌词 */
    suspend fun matchById(
        platform: String,
        id: String,
        track: JSONObject?,
        prefetch: Boolean,
    ): JSONObject = withContext(Dispatchers.IO) {
        if (id.isBlank()) return@withContext ok(null)
        cacheOf(platform, id)?.let { return@withContext ok(it) }
        val result = runCatching {
            when (platform) {
                "netease" -> netease(id)
                "qqmusic" -> qqmusic(id)
                "kugou" -> kugou(id, track)
                else -> null
            }
        }.getOrNull() ?: return@withContext ok(null)
        saveCache(platform, id, result)
        ok(result)
    }

    /** 按元数据模糊匹配 */
    suspend fun matchByQuery(platform: String, track: JSONObject?): JSONObject =
        withContext(Dispatchers.IO) {
            if (track == null) return@withContext ok(null)
            val fingerprint = track.lyricFingerprint()
            db.lyrics().matchedId(fingerprint, platform)?.let { cachedId ->
                cacheOf(platform, cachedId)?.let { return@withContext ok(it) }
            }
            val candidates = runCatching { search(platform, track) }.getOrElse { JSONArray() }
            if (candidates.length() == 0) return@withContext ok(null)
            val best = candidates.optJSONObject(0) ?: return@withContext ok(null)
            val id = best.optString("id")
            val text = runCatching {
                when (platform) {
                    "netease" -> netease(id)
                    "qqmusic" -> qqmusic(id, best.optString("mid"))
                    "kugou" -> kugouByHash(id, best.optString("hash"), track)
                    else -> null
                }
            }.getOrNull() ?: return@withContext ok(null)
            db.lyrics().putMatch(
                LyricMatchEntity(
                    fingerprint = fingerprint,
                    platform = platform,
                    platformId = id,
                    extra = best.optString("mid").ifEmpty { null },
                    matchedAt = nowMs(),
                ),
            )
            saveCache(platform, id, text)
            ok(text)
        }

    /** 搜索候选 */
    suspend fun searchCandidates(platform: String, keyword: String, track: JSONObject?): JSONObject =
        withContext(Dispatchers.IO) {
            val list = runCatching { search(platform, track ?: JSONObject().put("title", keyword)) }
                .getOrElse { JSONArray() }
            JSONObject().put("ok", true).put("data", list)
        }

    /** 记住/忘记匹配 */
    fun forgetMatch(track: JSONObject?, platform: String): Any? {
        if (track == null) return null
        kotlinx.coroutines.runBlocking {
            db.lyrics().forgetMatch(track.lyricFingerprint(), platform)
        }
        return null
    }

    fun rememberMatch(track: JSONObject?, platform: String, id: String): Any? {
        if (track == null) return null
        kotlinx.coroutines.runBlocking {
            db.lyrics().putMatch(
                LyricMatchEntity(
                    fingerprint = track.lyricFingerprint(),
                    platform = platform,
                    platformId = id,
                    extra = null,
                    matchedAt = nowMs(),
                ),
            )
        }
        return null
    }

    /** 手动匹配 */
    suspend fun getManualMatch(track: JSONObject?): Any? {
        if (track == null) return null
        val key = trackKey(track)
        val row = db.lyrics().manual(key) ?: return null
        return JSONObject().apply {
            put("platform", row.platform)
            put("id", row.platformId)
            put("name", row.name)
            put("artist", row.artist)
            row.duration?.let { put("duration", it) }
        }
    }

    suspend fun setManualMatch(track: JSONObject?, match: JSONObject?): Any? {
        if (track == null || match == null) return null
        db.lyrics().putManual(
            LyricManualMatchEntity(
                trackKey = trackKey(track),
                platform = match.optString("platform"),
                platformId = match.optString("id"),
                name = match.optString("name", track.trackTitle()),
                artist = match.optString("artist", track.trackArtistName().orEmpty()),
                duration = match.optLong("duration").takeIf { it > 0 },
                pickedAt = nowMs(),
            ),
        )
        val text = runCatching {
            when (match.optString("platform")) {
                "netease" -> netease(match.optString("id"))
                "qqmusic" -> qqmusic(match.optString("id"))
                "kugou" -> kugouByHash(match.optString("id"), match.optString("id"), track)
                else -> null
            }
        }.getOrNull()
        text?.let { saveCache(match.optString("platform"), match.optString("id"), it) }
        return null
    }

    suspend fun clearManualMatch(track: JSONObject?): Any? {
        if (track == null) return null
        db.lyrics().clearManual(trackKey(track))
        return null
    }

    /** 本地歌词匹配：同名文件或歌词库目录 */
    suspend fun matchLocalLyric(track: JSONObject?, order: List<String>): JSONObject =
        withContext(Dispatchers.IO) {
            if (track == null) return@withContext textResponse(null)
            val path = track.optString("path")
            val candidates = mutableListOf<String>()
            if (path.isNotBlank()) {
                val name = path.substringBeforeLast('.').substringAfterLast('/')
                // 同目录同名
                candidates.add(path.substringBeforeLast('.') + ".lrc")
                candidates.add(path.substringBeforeLast('.') + ".ttml")
                // 歌词库目录
                val repo = config.string("lyrics.repoDir")
                if (!repo.isNullOrBlank()) {
                    order.forEach { ext -> candidates.add("$repo/$name.$ext") }
                }
            }
            val found = candidates.firstOrNull { candidate ->
                runCatching { File(candidate).exists() && File(candidate).length() > 0 }.getOrDefault(false)
            } ?: return@withContext textResponse(null)
            val text = runCatching { File(found).readText() }.getOrNull()
            textResponse(text)
        }

    /** TTML 相关：安卓侧暂未接入 AMLL 在线库 */
    suspend fun fetchTTMLById(id: String): JSONObject = textResponse(null)

    suspend fun searchTTML(track: JSONObject?): JSONObject = textResponse(null)

    suspend fun fetchTTMLOverlay(track: JSONObject?, platform: String): JSONObject = textResponse(null)

    // ---------------------------------------------------------------------
    // 平台实现
    // ---------------------------------------------------------------------

    /** 网易云 */
    private fun netease(id: String): JSONObject? {
        val url = "https://music.163.com/api/song/lyric?id=$id&lv=1&kv=1&tv=-1&rv=1"
        val body = get(url, mapOf("Referer" to "https://music.163.com/")) ?: return null
        val json = JSONObject(body)
        val yrc = json.optJSONObject("yrc")?.optString("lyric").orEmpty()
        val lrc = json.optJSONObject("lrc")?.optString("lyric").orEmpty()
        val tlyric = json.optJSONObject("tlyric")?.optString("lyric").orEmpty()
        val roma = json.optJSONObject("romalrc")?.optString("lyric").orEmpty()
        val main = yrc.ifBlank { lrc }
        if (main.isBlank()) return null
        return JSONObject().apply {
            put("content", main)
            put("format", if (yrc.isNotBlank()) "yrc" else "lrc")
            put("platform", "netease")
            if (tlyric.isNotBlank()) put("translation", tlyric)
            if (roma.isNotBlank()) put("romaji", roma)
        }
    }

    /** QQ 音乐（id 为 songmid） */
    private fun qqmusic(mid: String, fallbackMid: String = ""): JSONObject? {
        val songmid = mid.ifBlank { fallbackMid }
        if (songmid.isBlank()) return null
        val url = "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?songmid=$songmid" +
            "&format=json&nobase64=1&g_tk=5381&loginUin=0&hostUin=0&platform=yqq&needNewCode=0"
        val body = get(
            url,
            mapOf(
                "Referer" to "https://y.qq.com/portal/player.html",
                "Cookie" to "qm_keyst=; qqmusic_key=",
            ),
        ) ?: return null
        val cleaned = body.trim().removePrefix("MusicJsonCallback(").removeSuffix(")")
        val json = runCatching { JSONObject(cleaned) }.getOrNull() ?: return null
        var lyric = json.optString("lyric")
        var trans = json.optString("trans")
        if (lyric.isBlank()) return null
        // 未按 nobase64 返回时手动解码
        if (!lyric.contains('[')) {
            lyric = runCatching {
                String(Base64.getDecoder().decode(lyric), Charsets.UTF_8)
            }.getOrDefault(lyric)
            trans = runCatching {
                String(Base64.getDecoder().decode(trans), Charsets.UTF_8)
            }.getOrDefault(trans)
        }
        return JSONObject().apply {
            put("content", lyric)
            put("format", "lrc")
            put("platform", "qqmusic")
            if (trans.isNotBlank()) put("translation", trans)
        }
    }

    /** 酷狗（id 为 hash 或 lyric id） */
    private fun kugou(id: String, track: JSONObject?): JSONObject? =
        kugouByHash(id, id, track)

    private fun kugouByHash(id: String, hash: String, track: JSONObject?): JSONObject? {
        val keyword = URLEncoder.encode(track?.trackTitle().orEmpty(), "UTF-8")
        val duration = ((track?.trackDuration() ?: 0L) / 1000).toString()
        val searchUrl = "https://krcs.kugou.com/search?ver=1&man=yes&client=mobi&keyword=$keyword" +
            "&duration=$duration&hash=$hash"
        val searchBody = get(searchUrl, mapOf("Referer" to "https://www.kugou.com/")) ?: return null
        val candidates = JSONObject(searchBody).optJSONArray("candidates") ?: return null
        val first = candidates.optJSONObject(0) ?: return null
        val lyricId = first.optString("id")
        val accessKey = first.optString("accesskey")
        if (lyricId.isBlank()) return null
        val downloadUrl = "https://lyrics.kugou.com/download?ver=1&client=pc&id=$lyricId" +
            "&accesskey=$accessKey&fmt=lrc&charset=utf8"
        val downloadBody = get(downloadUrl, mapOf("Referer" to "https://www.kugou.com/")) ?: return null
        val content = JSONObject(downloadBody).optString("content")
        if (content.isBlank()) return null
        val text = runCatching {
            String(Base64.getDecoder().decode(content), Charsets.UTF_8)
        }.getOrNull() ?: return null
        return JSONObject().apply {
            put("content", text)
            put("format", "lrc")
            put("platform", "kugou")
        }
    }

    /** 平台搜索 */
    private fun search(platform: String, track: JSONObject): JSONArray {
        val title = track.trackTitle()
        val artist = track.trackArtistName().orEmpty()
        val keyword = URLEncoder.encode("$title $artist".trim(), "UTF-8")
        return when (platform) {
            "netease" -> {
                val body = get(
                    "https://music.163.com/api/search/get/web?s=$keyword&type=1&limit=10",
                    mapOf("Referer" to "https://music.163.com/"),
                ) ?: return JSONArray()
                val songs = JSONObject(body).optJSONObject("result")?.optJSONArray("songs")
                    ?: return JSONArray()
                JSONArray().also { array ->
                    for (index in 0 until songs.length()) {
                        val song = songs.optJSONObject(index) ?: continue
                        array.put(
                            JSONObject().put("id", song.optString("id"))
                                .put("name", song.optString("name"))
                                .put("artist", song.optJSONArray("artists")?.optJSONObject(0)?.optString("name"))
                                .put("duration", song.optLong("duration"))
                                .put("platform", "netease"),
                        )
                    }
                }
            }
            "qqmusic" -> {
                val body = get(
                    "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?w=$keyword&format=json&n=10&p=1",
                    mapOf("Referer" to "https://y.qq.com/"),
                ) ?: return JSONArray()
                val songs = JSONObject(body).optJSONObject("data")?.optJSONObject("song")
                    ?.optJSONArray("list") ?: return JSONArray()
                JSONArray().also { array ->
                    for (index in 0 until songs.length()) {
                        val song = songs.optJSONObject(index) ?: continue
                        array.put(
                            JSONObject().put("id", song.optString("songmid"))
                                .put("mid", song.optString("songmid"))
                                .put("name", song.optString("songname"))
                                .put("artist", song.optJSONArray("singer")?.optJSONObject(0)?.optString("name"))
                                .put("duration", song.optLong("interval") * 1000)
                                .put("platform", "qqmusic"),
                        )
                    }
                }
            }
            else -> JSONArray()
        }
    }

    // ---------------------------------------------------------------------
    // 工具
    // ---------------------------------------------------------------------

    private fun get(url: String, headers: Map<String, String>): String? = runCatching {
        val builder = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 SPlayer-Next")
        headers.forEach { (key, value) -> builder.header(key, value) }
        Http.client.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) null else response.body?.string()
        }
    }.getOrNull()

    private fun cacheOf(platform: String, id: String): JSONObject? = kotlinx.coroutines.runBlocking {
        val raw = db.lyrics().cache(platform, id) ?: return@runBlocking null
        runCatching { JSONObject(raw) }.getOrNull()
    }

    private fun saveCache(platform: String, id: String, payload: JSONObject) {
        kotlinx.coroutines.runBlocking {
            db.lyrics().putCache(
                LyricCacheEntity(
                    platform = platform,
                    platformId = id,
                    data = payload.toString(),
                    fetchedAt = nowMs(),
                ),
            )
        }
    }

    private fun ok(data: Any?): JSONObject = JSONObject().put("ok", true).put("data", data)
        .let { if (data == null) it.put("data", JSONObject.NULL) else it }

    private fun textResponse(text: String?): JSONObject =
        JSONObject().put("ok", true).put("data", text)

    private fun trackKey(track: JSONObject): String {
        val id = track.optString("id")
        return if (id.isNotBlank()) id else track.trackTitle() + "|" + track.trackArtistName()
    }
}


