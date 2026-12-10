package top.imsyy.splayernext.util

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** 空 JSON 数组 */
fun jsonArrayOf(vararg values: Any?): JSONArray = JSONArray().apply { values.forEach { put(it) } }

/** 安全取字符串 */
fun JSONObject.str(key: String): String? = if (isNull(key)) null else optString(key).ifEmpty { null }

/** 安全取整型 */
fun JSONObject.intOrNull(key: String): Int? = if (has(key) && !isNull(key)) optInt(key) else null

/** 安全取长整型 */
fun JSONObject.longOrNull(key: String): Long? = if (has(key) && !isNull(key)) optLong(key) else null

/** JSON 数组转字符串列表 */
fun JSONArray.toStringList(): List<String> = buildList {
    for (index in 0 until length()) {
        val value = optString(index)
        if (value.isNotEmpty()) add(value)
    }
}

/** 字符串列表转 JSON 数组 */
fun Iterable<String>.toJsonArray(): JSONArray = JSONArray().also { array ->
    forEach { array.put(it) }
}

/**
 * 曲目 ID：与桌面端一致，取 sha256(path) 前 16 位十六进制
 * 保证同一批文件在两端生成的 ID 相同，歌单可互通
 */
fun trackIdOf(path: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(path.toByteArray())
    return digest.joinToString("") { "%02x".format(it) }.substring(0, 16)
}

/** 文件大小，读不到返回 0 */
fun File.sizeOrZero(): Long = runCatching { if (exists()) length() else 0L }.getOrDefault(0L)

/** 相对时间戳（毫秒） */
fun nowMs(): Long = System.currentTimeMillis()

/** 判断是否为网络地址 */
fun isRemoteUrl(value: String): Boolean =
    value.startsWith("http://") || value.startsWith("https://")

/** 判断是否为 content:// 或 file:// */
fun isAndroidUri(value: String): Boolean =
    value.startsWith("content://") || value.startsWith("file://") || value.startsWith("asset://")
