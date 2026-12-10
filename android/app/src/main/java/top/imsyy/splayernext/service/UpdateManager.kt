package top.imsyy.splayernext.service

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import top.imsyy.splayernext.data.ConfigRepository
import top.imsyy.splayernext.net.Http
import java.io.File

/**
 * 应用更新
 *
 * 桌面端用 electron-updater；安卓侧改为「清单 JSON + APK 下载 + 系统安装器」。
 * 状态结构对齐 shared/types/update.ts 的 UpdateState，渲染层设置页无需改动。
 * 清单地址由设置项 update.manifestUrl 提供，格式：
 * { "version": "1.2.2", "notes": "...", "date": "2026-01-01",
 *   "url": "https://.../app-release.apk", "size": 12345, "mandatory": false }
 */
class UpdateManager(
    private val context: Context,
    private val config: ConfigRepository,
) {

    var onEvent: ((JSONObject) -> Unit)? = null

    private var revision = 0
    private var phase = "idle"
    private var percent = 0
    private var error: JSONObject? = null
    private var meta: JSONObject? = null
    private var downloaded: File? = null

    private fun channel(): String =
        config.string("update.channel").orEmpty().ifBlank { "stable" }

    /** 当前完整状态（UpdateState） */
    fun getState(): JSONObject = JSONObject().apply {
        put("revision", revision)
        put("channel", channel())
        put("phase", phase)
        put("mode", "inApp")
        put("meta", meta ?: JSONObject.NULL)
        put("percent", percent)
        put("error", error ?: JSONObject.NULL)
    }

    private fun buildMeta(manifest: JSONObject): JSONObject = JSONObject().apply {
        put("version", manifest.optString("version"))
        put("releaseNotes", manifest.optString("notes"))
        put("releaseDate", manifest.optString("date", manifest.optString("releaseDate")))
        put("size", manifest.optLong("size", 0))
        put("releaseUrl", manifest.optString("url"))
    }

    /** 检查更新 */
    suspend fun check(manual: Boolean = true): JSONObject = withContext(Dispatchers.IO) {
        val manifestUrl = config.string("update.manifestUrl").orEmpty()
        if (manifestUrl.isBlank()) {
            phase = "idle"
            error = null
            return@withContext publish(null, manual)
        }
        phase = "checking"
        error = null
        publish(null, manual)

        val request = Request.Builder().url(manifestUrl)
            .header("User-Agent", "SPlayer-Next-Android")
            .build()
        val body = runCatching {
            Http.client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) error("HTTP ${response.code}")
                response.body?.string().orEmpty()
            }
        }.getOrElse { failure ->
            phase = "error"
            error = JSONObject().put("source", "check")
                .put("message", failure.message ?: "检查失败")
            return@withContext publish("error", manual)
        }
        val manifest = runCatching { JSONObject(body) }.getOrNull()
            ?: run {
                phase = "error"
                error = JSONObject().put("source", "check").put("message", "清单格式错误")
                return@withContext publish("error", manual)
            }

        val remote = manifest.optString("version")
        val current = appVersion()
        val available = compareVersion(remote, current) > 0
        meta = buildMeta(manifest)
        phase = if (available) "available" else "upToDate"
        publish(if (available) "available" else "upToDate", manual)
    }

    /** 下载 APK */
    suspend fun download(): JSONObject = withContext(Dispatchers.IO) {
        val url = meta?.optString("releaseUrl").orEmpty()
        if (url.isBlank()) {
            phase = "error"
            error = JSONObject().put("source", "download").put("message", "没有可下载的地址")
            return@withContext publish("error", false)
        }
        val dir = File(context.cacheDir, "update").apply { mkdirs() }
        val target = File(dir, "splayer-${meta?.optString("version") ?: "latest"}.apk")
        val tmp = File(dir, target.name + ".part")
        phase = "downloading"
        percent = 0
        publish(null, false)

        val request = Request.Builder().url(url).header("User-Agent", "SPlayer-Next-Android").build()
        val success = runCatching {
            Http.client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) error("HTTP ${response.code}")
                val payload = response.body ?: error("空响应")
                val total = payload.contentLength()
                var received = 0L
                var lastEmit = 0L
                payload.byteStream().use { input ->
                    tmp.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            received += read
                            val now = System.currentTimeMillis()
                            if (now - lastEmit > 250) {
                                lastEmit = now
                                percent = if (total > 0) (received * 100 / total).toInt() else 0
                                publish(null, false)
                            }
                        }
                    }
                }
                if (target.exists()) target.delete()
                tmp.renameTo(target)
                true
            }
        }.getOrElse { failure ->
            phase = "error"
            error = JSONObject().put("source", "download")
                .put("message", failure.message ?: "下载失败")
            publish("error", false)
            return@withContext getState()
        }
        if (!success) return@withContext getState()

        downloaded = target
        percent = 100
        phase = "downloaded"
        publish("downloaded", false)
    }

    /** 拉起系统安装器（需要 REQUEST_INSTALL_PACKAGES 权限） */
    fun install(): JSONObject {
        val file = downloaded
        if (file == null || !file.exists()) {
            phase = "error"
            error = JSONObject().put("source", "install").put("message", "尚未下载安装包")
            publish("error", false)
            return getState()
        }
        return runCatching {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            phase = "installing"
            publish(null, false)
        }.getOrElse { failure ->
            phase = "error"
            error = JSONObject().put("source", "install")
                .put("message", failure.message ?: "无法启动安装器")
            publish("error", false)
            getState()
        }
    }

    /** 打开发布页 */
    fun openDownloadPage(): Boolean = runCatching {
        val url = config.string("update.downloadPage").orEmpty().ifBlank {
            "https://github.com/SPlayer-Dev/SPlayer-Next/releases"
        }
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        true
    }.getOrDefault(false)

    suspend fun checkQuietly() {
        if (!config.bool("update.autoCheck", true)) return
        runCatching { check(false) }
    }

    // ---------------------------------------------------------------------

    private fun publish(notification: String?, manual: Boolean): JSONObject {
        revision += 1
        val state = getState()
        onEvent?.invoke(
            JSONObject().apply {
                put("state", state)
                if (notification != null) put("notification", notification)
                put("manual", manual)
            },
        )
        return state
    }

    private fun appVersion(): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.2.1"
    }.getOrDefault("1.2.1")

    /** 语义化版本比较：a > b 返回正数 */
    private fun compareVersion(a: String, b: String): Int {
        val left = a.split('.', '-').map { it.toIntOrNull() ?: 0 }
        val right = b.split('.', '-').map { it.toIntOrNull() ?: 0 }
        val size = maxOf(left.size, right.size)
        for (index in 0 until size) {
            val diff = (left.getOrElse(index) { 0 }) - (right.getOrElse(index) { 0 })
            if (diff != 0) return diff
        }
        return 0
    }
}
