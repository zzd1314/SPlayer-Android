package top.imsyy.splayernext.data

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction

/**
 * 曲目表
 *
 * 列与桌面端 library.db 的 tracks 表保持一致，
 * 便于后续做「桌面曲库导出 → 安卓导入」的迁移。
 */
@Entity(
    tableName = "tracks",
    indices = [Index("title"), Index("album"), Index("path", unique = true)],
)
data class TrackEntity(
    @PrimaryKey val id: String,
    val path: String,
    @ColumnInfo(name = "cue_path") val cuePath: String? = null,
    @ColumnInfo(name = "cue_audio_path") val cueAudioPath: String? = null,
    @ColumnInfo(name = "cue_start_ms") val cueStartMs: Long? = null,
    @ColumnInfo(name = "cue_end_ms") val cueEndMs: Long? = null,
    val title: String,
    val track: Int? = null,
    /** JSON 数组：[{"name":"..."}] */
    val artists: String = "[]",
    val album: String? = null,
    val duration: Long,
    val cover: String? = null,
    /** 播放用 URI（content:// 或 file://） */
    @ColumnInfo(name = "media_uri") val mediaUri: String? = null,
    val codec: String? = null,
    @ColumnInfo(name = "sample_rate") val sampleRate: Int? = null,
    @ColumnInfo(name = "bit_rate") val bitRate: Int? = null,
    val channels: Int? = null,
    @ColumnInfo(name = "bits_per_sample") val bitsPerSample: Int? = null,
    @ColumnInfo(name = "file_size") val fileSize: Long,
    @ColumnInfo(name = "file_mtime") val fileMtime: Long? = null,
    @ColumnInfo(name = "file_ctime") val fileCtime: Long? = null,
    @ColumnInfo(name = "scanned_at") val scannedAt: Long,
)

@Entity(tableName = "playlists")
data class PlaylistEntity(
    @PrimaryKey val id: String,
    val type: String = "local",
    val title: String,
    val description: String? = null,
    val cover: String? = null,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)

@Entity(tableName = "playlist_tracks", primaryKeys = ["playlist_id", "track_id"])
data class PlaylistTrackEntity(
    @ColumnInfo(name = "playlist_id") val playlistId: String,
    @ColumnInfo(name = "track_id") val trackId: String,
    val position: Int,
    @ColumnInfo(name = "added_at") val addedAt: Long,
)

@Entity(tableName = "play_history", indices = [Index("started_at"), Index("track_id")])
data class PlayHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "track_id") val trackId: String,
    val source: String,
    @ColumnInfo(name = "started_at") val startedAt: Long,
    @ColumnInfo(name = "listened_ms") val listenedMs: Long,
    @ColumnInfo(name = "track_json") val trackJson: String,
)

@Entity(tableName = "favorite_history", indices = [Index("at")])
data class FavoriteHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "track_id") val trackId: String,
    val source: String,
    val action: String,
    val at: Long,
    @ColumnInfo(name = "track_json") val trackJson: String,
)

@Entity(tableName = "download_tasks", indices = [Index("created_at")])
data class DownloadTaskEntity(
    @PrimaryKey @ColumnInfo(name = "task_id") val taskId: String,
    @ColumnInfo(name = "track_json") val trackJson: String,
    @ColumnInfo(name = "quality_level") val qualityLevel: String,
    val status: String,
    val received: Long = 0,
    val total: Long = 0,
    @ColumnInfo(name = "file_path") val filePath: String? = null,
    @ColumnInfo(name = "error_code") val errorCode: String? = null,
    @ColumnInfo(name = "tag_warning") val tagWarning: Int = 0,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "finished_at") val finishedAt: Long? = null,
)

@Entity(tableName = "lyric_cache", primaryKeys = ["platform", "platform_id"])
data class LyricCacheEntity(
    val platform: String,
    @ColumnInfo(name = "platform_id") val platformId: String,
    val data: String,
    @ColumnInfo(name = "fetched_at") val fetchedAt: Long,
)

@Entity(tableName = "lyric_match_cache", primaryKeys = ["fingerprint", "platform"])
data class LyricMatchEntity(
    val fingerprint: String,
    val platform: String,
    @ColumnInfo(name = "platform_id") val platformId: String,
    val extra: String? = null,
    @ColumnInfo(name = "matched_at") val matchedAt: Long,
)

@Entity(tableName = "lyric_manual_match")
data class LyricManualMatchEntity(
    @PrimaryKey @ColumnInfo(name = "track_key") val trackKey: String,
    val platform: String,
    @ColumnInfo(name = "platform_id") val platformId: String,
    val name: String,
    val artist: String,
    val duration: Long? = null,
    @ColumnInfo(name = "picked_at") val pickedAt: Long,
)

@Entity(tableName = "song_cache", indices = [Index("last_used_at"), Index("source")])
data class SongCacheEntity(
    @PrimaryKey @ColumnInfo(name = "cache_key") val cacheKey: String,
    val source: String,
    val filename: String,
    val size: Long,
    val mime: String? = null,
    @ColumnInfo(name = "cached_at") val cachedAt: Long,
    @ColumnInfo(name = "last_used_at") val lastUsedAt: Long,
)

/** 流媒体同步快照（服务端媒体库离线缓存） */
@Entity(tableName = "remote_items", primaryKeys = ["server_id", "kind", "remote_id"])
data class RemoteItemEntity(
    @ColumnInfo(name = "server_id") val serverId: String,
    val kind: String,
    @ColumnInfo(name = "remote_id") val remoteId: String,
    val data: String,
    val name: String,
    val generation: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)

@Dao
interface TrackDao {

    @Query("SELECT * FROM tracks ORDER BY title COLLATE NOCASE")
    suspend fun all(): List<TrackEntity>

    @Query("SELECT COUNT(*) FROM tracks")
    suspend fun count(): Int

    @Query("SELECT * FROM tracks WHERE id IN (:ids)")
    suspend fun byIds(ids: List<String>): List<TrackEntity>

    @Query("SELECT * FROM tracks WHERE path IN (:paths)")
    suspend fun byPaths(paths: List<String>): List<TrackEntity>

    @Query("SELECT * FROM tracks WHERE title LIKE '%' || :query || '%' OR artists LIKE '%' || :query || '%' OR album LIKE '%' || :query || '%' LIMIT 500")
    suspend fun search(query: String): List<TrackEntity>

    @Query("SELECT * FROM tracks ORDER BY RANDOM() LIMIT 1")
    suspend fun random(): TrackEntity?

    @Query("SELECT * FROM tracks ORDER BY RANDOM() LIMIT :limit")
    suspend fun randomMany(limit: Int): List<TrackEntity>

    @Query("SELECT * FROM tracks WHERE album = :album ORDER BY track, title")
    suspend fun byAlbum(album: String): List<TrackEntity>

    @Query("SELECT * FROM tracks WHERE artists LIKE '%' || :artist || '%' ORDER BY title")
    suspend fun byArtist(artist: String): List<TrackEntity>

    @Query("SELECT path, file_mtime, file_size FROM tracks")
    suspend fun fileRecords(): List<FileRecord>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(items: List<TrackEntity>)

    @Query("DELETE FROM tracks WHERE path IN (:paths)")
    suspend fun deleteByPaths(paths: List<String>)

    @Query("DELETE FROM tracks WHERE path LIKE :prefix || '%'")
    suspend fun deleteByPrefix(prefix: String)

    @Query("DELETE FROM tracks")
    suspend fun clear()
}

/** 增量扫描用的轻量文件记录 */
data class FileRecord(
    val path: String,
    @ColumnInfo(name = "file_mtime") val mtime: Long?,
    @ColumnInfo(name = "file_size") val size: Long,
)

@Dao
interface PlaylistDao {

    @Query("SELECT * FROM playlists ORDER BY updated_at DESC")
    suspend fun list(): List<PlaylistEntity>

    @Query("SELECT * FROM playlists WHERE id = :id")
    suspend fun get(id: String): PlaylistEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(playlist: PlaylistEntity)

    @Query("DELETE FROM playlists WHERE id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM playlists")
    suspend fun clear()

    @Query("SELECT * FROM playlist_tracks WHERE playlist_id = :playlistId ORDER BY position")
    suspend fun tracks(playlistId: String): List<PlaylistTrackEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTracks(items: List<PlaylistTrackEntity>)

    @Query("DELETE FROM playlist_tracks WHERE playlist_id = :playlistId")
    suspend fun clearTracks(playlistId: String)

    @Query("DELETE FROM playlist_tracks WHERE playlist_id = :playlistId AND track_id IN (:trackIds)")
    suspend fun removeTracks(playlistId: String, trackIds: List<String>)

    @Query("SELECT COALESCE(MAX(position), -1) FROM playlist_tracks WHERE playlist_id = :playlistId")
    suspend fun maxPosition(playlistId: String): Int

    @Transaction
    suspend fun replaceTracks(playlistId: String, items: List<PlaylistTrackEntity>) {
        clearTracks(playlistId)
        insertTracks(items)
    }
}

@Dao
interface StatsDao {

    @Insert
    suspend fun insertPlay(event: PlayHistoryEntity)

    @Insert
    suspend fun insertFavorite(event: FavoriteHistoryEntity)

    @Query("SELECT COALESCE(SUM(listened_ms), 0) FROM play_history WHERE started_at >= :since")
    suspend fun listenedSince(since: Long): Long

    @Query("SELECT COALESCE(SUM(listened_ms), 0) FROM play_history")
    suspend fun listenedTotal(): Long

    @Query("SELECT COUNT(*) FROM play_history WHERE started_at >= :since")
    suspend fun playsSince(since: Long): Int

    @Query("SELECT COUNT(*) FROM play_history")
    suspend fun playsTotal(): Int

    @Query("SELECT COUNT(*) FROM favorite_history WHERE action = 'add' AND at >= :since")
    suspend fun favoritesSince(since: Long): Int

    @Query("SELECT started_at FROM play_history ORDER BY started_at DESC")
    suspend fun allStartedAt(): List<Long>

    @Query("SELECT track_id AS trackId, track_json AS trackJson, COUNT(*) AS playCount FROM play_history GROUP BY track_id ORDER BY playCount DESC LIMIT :limit")
    suspend fun topTracks(limit: Int): List<TopTrackRow>

    @Query("SELECT track_json AS trackJson, MAX(started_at) AS lastAt FROM play_history GROUP BY track_id ORDER BY lastAt DESC LIMIT :limit")
    suspend fun recentTracks(limit: Int): List<RecentTrackRow>

    @Query("SELECT track_json AS trackJson, started_at AS startedAt FROM play_history ORDER BY started_at DESC")
    suspend fun allPlays(): List<PlayRow>

    @Query("SELECT strftime('%Y-%m-%d', started_at / 1000, 'unixepoch', 'localtime') AS day, COUNT(*) AS playCount FROM play_history WHERE started_at >= :since GROUP BY day ORDER BY day")
    suspend fun daily(since: Long): List<DailyRow>

    @Query("SELECT CAST(strftime('%H', started_at / 1000, 'unixepoch', 'localtime') AS INTEGER) AS hour, COUNT(*) AS playCount FROM play_history GROUP BY hour ORDER BY hour")
    suspend fun hourly(): List<HourlyRow>

    @Query("DELETE FROM play_history")
    suspend fun clearPlays()

    @Query("DELETE FROM favorite_history")
    suspend fun clearFavorites()
}

data class TopTrackRow(val trackId: String, val trackJson: String, val playCount: Int)
data class RecentTrackRow(val trackJson: String, val lastAt: Long)
data class PlayRow(val trackJson: String, val startedAt: Long)
data class DailyRow(val day: String, val playCount: Int)
data class HourlyRow(val hour: Int, val playCount: Int)

@Dao
interface DownloadDao {

    @Query("SELECT * FROM download_tasks ORDER BY created_at DESC")
    suspend fun list(): List<DownloadTaskEntity>

    @Query("SELECT * FROM download_tasks WHERE task_id = :id")
    suspend fun get(id: String): DownloadTaskEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(task: DownloadTaskEntity)

    @Query("UPDATE download_tasks SET received = :received, total = :total, status = :status WHERE task_id = :id")
    suspend fun progress(id: String, received: Long, total: Long, status: String)

    @Query("UPDATE download_tasks SET status = :status, error_code = :error, finished_at = :finishedAt WHERE task_id = :id")
    suspend fun finish(id: String, status: String, error: String?, finishedAt: Long?)

    @Query("DELETE FROM download_tasks WHERE task_id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM download_tasks WHERE status IN ('done', 'error', 'cancelled')")
    suspend fun clearFinished()
}

@Dao
interface LyricDao {

    @Query("SELECT data FROM lyric_cache WHERE platform = :platform AND platform_id = :id")
    suspend fun cache(platform: String, id: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putCache(item: LyricCacheEntity)

    @Query("SELECT platform_id FROM lyric_match_cache WHERE fingerprint = :fingerprint AND platform = :platform")
    suspend fun matchedId(fingerprint: String, platform: String): String?

    @Query("SELECT platform_id FROM lyric_match_cache WHERE fingerprint = :fingerprint")
    suspend fun matchedIds(fingerprint: String): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putMatch(item: LyricMatchEntity)

    @Query("DELETE FROM lyric_match_cache WHERE fingerprint = :fingerprint AND platform = :platform")
    suspend fun forgetMatch(fingerprint: String, platform: String)

    @Query("SELECT * FROM lyric_manual_match WHERE track_key = :trackKey")
    suspend fun manual(trackKey: String): LyricManualMatchEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putManual(item: LyricManualMatchEntity)

    @Query("DELETE FROM lyric_manual_match WHERE track_key = :trackKey")
    suspend fun clearManual(trackKey: String)

    @Query("DELETE FROM lyric_cache")
    suspend fun clearCache()

    @Query("DELETE FROM lyric_match_cache")
    suspend fun clearMatches()

    @Query("SELECT COUNT(*) FROM lyric_cache")
    suspend fun cacheCount(): Int
}

@Dao
interface SongCacheDao {

    @Query("SELECT * FROM song_cache WHERE cache_key = :key")
    suspend fun get(key: String): SongCacheEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(item: SongCacheEntity)

    @Query("UPDATE song_cache SET last_used_at = :now WHERE cache_key = :key")
    suspend fun touch(key: String, now: Long)

    @Query("SELECT * FROM song_cache ORDER BY last_used_at")
    suspend fun all(): List<SongCacheEntity>

    @Query("DELETE FROM song_cache WHERE cache_key = :key")
    suspend fun delete(key: String)

    @Query("DELETE FROM song_cache")
    suspend fun clear()
}

@Dao
interface RemoteDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(item: RemoteItemEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putAll(items: List<RemoteItemEntity>)

    @Query("SELECT * FROM remote_items WHERE server_id = :serverId AND kind = :kind")
    suspend fun list(serverId: String, kind: String): List<RemoteItemEntity>

    @Query("SELECT * FROM remote_items WHERE server_id = :serverId AND kind = :kind AND name LIKE '%' || :query || '%' LIMIT 200")
    suspend fun search(serverId: String, kind: String, query: String): List<RemoteItemEntity>

    @Query("DELETE FROM remote_items WHERE server_id = :serverId")
    suspend fun clearServer(serverId: String)

    @Query("DELETE FROM remote_items")
    suspend fun clearAll()
}

@Database(
    entities = [
        TrackEntity::class,
        PlaylistEntity::class,
        PlaylistTrackEntity::class,
        PlayHistoryEntity::class,
        FavoriteHistoryEntity::class,
        DownloadTaskEntity::class,
        LyricCacheEntity::class,
        LyricMatchEntity::class,
        LyricManualMatchEntity::class,
        SongCacheEntity::class,
        RemoteItemEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
abstract class AppDatabase : RoomDatabase() {

    abstract fun tracks(): TrackDao
    abstract fun playlists(): PlaylistDao
    abstract fun stats(): StatsDao
    abstract fun downloads(): DownloadDao
    abstract fun lyrics(): LyricDao
    abstract fun songCache(): SongCacheDao
    abstract fun remotals(): RemoteDao

    companion object {
        /** 建库；与桌面端一样启用 WAL 以提升并发读写 */
        fun create(context: Context): AppDatabase =
            Room.databaseBuilder(context, AppDatabase::class.java, "library.db")
                .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
                .fallbackToDestructiveMigrationOnDowngrade()
                .build()
    }
}

