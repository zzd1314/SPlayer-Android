package top.imsyy.splayernext.playback

import org.json.JSONArray
import org.json.JSONObject

/**
 * 正在播放中枢
 *
 * 渲染层通过 nowPlaying:update 把「当前曲目 + 已解析歌词 + 播放状态」推上来，
 * 这里缓存为快照，供通知栏歌词、锁屏信息与状态栏歌词读取。
 * 与桌面端 taskbar-lyric / nowPlaying 服务的数据流一致。
 */
object NowPlayingHub {

    @Volatile
    private var track: JSONObject? = null

    @Volatile
    private var lyricArray: JSONArray = JSONArray()

    /** 预解析的歌词行：[start, end, text] */
    @Volatile
    private var lines: List<Triple<Long, Long, String>> = emptyList()

    @Volatile
    var state: String = "idle"

    @Volatile
    var position: Long = 0

    @Volatile
    var playing: Boolean = false

    /** 更新快照 */
    fun update(payload: JSONObject) {
        track = payload.optJSONObject("track")
        lyricArray = payload.optJSONArray("lyric") ?: JSONArray()
        lines = parseLines(lyricArray)
    }

    /** 更新曲目（播放器加载时先写入，避免通知晚于首帧） */
    fun updateTrack(newTrack: JSONObject?) {
        track = newTrack
    }

    /** 当前曲目 */
    fun currentTrack(): JSONObject? = track

    /** 更新播放状态 */
    fun updateState(state: String, position: Long, playing: Boolean) {
        this.state = state
        this.position = position
        this.playing = playing
    }

    /** 歌词行数 */
    fun lineCount(): Int = lines.size

    /** 当前时间对应的歌词 */
    fun currentLine(positionMs: Long): String? {
        if (lines.isEmpty()) return null
        var result: String? = null
        for ((start, end, text) in lines) {
            if (positionMs + 60 >= start && (end <= 0 || positionMs <= end + 200)) {
                result = text
            } else if (start > positionMs + 60) {
                break
            }
        }
        return result
    }

    /** 解析 LyricLine[]：优先取 words 拼接，其次取原文 */
    private fun parseLines(array: JSONArray): List<Triple<Long, Long, String>> {
        val result = ArrayList<Triple<Long, Long, String>>(array.length())
        for (index in 0 until array.length()) {
            val line = array.optJSONObject(index) ?: continue
            val start = line.optLong("startTime", 0)
            val end = line.optLong("endTime", 0)
            val words = line.optJSONArray("words")
            val text = if (words != null && words.length() > 0) {
                buildString {
                    for (i in 0 until words.length()) {
                        append(words.optJSONObject(i)?.optString("word").orEmpty())
                    }
                }
            } else {
                line.optString("text").ifEmpty { line.optString("content") }
            }
            if (text.isNotBlank()) result.add(Triple(start, end, text.trim()))
        }
        return result
    }
}
