package top.imsyy.splayernext.lyric

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import top.imsyy.splayernext.data.ConfigRepository
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 安卓桌面歌词悬浮窗。
 *
 * 原生层持有完整歌词时间轴，按 100ms 刷新当前行；WebView 只负责在切歌、
 * 歌词加载、暂停/继续时推送数据，因此应用退到后台后歌词仍能继续滚动。
 */
class DesktopLyricOverlay(
    private val activity: android.app.Activity,
    private val config: ConfigRepository,
    private val onClosed: () -> Unit,
) {
    private val windowManager =
        activity.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val handler = Handler(Looper.getMainLooper())
    private val prefs = activity.getSharedPreferences("desktop_lyric", Context.MODE_PRIVATE)

    private var root: FrameLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var mainText: TextView? = null
    private var subText: TextView? = null

    private data class Line(val time: Long, val text: String, val translation: String)

    private val lines = mutableListOf<Line>()
    private var basePosition = 0L
    private var baseRealtime = 0L
    private var playing = false
    private var song = ""
    private var artist = ""

    private var lastMain = ""
    private var lastSub = ""

    val isShowing: Boolean
        get() = root != null

    /** 显示悬浮窗；没有悬浮窗权限时返回 false */
    fun show(): Boolean {
        root?.let {
            refreshStyle()
            return true
        }
        val metrics = activity.resources.displayMetrics
        val width = min(metrics.widthPixels - dp(32), dp(680)).coerceAtLeast(dp(220))
        val view = buildView()
        val layout = WindowManager.LayoutParams(
            width,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt("x", (metrics.widthPixels - width) / 2)
            y = prefs.getInt("y", dp(96))
        }
        return runCatching {
            windowManager.addView(view, layout)
            root = view
            params = layout
            refreshStyle()
            handler.post(ticker)
            true
        }.getOrElse {
            root = null
            params = null
            false
        }
    }

    fun hide() {
        handler.removeCallbacks(ticker)
        root?.let { view -> runCatching { windowManager.removeView(view) } }
        root = null
        params = null
    }

    /** 接收 WebView 推送的歌曲、歌词与当前进度 */
    fun update(payload: JSONObject) {
        val next = mutableListOf<Line>()
        val array: JSONArray = payload.optJSONArray("lines") ?: JSONArray()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val text = item.optString("text").trim()
            if (text.isEmpty()) continue
            next.add(
                Line(
                    time = item.optLong("time", 0L).coerceAtLeast(0L),
                    text = text,
                    translation = item.optString("translation").trim(),
                ),
            )
        }
        lines.clear()
        lines.addAll(next.sortedBy { it.time })
        song = payload.optString("song").trim()
        artist = payload.optString("artist").trim()
        basePosition = payload.optLong("position", 0L).coerceAtLeast(0L)
        baseRealtime = SystemClock.elapsedRealtime()
        playing = payload.optBoolean("playing", false)
        render(force = true)
    }

    /** 播放进度校准，不重新下发歌词 */
    fun updatePlayback(position: Long, isPlaying: Boolean) {
        basePosition = position.coerceAtLeast(0L)
        baseRealtime = SystemClock.elapsedRealtime()
        playing = isPlaying
        render(force = true)
    }

    /** 设置项变化后刷新字号、颜色、翻译开关 */
    fun refreshStyle() {
        val main = mainText ?: return
        val sub = subText ?: return
        val size = config.int("desktopLyric.fontSize", 24).coerceIn(14, 48)
        main.setTextSize(TypedValue.COMPLEX_UNIT_SP, size.toFloat())
        val weight = config.int("desktopLyric.fontWeight", 600)
        main.typeface = Typeface.create(
            Typeface.DEFAULT,
            if (weight >= 600) Typeface.BOLD else Typeface.NORMAL,
        )
        main.setTextColor(parseColor(config.string("desktopLyric.playedColor"), Color.WHITE))
        sub.setTextColor(
            withAlpha(
                parseColor(config.string("desktopLyric.unplayedColor"), Color.WHITE),
                0.72f,
            ),
        )
        val mask = config.bool("desktopLyric.backgroundMask", false)
        val color = if (mask) {
            parseColor(
                config.string("desktopLyric.backgroundMaskColor"),
                Color.parseColor("#E612151C"),
            )
        } else {
            Color.parseColor("#E612151C")
        }
        (root?.background as? GradientDrawable)?.setColor(color)
        render(force = true)
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (root == null) return
            render()
            handler.postDelayed(this, 100L)
        }
    }

    private fun render(force: Boolean = false) {
        val main = mainText ?: return
        val sub = subText ?: return
        val position = if (playing) {
            basePosition + (SystemClock.elapsedRealtime() - baseRealtime)
        } else {
            basePosition
        }
        var index = -1
        for (i in lines.indices) {
            if (lines[i].time <= position + 120L) index = i else break
        }
        val line = lines.getOrNull(index)
        val mainValue = line?.text?.takeIf { it.isNotBlank() }
            ?: song.takeIf { it.isNotBlank() }
            ?: "桌面歌词"

        val showTranslation = config.bool("desktopLyric.showTranslation", true)
        val doubleLine = config.bool("desktopLyric.doubleLine", true)
        var subValue = ""
        if (line != null) {
            subValue = if (showTranslation && line.translation.isNotBlank()) {
                line.translation
            } else {
                lines.getOrNull(index + 1)?.text.orEmpty()
            }
        } else {
            subValue = artist.ifBlank { "在播放器中播放歌曲后显示歌词" }
        }
        if (!doubleLine) subValue = ""

        if (force || mainValue != lastMain) {
            main.text = mainValue
            lastMain = mainValue
        }
        if (force || subValue != lastSub) {
            sub.text = subValue
            sub.visibility = if (subValue.isBlank()) View.GONE else View.VISIBLE
            lastSub = subValue
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildView(): FrameLayout {
        val root = FrameLayout(activity).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(Color.parseColor("#E612151C"))
                setStroke(dp(1), Color.parseColor("#33FFFFFF"))
            }
            elevation = dp(10).toFloat()
            contentDescription = "桌面歌词"
        }

        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(12), dp(8), dp(12))
        }
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val main = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            setTextColor(Color.WHITE)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setShadowLayer(dp(4).toFloat(), 0f, dp(1).toFloat(), Color.parseColor("#99000000"))
        }
        val sub = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor("#B8FFFFFF"))
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(5), 0, 0)
        }
        mainText = main
        subText = sub
        column.addView(
            main,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        column.addView(
            sub,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        val close = TextView(activity).apply {
            text = "×"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTextColor(Color.parseColor("#99FFFFFF"))
            gravity = Gravity.CENTER
            contentDescription = "关闭桌面歌词"
            setOnClickListener {
                hide()
                onClosed()
            }
        }
        row.addView(
            column,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        row.addView(
            close,
            LinearLayout.LayoutParams(dp(36), dp(36)),
        )
        root.addView(
            row,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        attachDrag(root)
        return root
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDrag(view: View) {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false

        view.setOnTouchListener { _, event ->
            val layout = params ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = layout.x
                    startY = layout.y
                    dragging = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).roundToInt()
                    val dy = (event.rawY - downRawY).roundToInt()
                    if (!dragging && (dx * dx + dy * dy) > dp(6) * dp(6)) dragging = true
                    if (dragging) {
                        val metrics = activity.resources.displayMetrics
                        val viewWidth = root?.width ?: layout.width
                        val viewHeight = root?.height ?: dp(72)
                        layout.x = (startX + dx).coerceIn(
                            0,
                            max(0, metrics.widthPixels - viewWidth),
                        )
                        layout.y = (startY + dy).coerceIn(
                            0,
                            max(0, metrics.heightPixels - viewHeight - dp(24)),
                        )
                        runCatching { windowManager.updateViewLayout(view, layout) }
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        prefs.edit()
                            .putInt("x", layout.x)
                            .putInt("y", layout.y)
                            .apply()
                    }
                    dragging = false
                    true
                }

                else -> false
            }
        }
    }

    private fun parseColor(value: String?, fallback: Int): Int {
        if (value.isNullOrBlank()) return fallback
        runCatching { return Color.parseColor(value) }
        val match = Regex("""rgba?\(([^)]+)\)""").find(value) ?: return fallback
        val parts = match.groupValues[1].split(",").map { it.trim() }
        if (parts.size < 3) return fallback
        val red = parts[0].toFloatOrNull()?.roundToInt() ?: return fallback
        val green = parts[1].toFloatOrNull()?.roundToInt() ?: return fallback
        val blue = parts[2].toFloatOrNull()?.roundToInt() ?: return fallback
        val alpha = if (parts.size >= 4) {
            (parts[3].toFloatOrNull()?.times(255f)?.roundToInt() ?: 255)
        } else {
            255
        }
        return Color.argb(
            alpha.coerceIn(0, 255),
            red.coerceIn(0, 255),
            green.coerceIn(0, 255),
            blue.coerceIn(0, 255),
        )
    }

    private fun withAlpha(color: Int, factor: Float): Int =
        Color.argb(
            (Color.alpha(color) * factor).roundToInt().coerceIn(0, 255),
            Color.red(color),
            Color.green(color),
            Color.blue(color),
        )

    private fun dp(value: Int): Int =
        (value * activity.resources.displayMetrics.density).roundToInt()
}
