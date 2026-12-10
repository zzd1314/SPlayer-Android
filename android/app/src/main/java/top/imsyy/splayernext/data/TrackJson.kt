package top.imsyy.splayernext.data

import org.json.JSONArray
import org.json.JSONObject
import top.imsyy.splayernext.util.intOrNull
import top.imsyy.splayernext.util.longOrNull
import top.imsyy.splayernext.util.nowMs
import top.imsyy.splayernext.util.sizeOrZero
import top.imsyy.splayernext.util.str
import top.imsyy.splayernext.util.trackIdOf
import java.io.File

/**
 * 数据库记录 ↔ 渲染层 Track 结构
 *
 * 字段名严格对齐 shared/types/player.ts 的 Track 接口，
 * 这样原项目的 SongList / PlayerBar / 队列等组件无需改动。
 */

/** TrackEntity → Track JSON */
fun TrackEntity.toTrackJson(): JSONObject {
    val artistsJson = runCatching { JSONArray(artists) }.getOrElse { JSONArray() }
    val coverUrl = cover
    return JSONObject().apply {
        put("id", id)
        put("source", "local")
        put("path", path)
        cuePath?.let { put("cuePath", it) }
        cueAudioPath?.let { put("cueAudioPath", it) }
        cueStartMs?.let { put("cueStartMs", it) }
        cueEndMs?.let { put("cueEndMs", it) }
        put("title", title)
        put("artists", artistsJson)
        album?.let { put("album", JSONObject().put("name", it).apply { coverUrl?.let { c -> put("cover", c) } }) }
        track?.let { put("track", it) }
        put("duration", duration)
        coverUrl?.let { put("cover", it) }
        if (mediaUri != null) put("mediaId", mediaUri)
        put("fileSize", fileSize)
        fileMtime?.let { put("mtime", it) }
        fileCtime?.let { put("ctime", it) }
        val quality = JSONObject()
        var hasQuality = false
        sampleRate?.let { quality.put("sampleRate", it); hasQuality = true }
        channels?.let { quality.put("channels", it); hasQuality = true }
        bitsPerSample?.let { quality.put("bitsPerSample", it); hasQuality = true }
        bitRate?.let { quality.put("bitRate", it); hasQuality = true }
        codec?.let { quality.put("codec", it); hasQuality = true }
        if (hasQuality) put("quality", quality)
    }
}

/** 播放历史里保存的 Track 快照 */
fun String.toTrackJsonOrNull(): JSONObject? = runCatching { JSONObject(this) }.getOrNull()

/** 构造本地曲目记录（扫描与标签编辑共用） */
fun buildTrackEntity(
    path: String,
    mediaUri: String?,
    title: String,
    artist: String,
    album: String,
    albumArtist: String?,
    trackNo: Int?,
    durationMs: Long,
    cover: String?,
    file: File?,
    codec: String? = null,
    sampleRate: Int? = null,
    bitRate: Int? = null,
    channels: Int? = null,
    bitsPerSample: Int? = null,
): TrackEntity {
    val artists = JSONArray().apply {
        artist.split('/', '、', ';', '&')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "<unknown>" }
            .forEach { put(JSONObject().put("name", it)) }
        if (length() == 0) put(JSONObject().put("name", "未知歌手"))
    }
    return TrackEntity(
        id = trackIdOf(path),
        path = path,
        title = title.ifBlank { file?.name ?: path },
        track = trackNo,
        artists = artists.toString(),
        album = album.ifBlank { null },
        duration = durationMs,
        cover = cover,
        mediaUri = mediaUri,
        codec = codec,
        sampleRate = sampleRate,
        bitRate = bitRate,
        channels = channels,
        bitsPerSample = bitsPerSample,
        fileSize = file?.sizeOrZero() ?: 0L,
        fileMtime = file?.lastModified(),
        fileCtime = file?.lastModified(),
        scannedAt = nowMs(),
    )
}

/** 歌单 JSON（含曲目数量） */
fun PlaylistEntity.toJson(trackCount: Int, cover: String?): JSONObject = JSONObject().apply {
    put("id", id)
    put("type", type)
    put("title", title)
    description?.let { put("description", it) }
    (cover ?: this@toJson.cover)?.let { put("cover", it) }
    put("trackCount", trackCount)
    put("createdAt", createdAt)
    put("updatedAt", updatedAt)
}

/** 从 Track JSON 中读取关键字段 */
fun JSONObject.trackId(): String = optString("id")
fun JSONObject.trackSource(): String = optString("source", "local")
fun JSONObject.trackTitle(): String = optString("title")
fun JSONObject.trackDuration(): Long = longOrNull("duration") ?: 0L
fun JSONObject.trackAlbumName(): String? = optJSONObject("album")?.str("name")
fun JSONObject.trackArtistName(): String? =
    optJSONArray("artists")?.optJSONObject(0)?.str("name")

/** 曲目指纹：用于歌词匹配缓存（标题 + 歌手 + 时长档） */
fun JSONObject.lyricFingerprint(): String {
    val title = trackTitle().lowercase().trim()
    val artist = (trackArtistName() ?: "").lowercase().trim()
    val seconds = (trackDuration() / 1000).toInt()
    return "$title|$artist|$seconds"
}

/** 读取曲目数量等聚合信息用 */
fun TrackEntity.trackNumber(): Int? = track

