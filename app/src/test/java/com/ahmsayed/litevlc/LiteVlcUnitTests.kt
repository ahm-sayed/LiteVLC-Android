package com.ahmsayed.litevlc

import com.ahmsayed.litevlc.models.AppPersistedState
import com.ahmsayed.litevlc.models.LibraryItem
import com.ahmsayed.litevlc.models.MediaProbeInfo
import com.ahmsayed.litevlc.models.PlaylistItem
import com.ahmsayed.litevlc.models.SavedPlaylist
import com.ahmsayed.litevlc.services.AutoUpdaterService
import com.ahmsayed.litevlc.services.MediaLibraryService
import com.ahmsayed.litevlc.services.StateStore
import com.ahmsayed.litevlc.services.PlaylistFileService
import com.ahmsayed.litevlc.services.SemVer
import com.ahmsayed.litevlc.services.SubtitleAutoSyncService
import com.ahmsayed.litevlc.services.SubtitleSearchService
import com.ahmsayed.litevlc.services.VoiceFingerprint
import com.ahmsayed.litevlc.ui.TrimVideoDialog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.Charset
import java.util.Locale
import kotlin.math.abs

class LiteVlcUnitTests {

    private fun buildSyntheticVoiceFingerprint(
        intervals: List<Pair<Double, Double>>,
        durationSec: Double = 240.0
    ): VoiceFingerprint {
        val bins = (durationSec * 10.0).toInt()
        val raw = FloatArray(bins)
        var sum = 0.0
        for ((s, e) in intervals) {
            val b0 = (s * 10.0).toInt().coerceIn(0, bins - 1)
            val b1 = (e * 10.0).toInt().coerceIn(b0 + 1, bins)
            for (b in b0 until b1) {
                raw[b] = 1f
            }
        }
        for (v in raw) sum += v
        val mean = (sum / bins).toFloat()
        val centered = FloatArray(bins) { raw[it] - mean }
        return VoiceFingerprint(
            sourceKey = "test-video",
            fileSize = 1024L,
            audioTrackIndex = 1,
            binSeconds = 0.1,
            analyzedDurationSeconds = durationSec,
            speechActivity = centered
        )
    }

    private fun formatSrt(sec: Double): String {
        val msTotal = (sec * 1000.0).toLong().coerceAtLeast(0L)
        val h = msTotal / 3_600_000L
        val m = (msTotal % 3_600_000L) / 60_000L
        val s = (msTotal % 60_000L) / 1000L
        val ms = msTotal % 1000L
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", h, m, s, ms)
    }

    private fun formatAss(sec: Double): String {
        val csTotal = (sec * 100.0).toLong().coerceAtLeast(0L)
        val h = csTotal / 360_000L
        val m = (csTotal % 360_000L) / 6_000L
        val s = (csTotal % 6_000L) / 100L
        val cs = csTotal % 100L
        return String.format(Locale.US, "%d:%02d:%02d.%02d", h, m, s, cs)
    }

    private val speechLines = listOf(
        12.0 to 15.4,
        24.5 to 27.8,
        38.2 to 42.1,
        55.0 to 58.6,
        71.3 to 75.0,
        89.4 to 93.2,
        112.0 to 116.5,
        134.8 to 139.0,
        158.2 to 162.4,
        182.0 to 186.1,
        205.5 to 209.8
    )

    @Test
    fun subtitleAutoSync_recoversPositiveOffsetFromSrt() {
        val fp = buildSyntheticVoiceFingerprint(speechLines)
        // Subtitle appears 7.6s TOO EARLY -> needs +7.6s offset
        val srt = buildString {
            speechLines.forEachIndexed { idx, (s, e) ->
                appendLine(idx + 1)
                appendLine("${formatSrt(s - 7.6)} --> ${formatSrt(e - 7.6)}")
                appendLine("Dialogue line ${idx + 1}")
                appendLine()
            }
        }

        val res = SubtitleAutoSyncService.analyzeSubtitleText(srt, fp, ".srt")
        assertTrue("Expected confident sync, got: ${res.summary}", res.succeeded)
        assertTrue("Expected modification needed", res.wasModified)
        assertTrue("Expected offset ~+7.6s, got ${res.offsetSeconds}", abs(res.offsetSeconds - 7.6) < 0.25)
        assertTrue("Expected scale ~1.0, got ${res.speedScale}", abs(res.speedScale - 1.0) < 0.005)
    }

    @Test
    fun subtitleAutoSync_recoversNegativeOffsetFromAss() {
        val fp = buildSyntheticVoiceFingerprint(speechLines)
        // Subtitle appears 5.2s TOO LATE -> needs -5.2s offset
        val ass = buildString {
            appendLine("[Script Info]")
            appendLine("Title: Test")
            appendLine("[Events]")
            speechLines.forEachIndexed { idx, (s, e) ->
                appendLine("Dialogue: 0,${formatAss(s + 5.2)},${formatAss(e + 5.2)},Default,,0,0,0,,Line ${idx + 1}")
            }
        }

        val res = SubtitleAutoSyncService.analyzeSubtitleText(ass, fp, ".ass")
        assertTrue("Expected confident ASS sync, got: ${res.summary}", res.succeeded)
        assertTrue("Expected modification needed", res.wasModified)
        assertTrue("Expected offset ~-5.2s, got ${res.offsetSeconds}", abs(res.offsetSeconds - (-5.2)) < 0.25)
    }

    @Test
    fun subtitleAutoSync_detectsAlreadySyncedVttShortTimestamps() {
        val fp = buildSyntheticVoiceFingerprint(speechLines)
        val vtt = buildString {
            appendLine("WEBVTT")
            appendLine()
            speechLines.forEachIndexed { idx, (s, e) ->
                val sMin = (s / 60).toInt()
                val sSec = s - sMin * 60
                val eMin = (e / 60).toInt()
                val eSec = e - eMin * 60
                appendLine(String.format(Locale.US, "%02d:%06.3f --> %02d:%06.3f", sMin, sSec, eMin, eSec))
                appendLine("Cue ${idx + 1}")
                appendLine()
            }
        }

        val res = SubtitleAutoSyncService.analyzeSubtitleText(vtt, fp, ".vtt")
        assertTrue("Expected confident VTT sync, got: ${res.summary}", res.succeeded)
        assertFalse("Already synced VTT should not be modified", res.wasModified)
        assertEquals(0.0, res.offsetSeconds, 0.01)
    }

    @Test
    fun subtitleAutoSync_decodesArabicWindows1256AndPreservesUtf8() {
        val arabicText = "مرحبا بك في مشغل الفيديو السريع"
        val cp1256Bytes = arabicText.toByteArray(Charset.forName("windows-1256"))
        val decodedCp1256 = SubtitleAutoSyncService.decodeSubtitleBytesSmart(cp1256Bytes)
        assertEquals(arabicText, decodedCp1256)

        val utf8Bytes = arabicText.toByteArray(Charsets.UTF_8)
        val decodedUtf8 = SubtitleAutoSyncService.decodeSubtitleBytesSmart(utf8Bytes, langHint = "ara")
        assertEquals(arabicText, decodedUtf8)
    }

    @Test
    fun subtitleAutoSync_transformsSrtTimestampsAccurately() {
        val srt = "1\n00:00:10,000 --> 00:00:12,500\nمرحبا\n"
        val shifted = SubtitleAutoSyncService.transformSrtTimestamps(srt, 1.0, 3.25)
        assertTrue(shifted.contains("00:00:13,250 --> 00:00:15,750"))
        assertTrue(shifted.contains("مرحبا"))
    }

    @Test
    fun playlistFileService_xspfAndM3u8Roundtrip() {
        val items = listOf(
            PlaylistItem("/storage/emulated/0/Movies/فيلم رائع.mkv", "فيلم رائع", 5400_000L),
            PlaylistItem("https://example.com/live/stream.m3u8", "Live Channel", 0L)
        )

        val xspf = PlaylistFileService.serialize(items, asXspf = true)
        val parsedXspf = PlaylistFileService.parseText(xspf, "favorites.xspf")
        assertEquals(2, parsedXspf.size)
        assertEquals("/storage/emulated/0/Movies/فيلم رائع.mkv", parsedXspf[0].uri)
        assertEquals("فيلم رائع", parsedXspf[0].title)
        assertEquals(5400_000L, parsedXspf[0].durationMs)
        assertEquals("https://example.com/live/stream.m3u8", parsedXspf[1].uri)

        val m3u = PlaylistFileService.serialize(items, asXspf = false)
        val parsedM3u = PlaylistFileService.parseText(m3u, "favorites.m3u8")
        assertEquals(2, parsedM3u.size)
        assertEquals(items[0].uri, parsedM3u[0].uri)
        assertEquals(items[0].title, parsedM3u[0].title)
        assertEquals(items[1].uri, parsedM3u[1].uri)

        assertTrue(PlaylistFileService.isPlaylistFileName("my_list.xspf"))
        assertTrue(PlaylistFileService.isPlaylistFileName("iptv.M3U8"))
        assertFalse(PlaylistFileService.isPlaylistFileName("movie.mkv"))
    }

    @Test
    fun subtitleSearchService_parsesMovieSeriesAndProbeFallback() {
        val movie = SubtitleSearchService.parseMediaFile(
            context = null,
            mediaUriOrPath = "/sdcard/Movies/Inception.2010.1080p.BluRay.x264-YTS.mkv"
        )
        assertEquals("Inception", movie.title)
        assertEquals(2010, movie.year)
        assertFalse(movie.isSeries)
        assertTrue(movie.releaseTokens.contains("1080p"))
        assertTrue(movie.releaseTokens.contains("bluray"))
        assertTrue(movie.releaseTokens.contains("yts"))

        val series = SubtitleSearchService.parseMediaFile(
            context = null,
            mediaUriOrPath = "/sdcard/Movies/Friends.S03E24.720p.WEB-DL.mkv"
        )
        assertEquals("Friends", series.title)
        assertEquals(3, series.season)
        assertEquals(24, series.episode)
        assertTrue(series.isSeries)

        val probe = MediaProbeInfo(
            durationSeconds = 8160.0,
            fps = 23.976,
            width = 1920L,
            height = 1080L,
            videoCodec = "hevc",
            embeddedTitle = "The.Matrix.1999.Remux"
        )
        val renamed = SubtitleSearchService.parseMediaFile(
            context = null,
            mediaUriOrPath = "/sdcard/Download/video.mkv",
            probe = probe
        )
        assertEquals("The Matrix", renamed.title)
        assertEquals(1999, renamed.year)
        assertTrue(renamed.releaseTokens.contains("1080p"))
        assertTrue(renamed.releaseTokens.contains("x265"))
    }

    @Test
    fun subtitleSearchService_computesValidOpenSubtitlesHash() {
        val tmp = File.createTempFile("os_hash_test", ".bin")
        try {
            tmp.writeBytes(ByteArray(200_000) { (it % 251).toByte() })
            val (hash, size) = SubtitleSearchService.computeOpenSubtitlesHash(null, tmp.absolutePath)
            assertNotNull(hash)
            assertEquals(16, hash!!.length)
            assertEquals(200_000L, size)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun autoUpdater_comparesSemVerAndSelectsCorrectAbi() {
        val v100 = SemVer.parse("v1.0.0")!!
        val v120 = SemVer.parse("v1.2.0")!!
        val v1100 = SemVer.parse("1.10.0")!!
        assertTrue(v100 < v120)
        assertTrue(v120 < v1100)

        val assets = listOf(
            Triple("LiteVLC-Android-v1.1.0-arm64-v8a.apk", "https://example.com/arm64.apk", 22_000_000L),
            Triple("LiteVLC-Android-v1.1.0-armeabi-v7a.apk", "https://example.com/armv7.apk", 20_000_000L),
            Triple("LiteVLC-Android-v1.1.0-universal.apk", "https://example.com/uni.apk", 48_000_000L)
        )

        val arm64Pick = AutoUpdaterService.selectBestApkAsset(assets, arrayOf("arm64-v8a", "armeabi-v7a"))
        assertEquals("LiteVLC-Android-v1.1.0-arm64-v8a.apk", arm64Pick?.first)

        val fallbackPick = AutoUpdaterService.selectBestApkAsset(assets, arrayOf("x86_64"))
        assertEquals("LiteVLC-Android-v1.1.0-universal.apk", fallbackPick?.first)
    }

    @Test
    fun trimDialog_parsesTimeFormats() {
        assertEquals(45.0, TrimVideoDialog.parseTimeInput("45")!!, 0.001)
        assertEquals(90.0, TrimVideoDialog.parseTimeInput("01:30")!!, 0.001)
        assertEquals(3723.5, TrimVideoDialog.parseTimeInput("1:02:03.5")!!, 0.001)
        assertNull(TrimVideoDialog.parseTimeInput("not-a-time"))
    }

    @Test
    fun mediaLibraryService_classifiesAllCommonVideoAndAudioFormats() {
        assertEquals(1, MediaLibraryService.classifyExtension("Movie.2025.1080p.mkv"))
        assertEquals(1, MediaLibraryService.classifyExtension("clip.MP4"))
        assertEquals(1, MediaLibraryService.classifyExtension("capture.avi"))
        assertEquals(1, MediaLibraryService.classifyExtension("stream.ts"))
        assertEquals(2, MediaLibraryService.classifyExtension("song.mp3"))
        assertEquals(2, MediaLibraryService.classifyExtension("voice.opus"))
        assertEquals(2, MediaLibraryService.classifyExtension("lossless.FLAC"))
        assertEquals(2, MediaLibraryService.classifyExtension("track.m4a"))
        assertEquals(0, MediaLibraryService.classifyExtension("subtitle.srt"))
        assertEquals(0, MediaLibraryService.classifyExtension("README"))
    }

    @Test
    fun mediaLibraryService_dedupesMergesMetadataAndGroupsFolders() {
        val map = LinkedHashMap<String, LibraryItem>()
        // MediaStore record (has content:// URI + duration)
        MediaLibraryService.mergeItem(
            map,
            LibraryItem(
                uri = "content://media/external/video/media/42",
                filePath = "/storage/emulated/0/Movies/film.mkv",
                title = "film.mkv",
                folderName = "Movies",
                durationMs = 7200_000L,
                sizeBytes = 1_500_000_000L,
                isAudio = false,
                dateModifiedSec = 1000L,
                folderPath = "/storage/emulated/0/Movies"
            )
        )
        // Filesystem record for same file (duration=0, file:// URI) -> should merge, NOT duplicate!
        MediaLibraryService.mergeItem(
            map,
            LibraryItem(
                uri = "file:///storage/emulated/0/Movies/film.mkv",
                filePath = "/storage/emulated/0/Movies/film.mkv",
                title = "film.mkv",
                folderName = "Movies",
                durationMs = 0L,
                sizeBytes = 1_500_000_000L,
                isAudio = false,
                dateModifiedSec = 1000L,
                folderPath = "/storage/emulated/0/Movies"
            )
        )
        // Second newer file in Download folder
        MediaLibraryService.mergeItem(
            map,
            LibraryItem(
                uri = "file:///storage/emulated/0/Download/episode1.mkv",
                filePath = "/storage/emulated/0/Download/episode1.mkv",
                title = "episode1.mkv",
                folderName = "Download",
                durationMs = 2400_000L,
                sizeBytes = 500_000_000L,
                isAudio = false,
                dateModifiedSec = 2000L,
                folderPath = "/storage/emulated/0/Download"
            )
        )

        assertEquals(2, map.size)
        val merged = map.values.first { it.title == "film.mkv" }
        assertTrue(merged.uri.startsWith("content://"))
        assertEquals(7200_000L, merged.durationMs)

        val folders = MediaLibraryService.groupIntoFolders(map.values.sortedByDescending { it.dateModifiedSec })
        assertEquals(2, folders.size)
        assertEquals("Download", folders[0].name)
        assertEquals("Movies", folders[1].name)
    }

    @Test
    fun stateStore_roundtripsSavedPlaylistsAndPinnedNotifications() {
        val state = AppPersistedState()
        state.savedPlaylists.add(
            SavedPlaylist(
                id = "gym001",
                name = "أغاني الجيم",
                items = mutableListOf(
                    PlaylistItem("/sdcard/Music/track1.mp3", "track1.mp3", 185_000L),
                    PlaylistItem("/sdcard/Movies/clip2.mp4", "clip2.mp4", 420_000L)
                ),
                defaultShuffle = true
            )
        )
        state.pinnedNotificationPlaylistIds.add("gym001")

        val json = StateStore.toJsonString(state)
        val restored = StateStore.fromJsonString(json)

        assertEquals(1, restored.savedPlaylists.size)
        val pl = restored.savedPlaylists[0]
        assertEquals("gym001", pl.id)
        assertEquals("أغاني الجيم", pl.name)
        assertTrue(pl.defaultShuffle)
        assertEquals(2, pl.items.size)
        assertEquals(185_000L, pl.items[0].durationMs)
        assertTrue(restored.pinnedNotificationPlaylistIds.contains("gym001"))
    }
}
