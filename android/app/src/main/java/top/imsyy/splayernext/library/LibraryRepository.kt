package top.imsyy.splayernext.library

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import top.imsyy.splayernext.data.AppDatabase
import top.imsyy.splayernext.data.ConfigRepository
import top.imsyy.splayernext.data.TrackEntity
import top.imsyy.splayernext.data.toTrackJson
import top.imsyy.splayernext.util.ipcFail
import top.imsyy.splayernext.util.ipcOk
import top.imsyy.splayernext.util.toJsonArray
import java.io.File

/**
 * 本地曲库
 *
 * 对应 electron/main/services/scanner.ts + database/queries.ts：
 * 扫描媒体库、维护 tracks 表、提供聚合与搜索查询。
 */
class LibraryRepository(
    private val context: Context,
    private val db: AppDatabase,
    private val config: ConfigRepository,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val scanner = MediaScanner(context)

    /** 扫描进度回调，由桥接层注入 */
    var onProgress: ((JSONObject) -> Unit)? = null

    @Volatile
    private var scanning = false
    private var scanJob: Job? = null

    /** 当前是否在扫描 */
    fun isScanning(): Boolean = scanning

    /**
     * 启动扫描
     * @param incremental 增量扫描时跳过 mtime/size 未变化的文件
     */
    fun scan(incremental: Boolean): JSONObject {
        if (scanning) return ipcOk()
        scanning = true
        scanJob = scope.launch {
            try {
                emitProgress("scanning", 0, 0, null)
                val found = mutableListOf<TrackEntity>()
                var scanned = 0
                var total = 0

                // 1. 系统媒体库
                found += scanner.scanMediaStore { current, all, name ->
                    scanned = current
                    total = maxOf(all, total)
                    emitProgress("scanning", current, all, name)
                }

                // 2. 用户通过 SAF 授权的目录
                val dirs = runCatching {
                    config.array("library.scanDirs")?.let { array ->
                        (0 until array.length()).mapNotNull { array.optString(it).ifEmpty { null } }
                    } ?: emptyList()
                }.getOrElse { emptyList() }
                for (dir in dirs) {
                    val uri = runCatching { Uri.parse(dir) }.getOrNull() ?: continue
                    if (uri.scheme != "content") continue
                    found += scanner.scanTree(uri) { current, all, name ->
                        emitProgress("scanning", scanned + current, total + all, name)
                    }
                }

                // 3. 增量：跳过未变化的
                val existing = db.tracks().fileRecords().associateBy { it.path }
                val upserts = if (incremental) {
                    found.filter { entity ->
                        val record = existing[entity.path]
                        record == null ||
                            record.mtime != entity.fileMtime ||
                            record.size != entity.fileSize
                    }
                } else {
                    found
                }

                if (upserts.isNotEmpty()) db.tracks().upsert(upserts)

                // 4. 清理已消失的文件
                val present = found.map { it.path }.toSet()
                val removed = existing.keys.filter { it !in present && it.isNotBlank() }
                if (removed.isNotEmpty()) db.tracks().deleteByPaths(removed)

                emitProgress("done", found.size, found.size, null)
            } catch (error: Exception) {
                emitProgress("error", 0, 0, error.message)
            } finally {
                scanning = false
            }
        }
        return ipcOk()
    }

    /** 取消扫描 */
    fun cancelScan(): JSONObject {
        scanJob?.cancel()
        scanJob = null
        scanning = false
        emitProgress("done", 0, 0, null)
        return ipcOk()
    }

    private fun emitProgress(phase: String, scanned: Int, total: Int, current: String?) {
        val payload = JSONObject().apply {
            put("phase", phase)
            put("scanned", scanned)
            put("total", total)
            if (current != null) put("current", current)
        }
        onProgress?.invoke(payload)
    }

    /** 全部曲目 */
    suspend fun getTracks(): JSONObject =
        ipcOk(db.tracks().all().map { it.toTrackJson() }.toJsonArray())

    /** 曲目数量 */
    suspend fun getTrackCount(): JSONObject = ipcOk(db.tracks().count())

    /** 按 ID 批量取 */
    suspend fun getTracksByIds(ids: List<String>): JSONObject =
        ipcOk(db.tracks().byIds(ids).map { it.toTrackJson() }.toJsonArray())

    /** 专辑聚合 */
    suspend fun getAlbums(): JSONObject {
        val groups = LinkedHashMap<String, MutableList<TrackEntity>>()
        db.tracks().all().forEach { track ->
            val album = track.album?.takeIf { it.isNotBlank() } ?: return@forEach
            groups.getOrPut(album) { mutableListOf() }.add(track)
        }
        val array = JSONArray()
        groups.entries
            .sortedBy { it.key.lowercase() }
            .forEach { (name, list) ->
                array.put(
                    JSONObject().apply {
                        put("name", name)
                        put("artist", firstArtist(list.first()))
                        put("trackCount", list.size)
                        list.firstOrNull { !it.cover.isNullOrBlank() }?.cover?.let { put("cover", it) }
                    },
                )
            }
        return ipcOk(array)
    }

    /** 歌手聚合 */
    suspend fun getArtists(): JSONObject {
        val groups = LinkedHashMap<String, MutableList<TrackEntity>>()
        db.tracks().all().forEach { track ->
            val names = runCatching { JSONArray(track.artists) }.getOrElse { JSONArray() }
            for (index in 0 until names.length()) {
                val name = names.optJSONObject(index)?.optString("name").orEmpty()
                if (name.isNotBlank()) groups.getOrPut(name) { mutableListOf() }.add(track)
            }
        }
        val array = JSONArray()
        groups.entries
            .sortedBy { it.key.lowercase() }
            .forEach { (name, list) ->
                array.put(
                    JSONObject().apply {
                        put("name", name)
                        put("trackCount", list.size)
                        list.firstOrNull { !it.cover.isNullOrBlank() }?.cover?.let { put("cover", it) }
                    },
                )
            }
        return ipcOk(array)
    }

    /** 某专辑曲目 */
    suspend fun getAlbumTracks(album: String): JSONObject =
        ipcOk(db.tracks().byAlbum(album).map { it.toTrackJson() }.toJsonArray())

    /** 某歌手曲目 */
    suspend fun getArtistTracks(artist: String): JSONObject =
        ipcOk(db.tracks().byArtist(artist).map { it.toTrackJson() }.toJsonArray())

    /** 搜索 */
    suspend fun searchTracks(query: String): JSONObject =
        ipcOk(db.tracks().search(query).map { it.toTrackJson() }.toJsonArray())

    /** 搜索窗分组结果 */
    suspend fun quickSearch(keyword: String): JSONObject {
        val tracks = db.tracks().search(keyword)
        val albums = JSONArray()
        val artists = JSONArray()
        val albumSeen = HashSet<String>()
        val artistSeen = HashSet<String>()
        tracks.forEach { track ->
            val album = track.album
            if (!album.isNullOrBlank() && albumSeen.add(album)) {
                albums.put(
                    JSONObject().apply {
                        put("name", album)
                        put("artist", firstArtist(track))
                        put("trackCount", 1)
                        track.cover?.let { put("cover", it) }
                    },
                )
            }
            runCatching { JSONArray(track.artists) }.getOrNull()?.let { names ->
                for (index in 0 until names.length()) {
                    val name = names.optJSONObject(index)?.optString("name").orEmpty()
                    if (name.isNotBlank() && artistSeen.add(name)) {
                        artists.put(
                            JSONObject().apply {
                                put("name", name)
                                put("trackCount", 1)
                                track.cover?.let { put("cover", it) }
                            },
                        )
                    }
                }
            }
        }
        return ipcOk(
            JSONObject().apply {
                put("tracks", tracks.map { it.toTrackJson() }.toJsonArray())
                put("albums", albums)
                put("artists", artists)
            },
        )
    }

    /** 随机单曲 */
    suspend fun getRandomTrack(): JSONObject {
        val track = db.tracks().random() ?: return ipcOk(null)
        return ipcOk(track.toTrackJson())
    }

    /** 随机多曲 */
    suspend fun getRandomTracks(limit: Int): JSONObject =
        ipcOk(db.tracks().randomMany(limit).map { it.toTrackJson() }.toJsonArray())

    /** 删除曲目 */
    suspend fun deleteTracks(paths: List<String>): JSONObject {
        var deleted = 0
        var failed = 0
        paths.forEach { path ->
            val ok = runCatching {
                when {
                    path.startsWith("content://") -> context.contentResolver.delete(Uri.parse(path), null, null) >= 0
                    else -> File(path).delete()
                }
            }.getOrDefault(false)
            if (ok) deleted++ else failed++
        }
        db.tracks().deleteByPaths(paths)
        return ipcOk(JSONObject().put("deleted", deleted).put("failed", failed))
    }

    /** 读取可编辑标签 */
    suspend fun readTags(path: String): JSONObject = ipcOk(scanner.readTags(path))

    /** 写入标签（Android 走 MediaStore 更新） */
    suspend fun writeTags(edits: JSONArray): JSONObject {
        val outcomes = JSONArray()
        for (index in 0 until edits.length()) {
            val edit = edits.optJSONObject(index) ?: continue
            val path = edit.optString("path")
            val fields = edit.optJSONObject("fields") ?: JSONObject()
            val uri = runCatching { Uri.parse(path) }.getOrNull()
            var ok = false
            if (uri != null && path.startsWith("content://")) {
                val values = android.content.ContentValues()
                fields.optString("title").takeIf { it.isNotBlank() }?.let {
                    values.put(android.provider.MediaStore.Audio.Media.TITLE, it)
                }
                fields.optString("artist").takeIf { it.isNotBlank() }?.let {
                    values.put(android.provider.MediaStore.Audio.Media.ARTIST, it)
                }
                fields.optString("album").takeIf { it.isNotBlank() }?.let {
                    values.put(android.provider.MediaStore.Audio.Media.ALBUM, it)
                }
                fields.optInt("year", 0).takeIf { it > 0 }?.let {
                    values.put(android.provider.MediaStore.Audio.Media.YEAR, it)
                }
                ok = runCatching { context.contentResolver.update(uri, values, null, null) > 0 }
                    .getOrDefault(false)
            }
            if (ok) {
                val entity = db.tracks().byPaths(listOf(path)).firstOrNull()
                if (entity != null) {
                    val updated = entity.copy(
                        title = fields.optString("title").ifBlank { entity.title },
                        artists = fields.optString("artist").ifBlank { entity.artists },
                        album = fields.optString("album").ifBlank { entity.album },
                    )
                    db.tracks().upsert(listOf(updated))
                }
            }
            outcomes.put(
                JSONObject().apply {
                    put("path", path)
                    put("success", ok)
                    if (!ok) put("error", "Android 仅支持修改媒体库元数据")
                },
            )
        }
        return ipcOk(outcomes)
    }

    /** 新增 SAF 目录 */
    fun addScanDir(dir: String): JSONObject {
        val array = config.array("library.scanDirs") ?: JSONArray()
        val list = (0 until array.length()).map { array.optString(it) }.toMutableList()
        if (dir.isNotBlank() && dir !in list) list.add(dir)
        config.set("library.scanDirs", JSONArray(list))
        return ipcOk(dir)
    }

    /** 移除扫描目录 */
    suspend fun removeScanDir(dir: String): JSONObject {
        val array = config.array("library.scanDirs") ?: JSONArray()
        val list = (0 until array.length())
            .map { array.optString(it) }
            .filter { it != dir }
        config.set("library.scanDirs", JSONArray(list))
        db.tracks().deleteByPrefix(dir)
        return ipcOk()
    }

    /** 已配置的扫描目录 */
    fun getScanDirs(): JSONObject {
        val array = config.array("library.scanDirs") ?: JSONArray()
        return ipcOk(JSONArray((0 until array.length()).map { array.optString(it) }))
    }

    private fun firstArtist(track: TrackEntity): String =
        runCatching { JSONArray(track.artists).optJSONObject(0)?.optString("name") }.getOrNull()
            ?: "未知歌手"
}
