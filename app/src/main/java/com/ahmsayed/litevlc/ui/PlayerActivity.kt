package com.ahmsayed.litevlc.ui

import android.app.AlertDialog
import android.app.PictureInPictureParams
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Rational
import android.view.GestureDetector
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.ahmsayed.litevlc.models.SavedPlaylist
import com.ahmsayed.litevlc.services.PlaylistShortcutService
import com.google.android.material.bottomsheet.BottomSheetDialog
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.ahmsayed.litevlc.LiteVlcApp
import com.ahmsayed.litevlc.R
import com.ahmsayed.litevlc.databinding.ActivityPlayerBinding
import com.ahmsayed.litevlc.engine.MpvEngine
import com.ahmsayed.litevlc.models.AspectMode
import com.ahmsayed.litevlc.models.LoopMode
import com.ahmsayed.litevlc.models.MediaTrack
import com.ahmsayed.litevlc.models.PlaylistItem
import com.ahmsayed.litevlc.models.RecentItem
import com.ahmsayed.litevlc.models.SavedSubtitleSync
import com.ahmsayed.litevlc.models.formatTime
import com.ahmsayed.litevlc.models.isAudioOnlyName
import com.ahmsayed.litevlc.services.BackgroundAudioService
import com.ahmsayed.litevlc.services.MediaLibraryService
import com.ahmsayed.litevlc.services.PlaylistFileService
import com.ahmsayed.litevlc.services.SubtitleAutoSyncService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class PlayerActivity : AppCompatActivity(), SurfaceHolder.Callback, MpvEngine.Listener {

    companion object {
        const val ACTION_OPEN_SAVED_PLAYLIST = "com.ahmsayed.litevlc.action.OPEN_SAVED_PLAYLIST"
        const val EXTRA_START_FROM_APP_PLAYLIST = "start_from_app_playlist"
        const val EXTRA_OPEN_DRAWER = "open_drawer"
        const val EXTRA_SAVED_PLAYLIST_ID = "saved_playlist_id"
        const val EXTRA_SHUFFLE_ON_START = "shuffle_on_start"
    }

    private lateinit var binding: ActivityPlayerBinding
    private val app: LiteVlcApp get() = LiteVlcApp.instance
    private val engine: MpvEngine get() = app.engine
    private val handler = Handler(Looper.getMainLooper())

    private var controlsVisible = true
    private var isScreenLocked = false
    private var isScrubbing = false
    private var isHudVisible = false
    private var lastCheckedSubKey: String? = null
    private var subSyncJob: Job? = null
    private var isSubSyncChecking = false

    private enum class GestureMode { NONE, BRIGHTNESS, VOLUME, SEEK }
    private var gestureMode = GestureMode.NONE
    private var gestureStartX = 0f
    private var gestureStartY = 0f
    private var gestureStartVal = 0f
    private var gestureSeekTarget = 0.0

    private lateinit var playlistAdapter: PlaylistAdapter

    private val hideControlsRunnable = Runnable {
        if (!isScrubbing && !engine.isPaused && binding.playlistDrawer.visibility != View.VISIBLE) {
            setControlsVisible(false)
        }
    }
    private val hideOsdRunnable = Runnable { binding.osdPill.visibility = View.GONE }
    private val hideSkipRunnable = Runnable {
        binding.leftSkipBadge.visibility = View.GONE
        binding.rightSkipBadge.visibility = View.GONE
    }
    private val autoSaveRunnable = object : Runnable {
        override fun run() {
            if (app.state.rememberPosition && engine.hasMedia && !engine.isPaused) {
                saveCurrentResumePosition()
                app.saveState()
            }
            handler.postDelayed(this, 5000L)
        }
    }
    private val hudRunnable = object : Runnable {
        override fun run() {
            if (isHudVisible) {
                val s = engine.getStatsSnapshot()
                binding.hudOverlay.text = buildString {
                    appendLine("Video: ${s.videoCodec} (${s.resolution})")
                    appendLine("Audio: ${s.audioCodec}")
                    appendLine("HWDec: ${s.hwDec}")
                    appendLine("FPS:   ${if (s.fps > 0) String.format(Locale.US, "%.2f", s.fps) else "—"}")
                    appendLine("Cache: ${String.format(Locale.US, "%.1f s", s.cacheSeconds)}")
                    appendLine("Sync:  ${String.format(Locale.US, "%+.1f ms", s.avSyncMs)}")
                    appendLine("Seek:  ${String.format(Locale.US, "%.0f ms (%s)", s.lastSeekMs, if (s.fastSeekEnabled) "Fast" else "Exact")}")
                    append("Drops: ${s.droppedFrames}")
                }
                handler.postDelayed(this, 450L)
            }
        }
    }
    private val autoSyncDebounceRunnable = Runnable {
        if (app.state.autoSyncSubtitles) runSubtitleSyncCheck(isManual = false)
    }

    private val noisyAudioReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                engine.markAudioNeedsReload()
                if (!engine.isPaused) {
                    engine.setPause(true)
                    showOsd("Paused", "Headphones disconnected")
                }
            }
        }
    }

    // SAF Pickers
    private val pickLocalSubLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            try {
                val name = MediaLibraryService.queryDisplayName(this@PlayerActivity, uri) ?: "external.srt"
                val dest = File(filesDir, "subtitles").apply { mkdirs() }.let { File(it, name) }
                contentResolver.openInputStream(uri)?.use { input ->
                    val raw = input.readBytes()
                    val decoded = SubtitleAutoSyncService.decodeSubtitleBytesSmart(raw)
                    val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
                    dest.writeBytes(bom + decoded.toByteArray(Charsets.UTF_8))
                }
                engine.addExternalSubtitle(dest.absolutePath)
                showOsd("Subtitle Loaded", name)
            } catch (ex: Throwable) {
                showOsd("Subtitle Error", ex.message)
            }
        }
    }

    private val addPlaylistFilesLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        for (u in uris) {
            try { contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Throwable) {}
            val name = MediaLibraryService.queryDisplayName(this, u) ?: u.lastPathSegment ?: "Media"
            app.activePlaylist.add(PlaylistItem(uri = u.toString(), title = name))
        }
        refreshPlaylistUi()
        showOsd("Added to Playlist", "+${uris.size} items")
    }

    private val loadPlaylistLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val name = MediaLibraryService.queryDisplayName(this, uri) ?: "playlist.xspf"
        try {
            val parsed = contentResolver.openInputStream(uri)?.use { PlaylistFileService.parseFromStream(it, name) } ?: emptyList()
            if (parsed.isEmpty()) {
                showOsd("Empty Playlist", name)
                return@registerForActivityResult
            }
            app.activePlaylist.clear()
            app.activePlaylist.addAll(parsed)
            refreshPlaylistUi()
            playIndex(0)
            showOsd("Playlist Loaded", "${parsed.size} items")
        } catch (ex: Throwable) {
            showOsd("Load Failed", ex.message)
        }
    }

    private val savePlaylistLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/xspf+xml")) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            val name = MediaLibraryService.queryDisplayName(this, uri) ?: "LiteVLC.xspf"
            val asXspf = !name.endsWith(".m3u8", true) && !name.endsWith(".m3u", true)
            contentResolver.openOutputStream(uri)?.use { PlaylistFileService.writeToStream(app.activePlaylist, it, asXspf) }
            showOsd("Playlist Saved", name)
        } catch (ex: Throwable) {
            showOsd("Save Failed", ex.message)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        enterImmersiveMode()

        engine.ensureInitialized(
            initialVolume = app.state.volume,
            fastSeek = app.state.fastSeek,
            audioBoost = app.state.audioBoost
        )
        engine.addListener(this)
        binding.mpvSurface.holder.addCallback(this)

        setupUiControls()
        setupGestures()
        setupPlaylistDrawer()
        syncAllBadges()

        registerReceiver(noisyAudioReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        handler.postDelayed(autoSaveRunnable, 5000L)

        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return

        // Direct launch from Home Screen Shortcut, Notification Panel Pin, or Saved Playlists tab
        val savedPlId = intent.getStringExtra(EXTRA_SAVED_PLAYLIST_ID)
            ?: intent.data?.takeIf { it.scheme == "litevlc" && it.host == "playlist" }?.lastPathSegment
        if (!savedPlId.isNullOrBlank()) {
            val savedPl = app.state.savedPlaylists.firstOrNull { it.id == savedPlId }
            if (savedPl == null || savedPl.items.isEmpty()) {
                Toast.makeText(this, "Saved playlist not found or empty", Toast.LENGTH_SHORT).show()
                finish()
                return
            }
            val shuffleFromQuery = intent.data?.getQueryParameter("shuffle")?.equals("true", true) == true
            val shouldShuffle = if (intent.hasExtra(EXTRA_SHUFFLE_ON_START)) {
                intent.getBooleanExtra(EXTRA_SHUFFLE_ON_START, savedPl.defaultShuffle)
            } else {
                shuffleFromQuery || savedPl.defaultShuffle
            }
            val list = savedPl.items.map { PlaylistItem(it.uri, it.title, it.durationMs) }.toMutableList()
            if (shouldShuffle && list.size >= 2) {
                list.shuffle()
            }
            app.activePlaylist.clear()
            app.activePlaylist.addAll(list)
            refreshPlaylistUi()
            playIndex(0)
            showOsd(
                if (shouldShuffle) "🔀 Mixed: ${savedPl.name}" else savedPl.name,
                "${list.size} item${if (list.size == 1) "" else "s"}",
                2200L
            )
            return
        }

        // Direct ACTION_VIEW from File Manager / Telegram / Browser
        if (intent.action == Intent.ACTION_VIEW && intent.data != null) {
            val uri = intent.data!!
            val name = MediaLibraryService.queryDisplayName(this, uri) ?: uri.lastPathSegment ?: uri.toString()
            if (PlaylistFileService.isPlaylistFileName(name)) {
                try {
                    val parsed = contentResolver.openInputStream(uri)?.use { PlaylistFileService.parseFromStream(it, name) } ?: emptyList()
                    if (parsed.isNotEmpty()) {
                        app.activePlaylist.clear()
                        app.activePlaylist.addAll(parsed)
                        refreshPlaylistUi()
                        playIndex(0)
                        setPlaylistDrawerVisible(true)
                        return
                    }
                } catch (_: Throwable) {
                }
            }
            app.activePlaylist.clear()
            app.activePlaylist.add(PlaylistItem(uri = uri.toString(), title = name))
            refreshPlaylistUi()
            playIndex(0)
            return
        }

        if (intent.getBooleanExtra(EXTRA_START_FROM_APP_PLAYLIST, false) && app.activePlaylist.isNotEmpty()) {
            refreshPlaylistUi()
            val idx = app.activePlaylistIndex.coerceIn(0, app.activePlaylist.lastIndex)
            playIndex(idx)
            if (intent.getBooleanExtra(EXTRA_OPEN_DRAWER, false)) {
                setPlaylistDrawerVisible(true)
            }
        } else if (engine.hasMedia) {
            // Resuming existing active playback from MainActivity "Playing ▶" pill
            binding.playerTitleText.text = engine.currentTitle
            binding.audioStageTitle.text = engine.currentTitle
            binding.audioStagePanel.visibility = if (engine.hasVideo) View.GONE else View.VISIBLE
            updatePlayPauseIcon(engine.isPaused)
            refreshPlaylistUi()
        }
    }

    private fun playIndex(index: Int, ignoreResume: Boolean = false) {
        if (index !in app.activePlaylist.indices) return
        saveCurrentResumePosition()
        cancelSubtitleSyncCheck(resetBadge = true)
        lastCheckedSubKey = null

        for (i in app.activePlaylist.indices) app.activePlaylist[i].isPlaying = (i == index)
        app.activePlaylistIndex = index
        val item = app.activePlaylist[index]

        val resumeSec = if (!ignoreResume && app.state.rememberPosition && !item.isStream) {
            app.state.resumePositions[item.uri]?.takeIf { it > 2.0 }
        } else null

        if (!item.isStream) {
            app.state.recentItems.removeAll { it.uri == item.uri }
            app.state.recentItems.add(0, RecentItem(item.uri, item.title))
            app.saveState()
        }

        binding.playerTitleText.text = item.title
        binding.audioStageTitle.text = item.title
        binding.audioStageSubtitle.text = if (isAudioOnlyName(item.title)) "Audio Playback • Hi-Fi" else "Loading Media..."
        binding.audioStagePanel.visibility = View.VISIBLE

        engine.loadMedia(item.uri, item.title, resumeSec)
        refreshPlaylistUi()

        if (resumeSec != null) {
            showOsd("Resumed at ${formatTime(resumeSec)}", "Tap Prev to restart", 2200L)
        }
        scheduleControlsAutoHide()
    }

    private fun playNext() {
        val list = app.activePlaylist
        if (list.isEmpty()) return
        var next = app.activePlaylistIndex + 1
        if (next >= list.size) {
            next = if (app.activeLoopMode == LoopMode.REPEAT_ALL) 0 else list.lastIndex
        }
        if (next != app.activePlaylistIndex) playIndex(next)
    }

    private fun playPrevious() {
        val list = app.activePlaylist
        if (list.isEmpty()) return
        if (engine.position > 4.0) {
            engine.seekAbsolute(0.0, forceFast = true)
            showOsd("Restarted", "00:00")
            return
        }
        val prev = (app.activePlaylistIndex - 1).coerceAtLeast(0)
        playIndex(prev)
    }

    private fun setupUiControls() {
        binding.backBtn.setOnClickListener { finish() }
        binding.playPauseBtn.setOnClickListener {
            engine.togglePause()
            scheduleControlsAutoHide()
        }
        binding.rewind10Btn.setOnClickListener {
            engine.seekRelative(-10.0)
            scheduleControlsAutoHide()
        }
        binding.forward10Btn.setOnClickListener {
            engine.seekRelative(10.0)
            scheduleControlsAutoHide()
        }
        binding.prevBtn.setOnClickListener { playPrevious() }
        binding.nextBtn.setOnClickListener { playNext() }

        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && engine.duration > 0.0) {
                    val target = (progress / 10000.0) * engine.duration
                    binding.timeReadoutText.text = "${formatTime(target)} / ${formatTime(engine.duration)}"
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {
                isScrubbing = true
                handler.removeCallbacks(hideControlsRunnable)
            }
            override fun onStopTrackingTouch(sb: SeekBar?) {
                isScrubbing = false
                if (engine.duration > 0.0 && sb != null) {
                    val target = (sb.progress / 10000.0) * engine.duration
                    engine.seekAbsolute(target, forceFast = false)
                }
                scheduleControlsAutoHide()
            }
        })

        binding.subSyncBtn.setOnClickListener { runSubtitleSyncCheck(isManual = true) }
        binding.moreToolsBtn.setOnClickListener { showMoreToolsSheet() }

        binding.lockBtn.setOnClickListener {
            isScreenLocked = true
            setControlsVisible(false)
            binding.unlockBtn.visibility = View.VISIBLE
            showOsd("Screen Locked", "Tap bottom-left to unlock")
        }
        binding.unlockBtn.setOnClickListener {
            isScreenLocked = false
            binding.unlockBtn.visibility = View.GONE
            setControlsVisible(true)
            showOsd("Screen Unlocked")
        }

        binding.speedBtn.setOnClickListener { showSpeedPicker() }
        binding.audioTrackBtn.setOnClickListener { showAudioMenu() }
        binding.subTrackBtn.setOnClickListener { showSubtitleMenu() }
        binding.aspectBtn.setOnClickListener {
            val next = engine.aspectMode.next()
            engine.setAspectMode(next)
            binding.aspectBtn.text = next.shortLabel
            showOsd("Video: ${next.label}")
        }
        binding.rotateBtn.setOnClickListener { toggleOrientation() }
        binding.playlistToggleBtn.setOnClickListener {
            setPlaylistDrawerVisible(binding.playlistDrawer.visibility != View.VISIBLE)
        }
    }

    private fun setupGestures() {
        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (isScreenLocked) {
                    binding.unlockBtn.visibility = if (binding.unlockBtn.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                    return true
                }
                if (binding.playlistDrawer.visibility == View.VISIBLE) {
                    setPlaylistDrawerVisible(false)
                    return true
                }
                setControlsVisible(!controlsVisible)
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (isScreenLocked || !engine.hasMedia) return true
                val w = binding.gestureLayer.width.coerceAtLeast(1)
                val xRatio = e.x / w.toFloat()
                when {
                    xRatio < 0.35f -> engine.seekRelative(-10.0)
                    xRatio > 0.65f -> engine.seekRelative(+10.0)
                    else -> {
                        val willResume = engine.isPaused
                        engine.togglePause()
                        showOsd(if (willResume) "Playing" else "Paused", formatTime(engine.position))
                    }
                }
                return true
            }
        })

        binding.gestureLayer.setOnTouchListener { v, ev ->
            if (isScreenLocked) {
                detector.onTouchEvent(ev)
                return@setOnTouchListener true
            }
            detector.onTouchEvent(ev)

            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    gestureMode = GestureMode.NONE
                    gestureStartX = ev.x
                    gestureStartY = ev.y
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.x - gestureStartX
                    val dy = ev.y - gestureStartY
                    val threshold = 32f
                    if (gestureMode == GestureMode.NONE && (abs(dx) > threshold || abs(dy) > threshold)) {
                        if (abs(dx) > abs(dy) * 1.25f) {
                            gestureMode = GestureMode.SEEK
                            gestureSeekTarget = engine.position
                        } else if (gestureStartX < v.width * 0.5f) {
                            gestureMode = GestureMode.BRIGHTNESS
                            val curB = window.attributes.screenBrightness
                            gestureStartVal = if (curB < 0f) 0.5f else curB
                        } else {
                            gestureMode = GestureMode.VOLUME
                            gestureStartVal = engine.volume.toFloat()
                        }
                    }

                    when (gestureMode) {
                        GestureMode.BRIGHTNESS -> {
                            val delta = -dy / (v.height * 0.7f)
                            val next = (gestureStartVal + delta).coerceIn(0.05f, 1.0f)
                            val lp = window.attributes
                            lp.screenBrightness = next
                            window.attributes = lp
                            showOsd("Brightness ${(next * 100).roundToInt()}%", durationMs = 700L)
                        }
                        GestureMode.VOLUME -> {
                            val delta = (-dy / (v.height * 0.7f)) * 200f
                            val next = (gestureStartVal + delta).coerceIn(0f, 200f).toDouble()
                            engine.setVolume(next)
                            showOsd("Volume ${next.roundToInt()}%", if (next > 100) "Boost Active" else null, durationMs = 700L)
                        }
                        GestureMode.SEEK -> {
                            if (engine.duration > 0.0) {
                                val deltaSec = (dx / v.width.coerceAtLeast(1)) * 90.0
                                gestureSeekTarget = (engine.position + deltaSec).coerceIn(0.0, engine.duration)
                                val sign = if (deltaSec >= 0) "+" else ""
                                showOsd("${formatTime(gestureSeekTarget)} (${sign}${deltaSec.roundToInt()}s)", durationMs = 700L)
                            }
                        }
                        GestureMode.NONE -> {}
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (gestureMode == GestureMode.SEEK && engine.hasMedia) {
                        engine.seekAbsolute(gestureSeekTarget, forceFast = true)
                    }
                    gestureMode = GestureMode.NONE
                }
            }
            true
        }
    }

    // ==================== PLAYLIST DRAWER & MIX SHUFFLE ====================

    private fun setupPlaylistDrawer() {
        playlistAdapter = PlaylistAdapter(
            onClick = { idx ->
                playIndex(idx)
                setPlaylistDrawerVisible(false)
            },
            onLongClick = { idx -> showPlaylistItemMenu(idx) }
        )
        binding.playlistRecycler.layoutManager = LinearLayoutManager(this)
        binding.playlistRecycler.adapter = playlistAdapter

        binding.closePlaylistBtn.setOnClickListener { setPlaylistDrawerVisible(false) }
        binding.mixPlaylistBtn.setOnClickListener { shufflePlaylist() }
        binding.loopPlaylistBtn.setOnClickListener {
            app.activeLoopMode = app.activeLoopMode.next()
            binding.loopPlaylistBtn.text = app.activeLoopMode.label
            showOsd(app.activeLoopMode.label)
        }
        binding.addPlaylistBtn.setOnClickListener {
            addPlaylistFilesLauncher.launch(arrayOf("video/*", "audio/*"))
        }
        binding.clearPlaylistBtn.setOnClickListener {
            app.activePlaylist.clear()
            app.activePlaylistIndex = -1
            refreshPlaylistUi()
            showOsd("Playlist Cleared")
        }
        binding.loadPlaylistFileBtn.setOnClickListener { loadPlaylistLauncher.launch(arrayOf("*/*")) }
        binding.savePlaylistFileBtn.setOnClickListener {
            if (app.activePlaylist.isEmpty()) {
                showOsd("Playlist is Empty", "Add files first")
            } else {
                showActionSheet(
                    "Save Current Playlist (${app.activePlaylist.size})",
                    listOf(
                        "📋  Save to LiteVLC Playlists (Home Shortcut / Pin)" to { promptSaveCurrentQueueAsPlaylist() },
                        "💾  Export as VLC File (.xspf)" to { savePlaylistLauncher.launch("LiteVLC_Playlist.xspf") }
                    )
                )
            }
        }
        refreshPlaylistUi()
    }

    private fun promptSaveCurrentQueueAsPlaylist() {
        val input = EditText(this).apply {
            hint = "Playlist name (e.g. Favorites)"
            setTextColor(getColor(R.color.text_primary))
            setHintTextColor(getColor(R.color.text_muted))
            setPadding(44, 32, 44, 24)
            isSingleLine = true
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Save to LiteVLC Playlists")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val name = input.text.toString().trim().ifBlank { "Playlist ${app.state.savedPlaylists.size + 1}" }
                val pl = SavedPlaylist(
                    id = java.util.UUID.randomUUID().toString().substring(0, 8),
                    name = name,
                    items = app.activePlaylist.map { PlaylistItem(it.uri, it.title, it.durationMs) }.toMutableList()
                )
                app.state.savedPlaylists.add(0, pl)
                app.saveState()
                PlaylistShortcutService.syncDynamicShortcuts(this, app.state.savedPlaylists)
                showOsd("Playlist Saved ✓", "Open Playlists tab to pin or shortcut", 2400L)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun shufflePlaylist() {
        val list = app.activePlaylist
        if (list.size < 2) {
            showOsd("Need 2+ Items to Mix", "Add more items first")
            return
        }
        val activeItem = list.getOrNull(app.activePlaylistIndex)
        val original = list.toList()
        val shuffled = original.toMutableList()

        // Unbiased Fisher-Yates shuffle, guaranteed visible reorder
        repeat(5) {
            for (i in shuffled.lastIndex downTo 1) {
                val j = kotlin.random.Random.nextInt(i + 1)
                val tmp = shuffled[i]
                shuffled[i] = shuffled[j]
                shuffled[j] = tmp
            }
            if (shuffled != original) return@repeat
        }
        if (shuffled == original) {
            val tmp = shuffled[0]; shuffled[0] = shuffled[1]; shuffled[1] = tmp
        }

        list.clear()
        list.addAll(shuffled)
        app.activePlaylistIndex = if (activeItem != null) list.indexOf(activeItem) else -1
        refreshPlaylistUi()
        showOsd("Playlist Mixed", "${list.size} items shuffled randomly")
    }

    private fun showPlaylistItemMenu(idx: Int) {
        val list = app.activePlaylist
        if (idx !in list.indices) return
        val actions = arrayOf("Play Now", "Move Up", "Move Down", "Remove from Playlist")
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(list[idx].title)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> playIndex(idx)
                    1 -> if (idx > 0) {
                        val it = list.removeAt(idx)
                        list.add(idx - 1, it)
                        if (app.activePlaylistIndex == idx) app.activePlaylistIndex = idx - 1
                        else if (app.activePlaylistIndex == idx - 1) app.activePlaylistIndex = idx
                        refreshPlaylistUi()
                    }
                    2 -> if (idx < list.lastIndex) {
                        val it = list.removeAt(idx)
                        list.add(idx + 1, it)
                        if (app.activePlaylistIndex == idx) app.activePlaylistIndex = idx + 1
                        else if (app.activePlaylistIndex == idx + 1) app.activePlaylistIndex = idx
                        refreshPlaylistUi()
                    }
                    3 -> {
                        list.removeAt(idx)
                        if (app.activePlaylistIndex == idx) app.activePlaylistIndex = -1
                        else if (app.activePlaylistIndex > idx) app.activePlaylistIndex--
                        refreshPlaylistUi()
                    }
                }
            }
            .show()
    }

    private fun refreshPlaylistUi() {
        binding.playlistHeaderText.text = "Playlist (${app.activePlaylist.size})"
        binding.loopPlaylistBtn.text = app.activeLoopMode.label
        playlistAdapter.submit(app.activePlaylist.toList())
    }

    private fun setPlaylistDrawerVisible(visible: Boolean) {
        binding.playlistDrawer.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) {
            refreshPlaylistUi()
            handler.removeCallbacks(hideControlsRunnable)
        } else {
            scheduleControlsAutoHide()
        }
    }

    // ==================== CLEAN ANDROID BOTTOM SHEETS (SPEED, AUDIO, SUBTITLES, MORE) ====================

    private fun showActionSheet(title: String, entries: List<Pair<String, () -> Unit>>) {
        val dlg = BottomSheetDialog(this)
        val dp = resources.displayMetrics.density
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_bottom_sheet)
            setPadding((16 * dp).toInt(), (10 * dp).toInt(), (16 * dp).toInt(), (20 * dp).toInt())
        }
        val handle = View(this).apply {
            layoutParams = LinearLayout.LayoutParams((36 * dp).toInt(), (4 * dp).toInt()).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = (12 * dp).toInt()
            }
            setBackgroundColor(0xFF3A4766.toInt())
        }
        val header = TextView(this).apply {
            text = title
            textSize = 15.5f
            setTextColor(getColor(R.color.text_primary))
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding((4 * dp).toInt(), 0, (4 * dp).toInt(), (10 * dp).toInt())
        }
        root.addView(handle)
        root.addView(header)

        val listCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for ((label, action) in entries) {
            val tv = TextView(this).apply {
                text = label
                textSize = 14f
                val isChecked = label.startsWith("✓ ")
                setTextColor(getColor(if (isChecked) R.color.accent_orange_light else R.color.text_primary))
                setTypeface(null, if (isChecked) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                gravity = Gravity.CENTER_VERTICAL
                minHeight = (46 * dp).toInt()
                setPadding((10 * dp).toInt(), (10 * dp).toInt(), (10 * dp).toInt(), (10 * dp).toInt())
                setOnClickListener {
                    dlg.dismiss()
                    action()
                }
            }
            listCol.addView(tv)
        }
        val scroll = ScrollView(this).apply {
            addView(listCol)
        }
        root.addView(scroll)
        dlg.setContentView(root)
        dlg.show()
    }

    private fun showMoreToolsSheet() {
        val entries = mutableListOf<Pair<String, () -> Unit>>()
        entries.add((if (engine.audioBoostEnabled) "✓ " else "") + "Audio Boost (Loud 200%, Zero-Lag)" to { toggleAudioBoost() })
        entries.add((if (app.state.autoSyncSubtitles) "✓ " else "") + "Auto-Sync Subtitles to Speech" to { toggleAutoSync() })
        entries.add("Check Subtitle Sync Now" to { runSubtitleSyncCheck(isManual = true) })
        entries.add((if (engine.fastSeekEnabled) "✓ " else "") + "Fast Zero-Lag Seek (±10s)" to {
            val next = !engine.fastSeekEnabled
            engine.setFastSeek(next)
            app.state.fastSeek = next
            app.saveState()
            syncAllBadges()
            showOsd(if (next) "Fast Keyframe Seek" else "Exact Frame Seek")
        })
        entries.add("Trim Clip (Lossless Cut)..." to { openTrimDialog() })
        entries.add("Capture Screenshot" to { captureScreenshot() })
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            entries.add("Picture-in-Picture (PiP)" to { enterPipIfSupported() })
        }
        entries.add((if (isHudVisible) "✓ " else "") + "Performance Stats HUD" to { toggleHud() })
        showActionSheet("Player Tools", entries)
    }

    private fun showSpeedPicker() {
        val speeds = doubleArrayOf(0.5, 0.75, 1.0, 1.25, 1.5, 1.75, 2.0, 2.5, 3.0)
        val entries = speeds.map { s ->
            val tag = if (abs(s - 1.0) < 0.01) " (Normal)" else ""
            val check = if (abs(engine.speed - s) < 0.03) "✓ " else ""
            val label = "$check${String.format(Locale.US, "%.2f", s).trimEnd('0').trimEnd('.')}x$tag"
            label to {
                engine.setSpeed(s)
                showOsd("Speed ${String.format(Locale.US, "%.2f", s).trimEnd('0').trimEnd('.')}x")
            }
        }
        showActionSheet("Playback Speed", entries)
    }

    private fun showAudioMenu() {
        val tracks = engine.getTracks().filter { it.type == "audio" }
        val entries = mutableListOf<Pair<String, () -> Unit>>()
        entries.add((if (engine.audioBoostEnabled) "✓ " else "") + "Voice & Loudness Boost (+6 dB)" to { toggleAudioBoost() })
        entries.add("Reset / Reconnect Audio Output" to {
            engine.reloadAudioOutput(bypassCooldown = true)
            showOsd("Audio Output Reconnected")
        })
        entries.add((if (tracks.none { it.selected }) "✓ " else "") + "Disable Audio" to {
            engine.setAudioTrack(null)
            showOsd("Audio Disabled")
        })
        for (t in tracks) {
            entries.add((if (t.selected) "✓ " else "") + t.displayName to {
                engine.setAudioTrack(t.id)
                showOsd("Audio Track", t.displayName)
            })
        }
        showActionSheet("Audio & Boost", entries)
    }

    private fun showSubtitleMenu() {
        val tracks = engine.getTracks().filter { it.type == "sub" }
        val activeSub = tracks.firstOrNull { it.selected }
        val entries = mutableListOf<Pair<String, () -> Unit>>()

        entries.add((if (isSubSyncChecking) "Cancel Sync Check" else "Check & Sync Subtitle with Audio") to {
            runSubtitleSyncCheck(isManual = true)
        })
        entries.add((if (app.state.autoSyncSubtitles) "✓ " else "") + "Auto-Sync on Every Video" to { toggleAutoSync() })
        entries.add("Search Subtitles Online (Auto-Sync)..." to { openSubtitleSearchDialog() })
        entries.add("Load Local Subtitle (.srt / .ass / .vtt)..." to { pickLocalSubLauncher.launch(arrayOf("*/*")) })

        val canSaveSrt = activeSub != null && activeSub.external && activeSub.externalFilename.endsWith(".srt", true) &&
            File(activeSub.externalFilename).exists() && (abs(engine.subDelay) >= 0.1 || abs(engine.subSpeed - 1.0) > 0.001)
        if (canSaveSrt) {
            entries.add("Save Synced Timing Permanently to .srt" to { saveCurrentSyncToSrt(activeSub) })
        }

        val delayTxt = String.format(Locale.US, "%+.1fs", engine.subDelay)
        entries.add("Subtitle Sync -0.5s (current: $delayTxt)" to {
            showOsd("Subtitle Sync ${String.format(Locale.US, "%+.1fs", engine.adjustSubDelay(-0.5))}")
        })
        entries.add("Subtitle Sync +0.5s" to {
            showOsd("Subtitle Sync ${String.format(Locale.US, "%+.1fs", engine.adjustSubDelay(+0.5))}")
        })
        if (abs(engine.subDelay) > 0.01 || abs(engine.subSpeed - 1.0) > 0.001) {
            entries.add("Reset Subtitle Sync (0.0s)" to {
                engine.resetSubDelay()
                setSubSyncUi(SubSyncUiState.IDLE)
                showOsd("Subtitle Sync 0.0s")
            })
        }

        entries.add((if (activeSub == null) "✓ " else "") + "Subtitles Off" to {
            engine.setSubtitleTrack(null)
            showOsd("Subtitles Off")
        })
        for (t in tracks) {
            entries.add((if (t.selected) "✓ " else "") + t.displayName to {
                engine.setSubtitleTrack(t.id)
                showOsd("Subtitle", t.displayName)
            })
        }

        showActionSheet("Subtitles & Sync", entries)
    }

    private fun openSubtitleSearchDialog() {
        val probe = engine.getMediaProbeInfo()
        SubtitleSearchDialog.show(
            context = this,
            scope = lifecycleScope,
            currentVideoUriOrPath = engine.currentOriginalUri,
            directVideoPath = engine.currentDirectPath,
            fallbackTitle = engine.currentTitle,
            probe = probe,
            preferredLang = app.state.preferredSubLang,
            onPickLocalSubtitle = { pickLocalSubLauncher.launch(arrayOf("*/*")) },
            onSubtitleApplied = { savedFile, note, lang ->
                app.state.preferredSubLang = lang
                engine.resetSubDelay()
                engine.addExternalSubtitle(savedFile.absolutePath)

                val src = engine.currentDirectPath ?: engine.currentOriginalUri
                if (src.isNotBlank()) {
                    val aid = engine.getActiveAudioTrack()?.id ?: 0
                    val pseudo = MediaTrack(id = 1, type = "sub", selected = true, external = true, externalFilename = savedFile.absolutePath)
                    val key = SubtitleAutoSyncService.buildTrackCacheKey(src, pseudo, aid)
                    lastCheckedSubKey = key
                    app.state.subtitleSyncCache[key] = SavedSubtitleSync(0.0, 1.0, 10.0)
                }
                app.saveState()
                setSubSyncUi(SubSyncUiState.IN_SYNC)
                showOsd("Subtitle Synced & Applied", note, 3000L)
            }
        )
    }

    private fun openTrimDialog() {
        val src = engine.currentDirectPath ?: engine.currentOriginalUri
        if (!engine.hasMedia || src.isBlank() || src.startsWith("http", true) || src.startsWith("rtsp", true)) {
            showOsd("Local Video Required", "Cannot trim network streams")
            return
        }
        if (!engine.isPaused) engine.setPause(true)
        TrimVideoDialog.show(
            context = this,
            scope = lifecycleScope,
            inputUriOrPath = src,
            mediaTitle = engine.currentTitle,
            durationSec = engine.duration,
            getCurrentPos = { engine.position },
            onSaved = { res ->
                showOsd("Clip Saved ✓", res.savedLocation, 3000L)
                Toast.makeText(this, "Saved to ${res.savedLocation}", Toast.LENGTH_LONG).show()
            }
        )
    }

    private fun captureScreenshot() {
        if (!engine.hasMedia) return
        val tmp = File(cacheDir, "LiteVLC_${System.currentTimeMillis()}.png")
        if (!engine.takeScreenshot(tmp) || !tmp.exists()) {
            showOsd("Screenshot Failed")
            return
        }
        try {
            val fileName = "LiteVLC_${System.currentTimeMillis()}.png"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/LiteVLC")
                }
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { out -> tmp.inputStream().use { it.copyTo(out) } }
                }
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "LiteVLC").apply { mkdirs() }
                tmp.copyTo(File(dir, fileName), overwrite = true)
            }
            tmp.delete()
            showOsd("Screenshot Saved ✓", "Pictures/LiteVLC")
        } catch (ex: Throwable) {
            showOsd("Screenshot Error", ex.message)
        }
    }

    // ==================== PER-VIDEO AUDIO-TO-SUBTITLE SYNC CHECK & AUTO-SYNC ====================

    private enum class SubSyncUiState { IDLE, CHECKING, IN_SYNC, SYNCED, UNCERTAIN }

    private fun setSubSyncUi(state: SubSyncUiState, offsetSec: Double = 0.0) {
        when (state) {
            SubSyncUiState.CHECKING -> {
                binding.subSyncBtn.visibility = View.VISIBLE
                binding.subSyncBtn.text = "Syncing..."
                binding.subSyncBtn.setBackgroundResource(R.drawable.bg_pill)
                binding.subSyncBtn.setTextColor(getColor(R.color.accent_cyan))
            }
            SubSyncUiState.IN_SYNC -> {
                binding.subSyncBtn.visibility = View.VISIBLE
                binding.subSyncBtn.text = "In Sync ✓"
                binding.subSyncBtn.setBackgroundResource(R.drawable.bg_pill_green)
                binding.subSyncBtn.setTextColor(getColor(R.color.accent_green))
            }
            SubSyncUiState.SYNCED -> {
                binding.subSyncBtn.visibility = View.VISIBLE
                binding.subSyncBtn.text = String.format(Locale.US, "Sync %+.1fs ✓", offsetSec)
                binding.subSyncBtn.setBackgroundResource(R.drawable.bg_pill_green)
                binding.subSyncBtn.setTextColor(getColor(R.color.accent_green))
            }
            SubSyncUiState.UNCERTAIN -> {
                binding.subSyncBtn.visibility = View.VISIBLE
                binding.subSyncBtn.text = "Sync ⚠"
                binding.subSyncBtn.setBackgroundResource(R.drawable.bg_pill)
                binding.subSyncBtn.setTextColor(getColor(R.color.accent_amber))
            }
            SubSyncUiState.IDLE -> {
                binding.subSyncBtn.visibility = View.GONE
            }
        }
    }

    private fun scheduleAutoSubSync() {
        handler.removeCallbacks(autoSyncDebounceRunnable)
        handler.postDelayed(autoSyncDebounceRunnable, 750L)
    }

    private fun cancelSubtitleSyncCheck(resetBadge: Boolean) {
        handler.removeCallbacks(autoSyncDebounceRunnable)
        subSyncJob?.cancel()
        subSyncJob = null
        isSubSyncChecking = false
        if (resetBadge) setSubSyncUi(SubSyncUiState.IDLE)
    }

    private fun runSubtitleSyncCheck(isManual: Boolean) {
        if (isSubSyncChecking) {
            if (isManual) {
                cancelSubtitleSyncCheck(resetBadge = true)
                showOsd("Sync Check Cancelled")
                return
            }
            cancelSubtitleSyncCheck(resetBadge = false)
        }

        val src = engine.currentDirectPath ?: engine.currentOriginalUri
        if (!engine.hasMedia || src.isBlank()) {
            if (isManual) showOsd("Open a Video First")
            return
        }
        if (src.startsWith("http", true) || src.startsWith("rtsp", true)) {
            if (isManual) showOsd("Local Videos Only", "Audio sync requires a local video")
            return
        }

        val activeSub = engine.getActiveSubtitleTrack()
        if (activeSub == null) {
            setSubSyncUi(SubSyncUiState.IDLE)
            if (isManual) showOsd("No Subtitle Active", "Tap CC → Search Subtitles Online", 2400L)
            return
        }

        val activeAudioId = engine.getActiveAudioTrack()?.id ?: 0
        val cacheKey = SubtitleAutoSyncService.buildTrackCacheKey(src, activeSub, activeAudioId)

        if (!isManual) {
            if (lastCheckedSubKey == cacheKey) return
            val cached = app.state.subtitleSyncCache[cacheKey]
            if (cached != null) {
                lastCheckedSubKey = cacheKey
                engine.setSubSync(cached.offsetSeconds, cached.speedScale)
                val shifted = abs(cached.offsetSeconds) >= 0.25 || abs(cached.speedScale - 1.0) > 0.001
                setSubSyncUi(if (shifted) SubSyncUiState.SYNCED else SubSyncUiState.IN_SYNC, cached.offsetSeconds)
                if (shifted) {
                    showOsd("Subtitle Sync Restored ✓", String.format(Locale.US, "%+.1fs (cached)", cached.offsetSeconds), 1800L)
                }
                return
            }
        }

        lastCheckedSubKey = cacheKey
        isSubSyncChecking = true
        setSubSyncUi(SubSyncUiState.CHECKING)
        if (isManual) showOsd("Checking Subtitle Sync...", "Analyzing speech audio...", 2400L)

        val capturedUri = engine.currentOriginalUri
        val capturedSubId = activeSub.id
        val capturedSubFile = activeSub.externalFilename

        subSyncJob = lifecycleScope.launch {
            try {
                val res = SubtitleAutoSyncService.analyzeActiveTrack(
                    context = this@PlayerActivity,
                    videoUriOrPath = src,
                    videoDurationSeconds = engine.duration,
                    subTrack = activeSub,
                    activeAudioTrackId = activeAudioId
                )

                val curSub = engine.getActiveSubtitleTrack()
                if (!engine.hasMedia || engine.currentOriginalUri != capturedUri ||
                    curSub == null || curSub.id != capturedSubId || curSub.externalFilename != capturedSubFile
                ) {
                    return@launch
                }

                if (res.succeeded) {
                    engine.setSubSync(res.offsetSeconds, res.speedScale)
                    app.state.subtitleSyncCache[cacheKey] = SavedSubtitleSync(res.offsetSeconds, res.speedScale, res.confidenceZ)
                    app.saveState()
                    if (res.wasModified) {
                        setSubSyncUi(SubSyncUiState.SYNCED, res.offsetSeconds)
                        showOsd(if (isManual) "Subtitle Synced ✓" else "Auto-Synced Subtitle ✓", res.summary, 3000L)
                    } else {
                        setSubSyncUi(SubSyncUiState.IN_SYNC)
                        showOsd("Subtitle Already in Sync ✓", res.summary, if (isManual) 2400L else 1500L)
                    }
                } else {
                    setSubSyncUi(if (isManual) SubSyncUiState.UNCERTAIN else SubSyncUiState.IDLE)
                    if (isManual) showOsd("Sync Check Uncertain", res.summary, 2800L)
                }
            } catch (_: CancellationException) {
            } catch (ex: Throwable) {
                setSubSyncUi(if (isManual) SubSyncUiState.UNCERTAIN else SubSyncUiState.IDLE)
                if (isManual) showOsd("Sync Check Failed", ex.message, 2600L)
            } finally {
                isSubSyncChecking = false
            }
        }
    }

    private fun saveCurrentSyncToSrt(activeSub: MediaTrack) {
        try {
            val f = File(activeSub.externalFilename)
            SubtitleAutoSyncService.saveSyncedSrtFile(f, engine.subSpeed, engine.subDelay)
            engine.resetSubDelay()
            engine.reloadExternalSubtitles()
            val src = engine.currentDirectPath ?: engine.currentOriginalUri
            val aid = engine.getActiveAudioTrack()?.id ?: 0
            val newKey = SubtitleAutoSyncService.buildTrackCacheKey(src, activeSub, aid)
            lastCheckedSubKey = newKey
            app.state.subtitleSyncCache[newKey] = SavedSubtitleSync(0.0, 1.0, 10.0)
            app.saveState()
            setSubSyncUi(SubSyncUiState.IN_SYNC)
            showOsd("Saved Sync to .srt ✓", f.name, 2400L)
        } catch (ex: Throwable) {
            showOsd("Could Not Save .srt", ex.message)
        }
    }

    private fun toggleAutoSync() {
        app.state.autoSyncSubtitles = !app.state.autoSyncSubtitles
        app.saveState()
        syncAllBadges()
        showOsd(if (app.state.autoSyncSubtitles) "Auto-Sync: ON" else "Auto-Sync: OFF")
        if (app.state.autoSyncSubtitles && engine.hasMedia && !isSubSyncChecking) {
            runSubtitleSyncCheck(isManual = false)
        }
    }

    private fun toggleAudioBoost() {
        val next = !engine.audioBoostEnabled
        engine.setAudioBoost(next)
        app.state.audioBoost = next
        app.saveState()
        syncAllBadges()
        showOsd(if (next) "Audio Boost: ON" else "Audio Boost: OFF", if (next) "Zero-lag dialogue boost" else "Standard gain")
    }

    private fun toggleHud() {
        isHudVisible = !isHudVisible
        binding.hudOverlay.visibility = if (isHudVisible) View.VISIBLE else View.GONE
        syncAllBadges()
        handler.removeCallbacks(hudRunnable)
        if (isHudVisible) handler.post(hudRunnable)
    }

    private fun toggleOrientation() {
        val isLand = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        requestedOrientation = if (isLand) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
    }

    private fun enterPipIfSupported() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            setControlsVisible(false)
            setPlaylistDrawerVisible(false)
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(Rational(16, 9))
                .build()
            enterPictureInPictureMode(params)
        } else {
            showOsd("PiP requires Android 8+")
        }
    }

    private fun syncAllBadges() {
        binding.audioTrackBtn.text = if (engine.audioBoostEnabled) "Audio+" else "Audio"
        binding.audioTrackBtn.setBackgroundResource(if (engine.audioBoostEnabled) R.drawable.bg_pill_orange else R.drawable.bg_pill)
        binding.audioTrackBtn.setTextColor(getColor(if (engine.audioBoostEnabled) R.color.accent_orange_light else R.color.text_primary))

        binding.aspectBtn.text = engine.aspectMode.shortLabel
        binding.speedBtn.text = "${String.format(Locale.US, "%.2f", engine.speed).trimEnd('0').trimEnd('.')}x"
        updateVolumeReadout(engine.volume)
    }

    // ==================== CONTROLS VISIBILITY, OSD, IMMERSIVE ====================

    private fun setControlsVisible(visible: Boolean) {
        controlsVisible = visible
        binding.controlsOverlay.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) scheduleControlsAutoHide() else handler.removeCallbacks(hideControlsRunnable)
    }

    private fun scheduleControlsAutoHide() {
        handler.removeCallbacks(hideControlsRunnable)
        if (!engine.isPaused && binding.playlistDrawer.visibility != View.VISIBLE) {
            handler.postDelayed(hideControlsRunnable, 3500L)
        }
    }

    private fun showOsd(title: String, sub: String? = null, durationMs: Long = 1300L) {
        binding.osdTitle.text = title
        if (!sub.isNullOrBlank()) {
            binding.osdSub.text = sub
            binding.osdSub.visibility = View.VISIBLE
        } else {
            binding.osdSub.visibility = View.GONE
        }
        binding.osdPill.visibility = View.VISIBLE
        handler.removeCallbacks(hideOsdRunnable)
        handler.postDelayed(hideOsdRunnable, durationMs)
    }

    private fun updatePlayPauseIcon(paused: Boolean) {
        binding.playPauseBtn.setImageResource(if (paused) R.drawable.ic_play_arrow else R.drawable.ic_pause)
    }

    private fun updateVolumeReadout(vol: Double) {
        val pct = vol.roundToInt()
        binding.volumeReadoutBadge.text = "Vol $pct%"
        binding.volumeReadoutBadge.setTextColor(getColor(if (pct > 100) R.color.accent_orange_light else R.color.text_secondary))
    }

    private fun saveCurrentResumePosition() {
        val item = app.activePlaylist.getOrNull(app.activePlaylistIndex) ?: return
        if (!app.state.rememberPosition || !engine.hasMedia || item.isStream || engine.duration < 10.0) return
        if (engine.position > 2.0 && engine.position < engine.duration - 3.0) {
            app.state.resumePositions[item.uri] = engine.position
        } else if (engine.position >= engine.duration - 3.0) {
            app.state.resumePositions.remove(item.uri)
        }
    }

    private fun enterImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, binding.playerRoot)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    // ==================== SURFACE & LIFECYCLE ====================

    override fun surfaceCreated(holder: SurfaceHolder) {
        engine.attachSurface(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        engine.setSurfaceSize(width, height)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        engine.detachSurface()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (engine.hasMedia && !engine.isPaused && engine.hasVideo && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            enterPipIfSupported()
        }
    }

    override fun onPause() {
        super.onPause()
        val inPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode
        // Pause active video BEFORE surfaceDestroyed() runs to guarantee zero MediaCodec stall on Back navigation.
        if (!inPip && engine.hasMedia && engine.hasVideo && !engine.isPaused && !isChangingConfigurations) {
            engine.setPause(true)
        }
    }

    override fun onStop() {
        super.onStop()
        saveCurrentResumePosition()
        app.state.volume = engine.volume
        app.saveState()

        val inPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode
        if (!inPip && engine.hasMedia && !engine.isPaused) {
            if (!engine.hasVideo) {
                // Keep background music playing cleanly with media notification controls!
                BackgroundAudioService.start(this)
            } else {
                engine.setPause(true)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        BackgroundAudioService.stop(this)
        enterImmersiveMode()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        cancelSubtitleSyncCheck(resetBadge = false)
        try { unregisterReceiver(noisyAudioReceiver) } catch (_: Throwable) {}
        engine.removeListener(this)
        super.onDestroy()
    }

    // ==================== MpvEngine.Listener ====================

    override fun onPositionChanged(positionSec: Double) {
        if (isScrubbing) return
        val dur = engine.duration
        binding.timeReadoutText.text = "${formatTime(positionSec)} / ${formatTime(dur)}"
        if (dur > 0.0) {
            binding.seekBar.progress = ((positionSec / dur) * 10000.0).toInt().coerceIn(0, 10000)
            val cacheRatio = ((positionSec + engine.cacheDuration.coerceAtLeast(0.0)) / dur).coerceIn(0.0, 1.0)
            binding.seekBar.secondaryProgress = (cacheRatio * 10000.0).toInt()
        }
    }

    override fun onDurationChanged(durationSec: Double) {
        app.activePlaylist.getOrNull(app.activePlaylistIndex)?.let {
            if (durationSec > 0.0) it.durationMs = (durationSec * 1000.0).toLong()
        }
        onPositionChanged(engine.position)
    }

    override fun onPauseChanged(paused: Boolean) {
        updatePlayPauseIcon(paused)
        if (paused) {
            saveCurrentResumePosition()
            app.saveState()
            handler.removeCallbacks(hideControlsRunnable)
        } else {
            scheduleControlsAutoHide()
        }
    }

    override fun onVolumeChanged(volume: Double) = updateVolumeReadout(volume)

    override fun onSpeedChanged(speed: Double) {
        binding.speedBtn.text = "${String.format(Locale.US, "%.2f", speed).trimEnd('0').trimEnd('.')}x"
    }

    override fun onMediaTitleChanged(title: String) {
        binding.playerTitleText.text = title
        binding.audioStageTitle.text = title
    }

    override fun onFileLoaded() {
        if (app.state.autoSyncSubtitles) scheduleAutoSubSync()
    }

    override fun onVideoOutputChanged(hasVideo: Boolean) {
        binding.audioStagePanel.visibility = if (hasVideo) View.GONE else View.VISIBLE
        if (!hasVideo) {
            binding.audioStageSubtitle.text = "Audio Playback • Hi-Fi"
        }
    }

    override fun onSubtitleTrackChanged() {
        if (!engine.hasMedia) return
        val active = engine.getActiveSubtitleTrack()
        if (active == null) {
            cancelSubtitleSyncCheck(resetBadge = true)
            lastCheckedSubKey = null
        } else if (app.state.autoSyncSubtitles) {
            scheduleAutoSubSync()
        } else {
            setSubSyncUi(SubSyncUiState.IDLE)
        }
    }

    override fun onFileLoadFailed() {
        cancelSubtitleSyncCheck(resetBadge = true)
        showOsd("Unable to Play File", "Unsupported or inaccessible file", 2500L)
    }

    override fun onFileEnded(isEof: Boolean) {
        cancelSubtitleSyncCheck(resetBadge = true)
        if (!isEof) return
        app.activePlaylist.getOrNull(app.activePlaylistIndex)?.let {
            app.state.resumePositions.remove(it.uri)
            app.saveState()
        }
        when {
            app.activeLoopMode == LoopMode.REPEAT_ONE && app.activePlaylistIndex >= 0 ->
                playIndex(app.activePlaylistIndex, ignoreResume = true)
            app.activePlaylistIndex + 1 < app.activePlaylist.size ->
                playIndex(app.activePlaylistIndex + 1)
            app.activeLoopMode == LoopMode.REPEAT_ALL && app.activePlaylist.isNotEmpty() ->
                playIndex(0)
        }
    }

    override fun onSeekPreview(accumulatedDelta: Double, predictedPos: Double) {
        val fwd = accumulatedDelta >= 0
        val txt = "${if (fwd) "+" else ""}${accumulatedDelta.roundToInt()}s\n${formatTime(predictedPos)}"
        if (fwd) {
            binding.leftSkipBadge.visibility = View.GONE
            binding.rightSkipBadge.text = txt
            binding.rightSkipBadge.visibility = View.VISIBLE
        } else {
            binding.rightSkipBadge.visibility = View.GONE
            binding.leftSkipBadge.text = txt
            binding.leftSkipBadge.visibility = View.VISIBLE
        }
        handler.removeCallbacks(hideSkipRunnable)
        handler.postDelayed(hideSkipRunnable, 850L)
        if (engine.duration > 0.0) {
            binding.timeReadoutText.text = "${formatTime(predictedPos)} / ${formatTime(engine.duration)}"
            binding.seekBar.progress = ((predictedPos / engine.duration) * 10000.0).toInt().coerceIn(0, 10000)
        }
    }

    override fun onSeekCompleted(elapsedMs: Double) {
        binding.seekLatencyBadge.text = "${elapsedMs.roundToInt()}ms"
        binding.seekLatencyBadge.visibility = View.VISIBLE
        binding.seekLatencyBadge.setTextColor(
            getColor(if (elapsedMs < 80.0) R.color.accent_green else R.color.accent_amber)
        )
    }

    // ==================== PLAYLIST ADAPTER ====================

    private class PlaylistAdapter(
        private val onClick: (Int) -> Unit,
        private val onLongClick: (Int) -> Unit
    ) : RecyclerView.Adapter<PlaylistAdapter.VH>() {

        private var items: List<PlaylistItem> = emptyList()

        fun submit(newItems: List<PlaylistItem>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_playlist_row, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.title.text = item.title
            holder.duration.text = item.durationText
            holder.indicator.visibility = if (item.isPlaying) View.VISIBLE else View.INVISIBLE
            holder.title.setTextColor(
                holder.itemView.context.getColor(if (item.isPlaying) R.color.text_primary else R.color.text_secondary)
            )
            holder.root.setBackgroundResource(if (item.isPlaying) R.drawable.bg_card else 0)
            holder.itemView.setOnClickListener { onClick(position) }
            holder.itemView.setOnLongClickListener { onLongClick(position); true }
        }

        override fun getItemCount(): Int = items.size

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val root: View = v.findViewById(R.id.rowRoot)
            val indicator: View = v.findViewById(R.id.activeIndicator)
            val title: TextView = v.findViewById(R.id.rowTitle)
            val duration: TextView = v.findViewById(R.id.rowDuration)
        }
    }
}
