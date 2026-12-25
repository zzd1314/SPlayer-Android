package top.imsyy.splayernext

import android.annotation.SuppressLint
import android.Manifest
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewClientCompat
import org.json.JSONArray
import org.json.JSONObject
import top.imsyy.splayernext.bridge.BridgeRouter
import top.imsyy.splayernext.bridge.JsBridge
import top.imsyy.splayernext.bridge.PickKind
import top.imsyy.splayernext.lyric.DesktopLyricOverlay
import top.imsyy.splayernext.util.Log
import java.io.File
import java.util.Locale

/**
 * 主界面
 *
 * 只做一件事：把打包进 assets 的原项目渲染层跑起来，并提供一个和
 * Electron preload 等价的 window.api。界面完全由 Vue 组件绘制，
 * 原生层不参与任何布局，保证视觉与桌面端一致。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var router: BridgeRouter
    private var rootView: FrameLayout? = null
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private var desktopLyricOverlay: DesktopLyricOverlay? = null
    private var desktopLyricPending = false

    /** 全屏播放器是否展开（展开时进入沉浸式，隐藏系统栏） */
    private var playerExpanded = false

    /** 最近一次收到的安全区（px），用于下发给渲染层的 CSS 变量 */
    private var safeLeft = 0
    private var safeTop = 0
    private var safeRight = 0
    private var safeBottom = 0

    private val appConfig get() = (application as SPlayerApp).container.config

    /** 等待 SAF 返回的请求 */
    private data class PendingPick(val requestId: String, val kind: PickKind, val extra: String? = null)

    private var pendingPick: PendingPick? = null

    private val pickDocument = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> handleDocumentResult(uri) }

    private val pickTree = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri -> handlePickResult(uri) }

    /** 云盘上传支持一次选多首 */
    private val pickCloudFiles = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris -> handleCloudResult(uris) }

    private val createDocument = registerForActivityResult(
        ActivityResultContracts.CreateDocument("*/*"),
    ) { uri -> handlePickResult(uri) }

    private val requestPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { }

    /** 听歌识曲按需申请的录音权限结果回调 */
    private var pendingRecordAction: (() -> Unit)? = null

    private val recordPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        val action = pendingRecordAction
        pendingRecordAction = null
        action?.invoke()
    }

    /** 从“显示在其他应用上层”设置页返回 */
    private val overlayPermission = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        if (!desktopLyricPending) return@registerForActivityResult
        desktopLyricPending = false
        if (Settings.canDrawOverlays(this)) {
            showDesktopLyricNow()
        } else {
            appConfig.set("desktopLyric.enabled", false)
            router.emit("desktopLyric:visibilityChange", "false")
            Toast.makeText(this, "未获得悬浮窗权限，桌面歌词无法显示", Toast.LENGTH_LONG).show()
        }
    }

    /** 等待网易云网页登录返回的 JS 请求 */
    private var pendingLoginWeb: String? = null

    private val loginWeb = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val requestId = pendingLoginWeb ?: return@registerForActivityResult
        pendingLoginWeb = null
        val cookie = result.data?.getStringExtra(LoginWebActivity.EXTRA_COOKIE)
        if (result.resultCode == RESULT_OK && !cookie.isNullOrBlank()) {
            val container = (application as SPlayerApp).container
            container.platforms.setCookie("netease", cookie)
            // 前端契约：window.api.apis.openLoginWeb 直接返回 { ok: true } | { ok: false, error }
            // 桥接层会解包 data，所以这里把业务信封放进 data 里。
            router.resolve(
                requestId,
                JSONObject().put("ok", true).put("data", JSONObject().put("ok", true)),
            )
        } else {
            router.resolve(
                requestId,
                JSONObject().put("ok", true)
                    .put("data", JSONObject().put("ok", false).put("error", "canceled")),
            )
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        current = this
        configureSystemBars()

        val container = (application as SPlayerApp).container
        router = BridgeRouter(this, container)

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#101014"))
            overScrollMode = View.OVER_SCROLL_NEVER
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                allowFileAccess = false
                allowContentAccess = true
                mediaPlaybackRequiresUserGesture = false
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
                cacheMode = WebSettings.LOAD_DEFAULT
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                textZoom = 100
            }
            if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)
        }

        val root = FrameLayout(this)
        root.setBackgroundColor(Color.parseColor("#101014"))
        rootView = root
        root.addView(
            webView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        // 边到边：根容器铺满整块屏幕，不再用 padding 给状态栏 / 刘海 / 导航栏让位。
        // 以前那样做会在顶部和横屏两侧露出一条窗口底色（浅色主题下就是白边）。
        // 安全区改为以 CSS 变量 --safe-* 下发给渲染层，由页面自己给交互元素留白；
        // 只有输入法弹起时把 WebView 底部顶上去，等价 adjustResize。
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val keyboard = if (ime.bottom > 0) ime.bottom else 0
            if (view.paddingBottom != keyboard) view.setPadding(0, 0, 0, keyboard)
            updateSafeArea(
                left = bars.left,
                top = bars.top,
                right = bars.right,
                bottom = if (keyboard > 0) 0 else bars.bottom,
            )
            WindowInsetsCompat.CONSUMED
        }
        setContentView(root)

        val mediaDir = File(filesDir, "media").apply { mkdirs() }
        val cacheDir = File(filesDir, "cache").apply { mkdirs() }
        val downloadDir = File(filesDir, "downloads").apply { mkdirs() }
        val assetLoader = WebViewAssetLoader.Builder()
            .setDomain("appassets.androidplatform.net")
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/media/", WebViewAssetLoader.InternalStoragePathHandler(this, mediaDir))
            .addPathHandler("/cache/", WebViewAssetLoader.InternalStoragePathHandler(this, cacheDir))
            .addPathHandler(
                "/downloads/",
                WebViewAssetLoader.InternalStoragePathHandler(this, downloadDir),
            )
            .build()

        webView.webViewClient = object : WebViewClientCompat() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? = assetLoader.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest,
            ): Boolean {
                val url = request.url
                if (url.host == "appassets.androidplatform.net") return false
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, url)) }
                return true
            }

            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                // 页面刷新 / 重建后根元素上的 CSS 变量会丢，重新下发一次安全区
                applySafeAreaToWeb()
            }

            override fun onRenderProcessGone(
                view: WebView,
                detail: android.webkit.RenderProcessGoneDetail,
            ): Boolean {
                // 渲染进程被系统回收：重建界面，避免整页白屏
                recreate()
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                Log.d("web", "${message.message()} @${message.lineNumber()}")
                return true
            }

            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams,
            ): Boolean {
                fileChooserCallback?.onReceiveValue(null)
                fileChooserCallback = callback
                return runCatching {
                    val accept = params.acceptTypes?.joinToString(",").orEmpty()
                    val filter = when {
                        accept.contains("image") -> arrayOf("image/*")
                        accept.contains("audio") -> arrayOf("audio/*")
                        else -> arrayOf("*/*")
                    }
                    pickDocument.launch(filter)
                }.isSuccess
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                // 听歌识曲需要在页面内使用麦克风；其余页面权限（摄像头等）一律拒绝
                val wantsAudio = request.resources.any {
                    it == PermissionRequest.RESOURCE_AUDIO_CAPTURE
                }
                if (wantsAudio &&
                    checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                } else {
                    request.deny()
                }
            }
        }

        webView.addJavascriptInterface(JsBridge(router), "SPlayerAndroid")
        router.attach(webView)
        webView.loadUrl(BuildConfig.WEB_ENTRY)
        restoreDesktopLyric()

        // 返回键：先交给渲染层（关闭弹窗 / 收起全屏播放器 / 路由后退）
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    webView.evaluateJavascript(
                        "(function(){try{return window.__splayerAndroidBack?window.__splayerAndroidBack():false}catch(e){return false}})()",
                    ) { result ->
                        if (result != "true") {
                            if (webView.canGoBack()) webView.goBack() else finish()
                        }
                    }
                }
            },
        )

        requestStartupPermissions()
        resolvePendingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        resolvePendingIntent(intent)
    }

    /** 处理外部打开音频 */
    private fun resolvePendingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW) {
            intent.data?.let { uri ->
                runCatching {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
                router.pushExternalFile(uri.toString())
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::router.isInitialized) {
            router.emit("system:darkModeChange", if (isNightMode(newConfig)) "true" else "false")
        }
    }

    private fun isNightMode(config: Configuration): Boolean =
        (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    /** 当前系统是否处于深色模式（网页端「跟随系统」主题使用） */
    fun isSystemDark(): Boolean = isNightMode(resources.configuration)

    /** 按需申请录音权限（听歌识曲）；未授权时也回调，由服务返回权限错误 */
    fun runWithRecordPermission(action: () -> Unit) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            action()
            return
        }
        pendingRecordAction = action
        recordPermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    /** 状态栏 / 导航栏透底，内容边到边铺满；图标深浅跟随应用主题 */
    private fun configureSystemBars() {
        // 真正的边到边：WebView 画到状态栏、刘海和导航栏下面（Android 15 强制，低版本这里同样生效）
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }
        applySystemTheme(JSONObject().put("dark", isSystemDark()))
    }

    /**
     * 把系统栏 / 刘海的安全区同步给渲染层（CSS px，写入根元素的 --safe-* 变量）。
     * 横竖屏切换、系统栏显隐变化时 [onApplyWindowInsets] 会再次回调这里。
     */
    private fun updateSafeArea(left: Int, top: Int, right: Int, bottom: Int) {
        if (left == safeLeft && top == safeTop && right == safeRight && bottom == safeBottom) return
        safeLeft = left
        safeTop = top
        safeRight = right
        safeBottom = bottom
        applySafeAreaToWeb()
    }

    /** 将最近一次安全区写入页面；页面未就绪时静默失败，onPageFinished 会补发 */
    private fun applySafeAreaToWeb() {
        if (!::webView.isInitialized) return
        val density = resources.displayMetrics.density.takeIf { it > 0f } ?: 1f
        val js = String.format(
            Locale.US,
            "(function(){var s=document.documentElement&&document.documentElement.style;if(!s)return;" +
                "s.setProperty('--safe-top','%.1fpx');s.setProperty('--safe-right','%.1fpx');" +
                "s.setProperty('--safe-bottom','%.1fpx');s.setProperty('--safe-left','%.1fpx');})()",
            safeTop / density,
            safeRight / density,
            safeBottom / density,
            safeLeft / density,
        )
        webView.evaluateJavascript(js, null)
    }

    /**
     * 全屏播放器展开 / 收起。
     *
     * 展开时进入沉浸式：隐藏状态栏和导航栏（边缘上滑临时唤出），横屏播歌时
     * 顶部和两侧不再有系统栏占位；收起后恢复系统栏。
     */
    fun setPlayerExpanded(expanded: Boolean) {
        playerExpanded = expanded
        applyImmersiveMode()
    }

    private fun applyImmersiveMode() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        if (playerExpanded) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    /**
     * 渲染层主题变化时同步系统栏。
     *
     * Android 15 已强制边到边，statusBarColor/navigationBarColor 不再可靠；
     * 页面本身铺满整屏，这里的底色只作为窗口 / 过渡时的兜底背景，并切换状态栏图标深浅。
     */
    fun applySystemTheme(payload: JSONObject) {
        val dark = payload.optBoolean("dark", true)
        val fallback = if (dark) "#101014" else "#f6f6f6"
        val colorString = payload.optString("background").ifBlank { fallback }
        val color = runCatching { Color.parseColor(colorString) }.getOrDefault(
            Color.parseColor(fallback),
        )
        rootView?.setBackgroundColor(color)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }

    /**
     * 切换桌面歌词。返回 true 表示悬浮窗已显示；没有悬浮窗权限时会先拉起授权页。
     */
    fun toggleDesktopLyric(): Boolean =
        setDesktopLyricEnabled(!appConfig.bool("desktopLyric.enabled"))

    /** 打开 / 关闭桌面歌词 */
    fun setDesktopLyricEnabled(enabled: Boolean): Boolean {
        if (!enabled) {
            desktopLyricOverlay?.hide()
            appConfig.set("desktopLyric.enabled", false)
            router.emit("desktopLyric:visibilityChange", "false")
            return false
        }
        if (!Settings.canDrawOverlays(this)) {
            desktopLyricPending = true
            appConfig.set("desktopLyric.enabled", false)
            router.emit("desktopLyric:visibilityChange", "false")
            Toast.makeText(
                this,
                "请允许 SPlayer 显示在其他应用上层，返回后自动开启桌面歌词",
                Toast.LENGTH_LONG,
            ).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName"),
            )
            runCatching { overlayPermission.launch(intent) }.onFailure {
                desktopLyricPending = false
                Toast.makeText(this, "无法打开悬浮窗权限设置", Toast.LENGTH_LONG).show()
            }
            return false
        }
        return showDesktopLyricNow()
    }

    /** 已具备权限时创建悬浮窗并同步开关状态 */
    private fun showDesktopLyricNow(): Boolean {
        val overlay = desktopLyricOverlay ?: DesktopLyricOverlay(
            this,
            appConfig,
        ) {
            setDesktopLyricEnabled(false)
        }.also { desktopLyricOverlay = it }
        if (!overlay.show()) {
            appConfig.set("desktopLyric.enabled", false)
            router.emit("desktopLyric:visibilityChange", "false")
            Toast.makeText(this, "桌面歌词窗口创建失败", Toast.LENGTH_LONG).show()
            return false
        }
        appConfig.set("desktopLyric.enabled", true)
        router.emit("desktopLyric:visibilityChange", "true")
        return true
    }

    fun isDesktopLyricOpen(): Boolean = desktopLyricOverlay?.isShowing == true

    fun updateDesktopLyric(payload: JSONObject) {
        desktopLyricOverlay?.update(payload)
    }

    fun updateDesktopLyricPlayback(position: Long, playing: Boolean) {
        desktopLyricOverlay?.updatePlayback(position, playing)
    }

    fun refreshDesktopLyricStyle() {
        desktopLyricOverlay?.refreshStyle()
    }

    /** 应用启动时恢复上次的桌面歌词开关；无权限则关闭，避免开关显示为开但无窗口 */
    private fun restoreDesktopLyric() {
        if (!appConfig.bool("desktopLyric.enabled")) return
        if (!Settings.canDrawOverlays(this)) {
            appConfig.set("desktopLyric.enabled", false)
            return
        }
        showDesktopLyricNow()
    }

    /** 启动时申请必要权限：媒体音频 + 通知（录音权限仅在听歌识曲时按需申请） */
    private fun requestStartupPermissions() {
        val permissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(android.Manifest.permission.READ_MEDIA_AUDIO)
            permissions.add(android.Manifest.permission.POST_NOTIFICATIONS)
        } else {
            permissions.add(android.Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        requestPermissions.launch(permissions.toTypedArray())
    }

    // ---------------------------------------------------------------------
    // 文件选择（SAF）
    // ---------------------------------------------------------------------

    /** 打开官方网页登录，成功后回填 Cookie */
    fun requestLoginWeb(requestId: String) {
        pendingLoginWeb = requestId
        loginWeb.launch(Intent(this, LoginWebActivity::class.java))
    }

    /** 发起一次选择，结果回填给对应的 JS 请求 */
    fun requestPick(requestId: String, kind: PickKind, extra: String? = null) {
        pendingPick = PendingPick(requestId, kind, extra)
        when (kind) {
            PickKind.SCAN_DIR, PickKind.DOWNLOAD_DIR, PickKind.LYRIC_DIR, PickKind.CACHE_DIR ->
                pickTree.launch(null)
            PickKind.IMAGE -> pickDocument.launch(arrayOf("image/*"))
            PickKind.AUDIO_FILES -> pickDocument.launch(arrayOf("audio/*"))
            PickKind.CLOUD_FILES -> pickCloudFiles.launch(arrayOf("audio/*"))
            PickKind.CONFIG_FILE -> pickDocument.launch(arrayOf("application/json", "text/plain", "*/*"))
            PickKind.PLUGIN_FILE -> pickDocument.launch(arrayOf("application/javascript", "text/plain", "*/*"))
            PickKind.SAVE_FILE -> createDocument.launch(extra ?: "splayer.txt")
        }
    }

    /** 文档选择（图片 / 单文件）结果 */
    private fun handleDocumentResult(uri: Uri?) {
        val callback = fileChooserCallback
        if (callback != null) {
            fileChooserCallback = null
            callback.onReceiveValue(if (uri != null) arrayOf(uri) else null)
            return
        }
        handlePickResult(uri)
    }

    /** 云盘批量选择结果：返回 {path,name,size} 列表 */
    private fun handleCloudResult(uris: List<Uri>?) {
        val pending = pendingPick ?: return
        if (pending.kind != PickKind.CLOUD_FILES) return
        pendingPick = null
        val songs = JSONArray()
        uris.orEmpty().forEach { uri ->
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            var name = uri.lastPathSegment?.substringAfterLast('/') ?: "audio"
            var size = 0L
            runCatching {
                contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                        val sizeIndex = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
                        if (nameIndex >= 0) name = cursor.getString(nameIndex) ?: name
                        if (sizeIndex >= 0) size = cursor.getLong(sizeIndex)
                    }
                }
            }
            songs.put(
                JSONObject()
                    .put("path", uri.toString())
                    .put("name", name)
                    .put("size", size),
            )
        }
        router.resolve(pending.requestId, JSONObject().put("ok", true).put("data", songs))
    }

    /** 处理目录选择与保存位置 */
    private fun handlePickResult(uri: Uri?) {
        val pending = pendingPick ?: return
        pendingPick = null
        if (uri == null) {
            val data = when (pending.kind) {
                PickKind.CONFIG_FILE -> JSONObject().put("ok", false).put("reason", "canceled")
                PickKind.SCAN_DIR ->
                    // 前端 addScanDir 契约：取消返回 { success: false, error: SCAN_DIR_NOT_SELECTED }
                    JSONObject().put("success", false).put("error", "SCAN_DIR_NOT_SELECTED")
                else -> JSONObject.NULL
            }
            router.resolve(pending.requestId, JSONObject().put("ok", true).put("data", data))
            return
        }
        runCatching {
            when (pending.kind) {
                PickKind.SCAN_DIR, PickKind.DOWNLOAD_DIR, PickKind.LYRIC_DIR, PickKind.CACHE_DIR -> {
                    // 部分存储提供方只授予只读权限，带写权限会整体失败导致重启后无法访问目录
                    val readWrite = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    val readOnly = Intent.FLAG_GRANT_READ_URI_PERMISSION
                    val persisted = runCatching {
                        contentResolver.takePersistableUriPermission(uri, readWrite)
                    }.isSuccess || runCatching {
                        contentResolver.takePersistableUriPermission(uri, readOnly)
                    }.isSuccess
                    if (!persisted) Log.w("pick", "无法持久化目录访问权限: $uri")
                    router.onDirectoryPicked(pending.requestId, pending.kind, uri.toString())
                }
                PickKind.SAVE_FILE -> router.onSaveTarget(pending.requestId, uri)
                PickKind.IMAGE ->
                    router.onImagePicked(pending.requestId, uri, pending.extra)
                PickKind.AUDIO_FILES ->
                    router.resolve(pending.requestId, JSONObject().put("ok", true).put("data", uri.toString()))
                PickKind.CLOUD_FILES ->
                    router.resolve(pending.requestId, JSONObject().put("ok", true).put("data", JSONArray()))
                PickKind.CONFIG_FILE -> router.onConfigPicked(pending.requestId, uri)
                PickKind.PLUGIN_FILE -> router.onPluginPicked(pending.requestId, uri)
            }
        }.onFailure { error ->
            Log.e("pick", "处理选择失败", error)
            router.resolve(
                pending.requestId,
                JSONObject().put("ok", false).put("error", error.message ?: "pick failed"),
            )
        }
    }

    override fun onResume() {
        super.onResume()
        current = this
        // 回到前台时系统栏可能被重新显示，播放页展开期间重新进入沉浸式
        if (playerExpanded) applyImmersiveMode()
    }

    override fun onPause() {
        super.onPause()
        if (current === this) current = null
    }

    override fun onDestroy() {
        desktopLyricOverlay?.hide()
        desktopLyricOverlay = null
        runCatching { webView.destroy() }
        super.onDestroy()
    }

    companion object {
        /** 当前实例，供桥接层回调 UI */
        @Volatile
        var current: MainActivity? = null
            private set

        /** 便捷构造 JSON 数组 */
        fun jsonArray(items: List<String>): JSONArray = JSONArray().also { array ->
            items.forEach { array.put(it) }
        }
    }
}

