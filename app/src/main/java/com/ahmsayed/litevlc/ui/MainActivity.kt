package com.ahmsayed.litevlc.ui

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.widget.ImageViewCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.ahmsayed.litevlc.BuildConfig
import com.ahmsayed.litevlc.LiteVlcApp
import com.ahmsayed.litevlc.R
import com.ahmsayed.litevlc.databinding.ActivityMainBinding
import com.ahmsayed.litevlc.engine.MpvEngine
import com.ahmsayed.litevlc.models.LibraryItem
import com.ahmsayed.litevlc.models.MediaFolder
import com.ahmsayed.litevlc.models.PlaylistItem
import com.ahmsayed.litevlc.models.SavedPlaylist
import com.ahmsayed.litevlc.models.formatTime
import com.ahmsayed.litevlc.models.isAudioOnlyName
import com.ahmsayed.litevlc.services.AutoUpdaterService
import com.ahmsayed.litevlc.services.MediaLibraryService
import com.ahmsayed.litevlc.services.PlaylistFileService
import com.ahmsayed.litevlc.services.PlaylistShortcutService
import com.ahmsayed.litevlc.services.ThumbnailLoader
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : AppCompatActivity(), MpvEngine.Listener {

    private lateinit var binding: ActivityMainBinding
    private val app: LiteVlcApp get() = LiteVlcApp.instance

    private enum class BottomTab { VIDEOS, MUSIC, PLAYLISTS, MORE }
    private var activeTab = BottomTab.VIDEOS
    private var showFoldersMode = false
    private var openFolder: MediaFolder? = null
    private var searchQuery: String = ""

    private var allVideos: List<LibraryItem> = emptyList()
    private var allAudio: List<LibraryItem> = emptyList()
    private var videoFolders: List<MediaFolder> = emptyList()

    private var lastPermSnapshot: String = ""
    private var promptedRuntimePermOnce = false
    private var isScanning = false
    private var pendingPinNotifPlaylistId: String? = null

    private val listAdapter = MediaListAdapter(
        onVideoClick = { item, scopeList -> openMediaFromList(item, scopeList) },
        onVideoLongClick = { item -> showAddMediaToPlaylistSheet(item) },
        onFolderClick = { folder -> openVideoFolder(folder) },
        onAudioClick = { item, scopeList -> openMediaFromList(item, scopeList) },
        onAudioLongClick = { item -> showAddMediaToPlaylistSheet(item) },
        onPlaylistPlay = { pl, shuffle -> launchSavedPlaylist(pl, shuffle) },
        onPlaylistOptions = { pl -> showSavedPlaylistActionsSheet(pl) }
    )

    private val openFilesLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        for (u in uris) {
            try {
                contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Throwable) {}
        }

        if (uris.size == 1) {
            val name = MediaLibraryService.queryDisplayName(this, uris[0]) ?: uris[0].lastPathSegment.orEmpty()
            if (PlaylistFileService.isPlaylistFileName(name)) {
                loadPlaylistUriAndPlay(uris[0], name)
                return@registerForActivityResult
            }
        }

        val items = uris.map { u ->
            val name = MediaLibraryService.queryDisplayName(this, u) ?: u.lastPathSegment ?: "Media"
            PlaylistItem(uri = u.toString(), title = name)
        }
        launchPlayerWithPlaylist(items, 0)
    }

    private val openPlaylistLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val name = MediaLibraryService.queryDisplayName(this, uri) ?: "playlist.xspf"
        loadPlaylistUriAndPlay(uri, name)
    }

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refreshPermissionUi()
        scanDeviceLibrary(showSpinner = true)
    }

    private val notifPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val pendingId = pendingPinNotifPlaylistId
        pendingPinNotifPlaylistId = null
        if (granted && pendingId != null) {
            val pl = app.state.savedPlaylists.firstOrNull { it.id == pendingId }
            if (pl != null && PlaylistShortcutService.pinToNotificationPanel(this, pl)) {
                Toast.makeText(this, "Pinned '${pl.name}' to Notification Panel ✓", Toast.LENGTH_SHORT).show()
                renderActiveScreen()
            }
        } else if (!granted && pendingId != null) {
            Toast.makeText(this, "Allow notifications in Settings to pin playlists", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.versionSubtitleText.text = "LiteVLC Android v${BuildConfig.VERSION_NAME}"
        binding.libraryRecycler.layoutManager = LinearLayoutManager(this)
        binding.libraryRecycler.adapter = listAdapter
        binding.swipeRefresh.setColorSchemeColors(getColor(R.color.accent_orange))
        binding.swipeRefresh.setProgressBackgroundColorSchemeColor(getColor(R.color.bg_surface))

        setupClicks()
        setupSearch()
        setupSettingsSwitches()
        setupBackNavigation()

        switchBottomTab(BottomTab.VIDEOS)
        refreshPermissionUi()
        PlaylistShortcutService.syncDynamicShortcuts(this, app.state.savedPlaylists)
        PlaylistShortcutService.restorePinnedNotifications(this)

        if (!MediaLibraryService.hasAnyMediaPermission(this)) {
            promptedRuntimePermOnce = true
            permLauncher.launch(MediaLibraryService.requiredRuntimePermissions())
        } else {
            scanDeviceLibrary(showSpinner = false)
        }

        checkForUpdateSilently()
    }

    override fun onStart() {
        super.onStart()
        app.engine.addListener(this)
    }

    override fun onStop() {
        super.onStop()
        app.engine.removeListener(this)
    }

    override fun onResume() {
        super.onResume()
        refreshSettingsSwitches()
        refreshMiniPlayer()

        // Resume APK install immediately after user returns from Android "Install unknown apps" toggle
        val pendingApk = AutoUpdaterService.pendingInstallApk
        if (pendingApk != null && pendingApk.exists() && AutoUpdaterService.canInstallPackages(this)) {
            AutoUpdaterService.pendingInstallApk = null
            AutoUpdaterService.launchApkInstaller(this, pendingApk)
        }

        val snap = permissionSnapshot()
        val permChanged = snap != lastPermSnapshot
        lastPermSnapshot = snap
        refreshPermissionUi()

        if (permChanged || (allVideos.isEmpty() && allAudio.isEmpty() && MediaLibraryService.hasAnyMediaPermission(this))) {
            scanDeviceLibrary(showSpinner = false)
        } else {
            renderActiveScreen()
        }
    }

    private fun permissionSnapshot(): String {
        val full = MediaLibraryService.hasFullMediaPermissions(this)
        val any = MediaLibraryService.hasAnyMediaPermission(this)
        val allFiles = MediaLibraryService.hasAllFilesAccess()
        return "$full|$any|$allFiles"
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    binding.searchBarContainer.visibility == View.VISIBLE -> closeSearch()
                    activeTab == BottomTab.VIDEOS && openFolder != null -> {
                        openFolder = null
                        renderActiveScreen()
                    }
                    activeTab != BottomTab.VIDEOS -> switchBottomTab(BottomTab.VIDEOS)
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    private fun setupClicks() {
        binding.folderBackBtn.setOnClickListener {
            openFolder = null
            renderActiveScreen()
        }

        binding.refreshBtn.setOnClickListener {
            scanDeviceLibrary(showSpinner = true)
        }

        binding.headerUpdateBtn.setOnClickListener {
            UpdateDialog.show(this, lifecycleScope)
        }

        binding.swipeRefresh.setOnRefreshListener {
            scanDeviceLibrary(showSpinner = true)
        }

        binding.navVideos.setOnClickListener { switchBottomTab(BottomTab.VIDEOS) }
        binding.navMusic.setOnClickListener { switchBottomTab(BottomTab.MUSIC) }
        binding.navPlaylists.setOnClickListener { switchBottomTab(BottomTab.PLAYLISTS) }
        binding.navMore.setOnClickListener { switchBottomTab(BottomTab.MORE) }

        binding.modeAllVideosChip.setOnClickListener {
            showFoldersMode = false
            openFolder = null
            renderActiveScreen()
        }

        binding.modeFoldersChip.setOnClickListener {
            showFoldersMode = true
            openFolder = null
            renderActiveScreen()
        }

        binding.newPlaylistBtn.setOnClickListener {
            openPlaylistEditor(existing = null)
        }

        binding.mixAllBtn.setOnClickListener {
            val pool = when (activeTab) {
                BottomTab.VIDEOS -> (openFolder?.items ?: allVideos)
                BottomTab.MUSIC -> allAudio
                else -> emptyList()
            }
            if (pool.isEmpty()) {
                Toast.makeText(this, "No media to shuffle", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val shuffled = pool.map { PlaylistItem(it.playTarget, it.title, it.durationMs) }.shuffled()
            launchPlayerWithPlaylist(shuffled, 0)
        }

        binding.grantPermissionBtn.setOnClickListener { requestStandardMediaAccess() }
        binding.emptyActionBtn.setOnClickListener {
            if (activeTab == BottomTab.PLAYLISTS) {
                openPlaylistEditor(existing = null)
            } else {
                requestStandardMediaAccess()
            }
        }
        binding.allFilesAccessBtn.setOnClickListener { openAllFilesAccessSettings() }
        binding.allFilesRow.setOnClickListener { openAllFilesAccessSettings() }

        // More tab actions
        binding.openFileRow.setOnClickListener {
            openFilesLauncher.launch(arrayOf("video/*", "audio/*", "application/xspf+xml", "audio/x-mpegurl", "*/*"))
        }
        binding.openStreamRow.setOnClickListener {
            OpenStreamDialog.show(this) { url ->
                launchPlayerWithPlaylist(listOf(PlaylistItem(uri = url, title = url)), 0)
            }
        }
        binding.openPlaylistRow.setOnClickListener {
            openPlaylistLauncher.launch(arrayOf("*/*"))
        }
        binding.updateRow.setOnClickListener {
            UpdateDialog.show(this, lifecycleScope)
        }

        // Mini Now-Playing bar
        binding.miniPlayerBar.setOnClickListener {
            startActivity(Intent(this, PlayerActivity::class.java))
        }
        binding.miniPlayPauseBtn.setOnClickListener {
            app.engine.togglePause()
            refreshMiniPlayer()
        }
        binding.miniNextBtn.setOnClickListener {
            val list = app.activePlaylist
            if (list.size > 1) {
                val next = (app.activePlaylistIndex + 1) % list.size
                app.activePlaylistIndex = next
                val item = list[next]
                app.engine.loadMedia(item.uri, item.title)
                refreshMiniPlayer()
            }
        }
    }

    private fun setupSearch() {
        binding.searchToggleBtn.setOnClickListener {
            if (binding.searchBarContainer.visibility == View.VISIBLE) {
                closeSearch()
            } else {
                binding.searchBarContainer.visibility = View.VISIBLE
                binding.searchInput.requestFocus()
            }
        }
        binding.searchCloseBtn.setOnClickListener { closeSearch() }
        binding.searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString()?.trim().orEmpty()
                renderActiveScreen()
            }
            override fun afterTextChanged(s: Editable?) {}
        })
    }

    private fun closeSearch() {
        searchQuery = ""
        binding.searchInput.setText("")
        binding.searchBarContainer.visibility = View.GONE
        renderActiveScreen()
    }

    private fun setupSettingsSwitches() {
        refreshSettingsSwitches()
        binding.switchBoost.setOnCheckedChangeListener { _, checked ->
            if (app.state.audioBoost != checked) {
                app.state.audioBoost = checked
                app.engine.setAudioBoost(checked)
                app.saveState()
            }
        }
        binding.switchResume.setOnCheckedChangeListener { _, checked ->
            if (app.state.rememberPosition != checked) {
                app.state.rememberPosition = checked
                app.saveState()
            }
        }
        binding.switchAutoSync.setOnCheckedChangeListener { _, checked ->
            if (app.state.autoSyncSubtitles != checked) {
                app.state.autoSyncSubtitles = checked
                app.saveState()
            }
        }
        binding.switchFastSeek.setOnCheckedChangeListener { _, checked ->
            if (app.state.fastSeek != checked) {
                app.state.fastSeek = checked
                app.engine.setFastSeek(checked)
                app.saveState()
            }
        }
    }

    private fun refreshSettingsSwitches() {
        binding.switchBoost.isChecked = app.state.audioBoost
        binding.switchResume.isChecked = app.state.rememberPosition
        binding.switchAutoSync.isChecked = app.state.autoSyncSubtitles
        binding.switchFastSeek.isChecked = app.state.fastSeek
    }

    private fun switchBottomTab(tab: BottomTab) {
        activeTab = tab
        if (tab != BottomTab.VIDEOS) openFolder = null

        val activeColor = getColor(R.color.accent_orange_light)
        val inactiveColor = getColor(R.color.text_secondary)

        fun styleNav(icon: ImageView, label: TextView, selected: Boolean) {
            val c = if (selected) activeColor else inactiveColor
            ImageViewCompat.setImageTintList(icon, ColorStateList.valueOf(c))
            label.setTextColor(c)
            label.setTypeface(null, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        }

        styleNav(binding.navVideosIcon, binding.navVideosLabel, tab == BottomTab.VIDEOS)
        styleNav(binding.navMusicIcon, binding.navMusicLabel, tab == BottomTab.MUSIC)
        styleNav(binding.navPlaylistsIcon, binding.navPlaylistsLabel, tab == BottomTab.PLAYLISTS)
        styleNav(binding.navMoreIcon, binding.navMoreLabel, tab == BottomTab.MORE)

        binding.mediaListScreen.visibility = if (tab == BottomTab.MORE) View.GONE else View.VISIBLE
        binding.moreScreen.visibility = if (tab == BottomTab.MORE) View.VISIBLE else View.GONE
        binding.searchToggleBtn.visibility = if (tab == BottomTab.MORE) View.GONE else View.VISIBLE
        binding.refreshBtn.visibility = if (tab == BottomTab.MORE || tab == BottomTab.PLAYLISTS) View.GONE else View.VISIBLE

        if (tab == BottomTab.MORE && binding.searchBarContainer.visibility == View.VISIBLE) {
            closeSearch()
        }
        renderActiveScreen()
    }

    private fun openVideoFolder(folder: MediaFolder) {
        openFolder = folder
        renderActiveScreen()
    }

    private fun renderActiveScreen() {
        val insideFolder = activeTab == BottomTab.VIDEOS && openFolder != null
        binding.folderBackBtn.visibility = if (insideFolder) View.VISIBLE else View.GONE
        binding.brandLogo.visibility = if (insideFolder) View.GONE else View.VISIBLE
        binding.headerTitleText.text = when {
            insideFolder -> openFolder!!.name
            activeTab == BottomTab.VIDEOS -> "Videos"
            activeTab == BottomTab.MUSIC -> "Music"
            activeTab == BottomTab.PLAYLISTS -> "Playlists"
            else -> "More & Settings"
        }

        val plCount = app.state.savedPlaylists.size
        binding.navPlaylistsLabel.text = if (plCount > 0) "Playlists ($plCount)" else "Playlists"

        if (activeTab == BottomTab.MORE) {
            renderRecentSection()
            refreshPermissionUi()
            return
        }

        val query = searchQuery.lowercase(Locale.US)
        val hasPerm = MediaLibraryService.hasAnyMediaPermission(this)

        when (activeTab) {
            BottomTab.VIDEOS -> {
                val showingFolders = showFoldersMode && openFolder == null && query.isEmpty()
                binding.modeFoldersChip.visibility = if (openFolder == null) View.VISIBLE else View.GONE
                binding.modeAllVideosChip.visibility = if (openFolder == null) View.VISIBLE else View.GONE
                binding.mixAllBtn.visibility = if (showingFolders) View.GONE else View.VISIBLE
                binding.newPlaylistBtn.visibility = View.GONE

                styleChip(binding.modeFoldersChip, showFoldersMode)
                styleChip(binding.modeAllVideosChip, !showFoldersMode)

                if (showingFolders) {
                    binding.countSummaryText.text = "${videoFolders.size} folders"
                    listAdapter.submitFolders(videoFolders)
                    updateEmptyState(
                        isEmpty = videoFolders.isEmpty(),
                        actionLabel = if (!hasPerm) "Allow Storage Access" else null,
                        title = if (!hasPerm) "Storage access needed" else "No videos found",
                        subtitle = if (!hasPerm)
                            "Tap below to allow LiteVLC to automatically show all videos and movies on your phone."
                        else
                            "Pull down to refresh, or enable 'All Files Access' to discover MKV/AVI movies in Downloads."
                    )
                } else {
                    val baseList = openFolder?.items ?: allVideos
                    val filtered = if (query.isEmpty()) baseList else baseList.filter {
                        it.title.lowercase(Locale.US).contains(query) || it.folderName.lowercase(Locale.US).contains(query)
                    }
                    binding.countSummaryText.text = "${filtered.size} video${if (filtered.size == 1) "" else "s"}"
                    listAdapter.submitVideos(filtered, app.state.rememberPosition, app.state.resumePositions)
                    updateEmptyState(
                        isEmpty = filtered.isEmpty(),
                        actionLabel = if (!hasPerm) "Allow Storage Access" else null,
                        title = when {
                            !hasPerm -> "Storage access needed"
                            query.isNotEmpty() -> "No videos match \"$searchQuery\""
                            else -> "No videos found"
                        },
                        subtitle = if (!hasPerm)
                            "Tap below to allow LiteVLC to automatically show all videos on your phone."
                        else
                            "Pull down to refresh, or long-press any video to add it to a Playlist."
                    )
                }
            }
            BottomTab.MUSIC -> {
                binding.modeFoldersChip.visibility = View.GONE
                binding.modeAllVideosChip.visibility = View.GONE
                binding.mixAllBtn.visibility = View.VISIBLE
                binding.newPlaylistBtn.visibility = View.GONE

                val filtered = if (query.isEmpty()) allAudio else allAudio.filter {
                    it.title.lowercase(Locale.US).contains(query) ||
                        it.artist.lowercase(Locale.US).contains(query) ||
                        it.folderName.lowercase(Locale.US).contains(query)
                }
                binding.countSummaryText.text = "${filtered.size} song${if (filtered.size == 1) "" else "s"}"
                listAdapter.submitAudio(filtered)
                updateEmptyState(
                    isEmpty = filtered.isEmpty(),
                    actionLabel = if (!hasPerm) "Allow Storage Access" else null,
                    title = when {
                        !hasPerm -> "Music access needed"
                        query.isNotEmpty() -> "No songs match \"$searchQuery\""
                        else -> "No music found"
                    },
                    subtitle = if (!hasPerm)
                        "Tap below to allow LiteVLC to show all songs and audio files on your phone."
                    else
                        "Pull down to refresh, or long-press any song to add it to a Playlist."
                )
            }
            BottomTab.PLAYLISTS -> {
                binding.modeFoldersChip.visibility = View.GONE
                binding.modeAllVideosChip.visibility = View.GONE
                binding.mixAllBtn.visibility = View.GONE
                binding.newPlaylistBtn.visibility = View.VISIBLE

                val allPl = app.state.savedPlaylists
                val filtered = if (query.isEmpty()) allPl else allPl.filter {
                    it.name.lowercase(Locale.US).contains(query)
                }
                binding.countSummaryText.text = "${filtered.size} playlist${if (filtered.size == 1) "" else "s"}"
                listAdapter.submitSavedPlaylists(
                    playlists = filtered,
                    pinnedIds = app.state.pinnedNotificationPlaylistIds,
                    mediaLookup = (allVideos + allAudio).associateBy { it.playTarget }
                )
                updateEmptyState(
                    isEmpty = filtered.isEmpty(),
                    actionLabel = if (query.isEmpty()) "+ Create Playlist" else null,
                    title = if (query.isNotEmpty()) "No playlists match \"$searchQuery\"" else "No saved playlists yet",
                    subtitle = "Create a playlist of your favorite videos or songs, pin it as a Home Screen shortcut or in your Notification Panel, and play or randomize with 1 tap!"
                )
            }
            BottomTab.MORE -> Unit
        }
    }

    private fun styleChip(tv: TextView, selected: Boolean) {
        tv.setBackgroundResource(if (selected) R.drawable.bg_pill_orange else R.drawable.bg_pill)
        tv.setTextColor(getColor(if (selected) R.color.accent_orange_light else R.color.text_secondary))
    }

    private fun updateEmptyState(isEmpty: Boolean, actionLabel: String?, title: String, subtitle: String) {
        binding.emptyLibraryView.visibility = if (isEmpty) View.VISIBLE else View.GONE
        binding.libraryRecycler.visibility = if (isEmpty) View.GONE else View.VISIBLE
        binding.emptyLibraryTitle.text = title
        binding.emptyLibrarySubtitle.text = subtitle
        if (isEmpty && !actionLabel.isNullOrBlank()) {
            binding.emptyActionBtn.text = actionLabel
            binding.emptyActionBtn.visibility = View.VISIBLE
        } else {
            binding.emptyActionBtn.visibility = View.GONE
        }
    }

    // ==================== SAVED PLAYLISTS, SHORTCUTS & NOTIFICATION PIN ====================

    private fun openPlaylistEditor(existing: SavedPlaylist?, preselectedItem: LibraryItem? = null) {
        SavedPlaylistEditorDialog.show(
            context = this,
            existing = existing,
            allVideos = allVideos,
            allAudio = allAudio,
            preselectedItem = preselectedItem
        ) { saved ->
            if (existing == null) {
                app.state.savedPlaylists.add(0, saved)
            }
            app.saveState()
            PlaylistShortcutService.syncDynamicShortcuts(this, app.state.savedPlaylists)
            if (saved.id in app.state.pinnedNotificationPlaylistIds) {
                PlaylistShortcutService.pinToNotificationPanel(this, saved)
            }
            Toast.makeText(this, "Saved '${saved.name}' (${saved.items.size} items) ✓", Toast.LENGTH_SHORT).show()
            renderActiveScreen()
        }
    }

    private fun launchSavedPlaylist(pl: SavedPlaylist, forceShuffle: Boolean) {
        if (pl.items.isEmpty()) {
            Toast.makeText(this, "Playlist '${pl.name}' is empty", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = PlaylistShortcutService.buildPlaylistLaunchIntent(this, pl.id, forceShuffle)
        startActivity(intent)
    }

    private fun showSavedPlaylistActionsSheet(pl: SavedPlaylist) {
        val isPinnedNotif = pl.id in app.state.pinnedNotificationPlaylistIds
        val entries = mutableListOf<Pair<String, () -> Unit>>()

        entries.add("📱  Add to Home Screen (Normal Play)" to {
            if (PlaylistShortcutService.pinToHomeScreen(this, pl, shuffleOnStart = false)) {
                Toast.makeText(this, "Shortcut requested for '${pl.name}'", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Your launcher does not support pinned shortcuts", Toast.LENGTH_SHORT).show()
            }
        })
        entries.add("🔀  Add to Home Screen (Auto-Randomize / Mix)" to {
            if (PlaylistShortcutService.pinToHomeScreen(this, pl, shuffleOnStart = true)) {
                Toast.makeText(this, "Auto-Mix shortcut requested for '${pl.name}'", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Your launcher does not support pinned shortcuts", Toast.LENGTH_SHORT).show()
            }
        })
        if (isPinnedNotif) {
            entries.add("🔕  Unpin from Notification Panel" to {
                PlaylistShortcutService.unpinFromNotificationPanel(this, pl.id)
                Toast.makeText(this, "Unpinned '${pl.name}'", Toast.LENGTH_SHORT).show()
                renderActiveScreen()
            })
        } else {
            entries.add("🔔  Pin to Notification Panel (Play / Mix)" to {
                requestPinToNotificationPanel(pl)
            })
        }
        entries.add("✏️  Edit Videos & Songs (${pl.items.size})" to {
            openPlaylistEditor(existing = pl)
        })
        entries.add((if (pl.defaultShuffle) "✓ " else "") + "Randomize Automatically by Default" to {
            pl.defaultShuffle = !pl.defaultShuffle
            app.saveState()
            PlaylistShortcutService.syncDynamicShortcuts(this, app.state.savedPlaylists)
            if (pl.id in app.state.pinnedNotificationPlaylistIds) {
                PlaylistShortcutService.pinToNotificationPanel(this, pl)
            }
            renderActiveScreen()
        })
        entries.add("🗑️  Delete Playlist" to {
            AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Delete '${pl.name}'?")
                .setMessage("This removes the saved playlist (your video & music files stay untouched).")
                .setPositiveButton("Delete") { _, _ ->
                    PlaylistShortcutService.unpinFromNotificationPanel(this, pl.id)
                    app.state.savedPlaylists.removeAll { it.id == pl.id }
                    app.saveState()
                    PlaylistShortcutService.syncDynamicShortcuts(this, app.state.savedPlaylists)
                    renderActiveScreen()
                }
                .setNegativeButton("Cancel", null)
                .show()
        })

        showBottomActionSheet(pl.name, entries)
    }

    private fun requestPinToNotificationPanel(pl: SavedPlaylist) {
        if (PlaylistShortcutService.hasNotificationPermission(this)) {
            if (PlaylistShortcutService.pinToNotificationPanel(this, pl)) {
                Toast.makeText(this, "Pinned '${pl.name}' to Notification Panel ✓", Toast.LENGTH_SHORT).show()
                renderActiveScreen()
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pendingPinNotifPlaylistId = pl.id
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun showAddMediaToPlaylistSheet(item: LibraryItem) {
        val entries = mutableListOf<Pair<String, () -> Unit>>()
        entries.add("➕  Create New Playlist with This Item" to {
            openPlaylistEditor(existing = null, preselectedItem = item)
        })
        for (pl in app.state.savedPlaylists) {
            val alreadyIn = pl.items.any { it.uri == item.playTarget }
            val prefix = if (alreadyIn) "✓ " else "📋 "
            entries.add("$prefix Add to '${pl.name}' (${pl.items.size})" to {
                if (!alreadyIn) {
                    pl.items.add(PlaylistItem(item.playTarget, item.title, item.durationMs))
                    app.saveState()
                    if (pl.id in app.state.pinnedNotificationPlaylistIds) {
                        PlaylistShortcutService.pinToNotificationPanel(this, pl)
                    }
                    Toast.makeText(this, "Added to '${pl.name}' ✓", Toast.LENGTH_SHORT).show()
                    renderActiveScreen()
                } else {
                    Toast.makeText(this, "Already in '${pl.name}'", Toast.LENGTH_SHORT).show()
                }
            })
        }
        showBottomActionSheet(item.displayTitle, entries)
    }

    private fun showBottomActionSheet(title: String, entries: List<Pair<String, () -> Unit>>) {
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
                val isHighlight = label.startsWith("✓ ") || label.startsWith("🔀")
                setTextColor(getColor(if (isHighlight) R.color.accent_orange_light else R.color.text_primary))
                setTypeface(null, if (isHighlight) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                gravity = Gravity.CENTER_VERTICAL
                minHeight = (46 * dp).toInt()
                setPadding((8 * dp).toInt(), (10 * dp).toInt(), (8 * dp).toInt(), (10 * dp).toInt())
                setOnClickListener {
                    dlg.dismiss()
                    action()
                }
            }
            listCol.addView(tv)
        }
        root.addView(ScrollView(this).apply { addView(listCol) })
        dlg.setContentView(root)
        dlg.show()
    }

    private fun renderRecentSection() {
        val container = binding.recentListContainer
        container.removeAllViews()
        val recents = app.state.recentItems.take(8)
        binding.recentHeaderLabel.visibility = if (recents.isEmpty()) View.GONE else View.VISIBLE
        if (recents.isEmpty()) return

        val inflater = LayoutInflater.from(this)
        for (rec in recents) {
            val row = inflater.inflate(R.layout.item_library_media, container, false)
            row.findViewById<ImageView>(R.id.itemIcon)
                .setImageResource(if (isAudioOnlyName(rec.title)) R.drawable.ic_music else R.drawable.ic_movie)
            row.findViewById<TextView>(R.id.itemTitle).text = rec.title
            row.findViewById<TextView>(R.id.itemSubtitle).text =
                if (rec.uri.startsWith("http", true)) "Network Stream" else "Recently Played"
            val badge = row.findViewById<TextView>(R.id.itemBadge)
            val resumeSec = if (app.state.rememberPosition) app.state.resumePositions[rec.uri] else null
            if (resumeSec != null && resumeSec > 2.0) {
                badge.text = "Resume ${formatTime(resumeSec)}"
                badge.visibility = View.VISIBLE
            } else {
                badge.visibility = View.GONE
            }
            row.setOnClickListener {
                launchPlayerWithPlaylist(listOf(PlaylistItem(rec.uri, rec.title)), 0)
            }
            container.addView(row)
        }
    }

    private fun openMediaFromList(item: LibraryItem, scopeList: List<LibraryItem>) {
        val playlist = scopeList.map { PlaylistItem(it.playTarget, it.title, it.durationMs) }
        val idx = playlist.indexOfFirst { it.uri == item.playTarget }.coerceAtLeast(0)
        launchPlayerWithPlaylist(playlist, idx)
    }

    private fun loadPlaylistUriAndPlay(uri: Uri, name: String) {
        lifecycleScope.launch {
            val parsed = withContext(Dispatchers.IO) {
                try {
                    contentResolver.openInputStream(uri)?.use { PlaylistFileService.parseFromStream(it, name) } ?: emptyList()
                } catch (_: Throwable) {
                    emptyList()
                }
            }
            if (parsed.isEmpty()) {
                Toast.makeText(this@MainActivity, "Playlist is empty or invalid", Toast.LENGTH_SHORT).show()
                return@launch
            }
            launchPlayerWithPlaylist(parsed, 0, openPlaylistDrawer = true)
        }
    }

    private fun launchPlayerWithPlaylist(items: List<PlaylistItem>, startIndex: Int, openPlaylistDrawer: Boolean = false) {
        app.activePlaylist.clear()
        app.activePlaylist.addAll(items)
        app.activePlaylistIndex = startIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))
        val intent = Intent(this, PlayerActivity::class.java).apply {
            putExtra(PlayerActivity.EXTRA_START_FROM_APP_PLAYLIST, true)
            putExtra(PlayerActivity.EXTRA_OPEN_DRAWER, openPlaylistDrawer)
        }
        startActivity(intent)
    }

    // ==================== PERMISSIONS & DEVICE MEDIA SCAN ====================

    private fun refreshPermissionUi() {
        val fullStandard = MediaLibraryService.hasFullMediaPermissions(this)
        val allFiles = MediaLibraryService.hasAllFilesAccess()
        val partial = MediaLibraryService.isPartialAccessOnly(this)

        binding.allFilesAccessBtn.visibility = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !allFiles) View.VISIBLE else View.GONE
        binding.allFilesRow.visibility = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) View.VISIBLE else View.GONE
        binding.allFilesStatusText.text = if (allFiles) {
            "Enabled ✓  (Sees all MKV, Download, Telegram & external .srt)"
        } else {
            "Tap to allow full device scan (MKV, Downloads & sibling .srt)"
        }
        binding.allFilesStatusText.setTextColor(getColor(if (allFiles) R.color.accent_green else R.color.text_secondary))

        if (fullStandard || allFiles) {
            binding.permissionBanner.visibility = View.GONE
        } else {
            binding.permissionBanner.visibility = View.VISIBLE
            if (partial) {
                binding.permissionTitle.text = "Limited Video Access Selected"
                binding.permissionSubtitle.text = "Only selected videos are visible. Tap 'Allow Media' and choose 'Allow all' — or enable 'All Files' to show every video & song."
            } else {
                binding.permissionTitle.text = "Allow Access to Videos & Music"
                binding.permissionSubtitle.text = "Grant media access so LiteVLC automatically displays all videos, movies, and songs on your phone."
            }
        }
    }

    private fun requestStandardMediaAccess() {
        val perms = MediaLibraryService.requiredRuntimePermissions()
        val canPromptAgain = perms.any { ActivityCompat.shouldShowRequestPermissionRationale(this, it) }
        if (!promptedRuntimePermOnce || canPromptAgain) {
            promptedRuntimePermOnce = true
            permLauncher.launch(perms)
        } else {
            try {
                val intent = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null)
                )
                startActivity(intent)
                Toast.makeText(this, "Enable Permissions → Music and audio / Photos and videos", Toast.LENGTH_LONG).show()
            } catch (_: Throwable) {
                permLauncher.launch(perms)
            }
        }
    }

    private fun openAllFilesAccessSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            requestStandardMediaAccess()
            return
        }
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        } catch (_: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            } catch (_: Throwable) {
                requestStandardMediaAccess()
            }
        }
    }

    private fun scanDeviceLibrary(showSpinner: Boolean) {
        if (isScanning) return
        isScanning = true
        if (showSpinner) binding.swipeRefresh.isRefreshing = true

        lifecycleScope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    MediaLibraryService.scanAllMedia(this@MainActivity)
                }
                allVideos = res.videos
                allAudio = res.audio
                videoFolders = MediaLibraryService.groupIntoFolders(allVideos)
                if (openFolder != null) {
                    openFolder = videoFolders.firstOrNull { it.path == openFolder!!.path || it.name == openFolder!!.name }
                }
                binding.navVideosLabel.text = if (allVideos.isNotEmpty()) "Videos (${allVideos.size})" else "Videos"
                binding.navMusicLabel.text = if (allAudio.isNotEmpty()) "Music (${allAudio.size})" else "Music"
                renderActiveScreen()
            } finally {
                isScanning = false
                binding.swipeRefresh.isRefreshing = false
            }
        }
    }

    // ==================== MINI NOW-PLAYING & AUTO-UPDATE ====================

    private fun refreshMiniPlayer() {
        val eng = app.engine
        if (eng.hasMedia) {
            binding.miniPlayerBar.visibility = View.VISIBLE
            binding.miniPlayerTitle.text = eng.currentTitle.ifBlank { "Now Playing" }
            binding.miniPlayerSub.text = if (eng.isPaused) "Paused  •  Tap to resume" else "Playing  •  Tap to open player"
            binding.miniPlayPauseBtn.setImageResource(if (eng.isPaused) R.drawable.ic_play_arrow else R.drawable.ic_pause)
        } else {
            binding.miniPlayerBar.visibility = View.GONE
        }
    }

    override fun onPauseChanged(paused: Boolean) {
        refreshMiniPlayer()
    }

    override fun onMediaTitleChanged(title: String) {
        refreshMiniPlayer()
    }

    override fun onFileEnded(isEof: Boolean) {
        refreshMiniPlayer()
    }

    private fun checkForUpdateSilently() {
        lifecycleScope.launch {
            delay(2000L)
            val res = AutoUpdaterService.checkForUpdate()
            if (res.updateAvailable) {
                binding.headerUpdateDot.visibility = View.VISIBLE
                binding.headerUpdateText.text = "Update ${res.tagName}"
                binding.headerUpdateBtn.setBackgroundResource(R.drawable.bg_pill_green)
                binding.headerUpdateText.setTextColor(getColor(R.color.accent_green))
                binding.navMoreDot.visibility = View.VISIBLE
                binding.updateBadgePill.visibility = View.VISIBLE
                binding.updateBadgePill.text = res.tagName
            }
        }
    }

    // ==================== MULTI-VIEW RECYCLER ADAPTER (VIDEOS / FOLDERS / MUSIC / PLAYLISTS) ====================

    private class MediaListAdapter(
        private val onVideoClick: (LibraryItem, List<LibraryItem>) -> Unit,
        private val onVideoLongClick: (LibraryItem) -> Unit,
        private val onFolderClick: (MediaFolder) -> Unit,
        private val onAudioClick: (LibraryItem, List<LibraryItem>) -> Unit,
        private val onAudioLongClick: (LibraryItem) -> Unit,
        private val onPlaylistPlay: (SavedPlaylist, Boolean) -> Unit,
        private val onPlaylistOptions: (SavedPlaylist) -> Unit
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        companion object {
            private const val TYPE_VIDEO = 1
            private const val TYPE_FOLDER = 2
            private const val TYPE_AUDIO = 3
            private const val TYPE_SAVED_PLAYLIST = 4
        }

        private var mode = TYPE_VIDEO
        private var videos: List<LibraryItem> = emptyList()
        private var folders: List<MediaFolder> = emptyList()
        private var audio: List<LibraryItem> = emptyList()
        private var savedPlaylists: List<SavedPlaylist> = emptyList()
        private var pinnedIds: Set<String> = emptySet()
        private var mediaLookup: Map<String, LibraryItem> = emptyMap()
        private var rememberPosition = true
        private var resumeMap: Map<String, Double> = emptyMap()

        fun submitVideos(list: List<LibraryItem>, remember: Boolean, resumes: Map<String, Double>) {
            mode = TYPE_VIDEO
            videos = list
            rememberPosition = remember
            resumeMap = resumes
            notifyDataSetChanged()
        }

        fun submitFolders(list: List<MediaFolder>) {
            mode = TYPE_FOLDER
            folders = list
            notifyDataSetChanged()
        }

        fun submitAudio(list: List<LibraryItem>) {
            mode = TYPE_AUDIO
            audio = list
            notifyDataSetChanged()
        }

        fun submitSavedPlaylists(
            playlists: List<SavedPlaylist>,
            pinnedIds: Set<String>,
            mediaLookup: Map<String, LibraryItem>
        ) {
            mode = TYPE_SAVED_PLAYLIST
            savedPlaylists = playlists
            this.pinnedIds = pinnedIds
            this.mediaLookup = mediaLookup
            notifyDataSetChanged()
        }

        override fun getItemViewType(position: Int): Int = mode

        override fun getItemCount(): Int = when (mode) {
            TYPE_VIDEO -> videos.size
            TYPE_FOLDER -> folders.size
            TYPE_AUDIO -> audio.size
            else -> savedPlaylists.size
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inf = LayoutInflater.from(parent.context)
            return when (viewType) {
                TYPE_VIDEO -> VideoVH(inf.inflate(R.layout.item_video_card, parent, false))
                TYPE_FOLDER -> FolderVH(inf.inflate(R.layout.item_folder_card, parent, false))
                TYPE_AUDIO -> AudioVH(inf.inflate(R.layout.item_audio_row, parent, false))
                else -> SavedPlaylistVH(inf.inflate(R.layout.item_saved_playlist_card, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (holder) {
                is VideoVH -> {
                    val item = videos[position]
                    holder.title.text = item.displayTitle
                    holder.meta.text = listOf(item.folderName, item.sizeText).filter { it.isNotBlank() }.joinToString("  •  ")
                    if (item.durationText.isNotEmpty()) {
                        holder.durationBadge.text = item.durationText
                        holder.durationBadge.visibility = View.VISIBLE
                    } else {
                        holder.durationBadge.visibility = View.GONE
                    }
                    val ext = item.extensionLabel
                    if (ext.isNotEmpty()) {
                        holder.extBadge.text = ext
                        holder.extBadge.visibility = View.VISIBLE
                    } else {
                        holder.extBadge.visibility = View.GONE
                    }

                    val resumeSec = if (rememberPosition) resumeMap[item.playTarget] ?: resumeMap[item.uri] else null
                    if (resumeSec != null && resumeSec > 2.0) {
                        holder.resumeBadge.text = "Resume ${formatTime(resumeSec)}"
                        holder.resumeBadge.visibility = View.VISIBLE
                        if (item.durationMs > 2000L) {
                            val pct = ((resumeSec * 1000.0 / item.durationMs) * 100.0).toInt().coerceIn(2, 100)
                            holder.progress.progress = pct
                            holder.progress.visibility = View.VISIBLE
                        } else {
                            holder.progress.visibility = View.GONE
                        }
                    } else {
                        holder.resumeBadge.visibility = View.GONE
                        holder.progress.visibility = View.GONE
                    }

                    ThumbnailLoader.load(holder.itemView.context, item, holder.thumb, R.drawable.ic_movie)
                    holder.itemView.setOnClickListener { onVideoClick(item, videos) }
                    holder.itemView.setOnLongClickListener {
                        onVideoLongClick(item)
                        true
                    }
                }
                is FolderVH -> {
                    val folder = folders[position]
                    holder.name.text = folder.name
                    holder.countBadge.text = folder.count.toString()
                    holder.meta.text = listOf(
                        "${folder.count} video${if (folder.count == 1) "" else "s"}",
                        folder.totalSizeText
                    ).filter { it.isNotBlank() }.joinToString("  •  ")
                    val cover = folder.latestItem
                    if (cover != null) {
                        ThumbnailLoader.load(holder.itemView.context, cover, holder.thumb, R.drawable.ic_folder)
                    } else {
                        holder.thumb.setImageResource(R.drawable.ic_folder)
                    }
                    holder.itemView.setOnClickListener { onFolderClick(folder) }
                }
                is AudioVH -> {
                    val item = audio[position]
                    holder.title.text = item.displayTitle
                    holder.meta.text = listOf(
                        item.artist.ifBlank { item.folderName },
                        item.sizeText
                    ).filter { it.isNotBlank() }.joinToString("  •  ")
                    holder.duration.text = item.durationText.ifEmpty { item.extensionLabel }
                    ThumbnailLoader.load(holder.itemView.context, item, holder.thumb, R.drawable.ic_music)
                    holder.itemView.setOnClickListener { onAudioClick(item, audio) }
                    holder.itemView.setOnLongClickListener {
                        onAudioLongClick(item)
                        true
                    }
                }
                is SavedPlaylistVH -> {
                    val pl = savedPlaylists[position]
                    holder.name.text = pl.name
                    holder.countBadge.text = pl.items.size.toString()
                    holder.meta.text = listOf(
                        "${pl.items.size} item${if (pl.items.size == 1) "" else "s"}",
                        pl.totalDurationText
                    ).filter { it.isNotBlank() }.joinToString("  •  ")
                    holder.shuffleBadge.visibility = if (pl.defaultShuffle) View.VISIBLE else View.GONE
                    holder.pinnedBadge.visibility = if (pl.id in pinnedIds) View.VISIBLE else View.GONE

                    val firstMedia = pl.items.firstOrNull()?.let { mediaLookup[it.uri] }
                    if (firstMedia != null) {
                        ThumbnailLoader.load(holder.itemView.context, firstMedia, holder.thumb, R.drawable.ic_playlist)
                    } else {
                        holder.thumb.scaleType = ImageView.ScaleType.CENTER_INSIDE
                        val pad = (holder.itemView.resources.displayMetrics.density * 14).toInt()
                        holder.thumb.setPadding(pad, pad, pad, pad)
                        holder.thumb.setImageResource(R.drawable.ic_playlist)
                    }

                    holder.itemView.setOnClickListener { onPlaylistPlay(pl, pl.defaultShuffle) }
                    holder.playBtn.setOnClickListener { onPlaylistPlay(pl, false) }
                    holder.mixBtn.setOnClickListener { onPlaylistPlay(pl, true) }
                    holder.pinBtn.setOnClickListener { onPlaylistOptions(pl) }
                    holder.moreBtn.setOnClickListener { onPlaylistOptions(pl) }
                }
            }
        }

        class VideoVH(v: View) : RecyclerView.ViewHolder(v) {
            val thumb: ImageView = v.findViewById(R.id.videoThumb)
            val durationBadge: TextView = v.findViewById(R.id.videoDurationBadge)
            val progress: ProgressBar = v.findViewById(R.id.videoWatchProgress)
            val title: TextView = v.findViewById(R.id.videoTitle)
            val meta: TextView = v.findViewById(R.id.videoMeta)
            val extBadge: TextView = v.findViewById(R.id.videoExtBadge)
            val resumeBadge: TextView = v.findViewById(R.id.videoResumeBadge)
        }

        class FolderVH(v: View) : RecyclerView.ViewHolder(v) {
            val thumb: ImageView = v.findViewById(R.id.folderThumb)
            val countBadge: TextView = v.findViewById(R.id.folderCountBadge)
            val name: TextView = v.findViewById(R.id.folderName)
            val meta: TextView = v.findViewById(R.id.folderMeta)
        }

        class AudioVH(v: View) : RecyclerView.ViewHolder(v) {
            val thumb: ImageView = v.findViewById(R.id.audioThumb)
            val title: TextView = v.findViewById(R.id.audioTitle)
            val meta: TextView = v.findViewById(R.id.audioMeta)
            val duration: TextView = v.findViewById(R.id.audioDuration)
        }

        class SavedPlaylistVH(v: View) : RecyclerView.ViewHolder(v) {
            val thumb: ImageView = v.findViewById(R.id.plThumb)
            val countBadge: TextView = v.findViewById(R.id.plCountBadge)
            val name: TextView = v.findViewById(R.id.plName)
            val meta: TextView = v.findViewById(R.id.plMeta)
            val shuffleBadge: TextView = v.findViewById(R.id.plShuffleBadge)
            val pinnedBadge: TextView = v.findViewById(R.id.plPinnedBadge)
            val playBtn: View = v.findViewById(R.id.plPlayBtn)
            val mixBtn: View = v.findViewById(R.id.plMixBtn)
            val pinBtn: View = v.findViewById(R.id.plPinBtn)
            val moreBtn: ImageButton = v.findViewById(R.id.plMoreBtn)
        }
    }
}
