package top.imsyy.splayernext.net

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 全局 HTTP 客户端
 *
 * 对应桌面端主进程的 undici/axios 单例：统一 UA、超时、Cookie 与连接池。
 * Cookie 落盘到 filesDir/cookies.json，等同 Electron 的 session cookie 持久化。
 */
object Http {

    @Volatile
    private var store: CookieStore? = null

    /** 绑定持久化目录 */
    fun attach(cookieFile: File) {
        if (store == null) store = CookieStore(cookieFile)
    }

    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .cookieJar(store ?: CookieStore(null))
            .build()
    }

    /**
     * 不挂 CookieJar 的客户端
     *
     * 用于扫码登录等需要「干净会话」的 weapi 请求：避免已持久化的旧 cookie
     * 覆盖请求头里的匿名 cookie（os=pc; appver=...），导致二维码会话与轮询会话不一致。
     */
    val statelessClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .cookieJar(CookieJar.NO_COOKIES)
            .build()
    }

    /** 读取某域名下的 cookie 串 */
    fun cookieHeader(url: String, fallback: String? = null): String =
        store?.cookieHeader(url)?.takeIf { it.isNotBlank() } ?: fallback.orEmpty()

    /** 手动写入 cookie（扫码登录后回填） */
    fun setCookie(url: String, cookie: String) {
        store?.setCookie(url, cookie)
    }

    /** 清空某域名 cookie */
    fun clearCookies(url: String) {
        store?.clear(url)
    }
}

/**
 * Cookie 容器
 *
 * 简化实现：按 host 存 raw cookie 字符串，够用且行为可预期。
 */
class CookieStore(private val file: File?) : CookieJar {

    private val data = HashMap<String, MutableMap<String, String>>()

    init {
        load()
    }

    @Synchronized
    private fun load() {
        val target = file ?: return
        runCatching {
            if (!target.exists()) return
            val root = org.json.JSONObject(target.readText())
            root.keys().forEach { host ->
                val obj = root.optJSONObject(host) ?: return@forEach
                val map = HashMap<String, String>()
                obj.keys().forEach { key -> map[key] = obj.optString(key) }
                data[host] = map
            }
        }
    }

    @Synchronized
    private fun persist() {
        val target = file ?: return
        runCatching {
            val root = org.json.JSONObject()
            data.forEach { (host, map) ->
                val obj = org.json.JSONObject()
                map.forEach { (key, value) -> obj.put(key, value) }
                root.put(host, obj)
            }
            target.writeText(root.toString())
        }
    }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        synchronized(this) {
            val map = data.getOrPut(url.host) { HashMap() }
            cookies.forEach { map[it.name] = it.value }
            persist()
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val map = synchronized(this) { data[url.host]?.toMap() ?: emptyMap() }
        return map.mapNotNull { (name, value) ->
            runCatching {
                Cookie.Builder().domain(url.host).path("/").name(name).value(value).build()
            }.getOrNull()
        }
    }

    /** 生成 Cookie 请求头 */
    @Synchronized
    fun cookieHeader(url: String): String {
        val host = url.toHttpUrlOrNull()?.host ?: return ""
        val map = data[host] ?: return ""
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    /** 写入 raw cookie 串 */
    @Synchronized
    fun setCookie(url: String, cookie: String) {
        val host = url.toHttpUrlOrNull()?.host ?: return
        val map = data.getOrPut(host) { HashMap() }
        cookie.split(';').forEach { part ->
            val index = part.indexOf('=')
            if (index > 0) {
                val key = part.substring(0, index).trim()
                val value = part.substring(index + 1).trim()
                if (key.isNotEmpty()) map[key] = value
            }
        }
        persist()
    }

    /** 清空域名 */
    @Synchronized
    fun clear(url: String) {
        val host = url.toHttpUrlOrNull()?.host ?: return
        data.remove(host)
        persist()
    }
}

