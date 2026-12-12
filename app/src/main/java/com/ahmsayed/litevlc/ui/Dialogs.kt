package com.ahmsayed.litevlc.ui

import android.app.AlertDialog
import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.ahmsayed.litevlc.LiteVlcApp
import com.ahmsayed.litevlc.R
import com.ahmsayed.litevlc.models.LibraryItem
import com.ahmsayed.litevlc.models.MediaProbeInfo
import com.ahmsayed.litevlc.models.PlaylistItem
import com.ahmsayed.litevlc.models.SavedPlaylist
import com.ahmsayed.litevlc.models.formatTime
import com.google.android.material.switchmaterial.SwitchMaterial
import com.ahmsayed.litevlc.services.AutoUpdaterService
import com.ahmsayed.litevlc.services.ParsedMediaQuery
import com.ahmsayed.litevlc.services.SubtitleAutoSyncService
import com.ahmsayed.litevlc.services.SubtitleCandidate
import com.ahmsayed.litevlc.services.SubtitleSearchService
import com.ahmsayed.litevlc.services.UpdateCheckResult
import com.ahmsayed.litevlc.services.VideoTrimService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

object OpenStreamDialog {
    fun show(context: Context, onOpen: (String) -> Unit) {
        val input = EditText(context).apply {
            hint = "https://... or rtsp://..."
            setTextColor(context.getColor(R.color.text_primary))
            setHintTextColor(context.getColor(R.color.text_muted))
            setPadding(40, 32, 40, 24)
            isSingleLine = true
        }
        AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Open Network Stream")
            .setView(input)
            .setPositiveButton("Play") { _, _ ->
                val url = input.text.toString().trim()
                if (url.isNotEmpty()) onOpen(url)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}

object UpdateDialog {
    fun show(context: Context, scope: CoroutineScope) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_update, null)
        val headline = view.findViewById<TextView>(R.id.updateHeadline)
        val versionLine = view.findViewById<TextView>(R.id.updateVersionLine)
        val banner = view.findViewById<TextView>(R.id.updateStatusBanner)
        val notes = view.findViewById<TextView>(R.id.updateNotesText)
        val progress = view.findViewById<ProgressBar>(R.id.updateProgress)
        val progressText = view.findViewById<TextView>(R.id.updateProgressText)
        val actionBtn = view.findViewById<TextView>(R.id.updateActionBtn)
        val recheckBtn = view.findViewById<TextView>(R.id.updateRecheckBtn)

        var activeJob: Job? = null
        var latestResult: UpdateCheckResult? = null

        val dlg = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setView(view)
            .setNegativeButton("Close") { _, _ -> activeJob?.cancel() }
            .create()
        dlg.setOnDismissListener { activeJob?.cancel() }
        dlg.show()

        fun runCheck() {
            activeJob?.cancel()
            val currentVer = AutoUpdaterService.getCurrentVersion()
            headline.text = "Checking GitHub Releases..."
            versionLine.text = "Installed: v$currentVer"
            banner.text = "Searching github.com/ahm-sayed/LiteVLC-Android..."
            banner.setTextColor(context.getColor(R.color.accent_cyan))
            notes.text = ""
            actionBtn.visibility = View.GONE
            recheckBtn.visibility = View.GONE
            progress.visibility = View.GONE
            progressText.visibility = View.GONE

            activeJob = scope.launch {
                val res = AutoUpdaterService.checkForUpdate()
                latestResult = res
                versionLine.text = "Installed: v${res.currentVersion}   •   Latest: v${res.latestVersion}"
                when {
                    !res.errorMessage.isNullOrBlank() -> {
                        headline.text = "Update Check Failed"
                        banner.text = res.errorMessage
                        banner.setTextColor(context.getColor(R.color.accent_red))
                        recheckBtn.visibility = View.VISIBLE
                    }
                    res.updateAvailable -> {
                        headline.text = "Update Available: ${res.tagName}"
                        val mb = if (res.apkSizeBytes > 0) " (${AutoUpdaterService.formatMb(res.apkSizeBytes)})" else ""
                        banner.text = "New version ready$mb — tap below to download & install directly on your phone."
                        banner.setTextColor(context.getColor(R.color.accent_green))
                        notes.text = res.releaseNotes.ifBlank { "Performance & feature improvements." }
                        actionBtn.text = "Download & Install ${res.tagName}"
                        actionBtn.isEnabled = true
                        actionBtn.alpha = 1f
                        actionBtn.visibility = View.VISIBLE
                    }
                    else -> {
                        headline.text = "You are up to date!"
                        banner.text = "LiteVLC Android v${res.currentVersion} is the latest release on GitHub."
                        banner.setTextColor(context.getColor(R.color.accent_cyan))
                        notes.text = res.releaseNotes
                        recheckBtn.visibility = View.VISIBLE
                    }
                }
            }
        }

        recheckBtn.setOnClickListener { runCheck() }

        actionBtn.setOnClickListener {
            val res = latestResult ?: return@setOnClickListener
            actionBtn.isEnabled = false
            actionBtn.alpha = 0.6f
            recheckBtn.visibility = View.GONE
            progress.visibility = View.VISIBLE
            progressText.visibility = View.VISIBLE
            progress.progress = 0
            progressText.text = "Connecting to GitHub (${res.apkFileName})..."

            activeJob = scope.launch {
                try {
                    val apk = AutoUpdaterService.downloadApk(context, res) { dl, tot ->
                        scope.launch(Dispatchers.Main) {
                            if (tot > 0L) {
                                val pct = ((dl * 100L) / tot).toInt().coerceIn(0, 100)
                                progress.progress = pct
                                progressText.text = "${AutoUpdaterService.formatMb(dl)} / ${AutoUpdaterService.formatMb(tot)} ($pct%)"
                            } else {
                                progressText.text = "Downloaded ${AutoUpdaterService.formatMb(dl)}..."
                            }
                        }
                    }
                    progress.progress = 100
                    val launchedNow = AutoUpdaterService.installOrRequestPermission(context, apk)
                    if (launchedNow) {
                        progressText.text = "Launching Android installer..."
                        dlg.dismiss()
                    } else {
                        android.widget.Toast.makeText(
                            context,
                            "Enable 'Allow from this source' then press Back to install automatically!",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                        dlg.dismiss()
                    }
                } catch (ex: Throwable) {
                    actionBtn.isEnabled = true
                    actionBtn.alpha = 1f
                    progressText.text = "Download failed: ${ex.message}"
                    recheckBtn.visibility = View.VISIBLE
                }
            }
        }

        runCheck()
    }
}

object TrimVideoDialog {
    fun show(
        context: Context,
        scope: CoroutineScope,
        inputUriOrPath: String,
        mediaTitle: String,
        durationSec: Double,
        getCurrentPos: () -> Double,
        onSaved: (VideoTrimService.TrimResult) -> Unit
    ) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_trim, null)
        val startInput = view.findViewById<EditText>(R.id.trimStartInput)
        val endInput = view.findViewById<EditText>(R.id.trimEndInput)
        val curStartBtn = view.findViewById<TextView>(R.id.trimUseCurrentStartBtn)
        val curEndBtn = view.findViewById<TextView>(R.id.trimUseCurrentEndBtn)
        val progress = view.findViewById<ProgressBar>(R.id.trimProgress)
        val status = view.findViewById<TextView>(R.id.trimStatusText)
        val saveBtn = view.findViewById<TextView>(R.id.trimSaveBtn)

        val curPos = getCurrentPos().coerceAtLeast(0.0)
        val defaultEnd = if (durationSec > 5.0) (curPos + 30.0).coerceAtMost(durationSec) else curPos + 30.0
        startInput.setText(formatTime(curPos))
        endInput.setText(formatTime(defaultEnd))
        status.text = if (durationSec > 0) "Video length: ${formatTime(durationSec)}" else ""

        curStartBtn.setOnClickListener { startInput.setText(formatTime(getCurrentPos())) }
        curEndBtn.setOnClickListener { endInput.setText(formatTime(getCurrentPos())) }

        var job: Job? = null
        val dlg = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setView(view)
            .setNegativeButton("Close") { _, _ -> job?.cancel() }
            .create()
        dlg.setOnDismissListener { job?.cancel() }
        dlg.show()

        saveBtn.setOnClickListener {
            val s = parseTimeInput(startInput.text.toString())
            val e = parseTimeInput(endInput.text.toString())
            if (s == null || e == null || e <= s + 0.1) {
                status.text = "Enter valid Start < End times (e.g. 01:20 and 02:05)."
                status.setTextColor(context.getColor(R.color.accent_amber))
                return@setOnClickListener
            }

            saveBtn.isEnabled = false
            saveBtn.alpha = 0.6f
            progress.visibility = View.VISIBLE
            progress.progress = 0
            status.setTextColor(context.getColor(R.color.accent_cyan))
            status.text = "Cutting clip losslessly..."

            job = scope.launch {
                try {
                    val res = VideoTrimService.trimClip(context, inputUriOrPath, mediaTitle, s, e) { pct ->
                        scope.launch(Dispatchers.Main) { progress.progress = (pct * 100).toInt().coerceIn(0, 100) }
                    }
                    onSaved(res)
                    dlg.dismiss()
                } catch (ex: Throwable) {
                    saveBtn.isEnabled = true
                    saveBtn.alpha = 1f
                    status.setTextColor(context.getColor(R.color.accent_red))
                    status.text = "Trim failed: ${ex.message}"
                }
            }
        }
    }

    internal fun parseTimeInput(raw: String): Double? {
        val parts = raw.trim().split(':').mapNotNull { it.trim().toDoubleOrNull() }
        return when (parts.size) {
            1 -> parts[0]
            2 -> parts[0] * 60.0 + parts[1]
            3 -> parts[0] * 3600.0 + parts[1] * 60.0 + parts[2]
            else -> null
        }
    }
}

object SubtitleSearchDialog {
    private val LANGS = listOf(
        "Arabic (العربية)" to "ara",
        "English" to "eng",
        "Arabic + English" to "ara,eng",
        "French" to "fre",
        "Spanish" to "spa",
        "German" to "ger",
        "Turkish" to "tur",
        "All Languages" to "all"
    )

    fun show(
        context: Context,
        scope: CoroutineScope,
        currentVideoUriOrPath: String?,
        directVideoPath: String?,
        fallbackTitle: String?,
        probe: MediaProbeInfo?,
        preferredLang: String,
        onPickLocalSubtitle: () -> Unit,
        onSubtitleApplied: (savedFile: File, syncSummary: String, selectedLang: String) -> Unit
    ) {
        val parsed = SubtitleSearchService.parseMediaFile(context, directVideoPath ?: currentVideoUriOrPath, fallbackTitle, probe)
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_subtitle_search, null)
        val probeLine = view.findViewById<TextView>(R.id.subProbeLine)
        val queryInput = view.findViewById<EditText>(R.id.subQueryInput)
        val seasonInput = view.findViewById<EditText>(R.id.subSeasonInput)
        val episodeInput = view.findViewById<EditText>(R.id.subEpisodeInput)
        val langSpinner = view.findViewById<Spinner>(R.id.subLangSpinner)
        val autoFindBtn = view.findViewById<TextView>(R.id.autoFindSyncBtn)
        val browseBtn = view.findViewById<TextView>(R.id.browseAllSubsBtn)
        val pickLocalBtn = view.findViewById<TextView>(R.id.pickLocalSubBtn)
        val statusText = view.findViewById<TextView>(R.id.subStatusText)
        val resultsRecycler = view.findViewById<RecyclerView>(R.id.subResultsRecycler)

        if (probe != null && probe.hasAnySignal) {
            val summary = probe.buildSummaryLine()
            if (summary.isNotBlank()) {
                probeLine.text = summary + (parsed.movieHash?.let { "  •  Hash OK" } ?: "")
                probeLine.visibility = View.VISIBLE
            }
        }

        queryInput.setText(parsed.title)
        parsed.season?.let { seasonInput.setText(it.toString()) }
        parsed.episode?.let { episodeInput.setText(it.toString()) }

        val spinAdapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, LANGS.map { it.first })
        langSpinner.adapter = spinAdapter
        val selIdx = LANGS.indexOfFirst { it.second.equals(preferredLang, true) }.coerceAtLeast(0)
        langSpinner.setSelection(selIdx)

        var activeJob: Job? = null
        var busy = false

        lateinit var dlg: AlertDialog
        val candAdapter = CandidateAdapter { cand ->
            if (busy) return@CandidateAdapter
            busy = true
            statusText.text = "Downloading & syncing ${cand.displayTitle}..."
            activeJob = scope.launch {
                try {
                    val (rawText, ext) = SubtitleSearchService.downloadSubtitleText(cand)
                    var finalText = rawText
                    var note = cand.matchBadge
                    val localSource = directVideoPath ?: currentVideoUriOrPath
                    if (ext.equals("srt", true) && !localSource.isNullOrBlank() && !localSource.startsWith("http", true)) {
                        try {
                            val fp = SubtitleAutoSyncService.getOrExtractVoiceFingerprint(
                                context, localSource, probe?.durationSeconds ?: 0.0
                            )
                            val sync = withContext(Dispatchers.Default) {
                                SubtitleAutoSyncService.analyzeSubtitleText(rawText, fp, ".srt")
                            }
                            if (sync.wasModified) {
                                finalText = SubtitleAutoSyncService.transformSrtTimestamps(rawText, sync.speedScale, sync.offsetSeconds)
                            }
                            note = sync.summary
                        } catch (_: Throwable) {
                        }
                    }
                    val saved = withContext(Dispatchers.IO) {
                        SubtitleSearchService.saveSubtitleText(context, finalText, ext, cand, directVideoPath)
                    }
                    val chosenLang = LANGS[langSpinner.selectedItemPosition].second
                    onSubtitleApplied(saved, note, chosenLang)
                    dlg.dismiss()
                } catch (ex: Throwable) {
                    busy = false
                    statusText.text = "Download failed: ${ex.message}"
                }
            }
        }
        resultsRecycler.layoutManager = LinearLayoutManager(context)
        resultsRecycler.adapter = candAdapter

        dlg = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setView(view)
            .setNegativeButton("Close") { _, _ -> activeJob?.cancel() }
            .create()
        dlg.setOnDismissListener { activeJob?.cancel() }
        dlg.show()

        fun buildScoringCtx(title: String): ParsedMediaQuery {
            val changed = title.isNotBlank() && parsed.title.isNotBlank() && !title.equals(parsed.title, true)
            return if (changed) {
                ParsedMediaQuery(probe = parsed.probe).apply { releaseTokens.addAll(parsed.releaseTokens) }
            } else parsed
        }

        pickLocalBtn.setOnClickListener {
            dlg.dismiss()
            onPickLocalSubtitle()
        }

        browseBtn.setOnClickListener {
            if (busy) return@setOnClickListener
            busy = true
            resultsRecycler.visibility = View.VISIBLE
            statusText.text = "Searching OpenSubtitles & IMDB..."
            activeJob = scope.launch {
                try {
                    val title = queryInput.text.toString().trim()
                    val s = seasonInput.text.toString().toIntOrNull()?.takeIf { it > 0 }
                    val e = episodeInput.text.toString().toIntOrNull()?.takeIf { it > 0 }
                    val lang = LANGS[langSpinner.selectedItemPosition].second
                    val resp = SubtitleSearchService.search(title, s, e, parsed.year, lang, buildScoringCtx(title))
                    candAdapter.submit(resp.results)
                    val prefix = resp.resolvedImdbInfo?.let { "$it • " } ?: ""
                    statusText.text = if (resp.results.isNotEmpty()) "$prefix${resp.results.size} subtitles found (tap one to apply)" else "No subtitles found."
                } catch (ex: Throwable) {
                    statusText.text = "Search error: ${ex.message}"
                } finally {
                    busy = false
                }
            }
        }

        // 1-Click Auto-Find & Audio-Speech Sync Hero Flow!
        autoFindBtn.setOnClickListener {
            if (busy) return@setOnClickListener
            busy = true
            autoFindBtn.alpha = 0.6f
            statusText.text = "Step 1/3: Searching best matching subtitles..."

            activeJob = scope.launch {
                try {
                    val title = queryInput.text.toString().trim()
                    val s = seasonInput.text.toString().toIntOrNull()?.takeIf { it > 0 }
                    val e = episodeInput.text.toString().toIntOrNull()?.takeIf { it > 0 }
                    val lang = LANGS[langSpinner.selectedItemPosition].second
                    val resp = SubtitleSearchService.search(title, s, e, parsed.year, lang, buildScoringCtx(title))

                    if (resp.results.isEmpty()) {
                        statusText.text = "No subtitles found. Try shortening the title or changing language."
                        busy = false
                        autoFindBtn.alpha = 1f
                        return@launch
                    }

                    val localSource = directVideoPath ?: currentVideoUriOrPath
                    val isLocal = !localSource.isNullOrBlank() && !localSource.startsWith("http", true) && !localSource.startsWith("rtsp", true)

                    val top = resp.results.sortedWith(
                        compareByDescending<SubtitleCandidate> { it.isExactHash }
                            .thenBy { it.fpsMismatched }
                            .thenByDescending { it.format.equals("srt", true) }
                            .thenByDescending { it.score }
                    ).take(if (isLocal) 3 else 1)

                    if (!isLocal) {
                        val best = top.first()
                        statusText.text = "Downloading ${best.displayTitle}..."
                        val (text, ext) = SubtitleSearchService.downloadSubtitleText(best)
                        val saved = withContext(Dispatchers.IO) {
                            SubtitleSearchService.saveSubtitleText(context, text, ext, best, null)
                        }
                        onSubtitleApplied(saved, best.matchBadge, lang)
                        dlg.dismiss()
                        return@launch
                    }

                    statusText.text = "Step 2/3: Analyzing video speech & testing top ${top.size} matches..."
                    val fpJob = async(Dispatchers.IO) {
                        runCatching {
                            SubtitleAutoSyncService.getOrExtractVoiceFingerprint(context, localSource, probe?.durationSeconds ?: 0.0)
                        }.getOrNull()
                    }
                    val dlJobs = top.map { cand ->
                        async(Dispatchers.IO) {
                            runCatching {
                                val (txt, ext) = SubtitleSearchService.downloadSubtitleText(cand)
                                Triple(cand, txt, ext)
                            }.getOrNull()
                        }
                    }

                    val fp = fpJob.await()
                    val downloaded = dlJobs.awaitAll().filterNotNull().filter { it.second.isNotBlank() }
                    if (downloaded.isEmpty()) {
                        statusText.text = "Could not download subtitle candidates. Try 'Browse All Results'."
                        busy = false
                        autoFindBtn.alpha = 1f
                        return@launch
                    }

                    statusText.text = "Step 3/3: Aligning timing to speech..."
                    val winner = if (fp != null) {
                        withContext(Dispatchers.Default) {
                            downloaded.map { (cand, txt, ext) ->
                                val sync = if (ext.equals("srt", true)) {
                                    SubtitleAutoSyncService.analyzeSubtitleText(txt, fp, ".srt")
                                } else {
                                    com.ahmsayed.litevlc.services.SubtitleSyncResult(false, summary = "Non-SRT (direct)")
                                }
                                val rank = sync.confidenceZ + (if (cand.isExactHash) 10.0 else 0.0)
                                Pair(Triple(cand, txt, ext), Pair(sync, rank))
                            }.maxBy { it.second.second }
                        }
                    } else {
                        val first = downloaded.first()
                        Pair(first, Pair(com.ahmsayed.litevlc.services.SubtitleSyncResult(false, summary = first.first.matchBadge), 0.0))
                    }

                    val (cand, rawText, ext) = winner.first
                    val sync = winner.second.first
                    var finalText = rawText
                    if (sync.wasModified && (!cand.isExactHash || abs(sync.offsetSeconds) >= 0.6)) {
                        finalText = SubtitleAutoSyncService.transformSrtTimestamps(rawText, sync.speedScale, sync.offsetSeconds)
                    }
                    val saved = withContext(Dispatchers.IO) {
                        SubtitleSearchService.saveSubtitleText(context, finalText, ext, cand, directVideoPath)
                    }
                    val note = if (cand.isExactHash && !sync.wasModified) "Exact Hash Sync ✓" else sync.summary
                    onSubtitleApplied(saved, note, lang)
                    dlg.dismiss()
                } catch (ex: Throwable) {
                    statusText.text = "Auto-sync error: ${ex.message}"
                    busy = false
                    autoFindBtn.alpha = 1f
                }
            }
        }
    }

    private class CandidateAdapter(private val onPick: (SubtitleCandidate) -> Unit) :
        RecyclerView.Adapter<CandidateAdapter.VH>() {
        private var list: List<SubtitleCandidate> = emptyList()
        fun submit(items: List<SubtitleCandidate>) {
            list = items
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_subtitle_candidate, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val c = list[position]
            holder.title.text = c.displayTitle
            holder.meta.text = c.metaLine
            holder.badge.text = c.matchBadge
            holder.itemView.setOnClickListener { onPick(c) }
        }

        override fun getItemCount(): Int = list.size

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val title: TextView = v.findViewById(R.id.candTitle)
            val meta: TextView = v.findViewById(R.id.candMeta)
            val badge: TextView = v.findViewById(R.id.candBadge)
        }
    }
}

object SavedPlaylistEditorDialog {
    fun show(
        context: Context,
        existing: SavedPlaylist?,
        allVideos: List<LibraryItem>,
        allAudio: List<LibraryItem>,
        preselectedItem: LibraryItem? = null,
        onSaved: (SavedPlaylist) -> Unit
    ) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_playlist_editor, null)
        val heading = view.findViewById<TextView>(R.id.plEditorHeading)
        val nameInput = view.findViewById<EditText>(R.id.plNameInput)
        val shuffleSwitch = view.findViewById<SwitchMaterial>(R.id.plAutoShuffleSwitch)
        val tabVideos = view.findViewById<TextView>(R.id.pickerTabVideos)
        val tabMusic = view.findViewById<TextView>(R.id.pickerTabMusic)
        val selectAllBtn = view.findViewById<TextView>(R.id.pickerSelectAllBtn)
        val searchInput = view.findViewById<EditText>(R.id.pickerSearchInput)
        val recycler = view.findViewById<RecyclerView>(R.id.pickerRecycler)
        val countText = view.findViewById<TextView>(R.id.pickerSelectedCount)
        val saveBtn = view.findViewById<TextView>(R.id.plSaveBtn)

        heading.text = if (existing == null) "Create Playlist" else "Edit Playlist"
        nameInput.setText(existing?.name.orEmpty())
        shuffleSwitch.isChecked = existing?.defaultShuffle ?: false

        // Map of target URI -> PlaylistItem preserving insertion order
        val selectedMap = LinkedHashMap<String, PlaylistItem>()
        if (existing != null) {
            for (item in existing.items) {
                selectedMap[item.uri] = PlaylistItem(item.uri, item.title, item.durationMs)
            }
        }
        if (preselectedItem != null) {
            selectedMap[preselectedItem.playTarget] = PlaylistItem(
                preselectedItem.playTarget,
                preselectedItem.title,
                preselectedItem.durationMs
            )
        }

        var showingMusic = preselectedItem?.isAudio ?: (allVideos.isEmpty() && allAudio.isNotEmpty())
        var query = ""

        fun updateCount() {
            val n = selectedMap.size
            countText.text = "$n item${if (n == 1) "" else "s"} selected"
        }

        val pickerAdapter = PickerAdapter(selectedMap) { updateCount() }
        recycler.layoutManager = LinearLayoutManager(context)
        recycler.adapter = pickerAdapter

        fun renderPicker() {
            tabVideos.text = "Videos (${allVideos.size})"
            tabMusic.text = "Music (${allAudio.size})"
            tabVideos.setBackgroundResource(if (!showingMusic) R.drawable.bg_pill_orange else R.drawable.bg_pill)
            tabVideos.setTextColor(context.getColor(if (!showingMusic) R.color.accent_orange_light else R.color.text_secondary))
            tabMusic.setBackgroundResource(if (showingMusic) R.drawable.bg_pill_orange else R.drawable.bg_pill)
            tabMusic.setTextColor(context.getColor(if (showingMusic) R.color.accent_orange_light else R.color.text_secondary))

            val base = if (showingMusic) allAudio else allVideos
            val q = query.lowercase(java.util.Locale.US)
            val filtered = if (q.isEmpty()) base else base.filter {
                it.title.lowercase(java.util.Locale.US).contains(q) ||
                    it.folderName.lowercase(java.util.Locale.US).contains(q)
            }
            pickerAdapter.submit(filtered)
            val allChecked = filtered.isNotEmpty() && filtered.all { selectedMap.containsKey(it.playTarget) }
            selectAllBtn.text = if (allChecked) "Clear Tab" else "Select All"
            updateCount()
        }

        tabVideos.setOnClickListener { showingMusic = false; renderPicker() }
        tabMusic.setOnClickListener { showingMusic = true; renderPicker() }

        selectAllBtn.setOnClickListener {
            val visible = pickerAdapter.currentItems()
            val allChecked = visible.isNotEmpty() && visible.all { selectedMap.containsKey(it.playTarget) }
            if (allChecked) {
                for (it in visible) selectedMap.remove(it.playTarget)
            } else {
                for (it in visible) {
                    selectedMap[it.playTarget] = PlaylistItem(it.playTarget, it.title, it.durationMs)
                }
            }
            renderPicker()
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                query = s?.toString()?.trim().orEmpty()
                renderPicker()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        renderPicker()

        val dlg = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setView(view)
            .setNegativeButton("Cancel", null)
            .create()
        dlg.show()

        saveBtn.setOnClickListener {
            val name = nameInput.text.toString().trim().ifBlank {
                "Playlist ${(LiteVlcApp.instance.state.savedPlaylists.size + 1)}"
            }
            if (selectedMap.isEmpty()) {
                Toast.makeText(context, "Select at least 1 video or song", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val result = if (existing != null) {
                existing.name = name
                existing.defaultShuffle = shuffleSwitch.isChecked
                existing.items.clear()
                existing.items.addAll(selectedMap.values)
                existing
            } else {
                SavedPlaylist(
                    id = java.util.UUID.randomUUID().toString().substring(0, 8),
                    name = name,
                    items = selectedMap.values.toMutableList(),
                    defaultShuffle = shuffleSwitch.isChecked
                )
            }
            onSaved(result)
            dlg.dismiss()
        }
    }

    private class PickerAdapter(
        private val selectedMap: LinkedHashMap<String, PlaylistItem>,
        private val onChanged: () -> Unit
    ) : RecyclerView.Adapter<PickerAdapter.VH>() {

        private var items: List<LibraryItem> = emptyList()

        fun submit(newItems: List<LibraryItem>) {
            items = newItems
            notifyDataSetChanged()
        }

        fun currentItems(): List<LibraryItem> = items

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_media_picker_row, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            val key = item.playTarget
            val checked = selectedMap.containsKey(key)
            holder.checkbox.isChecked = checked
            holder.title.text = item.displayTitle
            holder.meta.text = listOf(item.folderName, item.durationText, item.sizeText)
                .filter { it.isNotBlank() }
                .joinToString("  •  ")
            holder.itemView.setOnClickListener {
                if (selectedMap.containsKey(key)) {
                    selectedMap.remove(key)
                } else {
                    selectedMap[key] = PlaylistItem(key, item.title, item.durationMs)
                }
                notifyItemChanged(position)
                onChanged()
            }
        }

        override fun getItemCount(): Int = items.size

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val checkbox: CheckBox = v.findViewById(R.id.pickerCheckbox)
            val title: TextView = v.findViewById(R.id.pickerItemTitle)
            val meta: TextView = v.findViewById(R.id.pickerItemMeta)
        }
    }
}
