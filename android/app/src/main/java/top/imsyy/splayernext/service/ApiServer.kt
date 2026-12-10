package top.imsyy.splayernext.service

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import top.imsyy.splayernext.data.ConfigRepository
import top.imsyy.splayernext.util.Log
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * 本机 HTTP 服务
 *
 * 对应桌面端的「外部 HTTP API」与「MCP Server」：
 * - externalApi：给脚本/快捷指令用的 REST 接口
 * - mcp：给 AI 客户端用的 JSON-RPC（MCP Streamable HTTP，返回 JSON 而非 SSE）
 *
 * 只监听 127.0.0.1，避免暴露到局域网；端口可在设置里改。
 */
class ApiServer(
    private val context: Context,
    private val config: ConfigRepository,
    private val hooks: Hooks,
) {

    interface Hooks {
        fun nowPlaying(): JSONObject
        fun control(action: String, value: String?): Boolean
        fun search(query: String): JSONArray
        fun tracks(limit: Int): JSONArray
        fun stats(): JSONObject
    }

    private var apiSocket: ServerSocket? = null
    private var mcpSocket: ServerSocket? = null
    @Volatile private var running = false

    fun apiPort(): Int = config.int("externalApi.port", 3721)
    fun mcpPort(): Int = config.int("mcp.port", 3722)

    fun status(): JSONObject = JSONObject().apply {
        put("apiRunning", apiSocket != null)
        put("apiPort", apiPort())
        put("mcpRunning", mcpSocket != null)
        put("mcpPort", mcpPort())
    }

    fun start() {
        if (running) return
        running = true
        Log.i("api", "启动本机服务: api=${apiPort()} mcp=${mcpPort()}")
        startServer(apiPort(), isMcp = false)
        startServer(mcpPort(), isMcp = true)
    }

    fun stop() {
        running = false
        runCatching { apiSocket?.close() }
        runCatching { mcpSocket?.close() }
        apiSocket = null
        mcpSocket = null
    }

    private fun startServer(port: Int, isMcp: Boolean) {
        thread(name = if (isMcp) "mcp-server" else "api-server", isDaemon = true) {
            val socket = runCatching {
                ServerSocket(port, 16, InetAddress.getByName("127.0.0.1"))
            }.getOrElse { error ->
                Log.w("api", "端口 $port 监听失败: ${error.message}")
                return@thread
            }
            if (isMcp) mcpSocket = socket else apiSocket = socket
            Log.i("api", "${if (isMcp) "MCP" else "HTTP"} 服务已监听 127.0.0.1:$port")
            while (running && !socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { handle(client, isMcp) }
            }
        }
    }

    private fun handle(client: Socket, isMcp: Boolean) {
        client.use { socket ->
            socket.soTimeout = 10_000
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            val (method, path, headers) = readHead(input) ?: return respond(output, 400, JSONObject().put("error", "bad request"))
            val length = headers["content-length"]?.toIntOrNull() ?: 0
            val body = if (length > 0) {
                val buffer = ByteArray(length)
                var read = 0
                while (read < length) {
                    val count = input.read(buffer, read, length - read)
                    if (count <= 0) break
                    read += count
                }
                String(buffer, 0, read, Charsets.UTF_8)
            } else ""

            if (method == "OPTIONS") return respond(output, 204, null)

            if (isMcp) {
                val payload = runCatching { JSONObject(body) }.getOrNull()
                    ?: return respond(output, 400, JSONObject().put("error", "invalid json"))
                respond(output, 200, handleMcp(payload))
                return
            }

            when {
                path.startsWith("/api/status") -> respond(output, 200, JSONObject().apply {
                    put("name", "SPlayer Next")
                    put("platform", "android")
                    put("version", versionName())
                    put("playing", hooks.nowPlaying().optBoolean("playing", false))
                })
                path.startsWith("/api/now-playing") -> respond(output, 200, hooks.nowPlaying())
                path.startsWith("/api/library/tracks") -> {
                    val limit = queryParam(path, "limit")?.toIntOrNull() ?: 100
                    respond(output, 200, JSONObject().put("tracks", hooks.tracks(limit)))
                }
                path.startsWith("/api/search") -> {
                    val query = queryParam(path, "q").orEmpty()
                    respond(output, 200, JSONObject().put("tracks", hooks.search(query)))
                }
                path.startsWith("/api/stats") -> respond(output, 200, hooks.stats())
                path.startsWith("/api/control") -> {
                    val action = if (method == "POST") {
                        runCatching { JSONObject(body) }.getOrNull()?.optString("action").orEmpty()
                    } else {
                        queryParam(path, "action").orEmpty()
                    }
                    val value = if (method == "POST") {
                        runCatching { JSONObject(body) }.getOrNull()?.optString("value")
                    } else {
                        queryParam(path, "value")
                    }
                    val ok = action.isNotBlank() && hooks.control(action, value)
                    respond(output, if (ok) 200 else 400, JSONObject().put("ok", ok))
                }
                else -> respond(output, 404, JSONObject().put("error", "not found"))
            }
        }
    }

    // ---------------------------------------------------------------------
    // MCP（JSON-RPC 2.0）
    // ---------------------------------------------------------------------

    private fun handleMcp(request: JSONObject): JSONObject {
        val id = request.opt("id")
        val method = request.optString("method")
        val params = request.optJSONObject("params") ?: JSONObject()
        val result: Any? = when (method) {
            "initialize" -> JSONObject().apply {
                put("protocolVersion", params.optString("protocolVersion", "2024-11-05"))
                put("capabilities", JSONObject().put("tools", JSONObject()))
                put(
                    "serverInfo",
                    JSONObject().put("name", "splayer-next").put("version", versionName()),
                )
            }
            "notifications/initialized" -> return JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", JSONObject())
            "ping" -> JSONObject()
            "tools/list" -> JSONObject().put("tools", tools())
            "tools/call" -> callTool(
                params.optString("name"),
                params.optJSONObject("arguments") ?: JSONObject(),
            )
            else -> return error(id, -32601, "Method not found: $method")
        }
        return JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result)
    }

    private fun tools(): JSONArray = JSONArray().apply {
        put(tool("get_now_playing", "获取当前播放曲目与进度", JSONObject()))
        put(
            tool(
                "control_playback",
                "控制播放：play/pause/next/prev/stop，可选 seek(毫秒)/volume(0-1)",
                JSONObject().apply {
                    put("action", JSONObject().put("type", "string").put("description", "play|pause|next|prev|stop|seek|volume"))
                    put("value", JSONObject().put("type", "string").put("description", "seek 毫秒或 volume 数值"))
                },
            ),
        )
        put(
            tool(
                "search_tracks",
                "在本地曲库中搜索",
                JSONObject().put("query", JSONObject().put("type", "string")),
            ),
        )
        put(
            tool(
                "play_track",
                "按曲目 ID 播放",
                JSONObject().put("id", JSONObject().put("type", "string")),
            ),
        )
        put(tool("get_library_stats", "曲库与播放统计", JSONObject()))
    }

    private fun tool(name: String, description: String, properties: JSONObject): JSONObject =
        JSONObject().apply {
            put("name", name)
            put("description", description)
            put(
                "inputSchema",
                JSONObject().put("type", "object").put("properties", properties),
            )
        }

    private fun callTool(name: String, args: JSONObject): JSONObject {
        val payload = when (name) {
            "get_now_playing" -> hooks.nowPlaying()
            "control_playback" -> {
                val action = args.optString("action")
                val value = args.optString("value").ifBlank { null }
                JSONObject().put("ok", hooks.control(action, value))
            }
            "search_tracks" -> JSONObject().put("tracks", hooks.search(args.optString("query")))
            "play_track" -> JSONObject().put(
                "ok",
                hooks.control("play-track", args.optString("id")),
            )
            "get_library_stats" -> hooks.stats()
            else -> return JSONObject().put("isError", true).put(
                "content",
                JSONArray().put(JSONObject().put("type", "text").put("text", "未知工具: $name")),
            )
        }
        return JSONObject().put(
            "content",
            JSONArray().put(JSONObject().put("type", "text").put("text", payload.toString())),
        )
    }

    private fun error(id: Any?, code: Int, message: String): JSONObject = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", id)
        .put("error", JSONObject().put("code", code).put("message", message))

    // ---------------------------------------------------------------------
    // HTTP 基础
    // ---------------------------------------------------------------------

    private fun readHead(input: BufferedInputStream): Triple<String, String, Map<String, String>>? {
        val builder = StringBuilder()
        while (true) {
            val byte = input.read()
            if (byte == -1) return null
            builder.append(byte.toChar())
            if (builder.endsWith("\r\n\r\n")) break
            if (builder.length > 16_384) return null
        }
        val lines = builder.toString().trim().split("\r\n")
        val parts = lines.firstOrNull()?.split(' ') ?: return null
        if (parts.size < 2) return null
        val headers = HashMap<String, String>()
        lines.drop(1).forEach { line ->
            val index = line.indexOf(':')
            if (index > 0) headers[line.substring(0, index).trim().lowercase()] =
                line.substring(index + 1).trim()
        }
        return Triple(parts[0].uppercase(), parts[1], headers)
    }

    private fun respond(output: OutputStream, status: Int, body: JSONObject?) {
        val text = body?.toString().orEmpty()
        val bytes = text.toByteArray()
        val head = buildString {
            append("HTTP/1.1 $status ${reason(status)}\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Headers: content-type, mcp-session-id\r\n")
            append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            append("Connection: close\r\n\r\n")
        }
        runCatching {
            output.write(head.toByteArray())
            output.write(bytes)
            output.flush()
        }
    }

    private fun reason(status: Int): String = when (status) {
        200 -> "OK"
        204 -> "No Content"
        400 -> "Bad Request"
        404 -> "Not Found"
        else -> "OK"
    }

    private fun queryParam(path: String, key: String): String? {
        val query = path.substringAfter('?', "")
        if (query.isEmpty()) return null
        return query.split('&').firstOrNull { it.substringBefore('=') == key }
            ?.substringAfter('=', "")
            ?.let { java.net.URLDecoder.decode(it, "UTF-8") }
    }

    private fun versionName(): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.2.1"
    }.getOrDefault("1.2.1")
}
