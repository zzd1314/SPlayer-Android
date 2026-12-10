package top.imsyy.splayernext

import android.app.Application
import top.imsyy.splayernext.data.AppContainer
import top.imsyy.splayernext.util.Log
import kotlin.concurrent.thread

/**
 * 应用入口
 *
 * 与 Electron 主进程的职责边界对齐：这里持有全部"主进程级"单例
 * （配置、数据库、曲库、下载、流媒体、歌词），WebView 只负责渲染。
 */
class SPlayerApp : Application() {

    /** 全局容器 */
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        container = AppContainer(this)
        // 本机 HTTP 服务（外部 API / MCP）在后台启动，失败不影响主流程
        thread(name = "api-bootstrap", isDaemon = true) {
            runCatching { container.api.start() }
                .onFailure { Log.w("api", "启动失败: ${it.message}") }
        }
        // 首次启动且已授予音频权限时自动扫一遍曲库，避免首页空白
        thread(name = "library-bootstrap", isDaemon = true) {
            runCatching {
                val granted = checkSelfPermission(android.Manifest.permission.READ_MEDIA_AUDIO) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                if (granted && kotlinx.coroutines.runBlocking { container.database.tracks().count() } == 0) {
                    container.library.scan(false)
                }
            }.onFailure { Log.w("library", "自动扫描失败: ${it.message}") }
        }
    }

    companion object {
        lateinit var instance: SPlayerApp
            private set
    }
}
