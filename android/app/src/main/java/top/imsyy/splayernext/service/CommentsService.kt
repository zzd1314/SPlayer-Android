package top.imsyy.splayernext.service

import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import top.imsyy.splayernext.net.Http
import java.net.URLEncoder

/**
 * 歌曲评论
 *
 * 对应桌面端 electron/main/services/comments：内置网易云、QQ、酷狗三个来源。
 * 这里用各平台公开的 Web 接口直接取数，登录态复用全局 Cookie；
 * 返回结构与 shared/types/comment.ts 的 MusicCommentPage 保持一致。
 */
class CommentsService {

    /** 可用评论源，与桌面端内置源一致 */
    fun sources(): JSONArray = JSONArray().apply {
        put(
            JSONObject()
                .put("id", "builtin:netease")
                .put("name", "网易云")
                .put("kind", "builtin")
                .put("platform", "netease"),
        )
        put(
            JSONObject()
                .put("id", "builtin:qqmusic")
                .put("name", "QQ 音乐")
                .put("kind", "builtin")
                .put("platform", "qqmusic"),
        )
        put(
            JSONObject()
                .put("id", "builtin:kugou")
                .put("name", "酷狗")
                .put("kind", "builtin")
                .put("platform", "kugou")
                .put("tabs", JSONArray().put("hot")),
        )
    }

    /** 查询评论，返回 {ok, data|error} 信封给渲染层 */
    fun get(query: JSONObject): JSONObject {
        val sourceId = query.optString("sourceId")
        val track = query.optJSONObject("track") ?: JSONObject()
        val type = query.optString("type", "hot")
        val page = query.optInt("page", 1).coerceAtLeast(1)
        val limit = query.optInt("limit", 20).coerceIn(1, 50)
        return runCatching {
            val source = when {
                sourceId.startsWith("builtin:") -> sourceId.removePrefix("builtin:")
                track.optString("source").isNotBlank() -> track.optString("source")
                else -> "netease"
            }
            val pageData = when (source) {
                "netease" -> netease(track, type, page, limit)
                "qqmusic" -> qq(track, type, page, limit)
                "kugou" -> kugou(track, type, page, limit)
                else -> emptyPage(page, limit)
            }
            JSONObject().put("ok", true).put("data", pageData)
        }.getOrElse { error ->
            JSONObject().put("ok", false).put("error", error.message ?: "评论加载失败")
        }
    }

    // ------------------------------------------------------------------
    // 网易云
    // ------------------------------------------------------------------

    private fun netease(track: JSONObject, type: String, page: Int, limit: Int): JSONObject {
        val id = track.optString("id")
        if (id.isBlank()) return emptyPage(page, limit)
        val offset = (page - 1) * limit
        val body = getJson(
            "https://music.163.com/api/v1/resource/comments/R_SO_4_$id?limit=$limit&offset=$offset",
        ) ?: return emptyPage(page, limit)
        val raw = if (type == "hot") {
            body.optJSONArray("hotComments") ?: body.optJSONArray("comments") ?: JSONArray()
        } else {
            body.optJSONArray("comments") ?: JSONArray()
        }
        val list = JSONArray()
        for (index in 0 until raw.length()) {
            val item = raw.optJSONObject(index) ?: continue
            val user = item.optJSONObject("user") ?: JSONObject()
            val text = item.optString("content")
            if (text.isBlank()) continue
            val mapped = JSONObject()
                .put("id", item.optString("commentId"))
                .put("userName", user.optString("nickname"))
                .put("text", text)
            user.optString("userId").takeIf { it.isNotBlank() }?.let { mapped.put("userId", it) }
            user.optString("avatarUrl").takeIf { it.isNotBlank() }?.let {
                mapped.put("avatar", it.replace("http://", "https://"))
            }
            item.optLong("time", 0L).takeIf { it > 0 }?.let { mapped.put("time", it) }
            item.optJSONObject("ipLocation")?.optString("location")?.takeIf { it.isNotBlank() }
                ?.let { mapped.put("location", it) }
            item.optInt("likedCount", 0).takeIf { it > 0 }?.let { mapped.put("likedCount", it) }
            item.optInt("replyCount", 0).takeIf { it > 0 }?.let { mapped.put("replyTotal", it) }
            list.put(mapped)
        }
        return JSONObject()
            .put("list", list)
            .put("total", body.optInt("total", list.length()))
            .put("page", page)
            .put("limit", limit)
    }

    // ------------------------------------------------------------------
    // QQ 音乐 / 酷狗
    // ------------------------------------------------------------------

    private fun qq(track: JSONObject, type: String, page: Int, limit: Int): JSONObject {
        val id = track.optString("extId").ifEmpty { track.optString("id") }
        if (id.isBlank()) return emptyPage(page, limit)
        val url = "https://c.y.qq.com/base/fcgi-bin/fcg_global_comment_h5.fcg" +
            "?g_tk=5381&loginUin=0&hostUin=0&format=json&inCharset=utf8&outCharset=utf-8" +
            "&notice=0&platform=yqq.json&needNewCode=0&cid=205360772&reqtype=2" +
            "&biztype=1&topid=$id&cmd=6&needmusiccrit=0&pagenum=${page - 1}" +
            "&pagesize=$limit&lasthotcommentid=&domain=qq.com&ct=24&cv=101010"
        val body = getJson(url) ?: return emptyPage(page, limit)
        val raw = body.optJSONObject("comment")?.optJSONArray("commentlist") ?: JSONArray()
        val list = JSONArray()
        for (index in 0 until raw.length()) {
            val item = raw.optJSONObject(index) ?: continue
            val text = item.optString("rootcommentcontent").ifEmpty { item.optString("content") }
            if (text.isBlank()) continue
            list.put(
                JSONObject()
                    .put("id", item.optString("commentid"))
                    .put("userName", item.optString("nick"))
                    .put("text", text)
                    .put("time", item.optLong("time", 0L) * 1000)
                    .put("likedCount", item.optInt("praisenum", 0)),
            )
        }
        return JSONObject()
            .put("list", list)
            .put("total", body.optJSONObject("comment")?.optInt("commenttotal", list.length()) ?: list.length())
            .put("page", page)
            .put("limit", limit)
    }

    /**
     * 酷狗只有热评，且需要先拿 albumAudioId；这里按歌曲 hash 查询评论接口。
     * 没有可用的 hash 时返回空页，不阻断其它来源。
     */
    private fun kugou(track: JSONObject, type: String, page: Int, limit: Int): JSONObject {
        if (type != "hot") return emptyPage(page, limit)
        val hash = track.optString("extId").ifEmpty { track.optString("id") }
        if (hash.isBlank()) return emptyPage(page, limit)
        val body = getJson(
            "https://m.comment.kugou.com/index.php?r=commentsv2/getCommentWithLike" +
                "&code=KugouMusic&hash=${enc(hash)}&page=$page&pagesize=$limit",
        ) ?: return emptyPage(page, limit)
        val raw = body.optJSONArray("list") ?: JSONArray()
        val list = JSONArray()
        for (index in 0 until raw.length()) {
            val item = raw.optJSONObject(index) ?: continue
            val text = item.optString("content")
            if (text.isBlank()) continue
            list.put(
                JSONObject()
                    .put("id", item.optString("commentid"))
                    .put("userName", item.optString("username"))
                    .put("text", text)
                    .put("time", item.optLong("addtime", 0L) * 1000)
                    .put("likedCount", item.optInt("like", 0)),
            )
        }
        return JSONObject()
            .put("list", list)
            .put("total", body.optInt("total", list.length()))
            .put("page", page)
            .put("limit", limit)
    }

    // ------------------------------------------------------------------

    private fun emptyPage(page: Int, limit: Int): JSONObject =
        JSONObject().put("list", JSONArray()).put("total", 0).put("page", page).put("limit", limit)

    private fun getJson(url: String): JSONObject? = runCatching {
        val request = Request.Builder()
            .url(url)
            .header("Referer", "https://music.163.com/")
            .header("User-Agent", UA)
            .build()
        Http.client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty().trim()
            val cleaned = text.substringAfter('(', text).substringBeforeLast(')')
            if (cleaned.startsWith("{")) JSONObject(cleaned) else null
        }
    }.getOrNull()

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private companion object {
        const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Safari/537.36"
    }
}
