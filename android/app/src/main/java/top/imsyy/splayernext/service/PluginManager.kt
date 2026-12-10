package top.imsyy.splayernext.service

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import top.imsyy.splayernext.util.Log
import java.io.File
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/**
 * 插件仓库
 *
 * 对齐 electron/main/plugins/loader.ts 的头部解析规则：
 * 从脚本开头的 JSDoc 里读 @id / @name / @version / @author / @description / @homepage，
 * 未声明 @id 时用「name 的规范化形式」兜底，保证同一插件可原地更新。
 *
 * 脚本本身由渲染层的 JS 运行时执行（见 web/src/platform/plugin-runtime.ts），
 * 这里只负责安装、元数据、启停、权限与设置持久化。
 */
class PluginManager(private val context: Context) {

    private val root: File = File(context.filesDir, "plugins").apply { mkdirs() }
    private val store: File = File(root, "manifest.json")

    /** 已安装插件列表（PluginInfo 形状，与 shared/types/plugin.ts 对齐） */
    fun list(): JSONArray {
        val meta = readStore()
        val array = JSONArray()
        root.listFiles { file -> file.isFile && file.name.endsWith(".js") }
            ?.sortedBy { it.name }
            ?.forEach { file ->
                val id = file.nameWithoutExtension
                val record = meta.optJSONObject(id) ?: JSONObject()
                val info = parseHeader(file.readText())
                val enabled = record.optBoolean("enabled", true)
                array.put(
                    JSONObject().apply {
                        put(
                            "manifest",
                            JSONObject().apply {
                                put("id", id)
                                put("name", info.optString("name", id))
                                put("version", info.optString("version", "0.0.0"))
                                put("description", info.optString("description"))
                                put("author", info.optString("author"))
                                put("homepage", info.optString("homepage"))
                                put("grant", JSONArray().put("network"))
                                put("apiLevel", 1)
                                put("hash", record.optString("hash", hashOf(file.readText())))
                                put("fileName", file.name)
                                put("installedAt", record.optLong("installedAt", file.lastModified()))
                            },
                        )
                        put("enabled", enabled)
                        put(
                            "status",
                            if (enabled) JSONObject().put("state", "unloaded")
                            else JSONObject().put("state", "disabled"),
                        )
                        put(
                            "permissions",
                            record.optJSONObject("permissions")
                                ?: JSONObject().put("network", true),
                        )
                        put("settingsValues", record.optJSONObject("settings") ?: JSONObject())
                    },
                )
            }
        return array
    }

    /** 读取插件源码，供 JS 运行时执行 */
    fun source(id: String): String? {
        val file = File(root, "$id.js")
        if (!file.exists()) return null
        return file.readText()
    }

    /** 从本地文件安装（SAF 或路径） */
    fun installFromUri(uri: Uri): JSONObject = runCatching {
        val text = if (uri.scheme == null || uri.scheme == "file") {
            val path = uri.path ?: uri.toString()
            val file = File(path)
            if (file.exists()) file.readBytes() else error("文件不存在: $path")
        } else {
            context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: error("无法读取文件")
        }
        installText(decode(text))
    }.getOrElse { error ->
        JSONObject().put("ok", false).put("error", error.message ?: "安装失败")
    }

    fun installText(raw: String): JSONObject {
        val text = raw.trim()
        if (text.length < 16) return JSONObject().put("ok", false).put("error", "脚本内容为空")
        val header = parseHeader(text)
        val declared = header.optString("id")
        val name = header.optString("name")
        val id = if (declared.isNotBlank()) normalizeId(declared) else fallbackId(name, text)
        val file = File(root, "$id.js")
        file.writeText(text)
        val meta = readStore()
        val record = meta.optJSONObject(id) ?: JSONObject()
        record.put("enabled", record.optBoolean("enabled", true))
        record.put("installedAt", System.currentTimeMillis())
        record.put("hash", hashOf(text))
        record.put("permissions", record.optJSONObject("permissions") ?: JSONObject())
        record.put("settings", record.optJSONObject("settings") ?: JSONObject())
        meta.put(id, record)
        writeStore(meta)
        return JSONObject().put("ok", true).put("id", id)
    }

    fun uninstall(id: String): JSONObject {
        val file = File(root, "$id.js")
        val removed = file.exists() && file.delete()
        val meta = readStore()
        meta.remove(id)
        writeStore(meta)
        return JSONObject().put("ok", removed)
    }

    fun setEnabled(id: String, enabled: Boolean): JSONObject {
        val meta = readStore()
        val record = meta.optJSONObject(id) ?: JSONObject()
        record.put("enabled", enabled)
        meta.put(id, record)
        writeStore(meta)
        return JSONObject().put("ok", true).put("enabled", enabled)
    }

    fun setPermission(id: String, grant: String, enabled: Boolean): JSONObject {
        val meta = readStore()
        val record = meta.optJSONObject(id) ?: JSONObject()
        val permissions = record.optJSONObject("permissions") ?: JSONObject()
        permissions.put(grant, enabled)
        record.put("permissions", permissions)
        meta.put(id, record)
        writeStore(meta)
        return JSONObject().put("ok", true)
    }

    fun setSetting(id: String, key: String, value: Any?): JSONObject {
        val meta = readStore()
        val record = meta.optJSONObject(id) ?: JSONObject()
        val settings = record.optJSONObject("settings") ?: JSONObject()
        settings.put(key, value)
        record.put("settings", settings)
        meta.put(id, record)
        writeStore(meta)
        return JSONObject().put("ok", true)
    }

    /** 检查更新：拉取 @updateUrl 指向的脚本，比较 @version */
    fun checkUpdate(id: String, fetch: (String) -> String?): JSONObject {
        val file = File(root, "$id.js")
        if (!file.exists()) return JSONObject().put("ok", false).put("error", "插件不存在")
        val local = parseHeader(file.readText())
        val url = local.optString("updateurl")
        if (url.isBlank()) return JSONObject().put("ok", false).put("error", "插件未声明 @updateUrl")
        val remoteText = fetch(url)
            ?: return JSONObject().put("ok", false).put("error", "拉取失败")
        val remote = parseHeader(remoteText)
        val hasUpdate = compareVersion(remote.optString("version"), local.optString("version")) > 0
        return JSONObject().put("ok", true).put("hasUpdate", hasUpdate)
            .put("plugin", findInfo(id))
            .put("remoteVersion", remote.optString("version"))
    }

    /** 原地更新：覆盖脚本，保留启用态与设置 */
    fun applyUpdate(id: String, fetch: (String) -> String?): JSONObject {
        val file = File(root, "$id.js")
        if (!file.exists()) return JSONObject().put("ok", false).put("error", "插件不存在")
        val url = parseHeader(file.readText()).optString("updateurl")
        if (url.isBlank()) return JSONObject().put("ok", false).put("error", "插件未声明 @updateUrl")
        val text = fetch(url)
            ?: return JSONObject().put("ok", false).put("error", "下载失败").put("fallbackUrl", url)
        val result = installText(text)
        if (result.optBoolean("ok")) result.put("plugin", findInfo(id))
        return result
    }

    /** 插件市场索引（配置里的地址，缺省返回空列表） */
    fun market(manifestUrl: String?): JSONObject {
        if (manifestUrl.isNullOrBlank()) {
            return JSONObject().put("ok", false).put("plugins", JSONArray())
                .put("error", "未配置插件市场地址")
        }
        return runCatching {
            val request = okhttp3.Request.Builder().url(manifestUrl)
                .header("User-Agent", "SPlayer-Next-Android")
                .build()
            val body = top.imsyy.splayernext.net.Http.client.newCall(request).execute().use {
                it.body?.string().orEmpty()
            }
            val json = runCatching { JSONObject(body) }.getOrNull()
            val plugins = json?.optJSONArray("plugins") ?: JSONArray(body)
            JSONObject().put("ok", true).put("plugins", plugins)
        }.getOrElse { error ->
            Log.w("plugin", "市场拉取失败: ${error.message}")
            JSONObject().put("ok", false).put("plugins", JSONArray())
                .put("error", error.message ?: "拉取失败")
        }
    }

    // ---------------------------------------------------------------------

    private fun readStore(): JSONObject =
        runCatching { JSONObject(store.readText()) }.getOrElse { JSONObject().put("version", 1) }

    private fun writeStore(data: JSONObject) {
        runCatching { store.writeText(data.toString()) }
            .onFailure { Log.w("plugin", "写入清单失败: ${it.message}") }
    }

    /** 解析头部 JSDoc */
    private fun parseHeader(text: String): JSONObject {
        val result = JSONObject()
        val head = text.take(4096)
        val pattern = Regex("""@(\w+)\s+([^\r\n*]+)""")
        pattern.findAll(head).forEach { match ->
            val key = match.groupValues[1].lowercase()
            val value = match.groupValues[2].trim()
            if (key in setOf(
                    "id", "name", "version", "author", "description", "homepage",
                    "updateurl", "changelog",
                )
            ) {
                if (!result.has(key)) result.put(key, value)
            }
        }
        return result
    }

    private fun normalizeId(value: String): String =
        value.lowercase()
            .replace(Regex("[^a-z0-9._-]"), "-")
            .trim('-', '.', '_')
            .take(64)
            .ifBlank { "plugin" }

    private fun fallbackId(name: String, text: String): String {
        val base = name.ifBlank { "script" }.lowercase().replace(Regex("[^a-z0-9._-]"), "-")
        return (base.take(40) + "-" + hashOf(text).take(8)).trim('-')
    }

    private fun findInfo(id: String): JSONObject? {
        val array = list()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            if (item.optJSONObject("manifest")?.optString("id") == id) return item
        }
        return null
    }

    /** 语义化版本比较：a > b 返回正数 */
    private fun compareVersion(a: String, b: String): Int {
        val left = a.split('.', '-').map { it.toIntOrNull() ?: 0 }
        val right = b.split('.', '-').map { it.toIntOrNull() ?: 0 }
        for (index in 0 until maxOf(left.size, right.size)) {
            val diff = left.getOrElse(index) { 0 } - right.getOrElse(index) { 0 }
            if (diff != 0) return diff
        }
        return 0
    }

    private fun hashOf(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    /** 兼容 gzip 压缩的脚本（部分插件分发为 base64 + gzip） */
    private fun decode(bytes: ByteArray): String {
        if (bytes.size > 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
            return GZIPInputStream(bytes.inputStream()).bufferedReader().readText()
        }
        val text = String(bytes, Charsets.UTF_8)
        if (text.startsWith("H4sI")) {
            return runCatching {
                GZIPInputStream(
                    java.util.Base64.getDecoder().decode(text.trim()).inputStream(),
                ).bufferedReader().readText()
            }.getOrDefault(text)
        }
        return text
    }
}
