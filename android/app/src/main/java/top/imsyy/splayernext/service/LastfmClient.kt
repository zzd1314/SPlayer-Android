package top.imsyy.splayernext.service

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.Request
import org.json.JSONObject
import top.imsyy.splayernext.data.ConfigRepository
import top.imsyy.splayernext.net.Http
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * Last.fm 客户端
 *
 * 对齐 electron/main/services/lastfm.ts：
 * 令牌授权（auth.getToken → 浏览器确认 → auth.getSession）、
 * 正在播放、scrobble、喜欢。
 */
class LastfmClient(
    private val context: Context,
    private val config: ConfigRepository,
) {

    private val endpoint = "https://ws.audioscrobbler.com/2.0/"

    private val apiKey: String get() = config.string("lastfm.apiKey").orEmpty()
    private val apiSecret: String get() = config.string("lastfm.apiSecret").orEmpty()

    fun isConfigured(): Boolean = apiKey.isNotBlank() && apiSecret.isNotBlank()

    fun status(): JSONObject = JSONObject().apply {
        put("connected", sessionKey().isNotBlank())
        put("username", config.string("lastfm.username").orEmpty())
        put("configured", isConfigured())
        put("apiKeyMissing", apiKey.isBlank())
    }

    /** 申请 token，返回需要用户在浏览器中确认的地址 */
    suspend fun requestToken(): String? = withContext(Dispatchers.IO) {
        if (!isConfigured()) return@withContext null
        val json = call(mapOf("method" to "auth.getToken"), signed = true) ?: return@withContext null
        val token = json.optString("token")
        if (token.isBlank()) return@withContext null
        config.set("lastfm.token", token)
        "https://www.last.fm/api/auth/?api_key=$apiKey&token=$token"
    }

    /** 用户确认后换取 session key */
    suspend fun completeConnect(): JSONObject = withContext(Dispatchers.IO) {
        val token = config.string("lastfm.token").orEmpty()
        if (token.isBlank()) return@withContext JSONObject().put("ok", false).put("error", "缺少 token")
        val json = call(mapOf("method" to "auth.getSession", "token" to token), signed = true)
            ?: return@withContext JSONObject().put("ok", false).put("error", "请求失败")
        val session = json.optJSONObject("session")
            ?: return@withContext JSONObject().put("ok", false).put("error", json.optString("message", "授权未完成"))
        val key = session.optString("key")
        config.set("lastfm.sessionKey", key)
        config.set("lastfm.username", session.optString("name"))
        JSONObject().put("ok", key.isNotBlank()).put("username", session.optString("name"))
    }

    fun disconnect() {
        config.set("lastfm.sessionKey", "")
        config.set("lastfm.username", "")
        config.set("lastfm.token", "")
    }

    suspend fun nowPlaying(artist: String, track: String, album: String?, durationSec: Long) =
        withContext(Dispatchers.IO) {
            val params = mutableMapOf(
                "method" to "track.updateNowPlaying",
                "artist" to artist,
                "track" to track,
                "sk" to sessionKey(),
            )
            if (!album.isNullOrBlank()) params["album"] = album
            if (durationSec > 0) params["duration"] = durationSec.toString()
            call(params, signed = true, post = true, secretWithSession = true)
            JSONObject().put("ok", true)
        }

    suspend fun scrobble(
        artist: String,
        track: String,
        album: String?,
        durationSec: Long,
        timestampSec: Long,
    ) = withContext(Dispatchers.IO) {
        val params = mutableMapOf(
            "method" to "track.scrobble",
            "artist" to artist,
            "track" to track,
            "timestamp" to timestampSec.toString(),
            "sk" to sessionKey(),
        )
        if (!album.isNullOrBlank()) params["album"] = album
        if (durationSec > 0) params["duration"] = durationSec.toString()
        val json = call(params, signed = true, post = true, secretWithSession = true)
        JSONObject().put("ok", json?.optJSONObject("scrobbles") != null)
    }

    suspend fun love(artist: String, track: String, loved: Boolean) = withContext(Dispatchers.IO) {
        val params = mutableMapOf(
            "method" to if (loved) "track.love" else "track.unlove",
            "artist" to artist,
            "track" to track,
            "sk" to sessionKey(),
        )
        val json = call(params, signed = true, post = true, secretWithSession = true)
        JSONObject().put("ok", json != null)
    }

    // ---------------------------------------------------------------------

    private fun sessionKey(): String = config.string("lastfm.sessionKey").orEmpty()

    /** 调用接口；signed=true 时按 Last.fm 规则计算 api_sig */
    private fun call(
        params: Map<String, String>,
        signed: Boolean,
        post: Boolean = false,
        secretWithSession: Boolean = false,
    ): JSONObject? {
        val fields = LinkedHashMap(params)
        fields["api_key"] = apiKey
        if (signed) {
            val secret = if (secretWithSession) apiSecret else apiSecret
            val signature = fields.entries
                .filter { it.key != "format" && it.key != "callback" && it.value.isNotBlank() }
                .sortedBy { it.key }
                .joinToString("") { it.key + it.value } + secret
            fields["api_sig"] = md5(signature)
        }
        fields["format"] = "json"

        val body = FormBody.Builder().apply {
            fields.forEach { (key, value) -> add(key, value) }
        }.build()
        val request = if (post) {
            Request.Builder().url(endpoint).post(body)
        } else {
            val query = fields.entries.joinToString("&") {
                "${enc(it.key)}=${enc(it.value)}"
            }
            Request.Builder().url("$endpoint?$query").get()
        }.header("User-Agent", "SPlayer-Next-Android").build()

        return runCatching {
            Http.client.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (text.isBlank()) null else JSONObject(text)
            }
        }.getOrNull()
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun md5(value: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(value.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }
}
