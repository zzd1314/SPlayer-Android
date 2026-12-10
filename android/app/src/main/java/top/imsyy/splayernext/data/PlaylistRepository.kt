package top.imsyy.splayernext.data

import org.json.JSONObject
import top.imsyy.splayernext.library.LibraryRepository
import top.imsyy.splayernext.util.nowMs
import top.imsyy.splayernext.util.toJsonArray
import java.util.UUID

/**
 * 自建歌单
 *
 * 对应 electron/main/database/playlists.ts，只处理 type=local 的歌单，
 * 流媒体歌单由 StreamingRepository 负责，二者在渲染层统一呈现。
 */
class PlaylistRepository(
    private val db: AppDatabase,
    private val library: LibraryRepository,
) {

    /** 歌单列表（含曲目数） */
    suspend fun list(): Any {
        val rows = db.playlists().list().filter { it.type == "local" }
        val array = org.json.JSONArray()
        rows.forEach { entity ->
            val tracks = db.playlists().tracks(entity.id)
            val cover = firstCover(tracks.map { it.trackId })
            array.put(entity.toJson(tracks.size, cover))
        }
        return array
    }

    /** 歌单详情（含有序曲目） */
    suspend fun get(id: String): Any? {
        val entity = db.playlists().get(id) ?: return null
        val links = db.playlists().tracks(id)
        val ids = links.map { it.trackId }
        val tracks = if (ids.isEmpty()) emptyList() else db.tracks().byIds(ids)
        val byId = tracks.associateBy { it.id }
        val json = entity.toJson(links.size, firstCover(ids))
        json.put(
            "tracks",
            links.mapNotNull { byId[it.trackId] }.map { it.toTrackJson() }.toJsonArray(),
        )
        return json
    }

    /** 新建歌单 */
    suspend fun create(input: JSONObject): Any {
        val title = input.optString("title").trim()
        require(title.isNotEmpty()) { "歌单名称不能为空" }
        val now = nowMs()
        val entity = PlaylistEntity(
            id = "pl_${UUID.randomUUID()}",
            type = "local",
            title = title,
            description = input.optString("description").trim().ifEmpty { null },
            cover = input.optString("cover").ifEmpty { null },
            createdAt = now,
            updatedAt = now,
        )
        db.playlists().upsert(entity)
        return entity.toJson(0, entity.cover)
    }

    /** 更新歌单 */
    suspend fun update(id: String, input: JSONObject): Any? {
        val entity = db.playlists().get(id) ?: return null
        val next = entity.copy(
            title = input.optString("title").trim().ifEmpty { entity.title },
            description = if (input.has("description")) {
                input.optString("description").trim().ifEmpty { null }
            } else {
                entity.description
            },
            cover = if (input.has("cover")) input.optString("cover").ifEmpty { null } else entity.cover,
            updatedAt = nowMs(),
        )
        db.playlists().upsert(next)
        val count = db.playlists().tracks(id).size
        return next.toJson(count, next.cover)
    }

    /** 删除歌单 */
    suspend fun remove(id: String): Boolean {
        db.playlists().clearTracks(id)
        db.playlists().delete(id)
        return true
    }

    /** 添加曲目，返回实际新增数量 */
    suspend fun addTracks(id: String, trackIds: List<String>): Int {
        val playlist = db.playlists().get(id) ?: return 0
        if (playlist.type != "local") return 0
        val existing = db.playlists().tracks(id).map { it.trackId }.toSet()
        val valid = trackIds.distinct().filter { it !in existing && db.tracks().byIds(listOf(it)).isNotEmpty() }
        if (valid.isEmpty()) return 0
        var position = db.playlists().maxPosition(id) + 1
        val now = nowMs()
        db.playlists().insertTracks(
            valid.map {
                PlaylistTrackEntity(
                    playlistId = id,
                    trackId = it,
                    position = position++,
                    addedAt = now,
                )
            },
        )
        db.playlists().upsert(playlist.copy(updatedAt = now))
        return valid.size
    }

    /** 移除曲目 */
    suspend fun removeTracks(id: String, trackIds: List<String>): Int {
        if (trackIds.isEmpty()) return 0
        db.playlists().removeTracks(id, trackIds)
        db.playlists().get(id)?.let { db.playlists().upsert(it.copy(updatedAt = nowMs())) }
        return trackIds.size
    }

    /** 导入旧版歌单 */
    suspend fun importLegacy(records: org.json.JSONArray): Int {
        var count = 0
        for (index in 0 until records.length()) {
            val record = records.optJSONObject(index) ?: continue
            val title = record.optString("title").trim()
            if (title.isEmpty()) continue
            val now = nowMs()
            val entity = PlaylistEntity(
                id = "pl_${UUID.randomUUID()}",
                type = "local",
                title = title,
                description = null,
                cover = null,
                createdAt = record.optLong("createdAt", now),
                updatedAt = now,
            )
            db.playlists().upsert(entity)
            val ids = record.optJSONArray("trackIds")
            if (ids != null) {
                val list = (0 until ids.length()).map { ids.optString(it) }
                addTracks(entity.id, list)
            }
            count++
        }
        return count
    }

    /** 清空歌单（保留表结构） */
    suspend fun clear() {
        db.playlists().clear()
    }

    private suspend fun firstCover(ids: List<String>): String? {
        if (ids.isEmpty()) return null
        return db.tracks().byIds(ids).firstOrNull { !it.cover.isNullOrBlank() }?.cover
    }
}
