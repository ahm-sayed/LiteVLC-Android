package com.ahmsayed.litevlc.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.ahmsayed.litevlc.BuildConfig
import com.ahmsayed.litevlc.LiteVlcApp
import com.ahmsayed.litevlc.R
import com.ahmsayed.litevlc.databinding.ActivityMainBinding
import com.ahmsayed.litevlc.models.LibraryItem
import com.ahmsayed.litevlc.models.PlaylistItem
import com.ahmsayed.litevlc.models.formatTime
import com.ahmsayed.litevlc.models.isAudioOnlyName
import com.ahmsayed.litevlc.services.AutoUpdaterService
import com.ahmsayed.litevlc.services.MediaLibraryService
import com.ahmsayed.litevlc.services.PlaylistFileService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val app: LiteVlcApp get() = LiteVlcApp.instance

    private enum class LibraryTab { VIDEOS, AUDIO, RECENT }
    private var currentTab = LibraryTab.VIDEOS

    private var allVideos: List<LibraryItem> = emptyList()
    private var allAudio: List<LibraryItem> = emptyList()
    private val adapter = LibraryAdapter { item -> openLibraryItem(item) }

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
        refreshPermissionBanner()
        scanDeviceLibrary()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.versionTagText.text = "v${BuildConfig.VERSION_NAME}"
        binding.libraryRecycler.layoutManager = LinearLayoutManager(this)
        binding.libraryRecycler.adapter = adapter

        setupClicks()
        refreshToggles()
        refreshPermissionBanner()
        scanDeviceLibrary()
        checkForUpdateSilently()
    }

    override fun onResume() {
        super.onResume()
        refreshToggles()
        binding.nowPlayingBtn.visibility = if (app.engine.hasMedia) View.VISIBLE else View.GONE
        if (currentTab == LibraryTab.RECENT) renderCurrentTab()
    }

    private fun setupClicks() {
        binding.openFileBtn.setOnClickListener {
            openFilesLauncher.launch(arrayOf("video/*", "audio/*", "application/xspf+xml", "audio/x-mpegurl", "*/*"))
        }

        binding.openStreamBtn.setOnClickListener {
            OpenStreamDialog.show(this) { url ->
                launchPlayerWithPlaylist(listOf(PlaylistItem(uri = url, title = url)), 0)
            }
        }

        binding.openPlaylistBtn.setOnClickListener {
            openPlaylistLauncher.launch(arrayOf("*/*"))
        }

        binding.nowPlayingBtn.setOnClickListener {
            startActivity(Intent(this, PlayerActivity::class.java))
        }

        binding.updateBtn.setOnClickListener {
            UpdateDialog.show(this, lifecycleScope)
        }

        binding.grantPermissionBtn.setOnClickListener { requestMediaPermissions() }

        binding.toggleBoostChip.setOnClickListener {
            app.state.audioBoost = !app.state.audioBoost
            app.engine.setAudioBoost(app.state.audioBoost)
            app.saveState()
            refreshToggles()
        }

        binding.toggleResumeChip.setOnClickListener {
            app.state.rememberPosition = !app.state.rememberPosition
            app.saveState()
            refreshToggles()
            renderCurrentTab()
        }

        binding.toggleAutoSyncChip.setOnClickListener {
            app.state.autoSyncSubtitles = !app.state.autoSyncSubtitles
            app.saveState()
            refreshToggles()
        }

        binding.toggleFastSeekChip.setOnClickListener {
            app.state.fastSeek = !app.state.fastSeek
            app.engine.setFastSeek(app.state.fastSeek)
            app.saveState()
            refreshToggles()
        }

        binding.tabVideos.setOnClickListener { switchTab(LibraryTab.VIDEOS) }
        binding.tabAudio.setOnClickListener { switchTab(LibraryTab.AUDIO) }
        binding.tabRecent.setOnClickListener { switchTab(LibraryTab.RECENT) }

        binding.mixAllBtn.setOnClickListener {
            val items = when (currentTab) {
                LibraryTab.VIDEOS -> allVideos.map { PlaylistItem(it.playTarget, it.title, it.durationMs) }
                LibraryTab.AUDIO -> allAudio.map { PlaylistItem(it.playTarget, it.title, it.durationMs) }
                LibraryTab.RECENT -> app.state.recentItems.map { PlaylistItem(it.uri, it.title) }
            }
            if (items.isEmpty()) {
                Toast.makeText(this, "No items in this tab to mix", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val shuffled = items.shuffled()
            launchPlayerWithPlaylist(shuffled, 0)
        }
    }

    private fun refreshToggles() {
        val st = app.state
        binding.toggleBoostChip.text = if (st.audioBoost) "Boost: ON" else "Boost: OFF"
        binding.toggleBoostChip.setBackgroundResource(if (st.audioBoost) R.drawable.bg_pill_orange else R.drawable.bg_pill)
        binding.toggleBoostChip.setTextColor(getColor(if (st.audioBoost) R.color.accent_orange_light else R.color.text_muted))

        binding.toggleResumeChip.text = if (st.rememberPosition) "Resume: ON" else "Resume: OFF"
        binding.toggleResumeChip.setTextColor(getColor(if (st.rememberPosition) R.color.accent_cyan else R.color.text_muted))

        binding.toggleAutoSyncChip.text = if (st.autoSyncSubtitles) "Auto-Sync: ON" else "Auto-Sync: OFF"
        binding.toggleAutoSyncChip.setBackgroundResource(if (st.autoSyncSubtitles) R.drawable.bg_pill_green else R.drawable.bg_pill)
        binding.toggleAutoSyncChip.setTextColor(getColor(if (st.autoSyncSubtitles) R.color.accent_green else R.color.text_muted))

        binding.toggleFastSeekChip.text = if (st.fastSeek) "Fast Seek" else "Exact Seek"
        binding.toggleFastSeekChip.setBackgroundResource(if (st.fastSeek) R.drawable.bg_pill_green else R.drawable.bg_pill)
        binding.toggleFastSeekChip.setTextColor(getColor(if (st.fastSeek) R.color.accent_green else R.color.accent_amber))
    }

    private fun switchTab(tab: LibraryTab) {
        currentTab = tab
        fun styleTab(tv: TextView, selected: Boolean) {
            tv.setBackgroundResource(if (selected) R.drawable.bg_pill_orange else R.drawable.bg_pill)
            tv.setTextColor(getColor(if (selected) R.color.accent_orange_light else R.color.text_secondary))
        }
        styleTab(binding.tabVideos, tab == LibraryTab.VIDEOS)
        styleTab(binding.tabAudio, tab == LibraryTab.AUDIO)
        styleTab(binding.tabRecent, tab == LibraryTab.RECENT)
        renderCurrentTab()
    }

    private fun renderCurrentTab() {
        val rows: List<LibraryRow> = when (currentTab) {
            LibraryTab.VIDEOS -> allVideos.map { item ->
                val resumeSec = if (app.state.rememberPosition) app.state.resumePositions[item.playTarget] else null
                LibraryRow(
                    uri = item.playTarget,
                    title = item.title,
                    subtitle = listOfNotNull(
                        item.folderName.takeIf { it.isNotBlank() },
                        item.durationText.takeIf { it != "--:--" },
                        item.sizeText.takeIf { it.isNotBlank() }
                    ).joinToString("  •  "),
                    resumeBadge = resumeSec?.takeIf { it > 2.0 }?.let { "Resume ${formatTime(it)}" },
                    isAudio = false,
                    durationMs = item.durationMs
                )
            }
            LibraryTab.AUDIO -> allAudio.map { item ->
                LibraryRow(
                    uri = item.playTarget,
                    title = item.title,
                    subtitle = listOfNotNull(
                        item.folderName.takeIf { it.isNotBlank() },
                        item.durationText.takeIf { it != "--:--" },
                        item.sizeText.takeIf { it.isNotBlank() }
                    ).joinToString("  •  "),
                    resumeBadge = null,
                    isAudio = true,
                    durationMs = item.durationMs
                )
            }
            LibraryTab.RECENT -> app.state.recentItems.map { rec ->
                val resumeSec = if (app.state.rememberPosition) app.state.resumePositions[rec.uri] else null
                LibraryRow(
                    uri = rec.uri,
                    title = rec.title,
                    subtitle = if (rec.uri.startsWith("http", true)) "Network Stream" else "Recently Played",
                    resumeBadge = resumeSec?.takeIf { it > 2.0 }?.let { "Resume ${formatTime(it)}" },
                    isAudio = isAudioOnlyName(rec.title),
                    durationMs = 0L
                )
            }
        }

        adapter.submit(rows)
        val empty = rows.isEmpty()
        binding.emptyLibraryView.visibility = if (empty) View.VISIBLE else View.GONE
        binding.libraryRecycler.visibility = if (empty) View.GONE else View.VISIBLE
        binding.emptyLibraryTitle.text = when (currentTab) {
            LibraryTab.VIDEOS -> "No videos found"
            LibraryTab.AUDIO -> "No music files found"
            LibraryTab.RECENT -> "No recent playback yet"
        }
    }

    private fun openLibraryItem(row: LibraryRow) {
        val playlist = when (currentTab) {
            LibraryTab.VIDEOS -> allVideos.map { PlaylistItem(it.playTarget, it.title, it.durationMs) }
            LibraryTab.AUDIO -> allAudio.map { PlaylistItem(it.playTarget, it.title, it.durationMs) }
            LibraryTab.RECENT -> listOf(PlaylistItem(row.uri, row.title, row.durationMs))
        }
        val idx = playlist.indexOfFirst { it.uri == row.uri }.coerceAtLeast(0)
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

    private fun requiredMediaPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    private fun hasMediaPermission(): Boolean {
        return requiredMediaPermissions().any {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun refreshPermissionBanner() {
        binding.permissionBanner.visibility = if (hasMediaPermission()) View.GONE else View.VISIBLE
    }

    private fun requestMediaPermissions() {
        permLauncher.launch(requiredMediaPermissions())
    }

    private fun scanDeviceLibrary() {
        lifecycleScope.launch {
            val (vids, auds) = withContext(Dispatchers.IO) {
                MediaLibraryService.scanVideos(this@MainActivity) to MediaLibraryService.scanAudio(this@MainActivity)
            }
            allVideos = vids
            allAudio = auds
            binding.tabVideos.text = "Videos (${vids.size})"
            binding.tabAudio.text = "Music (${auds.size})"
            renderCurrentTab()
        }
    }

    private fun checkForUpdateSilently() {
        lifecycleScope.launch {
            delay(2500L)
            val res = AutoUpdaterService.checkForUpdate()
            if (res.updateAvailable) {
                binding.updateDot.visibility = View.VISIBLE
                binding.updateBtnText.text = "Update ${res.tagName}"
                binding.updateBtn.setBackgroundResource(R.drawable.bg_pill_green)
                binding.updateBtnText.setTextColor(getColor(R.color.accent_green))
            }
        }
    }

    private data class LibraryRow(
        val uri: String,
        val title: String,
        val subtitle: String,
        val resumeBadge: String?,
        val isAudio: Boolean,
        val durationMs: Long
    )

    private class LibraryAdapter(private val onClick: (LibraryRow) -> Unit) :
        RecyclerView.Adapter<LibraryAdapter.VH>() {

        private var items: List<LibraryRow> = emptyList()

        fun submit(newItems: List<LibraryRow>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_library_media, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val row = items[position]
            holder.title.text = row.title
            holder.subtitle.text = row.subtitle
            holder.icon.setImageResource(if (row.isAudio) R.drawable.ic_music else R.drawable.ic_movie)
            if (!row.resumeBadge.isNullOrBlank()) {
                holder.badge.text = row.resumeBadge
                holder.badge.visibility = View.VISIBLE
            } else {
                holder.badge.visibility = View.GONE
            }
            holder.itemView.setOnClickListener { onClick(row) }
        }

        override fun getItemCount(): Int = items.size

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val icon: ImageView = v.findViewById(R.id.itemIcon)
            val title: TextView = v.findViewById(R.id.itemTitle)
            val subtitle: TextView = v.findViewById(R.id.itemSubtitle)
            val badge: TextView = v.findViewById(R.id.itemBadge)
        }
    }
}
