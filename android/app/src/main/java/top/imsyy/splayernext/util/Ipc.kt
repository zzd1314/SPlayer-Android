package top.imsyy.splayernext.util

import org.json.JSONArray
import org.json.JSONObject

/**
 * IPC 响应包装
 *
 * 与 shared/types/player.ts 的 IpcResponse 一致：
 * Electron 端所有 player / library 通道都返回 { success, data?, error? }。
 */
fun ipcOk(data: Any? = null): JSONObject = JSONObject().apply {
    put("success", true)
    if (data != null) put("data", data)
}

/** 失败响应 */
fun ipcFail(error: String = "UNKNOWN", httpStatus: Int? = null): JSONObject = JSONObject().apply {
    put("success", false)
    put("error", error)
    if (httpStatus != null) put("httpStatus", httpStatus)
}

/** 把任意可序列化对象包成原生返回信封 */
fun nativeOk(data: Any? = null): JSONObject = JSONObject().apply {
    put("ok", true)
    if (data != null) put("data", data)
}

/** 原生返回失败 */
fun nativeFail(message: String): JSONObject = JSONObject().put("ok", false).put("error", message)

/** 列表转 JSONArray */
fun List<JSONObject>.toJsonArray(): JSONArray = JSONArray().also { array -> forEach { array.put(it) } }
