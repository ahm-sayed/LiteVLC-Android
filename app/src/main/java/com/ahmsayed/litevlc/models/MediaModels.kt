package com.ahmsayed.litevlc.models

import java.util.Locale

data class PlaylistItem(
    val uri: String,
    val title: String,
    var durationMs: Long = 0L,
    var isPlaying: Boolean = false
) {
    val isStream: Boolean
        get() = uri.startsWith("http://", ignoreCase = true) ||
            uri.startsWith("https://", ignoreCase = true) ||
            uri.startsWith("rtsp://", ignoreCase = true) ||
            uri.startsWith("rtmp://", ignoreCase = true)

    val durationText: String
        get() = if (durationMs > 0L) formatTime(durationMs / 1000.0) else "--:--"
}

data class MediaTrack(
    val id: Int,
    val type: String, // "video", "audio", "sub"
    val title: String = "",
    val lang: String = "",
    val codec: String = "",
    val selected: Boolean = false,
    val external: Boolean = false,
    val externalFilename: String = "",
    val ffIndex: Int = -1
) {
    val displayName: String
        get() {
            val parts = mutableListOf<String>()
            if (title.isNotBlank()) parts.add(title)
            if (lang.isNotBlank()) parts.add(lang.uppercase(Locale.US))
            if (codec.isNotBlank()) parts.add(codec.uppercase(Locale.US))
            if (external) parts.add("EXT")
            return if (parts.isNotEmpty()) "#$id  ${parts.joinToString(" • ")}" else "Track #$id"
        }
}

data class PlaybackStats(
    val videoCodec: String = "—",
    val audioCodec: String = "—",
    val hwDec: String = "auto",
    val resolution: String = "—",
    val fps: Double = 0.0,
    val cacheSeconds: Double = 0.0,
    val avSyncMs: Double = 0.0,
    val droppedFrames: Long = 0L,
    val lastSeekMs: Double = 0.0,
    val fastSeekEnabled: Boolean = true
)

data class MediaProbeInfo(
    val width: Long = 0L,
    val height: Long = 0L,
    val fps: Double = 0.0,
    val durationSeconds: Double = 0.0,
    val videoCodec: String = "",
    val videoBitrateKbps: Double = 0.0,
    val audioChannels: Long = 0L,
    val embeddedTitle: String = "",
    val embeddedEncoder: String = ""
) {
    val qualityLabel: String
        get() = when {
            width >= 3600 || height >= 2000 -> "2160p"
            width >= 1800 || height >= 1000 -> "1080p"
            width >= 1200 || height >= 680 -> "720p"
            width > 0 || height > 0 -> "480p"
            else -> ""
        }

    val codecToken: String
        get() {
            val c = videoCodec.lowercase(Locale.US)
            return when {
                c.contains("hevc") || c.contains("h265") || c.contains("265") -> "x265"
                c.contains("h264") || c.contains("avc") || c.contains("264") -> "x264"
                c.contains("av1") -> "av1"
                else -> ""
            }
        }

    val inferredSourceHint: String
        get() = when {
            fps in 24.8..25.2 -> "PAL / TV"
            (qualityLabel == "2160p" || qualityLabel == "1080p") && fps in 23.5..24.2 ->
                if (videoBitrateKbps >= 12000 || audioChannels >= 6) "BluRay / WEB-DL" else "WEB-DL / BluRay"
            qualityLabel == "720p" && fps in 23.5..24.2 -> "WEB / BluRay"
            else -> ""
        }

    val hasAnySignal: Boolean
        get() = width > 0 || fps > 0 || durationSeconds > 0 || embeddedTitle.isNotBlank()

    fun buildSummaryLine(): String {
        val parts = mutableListOf<String>()
        if (qualityLabel.isNotEmpty()) parts.add(if (qualityLabel == "2160p") "4K (2160p)" else qualityLabel)
        if (fps > 1.0) parts.add(String.format(Locale.US, "%.3f fps", fps).trimEnd('0').trimEnd('.').let { if (it.endsWith("fps")) it else "$it fps" })
        if (videoCodec.isNotBlank()) parts.add(videoCodec.uppercase(Locale.US))
        if (audioChannels >= 6) parts.add(if (audioChannels >= 8) "7.1" else "5.1")
        if (durationSeconds > 5.0) parts.add(formatTime(durationSeconds))
        if (inferredSourceHint.isNotEmpty()) parts.add(inferredSourceHint)
        return parts.joinToString("  •  ")
    }
}

data class LibraryItem(
    val uri: String,
    val filePath: String?,
    val title: String,
    val folderName: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val isAudio: Boolean,
    val artist: String = "",
    val albumId: Long = 0L,
    val dateModifiedSec: Long = 0L,
    val folderPath: String = ""
) {
    val playTarget: String
        get() = filePath?.takeIf { java.io.File(it).canRead() } ?: uri

    val displayTitle: String
        get() = title.substringBeforeLast('.').ifBlank { title }

    val extensionLabel: String
        get() {
            val ext = title.substringAfterLast('.', "").uppercase(Locale.US)
            return if (ext.length in 2..5 && ext != title.uppercase(Locale.US)) ext else ""
        }

    val durationText: String
        get() = if (durationMs > 0L) formatTime(durationMs / 1000.0) else ""

    val sizeText: String
        get() = when {
            sizeBytes >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", sizeBytes / (1024.0 * 1024.0 * 1024.0))
            sizeBytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", sizeBytes / (1024.0 * 1024.0))
            sizeBytes >= 1024L -> String.format(Locale.US, "%.0f KB", sizeBytes / 1024.0)
            else -> ""
        }
}

data class MediaFolder(
    val name: String,
    val path: String,
    val items: List<LibraryItem>
) {
    val count: Int get() = items.size
    val latestItem: LibraryItem? get() = items.firstOrNull()
    val totalSizeBytes: Long get() = items.sumOf { it.sizeBytes }
    val totalSizeText: String
        get() = when {
            totalSizeBytes >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f GB", totalSizeBytes / (1024.0 * 1024.0 * 1024.0))
            totalSizeBytes >= 1024L * 1024L -> String.format(Locale.US, "%.0f MB", totalSizeBytes / (1024.0 * 1024.0))
            else -> ""
        }
}

data class RecentItem(
    val uri: String,
    val title: String
)

data class SavedSubtitleSync(
    val offsetSeconds: Double = 0.0,
    val speedScale: Double = 1.0,
    val confidenceZ: Double = 0.0
)

enum class LoopMode {
    OFF,
    REPEAT_ALL,
    REPEAT_ONE;

    fun next(): LoopMode = entries[(ordinal + 1) % entries.size]

    val label: String
        get() = when (this) {
            OFF -> "Loop: Off"
            REPEAT_ALL -> "Loop: All"
            REPEAT_ONE -> "Loop: One"
        }
}

enum class AspectMode(
    val label: String,
    val shortLabel: String,
    val overrideValue: String,
    val keepAspect: Boolean,
    val panScan: Double
) {
    FIT("Fit (Original)", "Fit", "-1", true, 0.0),
    FILL("Fill (No Black Bars)", "Fill", "-1", true, 1.0),
    STRETCH("Stretch (Full Screen)", "Stretch", "-1", false, 0.0),
    RATIO_16_9("16:9 Widescreen", "16:9", "16:9", true, 0.0),
    RATIO_4_3("4:3 Classic", "4:3", "4:3", true, 0.0),
    RATIO_21_9("21:9 Cinema", "21:9", "21:9", true, 0.0);

    fun next(): AspectMode = entries[(ordinal + 1) % entries.size]
}

data class SavedPlaylist(
    val id: String,
    var name: String,
    val items: MutableList<PlaylistItem> = mutableListOf(),
    var defaultShuffle: Boolean = false,
    val createdAtMs: Long = System.currentTimeMillis()
) {
    val totalDurationMs: Long get() = items.sumOf { it.durationMs.coerceAtLeast(0L) }
    val totalDurationText: String
        get() = if (totalDurationMs > 0L) formatTime(totalDurationMs / 1000.0) else ""
}

data class AppPersistedState(
    var volume: Double = 100.0,
    var fastSeek: Boolean = true,
    var rememberPosition: Boolean = true,
    var audioBoost: Boolean = true,
    var autoSyncSubtitles: Boolean = true,
    var preferredSubLang: String = "ara",
    val recentItems: MutableList<RecentItem> = mutableListOf(),
    val resumePositions: MutableMap<String, Double> = LinkedHashMap(),
    val subtitleSyncCache: MutableMap<String, SavedSubtitleSync> = LinkedHashMap(),
    val savedPlaylists: MutableList<SavedPlaylist> = mutableListOf(),
    val pinnedNotificationPlaylistIds: MutableSet<String> = LinkedHashSet()
)

fun formatTime(seconds: Double): String {
    if (seconds.isNaN() || seconds.isInfinite() || seconds < 0.0) return "00:00"
    val totalSec = seconds.toLong()
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) {
        String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    } else {
        String.format(Locale.US, "%02d:%02d", m, s)
    }
}

private val AUDIO_EXTS = setOf("mp3", "flac", "wav", "ogg", "opus", "aac", "m4a", "wma", "alac")

fun isAudioOnlyName(nameOrPath: String): Boolean {
    val clean = nameOrPath.substringBefore('?').substringBefore('#')
    val dot = clean.lastIndexOf('.')
    if (dot < 0 || dot >= clean.length - 1) return false
    return clean.substring(dot + 1).lowercase(Locale.US) in AUDIO_EXTS
}
