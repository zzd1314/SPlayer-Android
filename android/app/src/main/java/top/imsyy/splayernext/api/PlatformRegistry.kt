package top.imsyy.splayernext.api

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.Request
import org.json.JSONObject
import top.imsyy.splayernext.data.ConfigRepository
import top.imsyy.splayernext.net.Http
import java.math.BigInteger
import java.net.URLEncoder
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 平台接口注册表
 *
 * 渲染层的 `window.api.apis.call(platform, name, params)` 落到这里，
 * 返回结构对齐 shared/types/apis.ts 的 ApiCallResponse：{ ok, status, body, error }。
 */
class PlatformRegistry(
    private val context: Context,
    private val config: ConfigRepository,
    private val netease: NeteaseClient,
) {

    suspend fun call(platform: String, name: String, params: JSONObject): JSONObject =
        withContext(Dispatchers.IO) {
            when (platform) {
                "netease" -> netease.call(name, params)
                "qqmusic" -> QqMusicClient.call(name, params)
                "kugou" -> KugouClient.call(name, params)
                else -> JSONObject().put("ok", false).put("error", "未知平台: $platform")
            }
        }

    fun clearSession(platform: String): Boolean {
        val url = when (platform) {
            "netease" -> "https://music.163.com"
            "qqmusic" -> "https://y.qq.com"
            "kugou" -> "https://www.kugou.com"
            else -> return false
        }
        Http.clearCookies(url)
        if (platform == "netease") config.set("netease.cookie", "")
        return true
    }

    fun setCookie(platform: String, cookie: String): Boolean {
        val url = when (platform) {
            "netease" -> "https://music.163.com"
            "qqmusic" -> "https://y.qq.com"
            "kugou" -> "https://www.kugou.com"
            else -> return false
        }
        Http.setCookie(url, cookie)
        if (platform == "netease") config.set("netease.cookie", cookie)
        return true
    }

    /** 返回给渲染层的扫码登录地址 */
    fun loginPage(platform: String): String? = when (platform) {
        "netease" -> "https://music.163.com/login"
        "qqmusic" -> "https://y.qq.com"
        "kugou" -> "https://www.kugou.com"
        else -> null
    }
}

/**
 * 网易云音乐
 *
 * 使用官方 Web API（music.163.com/api/ 系列）而非加密的 weapi/eapi：
 * 搜索、详情、播放地址、歌词、歌单、专辑、歌手、扫码登录都已覆盖，
 * 登录态通过 Cookie 持久化（与桌面端一致）。
 */
class NeteaseClient(private val config: ConfigRepository) {

    private val base = "https://music.163.com"

    suspend fun call(name: String, params: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val result = runCatching { route(name, params) }
        result.fold(
            onSuccess = { body ->
                JSONObject().put("ok", true).put("status", 200).put("body", body)
            },
            onFailure = { error ->
                JSONObject().put("ok", false).put("error", error.message ?: "请求失败")
            },
        )
    }

    /** 接口路由 */
    private fun route(name: String, params: JSONObject): Any {
        return when (name) {
            "search", "cloudsearch" -> {
                val keyword = params.optString("keywords").ifEmpty { params.optString("keyword") }
                val limit = params.optInt("limit", 30)
                val offset = params.optInt("offset", 0)
                val type = params.optInt("type", 1)
                // 旧 /api/search/get/web 不返回封面 picUrl；改用网页端 cloudsearch，
                // 返回 al.picUrl，搜索结果与列表封面才能正常显示。
                val response = weapi(
                    "/weapi/cloudsearch/get/web",
                    JSONObject()
                        .put("s", keyword)
                        .put("type", type)
                        .put("limit", limit)
                        .put("offset", offset)
                        .put("total", true)
                        .put("csrf_token", csrfToken()),
                    withCookie = true,
                )
                response.body
            }
            "search_suggest" -> {
                get("/api/search/suggest/web?csrf_token=&s=${enc(params.optString("keywords"))}")
            }
            "song_url" -> {
                val id = params.optString("id").ifEmpty { params.optString("ids") }
                val ids = if (id.startsWith("[")) id else "[${id}]"
                val br = params.optInt("br", 999000)
                get("/api/song/enhance/player/url?ids=${enc(ids)}&br=$br")
            }
            "song_url_v1" -> {
                val id = params.optString("id").ifEmpty { params.optString("ids") }
                val ids = if (id.startsWith("[")) id else "[${id}]"
                val level = params.optString("level", "exhigh")
                get("/api/song/enhance/player/url/v1?ids=${enc(ids)}&level=${enc(level)}")
            }
            "song_download_url" -> {
                val id = params.optString("id")
                get("/api/song/enhance/download/url?id=$id&br=${params.optInt("br", 999000)}")
            }
            "song_detail" -> {
                val ids = params.optString("ids").ifEmpty { "[${params.optString("id")}]" }
                get("/api/song/detail?ids=${enc(ids)}")
            }
            "lyric" -> {
                val id = params.optString("id")
                get("/api/song/lyric?id=$id&lv=1&kv=1&tv=-1&rv=1")
            }
            "playlist_detail" -> get(
                "/api/v6/playlist/detail?id=${params.optString("id")}&n=100000&s=8",
            )
            "playlist_tracks" -> {
                val id = params.optString("id")
                val limit = params.optInt("limit", 500)
                get("/api/playlist/track/all?id=$id&limit=$limit&offset=${params.optInt("offset", 0)}")
            }
            "album" -> get("/api/album/${params.optString("id")}")
            "albums" -> get("/api/album/${params.optString("id")}")
            "artist" -> get("/api/artist/${params.optString("id")}")
            // 歌手详情页：资料 + 热门歌曲，响应结构为 { artist, hotSongs }
            "artists" -> get("/api/v1/artist/${params.optString("id")}")
            "artist_albums" -> get(
                "/api/artist/albums/${params.optString("id")}?limit=${params.optInt("limit", 50)}&offset=${params.optInt("offset", 0)}",
            )
            "artist_album" -> get(
                "/api/artist/albums/${params.optString("id")}?limit=${params.optInt("limit", 200)}&offset=${params.optInt("offset", 0)}",
            )
            "artist_songs" -> get(
                "/api/v1/artist/songs?id=${params.optString("id")}" +
                    "&limit=${params.optInt("limit", 100)}" +
                    "&offset=${params.optInt("offset", 0)}" +
                    "&order=${enc(params.optString("order", "hot"))}",
            )
            "songs" -> get(
                "/api/song/detail?ids=${enc(params.optString("ids").ifEmpty { "[${params.optString("id")}]" })}",
            )
            "toplist" -> get("/api/toplists")
            "personalized" -> get("/api/personalized/playlist?limit=${params.optInt("limit", 12)}")
            "recommend_songs" -> get("/api/v1/discovery/recommend/songs")
            "recommend_resource" -> get("/api/v1/discovery/recommend/resource")
            "top_artists" -> get("/api/top/artists?limit=${params.optInt("limit", 12)}")
            "album_new" -> get("/api/album/new?area=${params.optString("area", "ALL")}&limit=${params.optInt("limit", 12)}")
            "personal_fm" -> get("/api/personal_fm")
            "fm_trash" -> get("/api/radio/trash/expire?id=${params.optString("id")}")
            "playmode_intelligence" -> {
                val id = params.optString("id").ifEmpty { params.optString("startMusicId") }
                post(
                    "/api/playmode/intelligence/list?id=$id&count=${params.optInt("count", 20)}",
                )
            }
            "toplist_detail" -> get("/api/playlist/detail?id=${params.optString("id")}")
            "user_playlist" -> get(
                "/api/user/playlist?uid=${params.optString("uid")}&limit=${params.optInt("limit", 100)}&offset=${params.optInt("offset", 0)}",
            )
            "album_sublist" -> get(
                "/api/album/sublist?limit=${params.optInt("limit", 25)}&offset=${params.optInt("offset", 0)}",
            )
            "artist_sublist" -> get(
                "/api/artist/sublist?limit=${params.optInt("limit", 25)}&offset=${params.optInt("offset", 0)}",
            )
            "likelist" -> get("/api/song/like/get?uid=${params.optString("uid")}")
            "song_like" -> {
                val id = params.optString("id")
                val like = params.optBoolean("like", true)
                val uid = params.optString("uid")
                val query = "/api/v1/song/like?id=$id&like=${if (like) "true" else "false"}" +
                    "&uid=$uid&csrf_token=${enc(csrfToken())}"
                write(query, JSONObject())
            }
            "album_sub" -> write(
                "/api/album/sub?t=${params.optInt("t", 1)}&csrf_token=${enc(csrfToken())}",
                JSONObject().put("id", params.optString("id")),
            )
            "artist_sub" -> write(
                "/api/artist/sub?t=${params.optInt("t", 1)}&csrf_token=${enc(csrfToken())}",
                JSONObject().put("id", params.optString("id")),
            )
            "playlist_subscribe" -> write(
                "/api/playlist/subscribe?t=${params.optInt("t", 1)}&csrf_token=${enc(csrfToken())}",
                JSONObject().put("id", params.optString("id")),
            )
            "playlist_create" -> write(
                "/api/playlist/create?csrf_token=${enc(csrfToken())}",
                JSONObject()
                    .put("name", params.optString("name"))
                    .put("privacy", params.optInt("privacy", 0)),
            )
            "playlist_delete" -> write(
                "/api/playlist/delete?csrf_token=${enc(csrfToken())}",
                JSONObject().put("id", params.optString("id")),
            )
            "playlist_name_update" -> write(
                "/api/playlist/name/update?csrf_token=${enc(csrfToken())}",
                JSONObject()
                    .put("id", params.optString("id"))
                    .put("name", params.optString("name")),
            )
            "playlist_desc_update" -> write(
                "/api/playlist/desc/update?csrf_token=${enc(csrfToken())}",
                JSONObject()
                    .put("id", params.optString("id"))
                    .put("desc", params.optString("desc")),
            )
            "playlist_order_update" -> write(
                "/api/playlist/order/update?csrf_token=${enc(csrfToken())}",
                JSONObject().put("ids", params.optString("ids")),
            )
            "cloud_match" -> get(
                "/api/cloud/user/song/match?uid=${params.optString("uid")}" +
                    "&sid=${params.optString("sid")}&asid=${params.optString("asid")}",
            )
            "user_level" -> get("/api/user/level")
            "login_refresh" -> {
                val result = runCatching { get("/api/nuser/account/get") }.getOrDefault(JSONObject())
                val live = Http.cookieHeader(base)
                if (live.isNotBlank()) config.set("netease.cookie", live)
                if (result is JSONObject) {
                    if (live.isNotBlank()) result.put("cookie", live)
                    result
                } else {
                    JSONObject().put("code", 200)
                }
            }
            "deviceinfo_center_upload" -> JSONObject().put("code", 200)
            "logout" -> {
                runCatching {
                    write("/weapi/logout?csrf_token=${enc(csrfToken())}", JSONObject())
                }
                config.set("netease.cookie", "")
                Http.clearCookies(base)
                JSONObject().put("code", 200)
            }
            "user_subcount" -> get("/api/subcount")
            "user_account" -> get("/api/nuser/account/get")
            "login_status" -> get("/api/nuser/account/get")
            "user_cloud" -> get(
                "/api/v1/cloud/get?limit=${params.optInt("limit", 50)}&offset=${params.optInt("offset", 0)}",
            )
            "user_cloud_del" -> {
                val ids = params.optString("id").ifEmpty { params.optString("ids") }
                post("/api/cloud/del?ids=${enc(ids)}")
            }
            "like" -> {
                val id = params.optString("id")
                val like = params.optBoolean("like", true)
                post("/api/radio/like?alg=itembased&trackId=$id&like=${if (like) "true" else "false"}&time=3")
            }
            "login_qr_key" -> {
                // 官方 /api 二维码接口在部分网络环境会被 8821 风控；
                // 改用网页端同款 weapi 加密协议，成功率更高。
                val response = weapi(
                    "/weapi/login/qrcode/unikey",
                    JSONObject().put("type", 1).put("noCheckToken", true),
                    withCookie = false,
                )
                val unikey = response.body.optString("unikey")
                if (unikey.isBlank()) {
                    throw IllegalStateException("二维码生成失败：${response.body.optInt("code", -1)}")
                }
                JSONObject().put("code", 200).put(
                    "data",
                    JSONObject().put("code", 200).put("unikey", unikey),
                )
            }
            "login_qr_check" -> {
                val key = params.optString("key")
                val response = weapi(
                    "/weapi/login/qrcode/client/login",
                    JSONObject()
                        .put("type", 1)
                        .put("noCheckToken", true)
                        .put("key", key),
                    withCookie = false,
                )
                val code = response.body.optInt("code", 801)
                if (code == 803) {
                    // 803 时响应头里的 Set-Cookie 才是新会话凭据；
                    // withCookie=false 的请求走无 CookieJar 的客户端，这里手动解析并合并回写。
                    val updates = response.setCookies.mapNotNull { header ->
                        header.substringBefore(';').trim().takeIf { it.contains('=') }
                    }
                    val existing = config.string("netease.cookie").orEmpty()
                    val merged = if (updates.isNotEmpty()) mergeCookies(existing, updates) else existing
                    if (merged.isNotBlank()) {
                        config.set("netease.cookie", merged)
                        Http.setCookie(base, merged)
                    }
                    response.body.put("cookie", merged)
                }
                response.body
            }
            else -> throw IllegalStateException("网易云接口未实现: $name")
        }
    }

    private fun get(path: String): Any {
        val request = Request.Builder()
            .url(base + path)
            .header("Referer", "https://music.163.com/")
            .header("User-Agent", UA)
            .header("Cookie", cookieHeader())
            .build()
        return Http.client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (text.isBlank()) JSONObject() else JSONObject(text)
        }
    }

    private fun post(path: String): Any {
        val request = Request.Builder()
            .url(base + path)
            .header("Referer", "https://music.163.com/")
            .header("User-Agent", UA)
            .header("Cookie", cookieHeader())
            .post(okhttp3.RequestBody.create(null, ByteArray(0)))
            .build()
        return Http.client.newCall(request).execute().use { response ->
            JSONObject(response.body?.string().orEmpty())
        }
    }

    /** 带表单的写请求，自动附带 csrf_token */
    private fun write(path: String, form: JSONObject): Any {
        val builder = FormBody.Builder()
        form.keys().forEach { key ->
            val value = form.opt(key)
            if (value != null && value != JSONObject.NULL) builder.add(key, value.toString())
        }
        if (!form.has("csrf_token")) builder.add("csrf_token", csrfToken())
        val request = Request.Builder()
            .url(base + path)
            .header("Referer", "https://music.163.com/")
            .header("User-Agent", UA)
            .header("Cookie", cookieHeader())
            .post(builder.build())
            .build()
        return Http.client.newCall(request).execute().use { response ->
            JSONObject(response.body?.string().orEmpty().ifBlank { "{}" })
        }
    }

    private data class WeapiResponse(val body: JSONObject, val setCookies: List<String>)

    /** 网易云网页端 weapi 协议（AES-CBC + RSA） */
    private fun weapi(path: String, payload: JSONObject, withCookie: Boolean): WeapiResponse {
        val secret = randomString(16)
        val params = aesEncrypt(aesEncrypt(payload.toString(), NONCE_KEY), secret)
        val encSecKey = rsaEncrypt(secret)
        val body = FormBody.Builder()
            .add("params", params)
            .add("encSecKey", encSecKey)
            .build()
        val cookie = if (withCookie) cookieHeader() else "os=pc; appver=2.9.7"
        val request = Request.Builder()
            .url(base + path)
            .header("Referer", "https://music.163.com/")
            .header("Origin", "https://music.163.com")
            .header("User-Agent", UA)
            .header("Cookie", cookie)
            .post(body)
            .build()
        return (if (withCookie) Http.client else Http.statelessClient).newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            WeapiResponse(
                if (text.isBlank()) JSONObject() else JSONObject(text),
                response.headers("Set-Cookie"),
            )
        }
    }

    /** 用新下发的 cookie 覆盖同名项，保留旧会话里未被更新的项 */
    private fun mergeCookies(existing: String, updates: List<String>): String {
        val map = LinkedHashMap<String, String>()
        fun put(pair: String) {
            val index = pair.indexOf('=')
            if (index > 0) map[pair.substring(0, index).trim()] = pair.substring(index + 1).trim()
        }
        existing.split(';').forEach { part -> if (part.isNotBlank()) put(part) }
        updates.forEach { put(it) }
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun aesEncrypt(text: String, key: String): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        val secret = SecretKeySpec(key.toByteArray(Charsets.UTF_8), "AES")
        cipher.init(Cipher.ENCRYPT_MODE, secret, IvParameterSpec(IV.toByteArray(Charsets.UTF_8)))
        val encrypted = cipher.doFinal(text.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(encrypted, Base64.NO_WRAP)
    }

    private fun rsaEncrypt(text: String): String {
        val reversed = text.reversed().toByteArray(Charsets.UTF_8)
        val message = BigInteger(1, reversed)
        val modulus = BigInteger(RSA_MODULUS, 16)
        val exponent = BigInteger(RSA_EXPONENT, 16)
        return message.modPow(exponent, modulus).toString(16).padStart(256, '0')
    }

    private fun randomString(length: Int): String {
        val chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val random = SecureRandom()
        return buildString(length) { repeat(length) { append(chars[random.nextInt(chars.length)]) } }
    }

    /** 读取当前 cookie 中的 csrf token */
    private fun csrfToken(): String =
        Regex("(?:^|;\\s*)__csrf=([^;]+)").find(cookieHeader())?.groupValues?.get(1).orEmpty()

    /** 优先读取 CookieJar 中的实时会话，配置值仅作冷启动兜底 */
    private fun cookieHeader(): String {
        val live = Http.cookieHeader(base)
        if (live.isNotBlank()) return live
        return config.string("netease.cookie").orEmpty()
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    companion object {
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Safari/537.36"
        private const val NONCE_KEY = "0CoJUm6Qyw8W8jud"
        private const val IV = "0102030405060708"
        private const val RSA_EXPONENT = "010001"
        private const val RSA_MODULUS =
            "00e0b509f6259df8642dbc35662901477df22677ec152b5ff68ace615bb7b725152b3ab17a876aea8a5aa76d2e417629ec4ee341f56135fccf695280104e0312ecbda92557c93870114af6c9d05c4f7f0c3685b7a46bee255932575cce10b424d813cfe4875d3e82047b97ddef52741d546b8e289dc6935b3ece0462db0a22b8e7"
    }
}

/** QQ 音乐（最小可用集） */
object QqMusicClient {

    fun call(name: String, params: JSONObject): JSONObject = runCatching {
        when (name) {
            "search" -> get(
                "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?w=${
                    URLEncoder.encode(params.optString("keywords"), "UTF-8")
                }&format=json&n=${params.optInt("limit", 30)}&p=1",
            )
            "song_url" -> {
                val mid = params.optString("mid").ifEmpty { params.optString("id") }
                JSONObject().put(
                    "url",
                    "https://isure.stream.qqmusic.qq.com/C400$mid.m4a?guid=10000&vkey=&uin=0&fromtag=66",
                )
            }
            "lyric" -> {
                val mid = params.optString("mid").ifEmpty { params.optString("id") }
                get(
                    "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?songmid=$mid&format=json&nobase64=1",
                )
            }
            else -> JSONObject().put("error", "QQ 音乐接口未实现: $name")
        }.let { JSONObject().put("ok", true).put("status", 200).put("body", it) }
    }.getOrElse { JSONObject().put("ok", false).put("error", it.message) }

    private fun get(url: String): JSONObject {
        val request = Request.Builder().url(url)
            .header("Referer", "https://y.qq.com/")
            .header("User-Agent", "Mozilla/5.0")
            .build()
        return Http.client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty().trim()
            val cleaned = text.removePrefix("MusicJsonCallback(").removeSuffix(")")
            if (cleaned.startsWith("{")) JSONObject(cleaned) else JSONObject()
        }
    }
}

/** 酷狗音乐（最小可用集） */
object KugouClient {

    fun call(name: String, params: JSONObject): JSONObject = runCatching {
        when (name) {
            "search" -> get(
                "https://mobilecdn.kugou.com/api/v3/search/song?format=json&keyword=${
                    URLEncoder.encode(params.optString("keywords"), "UTF-8")
                }&page=1&pagesize=${params.optInt("limit", 30)}",
            )
            "song_url" -> {
                val hash = params.optString("hash").ifEmpty { params.optString("id") }
                get("https://wwwapi.kugou.com/yy/index.php?r=play/getdata&hash=$hash")
            }
            "lyric" -> {
                val hash = params.optString("hash").ifEmpty { params.optString("id") }
                get("https://krcs.kugou.com/search?ver=1&man=yes&client=mobi&hash=$hash")
            }
            else -> JSONObject().put("error", "酷狗接口未实现: $name")
        }.let { JSONObject().put("ok", true).put("status", 200).put("body", it) }
    }.getOrElse { JSONObject().put("ok", false).put("error", it.message) }

    private fun get(url: String): JSONObject {
        val request = Request.Builder().url(url)
            .header("Referer", "https://www.kugou.com/")
            .header("User-Agent", "Mozilla/5.0")
            .build()
        return Http.client.newCall(request).execute().use { response ->
            JSONObject(response.body?.string().orEmpty())
        }
    }
}


