package top.imsyy.splayernext.data

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import top.imsyy.splayernext.net.Http
import top.imsyy.splayernext.util.nowMs
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 下载管理
 *
 * 沿用桌面端的两段式流程：先入队，轮到该任务时向渲染层索取真实地址
 * （download:resolve），渲染层解析完成后回传 download:submitResolution，
 * 原生侧再落盘。这样加密音源、临时签名等逻辑继续留在渲染层，原生只管下载。
 */
class DownloadRepository(
    private val context: Context,
    private val db: AppDatabase,
    private val config: ConfigRepository,
) {

    var onEvent: ((String, JSONObject) -> Unit)? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val calls = ConcurrentHashMap<String, Call>()
    private val requests = ConcurrentHashMap<String, JSONObject>()

    /** 下载目录 */
    fun getDir(): String {
        val custom = config.string("download.dir")
        val dir = if (!custom.isNullOrBlank() && custom.startsWith("file")) {
            File(android.net.Uri.parse(custom).path ?: custom)
        } else if (!custom.isNullOrBlank() && !custom.startsWith("content://")) {
            File(custom)
        } else {
            File(context.filesDir, "downloads")
        }
        if (!dir.exists()) dir.mkdirs()
        return dir.absolutePath
    }

    /** 设置下载目录（SAF 选择结果） */
    fun setDir(uri: String) {
        config.set("download.dir", uri)
    }

    /** 恢复默认目录 */
    fun resetDir(): String {
        config.set("download.dir", null)
        return getDir()
    }

    /** 入队单个任务 */
    fun start(request: JSONObject): JSONObject {
        val track = request.optJSONObject("track")
            ?: return JSONObject().put("ok", false).put("reason", "missing track")
        val taskId = "dl_${UUID.randomUUID()}"
        val quality = request.optString("qualityLevel", "hires")
        requests[taskId] = request
        scope.launch {
            db.downloads().upsert(
                DownloadTaskEntity(
                    taskId = taskId,
                    trackJson = track.toString(),
                    qualityLevel = quality,
                    status = "waiting",
                    createdAt = nowMs(),
                ),
            )
            emitState(taskId, "waiting")
            // 向渲染层索取真实地址
            emit(
                "download:resolve",
                JSONObject().put("taskId", taskId).put("track", track)
                    .put("qualityLevel", quality)
                    .put("usePlaybackForDownload", request.optBoolean("usePlaybackForDownload", false))
                    .put("tagOptions", request.optJSONObject("tagOptions") ?: JSONObject())
                    .put("lyricFileFormat", request.optString("lyricFileFormat", "lrc")),
            )
        }
        return JSONObject().put("ok", true).put("taskId", taskId)
    }

    /** 批量入队 */
    fun startMany(reqs: JSONArray): JSONArray {
        val results = JSONArray()
        for (index in 0 until reqs.length()) {
            val request = reqs.optJSONObject(index) ?: continue
            results.put(start(request))
        }
        return results
    }

    /** 渲染层回传地址后真正开始下载 */
    fun submitResolution(taskId: String, resolution: JSONObject) {
        val url = resolution.optString("url")
        if (url.isBlank()) {
            failResolution(taskId)
            return
        }
        scope.launch {
            runCatching {
                val task = db.downloads().get(taskId) ?: return@runCatching
                val track = JSONObject(task.trackJson)
                val ext = resolution.optString("declaredFormat")
                    .ifEmpty { url.substringBefore('?').substringAfterLast('.', "mp3") }
                val name = buildFileName(track, ext)
                val dir = File(getDir()).apply { mkdirs() }
                val target = File(dir, name)
                val tmp = File(dir, "$name.part")

                db.downloads().progress(taskId, 0, 0, "downloading")
                emitState(taskId, "downloading")

                val request = Request.Builder()
                    .url(url)
                    .header("User-Agent", "Mozilla/5.0 SPlayer-Next")
                    .build()
                val call = Http.client.newCall(request)
                calls[taskId] = call
                call.execute().use { response ->
                    if (!response.isSuccessful) error("HTTP ${response.code}")
                    val body = response.body ?: error("empty body")
                    val total = body.contentLength()
                    var received = 0L
                    var lastEmit = 0L
                    body.byteStream().use { input ->
                        tmp.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val read = input.read(buffer)
                                if (read <= 0) break
                                output.write(buffer, 0, read)
                                received += read
                                val now = nowMs()
                                if (now - lastEmit > 400) {
                                    lastEmit = now
                                    db.downloads().progress(taskId, received, total, "downloading")
                                    emitProgress(taskId, received, total)
                                }
                            }
                        }
                    }
                    if (target.exists()) target.delete()
                    tmp.renameTo(target)

                    // 歌词以同名 .lrc 落盘（Android 侧不做内嵌，避免破坏文件）
                    val lyricText = resolution.optString("lyricText")
                    if (lyricText.isNotBlank()) {
                        File(dir, name.substringBeforeLast('.') + ".lrc").writeText(lyricText)
                    }

                    // 入库，支持"立即播放已下载"
                    val entity = buildTrackEntity(
                        path = target.absolutePath,
                        mediaUri = android.net.Uri.fromFile(target).toString(),
                        title = track.optString("title"),
                        artist = track.optJSONArray("artists")?.optJSONObject(0)?.optString("name").orEmpty(),
                        album = track.optJSONObject("album")?.optString("name").orEmpty(),
                        albumArtist = null,
                        trackNo = null,
                        durationMs = track.optLong("duration", 0),
                        cover = track.optString("cover").ifEmpty { null },
                        file = target,
                        codec = ext.uppercase(),
                    )
                    db.tracks().upsert(listOf(entity))
                    db.downloads().finish(taskId, "done", null, nowMs())
                    emitState(taskId, "done")
                }
            }.onFailure { error ->
                db.downloads().finish(taskId, "error", error.message ?: "download failed", nowMs())
                emitState(taskId, "error")
            }.also {
                calls.remove(taskId)
                requests.remove(taskId)
            }
        }
    }

    /** 解析失败 */
    fun failResolution(taskId: String) {
        scope.launch {
            db.downloads().finish(taskId, "error", "resolve failed", nowMs())
            emitState(taskId, "error")
        }
    }

    /** 取消 */
    fun cancel(taskId: String): JSONObject {
        calls.remove(taskId)?.cancel()
        scope.launch {
            db.downloads().finish(taskId, "cancelled", null, nowMs())
            emitState(taskId, "cancelled")
        }
        return JSONObject().put("ok", true)
    }

    /** 重试 */
    fun retry(request: JSONObject): JSONObject = start(request)

    /** 移除记录 */
    fun remove(taskId: String): JSONObject {
        scope.launch { db.downloads().delete(taskId) }
        return JSONObject().put("ok", true)
    }

    /** 清空已完成 */
    fun clearFinished(): JSONObject {
        scope.launch { db.downloads().clearFinished() }
        return JSONObject().put("ok", true)
    }

    /** 任务列表 */
    suspend fun list(): JSONArray = JSONArray().apply {
        db.downloads().list().forEach { task ->
            put(
                JSONObject().apply {
                    put("taskId", task.taskId)
                    put("track", runCatching { JSONObject(task.trackJson) }.getOrNull())
                    put("qualityLevel", task.qualityLevel)
                    put("status", task.status)
                    put("received", task.received)
                    put("total", task.total)
                    task.filePath?.let { put("filePath", it) }
                    task.errorCode?.let { put("error", it) }
                    put("createdAt", task.createdAt)
                },
            )
        }
    }

    /** 查询某曲目的已下载文件 */
    suspend fun lookup(track: JSONObject): JSONObject? {
        val id = track.optString("id")
        val title = track.optString("title")
        val hit = db.downloads().list().firstOrNull { task ->
            task.status == "done" && runCatching {
                val saved = JSONObject(task.trackJson)
                (id.isNotEmpty() && saved.optString("id") == id) || saved.optString("title") == title
            }.getOrDefault(false)
        } ?: return null
        val path = hit.filePath ?: return null
        if (!File(path).exists()) return null
        return JSONObject().put("path", path).put("taskId", hit.taskId)
    }

    /** 生成文件名 */
    private fun buildFileName(track: JSONObject, ext: String): String {
        val title = track.optString("title").ifBlank { "未知歌曲" }
        val artist = track.optJSONArray("artists")?.optJSONObject(0)?.optString("name").orEmpty()
        val album = track.optJSONObject("album")?.optString("name").orEmpty()
        val template = config.string("download.filenameTemplate")
        val base = if (!template.isNullOrBlank()) {
            template.replace("{title}", title)
                .replace("{artist}", artist)
                .replace("{album}", album)
                .replace("{quality}", "")
        } else {
            listOf(title, artist).filter { it.isNotBlank() }.joinToString(" - ")
        }
        return sanitize(base) + "." + ext.trimStart('.')
    }

    private fun sanitize(value: String): String =
        value.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(120).ifBlank { "track" }

    private fun emit(channel: String, payload: JSONObject) {
        onEvent?.invoke(channel, payload)
    }

    private fun emitProgress(taskId: String, received: Long, total: Long) {
        emit(
            "download:progress",
            JSONObject().put("taskId", taskId).put("received", received).put("total", total),
        )
    }

    private fun emitState(taskId: String, status: String) {
        emit("download:state", JSONObject().put("taskId", taskId).put("status", status))
    }
}
