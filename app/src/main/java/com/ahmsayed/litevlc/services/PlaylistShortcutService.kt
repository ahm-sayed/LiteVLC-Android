package com.ahmsayed.litevlc.services

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.ahmsayed.litevlc.LiteVlcApp
import com.ahmsayed.litevlc.R
import com.ahmsayed.litevlc.models.SavedPlaylist
import com.ahmsayed.litevlc.ui.PlayerActivity

/**
 * Manages:
 * 1. Pinned Home Screen Shortcuts for any Saved Playlist (Normal OR Auto-Randomize / Mix mode!).
 * 2. Dynamic launcher long-press shortcuts for your top playlists.
 * 3. Persistent Notification Panel shortcuts (with 1-tap Play, Mix/Randomize, and Unpin buttons!).
 */
object PlaylistShortcutService {

    private const val CHANNEL_ID = "litevlc_pinned_playlists"
    const val ACTION_UNPIN_NOTIFICATION = "com.ahmsayed.litevlc.action.UNPIN_PLAYLIST_NOTIF"
    const val EXTRA_PLAYLIST_ID = "playlist_id"

    fun buildPlaylistLaunchIntent(context: Context, playlistId: String, shuffleOnStart: Boolean): Intent {
        return Intent(context, PlayerActivity::class.java).apply {
            action = PlayerActivity.ACTION_OPEN_SAVED_PLAYLIST
            data = Uri.parse("litevlc://playlist/$playlistId?shuffle=$shuffleOnStart")
            putExtra(PlayerActivity.EXTRA_SAVED_PLAYLIST_ID, playlistId)
            putExtra(PlayerActivity.EXTRA_SHUFFLE_ON_START, shuffleOnStart)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
    }

    fun pinToHomeScreen(context: Context, playlist: SavedPlaylist, shuffleOnStart: Boolean): Boolean {
        val shortcutId = "pl_${playlist.id}_${if (shuffleOnStart) "mix" else "play"}"
        val shortLabel = if (shuffleOnStart) "${playlist.name} (Mix)" else playlist.name
        val longLabel = if (shuffleOnStart) "Mix ${playlist.name} (${playlist.items.size})" else "Play ${playlist.name} (${playlist.items.size})"

        val launchIntent = buildPlaylistLaunchIntent(context, playlist.id, shuffleOnStart)
        val shortcut = ShortcutInfoCompat.Builder(context, shortcutId)
            .setShortLabel(shortLabel.take(25))
            .setLongLabel(longLabel.take(45))
            .setIcon(IconCompat.createWithResource(context, R.mipmap.ic_launcher))
            .setIntent(launchIntent)
            .build()

        return if (ShortcutManagerCompat.isRequestPinShortcutSupported(context)) {
            ShortcutManagerCompat.requestPinShortcut(context, shortcut, null)
            true
        } else {
            false
        }
    }

    fun syncDynamicShortcuts(context: Context, playlists: List<SavedPlaylist>) {
        try {
            val top = playlists.filter { it.items.isNotEmpty() }.take(4).map { pl ->
                val shuffle = pl.defaultShuffle
                val label = if (shuffle) "Mix: ${pl.name}" else pl.name
                ShortcutInfoCompat.Builder(context, "dyn_${pl.id}")
                    .setShortLabel(label.take(25))
                    .setLongLabel("${pl.name} (${pl.items.size} items)".take(45))
                    .setIcon(IconCompat.createWithResource(context, R.mipmap.ic_launcher))
                    .setIntent(buildPlaylistLaunchIntent(context, pl.id, shuffle))
                    .build()
            }
            ShortcutManagerCompat.setDynamicShortcuts(context, top)
        } catch (_: Throwable) {
        }
    }

    fun hasNotificationPermission(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    private fun notificationIdFor(playlistId: String): Int {
        return 40000 + (playlistId.hashCode() and 0x7FFF)
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "Pinned Playlists",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Quick-launch shortcuts for your pinned LiteVLC playlists"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(ch)
            }
        }
    }

    fun pinToNotificationPanel(context: Context, playlist: SavedPlaylist): Boolean {
        if (!hasNotificationPermission(context)) return false
        ensureChannel(context)

        val notifId = notificationIdFor(playlist.id)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        val bodyIntent = buildPlaylistLaunchIntent(context, playlist.id, playlist.defaultShuffle)
        val bodyPi = PendingIntent.getActivity(context, notifId, bodyIntent, flags)

        val playIntent = buildPlaylistLaunchIntent(context, playlist.id, shuffleOnStart = false)
        val playPi = PendingIntent.getActivity(context, notifId + 1, playIntent, flags)

        val mixIntent = buildPlaylistLaunchIntent(context, playlist.id, shuffleOnStart = true)
        val mixPi = PendingIntent.getActivity(context, notifId + 2, mixIntent, flags)

        val unpinIntent = Intent(context, PlaylistNotificationReceiver::class.java).apply {
            action = ACTION_UNPIN_NOTIFICATION
            putExtra(EXTRA_PLAYLIST_ID, playlist.id)
        }
        val unpinPi = PendingIntent.getBroadcast(context, notifId + 3, unpinIntent, flags)

        val itemWord = if (playlist.items.size == 1) "item" else "items"
        val subText = if (playlist.defaultShuffle) {
            "${playlist.items.size} $itemWord  •  Auto-Randomize ON"
        } else {
            "${playlist.items.size} $itemWord  •  Tap Play or Mix"
        }

        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_playlist)
            .setContentTitle(playlist.name)
            .setContentText(subText)
            .setContentIntent(bodyPi)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .addAction(R.drawable.ic_play_arrow, "Play", playPi)
            .addAction(R.drawable.ic_shuffle, "Mix", mixPi)
            .addAction(R.drawable.ic_close, "Unpin", unpinPi)
            .build()

        val nm = context.getSystemService(NotificationManager::class.java)
        nm.notify(notifId, notif)

        val app = LiteVlcApp.instance
        app.state.pinnedNotificationPlaylistIds.add(playlist.id)
        app.saveState()
        return true
    }

    fun unpinFromNotificationPanel(context: Context, playlistId: String) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.cancel(notificationIdFor(playlistId))
        val app = LiteVlcApp.instance
        if (app.state.pinnedNotificationPlaylistIds.remove(playlistId)) {
            app.saveState()
        }
    }

    fun restorePinnedNotifications(context: Context) {
        if (!hasNotificationPermission(context)) return
        val app = LiteVlcApp.instance
        val validIds = app.state.savedPlaylists.map { it.id }.toSet()
        app.state.pinnedNotificationPlaylistIds.retainAll(validIds)
        for (id in app.state.pinnedNotificationPlaylistIds.toList()) {
            val pl = app.state.savedPlaylists.firstOrNull { it.id == id } ?: continue
            if (pl.items.isNotEmpty()) pinToNotificationPanel(context, pl)
        }
    }
}

class PlaylistNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == PlaylistShortcutService.ACTION_UNPIN_NOTIFICATION) {
            val id = intent.getStringExtra(PlaylistShortcutService.EXTRA_PLAYLIST_ID) ?: return
            PlaylistShortcutService.unpinFromNotificationPanel(context, id)
            Toast.makeText(context, "Playlist unpinned from notifications", Toast.LENGTH_SHORT).show()
        }
    }
}
