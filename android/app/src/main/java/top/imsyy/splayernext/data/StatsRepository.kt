package top.imsyy.splayernext.data

import org.json.JSONArray
import org.json.JSONObject
import top.imsyy.splayernext.library.LibraryRepository
import top.imsyy.splayernext.util.nowMs

/**
 * 播放统计
 *
 * 对应 electron/main/database/playStats.ts。播放事件由渲染层在切歌/暂停时上报，
 * 这里只做写入与聚合查询，保持与桌面端一致的字段结构。
 */
class StatsRepository(
    private val db: AppDatabase,
    private val library: LibraryRepository,
) {

    /** 记录一次播放 */
    suspend fun recordPlay(event: JSONObject) {
        val track = event.optJSONObject("track") ?: return
        db.stats().insertPlay(
            PlayHistoryEntity(
                trackId = track.optString("id"),
                source = track.optString("source", "local"),
                startedAt = event.optLong("startedAt", nowMs()),
                listenedMs = event.optLong("listenedMs", 0),
                trackJson = track.toString(),
            ),
        )
    }

    /** 记录一次收藏变更 */
    suspend fun recordFavorite(event: JSONObject) {
        val track = event.optJSONObject("track") ?: return
        db.stats().insertFavorite(
            FavoriteHistoryEntity(
                trackId = track.optString("id"),
                source = track.optString("source", "local"),
                action = event.optString("action", "add"),
                at = nowMs(),
                trackJson = track.toString(),
            ),
        )
    }

    /** 汇总 */
    suspend fun summary(): JSONObject {
        val now = nowMs()
        val startOfToday = startOfDay(now)
        val startOfWeek = startOfWeek(now)
        val startOfLastWeek = startOfWeek - 7L * 24 * 3600 * 1000

        val totalMs = db.stats().listenedTotal()
        val weekMs = db.stats().listenedSince(startOfWeek)
        val lastWeekMs = db.stats().listenedSince(startOfLastWeek) - weekMs
        val todayMs = db.stats().listenedSince(startOfToday)

        return JSONObject().apply {
            put("todayListenedMs", todayMs)
            put("weekListenedMs", weekMs)
            put("lastWeekListenedMs", maxOf(0L, lastWeekMs))
            put("totalListenedMs", totalMs)
            put("weekPlayCount", db.stats().playsSince(startOfWeek))
            put("totalPlayCount", db.stats().playsTotal())
            put("weekFavoriteAdds", db.stats().favoritesSince(startOfWeek))
            put("streakDays", streakDays())
        }
    }

    /** 最常播放的曲目 */
    suspend fun topTracks(limit: Int): JSONArray =
        JSONArray().apply {
            db.stats().topTracks(limit).forEach { row ->
                put(
                    JSONObject().apply {
                        put("track", JSONObject(row.trackJson))
                        put("playCount", row.playCount)
                    },
                )
            }
        }

    /** 最近播放 */
    suspend fun recentTracks(limit: Int): JSONArray =
        JSONArray().apply {
            db.stats().recentTracks(limit).forEach { row ->
                put(JSONObject(row.trackJson))
            }
        }

    /** 曲库概览 */
    suspend fun libraryStats(): JSONObject {
        val tracks = db.tracks().all()
        val albums = HashSet<String>()
        val artists = HashSet<String>()
        val codecs = HashMap<String, Int>()
        var duration = 0L
        var size = 0L
        tracks.forEach { track ->
            track.album?.takeIf { it.isNotBlank() }?.let { albums.add(it) }
            runCatching { JSONArray(track.artists) }.getOrNull()?.let { names ->
                for (index in 0 until names.length()) {
                    names.optJSONObject(index)?.optString("name")
                        ?.takeIf { it.isNotBlank() }?.let { artists.add(it) }
                }
            }
            duration += track.duration
            size += track.fileSize
            val codec = track.codec?.uppercase() ?: "未知"
            codecs[codec] = (codecs[codec] ?: 0) + 1
        }
        val codecArray = JSONArray()
        codecs.entries.sortedByDescending { it.value }.forEach { (name, count) ->
            codecArray.put(JSONObject().put("codec", name).put("count", count))
        }
        return JSONObject().apply {
            put("trackCount", tracks.size)
            put("albumCount", albums.size)
            put("artistCount", artists.size)
            put("totalDurationMs", duration)
            put("totalFileSize", size)
            put("codecs", codecArray)
        }
    }

    /** 最近 N 天播放次数 */
    suspend fun daily(days: Int): JSONArray {
        val since = startOfDay(nowMs()) - (days - 1).toLong() * 24 * 3600 * 1000
        return JSONArray().apply {
            db.stats().daily(since).forEach { row ->
                put(JSONObject().put("day", row.day).put("playCount", row.playCount))
            }
        }
    }

    /** 各小时累计播放次数 */
    suspend fun hourly(): JSONArray = JSONArray().apply {
        db.stats().hourly().forEach { row ->
            put(JSONObject().put("hour", row.hour).put("playCount", row.playCount))
        }
    }

    /** 高频专辑 */
    suspend fun topAlbums(limit: Int): JSONArray {
        val counter = LinkedHashMap<String, Pair<JSONObject, Int>>()
        db.stats().allPlays().forEach { row ->
            val track = runCatching { JSONObject(row.trackJson) }.getOrNull() ?: return@forEach
            val album = track.optJSONObject("album")?.optString("name")?.takeIf { it.isNotBlank() }
                ?: "未知专辑"
            val current = counter[album]
            counter[album] = if (current == null) track to 1 else current.first to current.second + 1
        }
        return JSONArray().apply {
            counter.entries.sortedByDescending { it.value.second }.take(limit).forEach { (_, value) ->
                put(JSONObject().put("track", value.first).put("playCount", value.second))
            }
        }
    }

    /** 高频歌手 */
    suspend fun topArtists(limit: Int): JSONArray {
        val counter = LinkedHashMap<String, Pair<JSONObject, Int>>()
        db.stats().allPlays().forEach { row ->
            val track = runCatching { JSONObject(row.trackJson) }.getOrNull() ?: return@forEach
            val name = track.optJSONArray("artists")?.optJSONObject(0)?.optString("name")
                ?.takeIf { it.isNotBlank() } ?: "未知歌手"
            val current = counter[name]
            counter[name] = if (current == null) track to 1 else current.first to current.second + 1
        }
        return JSONArray().apply {
            counter.entries.sortedByDescending { it.value.second }.take(limit).forEach { (name, value) ->
                put(
                    JSONObject()
                        .put("artist", JSONObject().put("name", name))
                        .put("track", value.first)
                        .put("playCount", value.second),
                )
            }
        }
    }

    /** 连续收听天数 */
    private suspend fun streakDays(): Int {
        val days = db.stats().allStartedAt()
            .map { startOfDay(it) }
            .distinct()
            .sortedDescending()
        if (days.isEmpty()) return 0
        val today = startOfDay(nowMs())
        var expected = if (days.first() == today) today else today - DAY
        if (days.first() != today && days.first() != today - DAY) return 0
        var count = 0
        for (day in days) {
            if (day == expected) {
                count++
                expected -= DAY
            } else if (day < expected) {
                break
            }
        }
        return count
    }

    private fun startOfDay(ms: Long): Long {
        val calendar = java.util.Calendar.getInstance()
        calendar.timeInMillis = ms
        calendar.set(java.util.Calendar.HOUR_OF_DAY, 0)
        calendar.set(java.util.Calendar.MINUTE, 0)
        calendar.set(java.util.Calendar.SECOND, 0)
        calendar.set(java.util.Calendar.MILLISECOND, 0)
        return calendar.timeInMillis
    }

    private fun startOfWeek(ms: Long): Long {
        val calendar = java.util.Calendar.getInstance()
        calendar.timeInMillis = startOfDay(ms)
        // 周一为一周起点
        val dayOfWeek = calendar.get(java.util.Calendar.DAY_OF_WEEK)
        val offset = if (dayOfWeek == java.util.Calendar.SUNDAY) 6 else dayOfWeek - 2
        return calendar.timeInMillis - offset.toLong() * DAY
    }

    companion object {
        private const val DAY = 24L * 3600 * 1000
    }
}

