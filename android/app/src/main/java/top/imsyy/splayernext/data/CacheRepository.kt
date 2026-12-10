package top.imsyy.splayernext.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import top.imsyy.splayernext.net.Http
import top.imsyy.splayernext.util.nowMs
import java.io.File
import java.security.MessageDigest

/**
 * 缓存管理
 *
 * 对应 electron/main/ipc/cache.ts 的目录统计与清理，
 * 以及 songCache 服务的音频缓存（cache:song:*）。
 */
class CacheRepository(
    private val context: Context,
    private val db: AppDatabase,
) {

    private val cacheRoot: File = File(context.filesDir, "cache").apply { mkdirs() }
    private val songDir: File = File(cacheRoot, "songs").apply { mkdirs() }

    /** 各类缓存占用 */
    suspend fun stats(): JSONArray = withContext(Dispatchers.IO) {
        val array = JSONArray()
        array.put(entry("covers", "file", File(context.filesDir, "media/covers")))
        array.put(entry("backgrounds", "file", File(context.filesDir, "media/backgrounds")))
        array.put(entry("songs", "file", songDir))
        array.put(entry("cache", "file", cacheRoot))
        array.put(
            JSONObject().apply {
                put("id", "lyric")
                put("kind", "db")
                put("path", "library.db · lyric_cache")
                put("size", db.lyrics().cacheCount() * 1024L)
            },
        )
        array
    }

    private fun entry(id: String, kind: String, dir: File): JSONObject = JSONObject().apply {
        put("id", id)
        put("kind", kind)
        put("path", dir.absolutePath)
        put("size", dirSize(dir))
    }

    private fun dirSize(dir: File): Long {
        if (!dir.exists()) return 0
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    /** 清理指定类别 */
    suspend fun clear(id: String) = withContext(Dispatchers.IO) {
        when (id) {
            "covers" -> File(context.filesDir, "media/covers").clearDir()
            "backgrounds" -> File(context.filesDir, "media/backgrounds").clearDir()
            "songs", "cache" -> songDir.clearDir()
            "lyric" -> db.lyrics().clearCache()
            "lyricTTML", "lyricMatch" -> db.lyrics().clearMatches()
            else -> cacheRoot.clearDir()
        }
    }

    /** 查缓存命中 */
    suspend fun lookup(key: String): JSONObject? {
        val row = db.songCache().get(key) ?: return null
        val file = File(songDir, row.filename)
        if (!file.exists()) return null
        db.songCache().touch(key, nowMs())
        return JSONObject().apply {
            put("path", file.absolutePath)
            put("url", "https://appassets.androidplatform.net/cache/songs/${row.filename}")
            put("size", row.size)
            put("mime", row.mime)
        }
    }

    /** 下载并缓存音频 */
    suspend fun fetch(key: String, source: String, url: String): JSONObject? = withContext(Dispatchers.IO) {
        if (url.isBlank()) return@withContext null
        val name = sha1(key) + guessExt(url)
        val target = File(songDir, name)
        if (target.exists() && target.length() > 0) {
            return@withContext JSONObject().put("path", target.absolutePath)
        }
        val request = Request.Builder().url(url).header("User-Agent", "SPlayer-Next").build()
        val response = runCatching { Http.client.newCall(request).execute() }.getOrNull()
            ?: return@withContext null
        response.use { res ->
            if (!res.isSuccessful) return@withContext null
            val body = res.body ?: return@withContext null
            val tmp = File(songDir, "$name.tmp")
            body.byteStream().use { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
            }
            if (target.exists()) target.delete()
            tmp.renameTo(target)
            db.songCache().put(
                SongCacheEntity(
                    cacheKey = key,
                    source = source,
                    filename = name,
                    size = target.length(),
                    mime = res.header("Content-Type"),
                    cachedAt = nowMs(),
                    lastUsedAt = nowMs(),
                ),
            )
        }
        JSONObject().put("path", target.absolutePath)
    }

    private fun sha1(value: String): String =
        MessageDigest.getInstance("SHA-1").digest(value.toByteArray())
            .joinToString("") { "%02x".format(it) }

    private fun guessExt(url: String): String {
        val path = url.substringBefore('?').substringAfterLast('/', "")
        val ext = path.substringAfterLast('.', "").lowercase()
        return if (ext in setOf("mp3", "flac", "m4a", "aac", "ogg", "opus", "wav")) ".$ext" else ".mp3"
    }

    private fun File.clearDir() {
        if (!exists()) return
        listFiles()?.forEach { runCatching { it.deleteRecursively() } }
    }
}
