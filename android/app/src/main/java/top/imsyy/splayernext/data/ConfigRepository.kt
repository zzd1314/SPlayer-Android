package top.imsyy.splayernext.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 配置仓库
 *
 * 对应桌面端 electron-store 维护的 SystemConfig：整份 JSON 落盘，
 * 支持 dot path 读写，读取时与内置默认值深合并，保证升级后新增字段自动出现。
 */
class ConfigRepository(private val context: Context) {

    private val file = File(context.filesDir, "config.json")

    /** 内置默认值（随包放在 assets/defaults/system-config.json） */
    private val defaults: JSONObject = runCatching {
        context.assets.open("defaults/system-config.json").bufferedReader().use { it.readText() }
    }.map { JSONObject(it) }.getOrElse { JSONObject() }

    /** 用户覆盖项 */
    private var data: JSONObject = load()

    private fun load(): JSONObject = runCatching {
        if (file.exists()) JSONObject(file.readText()) else JSONObject()
    }.getOrElse { JSONObject() }

    /** 落盘：先写临时文件再替换，避免掉电写坏 */
    @Synchronized
    private fun persist() {
        runCatching {
            val tmp = File(file.parentFile, "config.json.tmp")
            tmp.writeText(data.toString())
            if (file.exists()) file.delete()
            tmp.renameTo(file)
        }
    }

    /** 完整配置（默认值 + 用户覆盖） */
    @Synchronized
    fun getAll(): JSONObject = deepMerge(JSONObject(defaults.toString()), data)

    /** 读取单个字段 */
    @Synchronized
    fun get(path: String): Any? {
        val value = getByPath(data, path)
        return value ?: getByPath(defaults, path)
    }

    /** 写入单个字段 */
    @Synchronized
    fun set(path: String, value: Any?): Boolean {
        setByPath(data, path, value)
        persist()
        return true
    }

    /** 重置为默认值 */
    @Synchronized
    fun reset(): JSONObject {
        data = JSONObject()
        persist()
        return getAll()
    }

    /** 整体替换（导入备份） */
    @Synchronized
    fun replaceAll(next: JSONObject): JSONObject {
        data = next
        persist()
        return getAll()
    }

    /** 读取字符串 */
    fun string(path: String, fallback: String? = null): String? =
        get(path) as? String ?: fallback

    /** 读取布尔 */
    fun bool(path: String, fallback: Boolean = false): Boolean =
        get(path) as? Boolean ?: fallback

    /** 读取整数 */
    fun int(path: String, fallback: Int = 0): Int =
        (get(path) as? Number)?.toInt() ?: fallback

    /** 读取浮点 */
    fun double(path: String, fallback: Double = 0.0): Double =
        (get(path) as? Number)?.toDouble() ?: fallback

    /** 读取对象 */
    fun obj(path: String): JSONObject? = get(path) as? JSONObject

    /** 读取数组 */
    fun array(path: String): JSONArray? = get(path) as? JSONArray

    companion object {

        /** 深合并：base 为底，override 覆盖 */
        fun deepMerge(base: JSONObject, override: JSONObject): JSONObject {
            val keys = override.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val next = override.opt(key)
                val current = base.opt(key)
                if (next is JSONObject && current is JSONObject) {
                    deepMerge(current, next)
                } else {
                    base.put(key, next)
                }
            }
            return base
        }

        /** dot path 读取 */
        fun getByPath(root: Any?, path: String): Any? {
            var cur: Any? = root
            for (key in path.split('.')) {
                cur = when (cur) {
                    is JSONObject -> if (cur.has(key)) cur.opt(key) else return null
                    is Map<*, *> -> cur[key] ?: return null
                    else -> return null
                }
            }
            return cur
        }

        /** dot path 写入，缺失的中间对象自动补齐 */
        fun setByPath(root: JSONObject, path: String, value: Any?) {
            val keys = path.split('.')
            if (keys.any { it == "__proto__" || it == "constructor" || it == "prototype" }) return
            var cur = root
            for (index in 0 until keys.size - 1) {
                val key = keys[index]
                val child = cur.optJSONObject(key)
                cur = if (child != null) {
                    child
                } else {
                    JSONObject().also { cur.put(key, it) }
                }
            }
            cur.put(keys.last(), value ?: JSONObject.NULL)
        }
    }
}
