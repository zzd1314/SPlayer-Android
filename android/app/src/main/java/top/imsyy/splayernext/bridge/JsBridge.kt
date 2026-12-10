package top.imsyy.splayernext.bridge

import android.webkit.JavascriptInterface
import org.json.JSONObject

/**
 * WebView 注入对象
 *
 * 只暴露两个方法，渲染层所有能力都通过 channel 分发，
 * 避免把大量原生方法直接摊到 JS 全局。
 */
class JsBridge(private val router: BridgeRouter) {

    /** 发起一次调用；结果通过 window.__splayerNativeResolve 回传 */
    @JavascriptInterface
    fun invoke(requestId: String, channel: String, payload: String) {
        router.handle(requestId, channel, payload)
    }

    /** 平台信息 */
    @JavascriptInterface
    fun info(): String = JSONObject().apply {
        put("platform", "android")
        put("installType", "apk")
        put("osType", "Android ${android.os.Build.VERSION.RELEASE}")
        put("arch", System.getProperty("os.arch") ?: "arm64")
        put("release", android.os.Build.VERSION.RELEASE)
        put("appVersion", top.imsyy.splayernext.BuildConfig.VERSION_NAME)
    }.toString()
}
