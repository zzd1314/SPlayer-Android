package top.imsyy.splayernext.library

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import org.json.JSONObject
import top.imsyy.splayernext.data.TrackEntity
import top.imsyy.splayernext.data.buildTrackEntity
import top.imsyy.splayernext.util.nowMs
import java.io.File

/**
 * 媒体扫描器
 *
 * Android 没有"遍历目录"的通用权限，等价能力是 MediaStore：
 * 系统媒体库已经索引了全部音频，扫描时按 IS_MUSIC 过滤后读取标签。
 * 额外支持用户通过 SAF 授权的目录（DocumentsContract 递归），
 * 用于收纳不在系统媒体库里的文件（例如下载目录）。
 */
class MediaScanner(private val context: Context) {

    /** 封面缓存目录 */
    private val coverDir: File = File(context.filesDir, "media/covers").apply { mkdirs() }

    /** 需要跳过的超短音频（提示音等） */
    private val minDurationMs = 5_000L

    /**
     * 扫描系统媒体库
     * @param onProgress 进度回调（scanned/total/current）
     * @returns 扫描到的曲目
     */
    fun scanMediaStore(onProgress: (Int, Int, String?) -> Unit): List<TrackEntity> {
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.ALBUM_ID,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.DATE_MODIFIED,
            MediaStore.Audio.Media.TRACK,
            MediaStore.Audio.Media.MIME_TYPE,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.DATA,
        )
        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
        val result = mutableListOf<TrackEntity>()
        val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI

        val cursor = runCatching {
            context.contentResolver.query(collection, projection, selection, null, null)
        }.getOrNull() ?: return emptyList()

        val total = cursor.count
        var scanned = 0
        cursor.use { c ->
            while (c.moveToNext()) {
                scanned++
                val name = c.getStringOrNull(c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME))
                onProgress(scanned, total, name)
                val id = c.getLong(c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID))
                val duration = c.getLong(c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION))
                if (duration in 1 until minDurationMs) continue
                val uri = android.content.ContentUris.withAppendedId(collection, id)
                val filePath = c.getStringOrNull(c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA))
                val displayPath = filePath ?: uri.toString()
                val title = c.getStringOrNull(c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE))
                    ?: name?.substringBeforeLast('.') ?: displayPath
                val artist = c.getStringOrNull(c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)) ?: ""
                val album = c.getStringOrNull(c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)) ?: ""
                val trackNo = c.getInt(c.getColumnIndexOrThrow(MediaStore.Audio.Media.TRACK)).takeIf { it > 0 }
                val mime = c.getStringOrNull(c.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE))
                val size = c.getLong(c.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE))
                val modified = c.getLong(c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_MODIFIED)) * 1000

                val cover = extractCover(uri, displayPath)
                val entity = buildTrackEntity(
                    path = displayPath,
                    mediaUri = uri.toString(),
                    title = title,
                    artist = artist,
                    album = album,
                    albumArtist = null,
                    trackNo = trackNo,
                    durationMs = duration,
                    cover = cover,
                    file = null,
                    codec = codecOf(mime, displayPath),
                ).copy(fileSize = size, fileMtime = modified, fileCtime = modified, scannedAt = nowMs())
                result.add(entity)
            }
        }
        return result
    }

    /**
     * 扫描 SAF 授权的目录
     * @param treeUri 目录 URI
     * @param onProgress 进度回调
     */
    fun scanTree(treeUri: Uri, onProgress: (Int, Int, String?) -> Unit): List<TrackEntity> {
        val resolver = context.contentResolver
        val rootId = android.provider.DocumentsContract.getTreeDocumentId(treeUri)
        val children = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, rootId)
        val files = mutableListOf<TreeFile>()

        fun walk(dirUri: Uri, depth: Int) {
            if (depth > 12) return
            val projection = arrayOf(
                android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE,
                android.provider.DocumentsContract.Document.COLUMN_SIZE,
                android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            )
            runCatching {
                resolver.query(dirUri, projection, null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        val docId = c.getString(0)
                        val name = c.getString(1) ?: continue
                        val mime = c.getString(2) ?: ""
                        val childUri = android.provider.DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                        if (mime == android.provider.DocumentsContract.Document.MIME_TYPE_DIR) {
                            val childDir = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
                            walk(childDir, depth + 1)
                        } else if (mime.startsWith("audio/") || name.isAudioName()) {
                            val sizeIdx = c.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_SIZE)
                            val modifiedIdx = c.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                            val size = if (sizeIdx >= 0 && !c.isNull(sizeIdx)) c.getLong(sizeIdx) else 0L
                            val modified = if (modifiedIdx >= 0 && !c.isNull(modifiedIdx)) c.getLong(modifiedIdx) else 0L
                            files.add(TreeFile(childUri, name, size, modified))
                        }
                    }
                }
            }
        }
        walk(children, 0)

        val result = mutableListOf<TrackEntity>()
        files.forEachIndexed { index, file ->
            onProgress(index + 1, files.size, file.name)
            val meta = readMetadata(file.uri)
            val cover = extractCover(file.uri, file.uri.toString())
            val mtime = file.lastModified.takeIf { it > 0 }
            result.add(
                buildTrackEntity(
                    path = file.uri.toString(),
                    mediaUri = file.uri.toString(),
                    title = meta.title ?: file.name.substringBeforeLast('.'),
                    artist = meta.artist ?: "",
                    album = meta.album ?: "",
                    albumArtist = null,
                    trackNo = meta.track,
                    durationMs = meta.duration,
                    cover = cover,
                    file = null,
                    codec = codecOf(meta.mime, file.name),
                ).copy(
                    fileSize = if (file.size > 0) file.size else meta.size,
                    fileMtime = mtime,
                    fileCtime = mtime,
                    scannedAt = nowMs(),
                ),
            )
        }
        return result
    }

    private data class TreeFile(val uri: Uri, val name: String, val size: Long, val lastModified: Long)

    /** 读取标签 */
    fun readTags(uri: String): JSONObject {
        val meta = readMetadata(Uri.parse(uri))
        return JSONObject().apply {
            put("title", meta.title ?: "")
            put("artist", meta.artist ?: "")
            put("album", meta.album ?: "")
            put("albumArtist", meta.albumArtist ?: "")
            put("year", meta.year ?: 0)
            put("genre", meta.genre ?: "")
            put("track", meta.track ?: 0)
            put("disc", 0)
            put("comment", "")
            put("lyrics", meta.lyrics ?: "")
        }
    }

    /** 单曲元数据 */
    data class Meta(
        val title: String? = null,
        val artist: String? = null,
        val album: String? = null,
        val albumArtist: String? = null,
        val year: Int? = null,
        val genre: String? = null,
        val track: Int? = null,
        val duration: Long = 0,
        val size: Long = 0,
        val mime: String? = null,
        val lyrics: String? = null,
    )

    /** 用 MediaMetadataRetriever 读取标签 */
    fun readMetadata(uri: Uri): Meta {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            fun value(key: Int): String? = retriever.extractMetadata(key)?.trim()?.ifEmpty { null }
            val duration = value(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val track = value(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)
                ?.substringBefore('/')?.toIntOrNull()
            Meta(
                title = value(MediaMetadataRetriever.METADATA_KEY_TITLE),
                artist = value(MediaMetadataRetriever.METADATA_KEY_ARTIST),
                album = value(MediaMetadataRetriever.METADATA_KEY_ALBUM),
                albumArtist = value(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST),
                year = value(MediaMetadataRetriever.METADATA_KEY_YEAR)?.toIntOrNull(),
                genre = value(MediaMetadataRetriever.METADATA_KEY_GENRE),
                track = track,
                duration = duration,
                mime = value(MediaMetadataRetriever.METADATA_KEY_MIMETYPE),
                lyrics = null,
            )
        } catch (_: Exception) {
            Meta()
        } finally {
            runCatching { retriever.release() }
        }
    }

    /** 抽取内嵌封面到缓存目录，返回可被 WebView 访问的 URL */
    fun extractCover(uri: Uri, key: String): String? {
        val target = File(coverDir, "${key.hashCode().toUInt().toString(16)}.jpg")
        if (target.exists() && target.length() > 0) return coverUrl(target)
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val bytes = retriever.embeddedPicture ?: return null
            target.writeBytes(bytes)
            coverUrl(target)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    /** 封面 URL：走 WebViewAssetLoader 的 /media/ 路径 */
    private fun coverUrl(file: File): String =
        "https://appassets.androidplatform.net/media/covers/${file.name}"

    /** MIME / 扩展名 → 编码名 */
    private fun codecOf(mime: String?, path: String): String? {
        val ext = path.substringAfterLast('.', "").lowercase()
        return when {
            ext == "flac" -> "FLAC"
            ext == "mp3" -> "MP3"
            ext == "m4a" || ext == "aac" -> "AAC"
            ext == "wav" -> "WAV"
            ext == "ogg" || ext == "oga" -> "Vorbis"
            ext == "opus" -> "Opus"
            ext == "ape" -> "APE"
            ext == "wma" -> "WMA"
            ext == "aiff" || ext == "aif" -> "AIFF"
            ext == "dsf" -> "DSD"
            mime?.contains("flac") == true -> "FLAC"
            mime?.contains("mpeg") == true -> "MP3"
            else -> ext.uppercase().ifEmpty { null }
        }
    }

    private fun String.isAudioName(): Boolean {
        val ext = substringAfterLast('.', "").lowercase()
        return ext in setOf("mp3", "flac", "wav", "aac", "m4a", "ogg", "opus", "ape", "wma", "aiff", "aif", "dsf", "dff")
    }

    private fun android.database.Cursor.getStringOrNull(index: Int): String? =
        if (index >= 0 && !isNull(index)) getString(index) else null
}
