package top.imsyy.splayernext

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding

/**
 * 网易云官方网页登录
 *
 * 网易云已对二维码登录接口做风控（常见返回 8821），因此“自动获取”改为
 * 在应用内打开官方登录页，用户可用手机号/验证码正常登录；登录成功后从
 * WebView 的 CookieManager 取出 MUSIC_U，写回原生 CookieStore。
 */
class LoginWebActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_COOKIE = "cookie"
        private const val LOGIN_URL = "https://music.163.com/login"
        private const val COOKIE_URL = "https://music.163.com"
    }

    private lateinit var webView: WebView
    private lateinit var progressBar: ProgressBar
    private val handler = Handler(Looper.getMainLooper())
    private var finished = false

    private val cookiePoll = object : Runnable {
        override fun run() {
            if (finished) return
            checkCookie()
            if (!finished) handler.postDelayed(this, 700)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_login_web)

        window.statusBarColor = Color.parseColor("#101014")
        window.navigationBarColor = Color.parseColor("#101014")
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            view.updatePadding(
                left = bars.left,
                top = bars.top,
                right = bars.right,
                bottom = bars.bottom,
            )
            insets
        }

        progressBar = findViewById(R.id.progress)
        findViewById<TextView>(R.id.btnClose).setOnClickListener { finish() }
        findViewById<TextView>(R.id.btnBack).setOnClickListener {
            if (webView.canGoBack()) webView.goBack() else finish()
        }

        webView = findViewById<WebView>(R.id.webView).apply {
            setBackgroundColor(Color.WHITE)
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
            }
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    progressBar.visibility = View.VISIBLE
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    progressBar.visibility = View.GONE
                    checkCookie()
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): Boolean {
                    val url = request?.url?.toString().orEmpty()
                    // 登录可能经过 passport / 163 域名，https 页面都留在 WebView 内，
                    // 保证最终写回 music.163.com 的 MUSIC_U 能被同一个 CookieStore 看到。
                    return !url.startsWith("http://") && !url.startsWith("https://")
                }
            }
            loadUrl(LOGIN_URL)
        }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (webView.canGoBack()) webView.goBack() else finish()
                }
            },
        )

        handler.postDelayed(cookiePoll, 800)
    }

    /** 官方页面登录成功后，CookieManager 里会出现 MUSIC_U */
    private fun checkCookie() {
        if (finished) return
        // 登录页会跳到 y.music.163.com/m/login，MUSIC_U 可能挂在子域，
        // 两个入口都取一次，避免只查主域漏掉。
        val cookie = listOf(COOKIE_URL, "https://y.music.163.com")
            .mapNotNull { url ->
                runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
            }
            .filter { it.isNotBlank() }
            .joinToString("; ")
        if (!cookie.contains("MUSIC_U=")) return
        finished = true
        handler.removeCallbacksAndMessages(null)
        setResult(
            RESULT_OK,
            Intent().putExtra(EXTRA_COOKIE, cookie),
        )
        finish()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (::webView.isInitialized) {
            webView.stopLoading()
            webView.loadUrl("about:blank")
            webView.destroy()
        }
        super.onDestroy()
    }
}

