package com.ahmsayed.litevlc.services

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.media.app.NotificationCompat.MediaStyle
import com.ahmsayed.litevlc.LiteVlcApp
import com.ahmsayed.litevlc.R
import com.ahmsayed.litevlc.engine.MpvEngine
import com.ahmsayed.litevlc.ui.PlayerActivity

/**
 * Lightweight foreground notification service for background audio playback & lock-screen controls.
 */
class BackgroundAudioService : Service(), MpvEngine.Listener {

    companion object {
        private const val CHANNEL_ID = "litevlc_playback"
        private const val NOTIF_ID = 1042
        const val ACTION_TOGGLE_PAUSE = "com.ahmsayed.litevlc.ACTION_TOGGLE_PAUSE"
        const val ACTION_PREV = "com.ahmsayed.litevlc.ACTION_PREV"
        const val ACTION_NEXT = "com.ahmsayed.litevlc.ACTION_NEXT"
        const val ACTION_STOP = "com.ahmsayed.litevlc.ACTION_STOP"

        fun start(context: Context) {
            val intent = Intent(context, BackgroundAudioService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, BackgroundAudioService::class.java))
        }
    }

    private val app: LiteVlcApp get() = LiteVlcApp.instance

    override fun onCreate() {
        super.onCreate()
        createChannel()
        app.engine.addListener(this)
        startForeground(NOTIF_ID, buildNotification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE_PAUSE -> app.engine.togglePause()
            ACTION_PREV -> playRelative(-1)
            ACTION_NEXT -> playRelative(+1)
            ACTION_STOP -> {
                app.engine.stop()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        updateNotification()
        return START_NOT_STICKY
    }

    private fun playRelative(delta: Int) {
        val list = app.activePlaylist
        if (list.isEmpty()) return
        val next = (app.activePlaylistIndex + delta).coerceIn(0, list.lastIndex)
        if (next != app.activePlaylistIndex) {
            for (i in list.indices) list[i].isPlaying = i == next
            app.activePlaylistIndex = next
            val item = list[next]
            app.engine.loadMedia(item.uri, item.title)
        }
    }

    override fun onPauseChanged(paused: Boolean) = updateNotification()
    override fun onMediaTitleChanged(title: String) = updateNotification()
    override fun onFileEnded(isEof: Boolean) {
        if (!isEof) return
        val list = app.activePlaylist
        if (app.activePlaylistIndex + 1 < list.size) {
            playRelative(+1)
        }
    }

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIF_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, PlayerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        fun actionPi(action: String, reqCode: Int): PendingIntent = PendingIntent.getService(
            this, reqCode, Intent(this, BackgroundAudioService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val paused = app.engine.isPaused
        val title = app.engine.currentTitle.ifBlank { "LiteVLC" }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_play_arrow)
            .setContentTitle(title)
            .setContentText(if (paused) "Paused • LiteVLC" else "Playing • LiteVLC")
            .setContentIntent(contentPi)
            .setOngoing(!paused)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(R.drawable.ic_skip_previous, "Previous", actionPi(ACTION_PREV, 1))
            .addAction(
                if (paused) R.drawable.ic_play_arrow else R.drawable.ic_pause,
                if (paused) "Play" else "Pause",
                actionPi(ACTION_TOGGLE_PAUSE, 2)
            )
            .addAction(R.drawable.ic_skip_next, "Next", actionPi(ACTION_NEXT, 3))
            .addAction(R.drawable.ic_close, "Stop", actionPi(ACTION_STOP, 4))
            .setStyle(MediaStyle().setShowActionsInCompactView(0, 1, 2))
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val ch = NotificationChannel(CHANNEL_ID, "LiteVLC Playback", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Background audio and video playback controls"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    override fun onDestroy() {
        app.engine.removeListener(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
