package top.imsyy.splayernext.playback

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.media.app.NotificationCompat.MediaStyle
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionResult
import androidx.core.app.NotificationCompat
import top.imsyy.splayernext.MainActivity
import top.imsyy.splayernext.R
import top.imsyy.splayernext.SPlayerApp

/**
 * 播放前台服务
 *
 * 承担三件事：
 * 1. 托管 MediaSession（蓝牙/线控/锁屏控制）
 * 2. 维护媒体通知，并把当前歌词显示在通知副标题上
 *    —— 这是桌面端「任务栏歌词 / 桌面歌词」在 Android 上的等价能力
 * 3. 把系统侧的控制动作转成 PlayerEvent 回灌渲染层，保持单一数据源
 */
@UnstableApi
class PlaybackService : MediaSessionService() {

    private var session: MediaSession? = null
    private val handler = Handler(Looper.getMainLooper())
    private var lastLyric: String? = null
    private var lastNotifiedState: String? = null
    private var lastTrackKey: String? = null

    private val lyricTicker = object : Runnable {
        override fun run() {
            refreshNotificationIfNeeded()
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        createChannel()
        // 进入前台，避免 startForegroundService 后 5 秒内未调用 startForeground 被系统回收
        runCatching { startForeground(NOTIFICATION_ID, buildNotification()) }
        val container = (application as SPlayerApp).container
        val player = container.player.attachPlayer()
        session = MediaSession.Builder(this, player)
            .setSessionActivity(contentIntent())
            .setCallback(
                object : MediaSession.Callback {
                    override fun onPlayerCommandRequest(
                        session: MediaSession,
                        controller: MediaSession.ControllerInfo,
                        command: Int,
                    ): Int {
                        // 播放/暂停/上一首/下一首交由渲染层处理，保证队列与 UI 状态一致
                        when (command) {
                            Player.COMMAND_PLAY_PAUSE -> {
                                container.player.dispatch(
                                    if (player.isPlaying) "pause" else "play",
                                )
                                return SessionResult.RESULT_SUCCESS
                            }
                            Player.COMMAND_SEEK_TO_NEXT,
                            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                            -> {
                                container.player.dispatch("next")
                                return SessionResult.RESULT_SUCCESS
                            }
                            Player.COMMAND_SEEK_TO_PREVIOUS,
                            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                            -> {
                                container.player.dispatch("prev")
                                return SessionResult.RESULT_SUCCESS
                            }
                            else -> Unit
                        }
                        return super.onPlayerCommandRequest(session, controller, command)
                    }
                },
            )
            .build()
        handler.post(lyricTicker)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        val notification = buildNotification()
        val manager = getSystemService(NotificationManager::class.java)
        if (startInForegroundRequired) {
            startForeground(NOTIFICATION_ID, notification)
        } else {
            manager.notify(NOTIFICATION_ID, notification)
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 与桌面端一致：关闭窗口即停止播放
        (application as SPlayerApp).container.player.dispatch("stop")
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        handler.removeCallbacks(lyricTicker)
        session?.release()
        session = null
        instance = null
        super.onDestroy()
    }

    /** 歌词/状态/曲目变化时刷新通知 */
    private fun refreshNotificationIfNeeded() {
        val manager = getSystemService(NotificationManager::class.java)
        val lyric = NowPlayingHub.currentLine(NowPlayingHub.position)
        val state = NowPlayingHub.state
        val trackKey = NowPlayingHub.currentTrack()?.let { track ->
            listOf(
                track.optString("id"),
                track.optString("title"),
                track.optString("cover"),
            ).joinToString("|")
        }
        if (lyric != lastLyric || state != lastNotifiedState || trackKey != lastTrackKey) {
            lastLyric = lyric
            lastNotifiedState = state
            lastTrackKey = trackKey
            runCatching { manager.notify(NOTIFICATION_ID, buildNotification()) }
        }
    }

    /** 构建媒体通知 */
    private fun buildNotification(): Notification {
        val track = NowPlayingHub.currentTrack()
        val player = (application as SPlayerApp).container.player.attachPlayer()
        val mediaMetadata = player.currentMediaItem?.mediaMetadata
        val title = track?.optString("title").orEmpty()
            .ifEmpty { mediaMetadata?.title?.toString().orEmpty() }
            .ifEmpty { "SPlayer Next" }
        val artist = track?.optJSONArray("artists")?.optJSONObject(0)?.optString("name").orEmpty()
            .ifEmpty { mediaMetadata?.artist?.toString().orEmpty() }
        val album = track?.optJSONObject("album")?.optString("name").orEmpty()
            .ifEmpty { mediaMetadata?.albumTitle?.toString().orEmpty() }
        val lyric = NowPlayingHub.currentLine(NowPlayingHub.position)
        val playing = NowPlayingHub.state == "playing"

        val builder = NotificationCompat.Builder(this, CHANNEL_PLAYBACK)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(lyric ?: artist)
            .setSubText(listOfNotNull(artist.takeIf { it.isNotBlank() }, album.takeIf { it.isNotBlank() }).joinToString(" · "))
            .setContentIntent(contentIntent())
            .setOngoing(playing)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .addAction(R.drawable.ic_prev, "上一首", action(ACTION_PREV))
            .addAction(
                if (playing) R.drawable.ic_pause else R.drawable.ic_play,
                if (playing) "暂停" else "播放",
                action(ACTION_TOGGLE),
            )
            .addAction(R.drawable.ic_next, "下一首", action(ACTION_NEXT))

        session?.let {
            builder.setStyle(
                MediaStyle()
                    .setMediaSession(it.sessionCompatToken)
                    .setShowActionsInCompactView(0, 1, 2),
            )
        }
        return builder.build()
    }

    private fun contentIntent(): PendingIntent =
        PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun action(action: String): PendingIntent =
        PendingIntent.getBroadcast(
            this,
            action.hashCode(),
            Intent(this, MediaActionReceiver::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_PLAYBACK) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_PLAYBACK,
                getString(R.string.notification_channel_playback),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            },
        )
    }

    companion object {
        const val CHANNEL_PLAYBACK = "splayer_playback"
        const val NOTIFICATION_ID = 1001
        const val ACTION_PREV = "top.imsyy.splayernext.PREV"
        const val ACTION_NEXT = "top.imsyy.splayernext.NEXT"
        const val ACTION_TOGGLE = "top.imsyy.splayernext.TOGGLE"

        @Volatile
        var instance: PlaybackService? = null
            private set

        /** 启动服务，确保通知与 MediaSession 就绪 */
        fun start(context: Context) {
            val intent = Intent(context, PlaybackService::class.java)
            runCatching { context.startForegroundService(intent) }
        }

        /** 已存在时不再重复 startForegroundService，避免后台限制抛错 */
        fun ensureStarted(context: Context) {
            if (instance != null) return
            start(context)
        }
    }
}

/** 通知栏按钮回调 */
class MediaActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val player = (context.applicationContext as SPlayerApp).container.player
        when (intent.action) {
            PlaybackService.ACTION_PREV -> player.dispatch("prev")
            PlaybackService.ACTION_NEXT -> player.dispatch("next")
            PlaybackService.ACTION_TOGGLE -> {
                val playing = NowPlayingHub.state == "playing"
                player.dispatch(if (playing) "pause" else "play")
            }
        }
    }
}

