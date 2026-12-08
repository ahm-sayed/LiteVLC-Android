package com.ahmsayed.litevlc.services

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.ahmsayed.litevlc.models.MediaTrack
import `is`.xyz.mpv.MPV
import `is`.xyz.mpv.MPVNode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt

data class VoiceFingerprint(
    val sourceKey: String,
    val fileSize: Long,
    val audioTrackIndex: Int,
    val binSeconds: Double = 0.1,
    val analyzedDurationSeconds: Double,
    val speechActivity: FloatArray
)

data class SubtitleSyncResult(
    val succeeded: Boolean,
    val offsetSeconds: Double = 0.0,
    val speedScale: Double = 1.0,
    val correlation: Double = 0.0,
    val confidenceZ: Double = 0.0,
    val cueCount: Int = 0,
    val wasModified: Boolean = false,
    val summary: String = ""
)

data class SubtitleCue(
    val index: Int,
    val startSec: Double,
    val endSec: Double
)

/**
 * Automatic Audio-Speech Subtitle Synchronizer for Android (100% algorithmic parity with LiteVLC Windows):
 * - Extracts human speech-band (300-1800 Hz) energy via native Android MediaExtractor + MediaCodec + Biquad Bandpass
 *   directly from local paths or SAF content:// URIs (no external binaries, works in parallel with playback!).
 * - Supports external (.srt, .vtt, .ass, .ssa) with Arabic CP1256 auto-detection AND embedded MKV/MP4 tracks via headless MPV.
 * - Cross-correlates cue intervals across [-90s..+90s] and FPS ratios (1.0, 23.976/25, 25/23.976) with parabolic refinement.
 */
object SubtitleAutoSyncService {
    private const val BIN_SECONDS = 0.1 // 10 Hz (100ms bins)
    private const val MAX_ANALYZE_SECONDS = 900.0 // Up to first 15 minutes
    private const val MAX_SEARCH_OFFSET_SECONDS = 90.0

    private val cacheLock = Any()
    private var cachedFingerprint: VoiceFingerprint? = null

    private val SRT_TIME_REGEX = Regex(
        """(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})"""
    )
    private val VTT_SHORT_REGEX = Regex(
        """(?<!\d:)(\d{1,2}):(\d{2})\.(\d{1,3})\s*-->\s*(\d{1,2}):(\d{2})\.(\d{1,3})"""
    )
    private val ASS_DIALOGUE_REGEX = Regex(
        """^Dialogue:\s*\d+\s*,\s*(\d{1,2}):(\d{2}):(\d{2})\.(\d{1,2})\s*,\s*(\d{1,2}):(\d{2}):(\d{2})\.(\d{1,2})\s*,""",
        setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE)
    )

    private val BITMAP_CODECS = setOf(
        "hdmv_pgs_subtitle", "pgssub", "dvd_subtitle", "vobsub", "dvb_subtitle", "dvbsub", "xsub"
    )

    fun buildTrackCacheKey(sourceUriOrPath: String, subTrack: MediaTrack, activeAudioTrackId: Int): String {
        val vidSize = try {
            if (!sourceUriOrPath.startsWith("content://", true)) File(sourceUriOrPath).length() else 0L
        } catch (_: Throwable) { 0L }

        return if (subTrack.external && subTrack.externalFilename.isNotBlank()) {
            val f = File(subTrack.externalFilename)
            val sSize = if (f.exists()) f.length() else 0L
            val sMod = if (f.exists()) f.lastModified() else 0L
            "$sourceUriOrPath|$vidSize|aid:$activeAudioTrackId|ext:${subTrack.externalFilename}|$sSize|$sMod"
        } else {
            "$sourceUriOrPath|$vidSize|aid:$activeAudioTrackId|emb:${subTrack.id}:${subTrack.ffIndex}:${subTrack.codec}"
        }
    }

    suspend fun analyzeActiveTrack(
        context: Context,
        videoUriOrPath: String,
        videoDurationSeconds: Double,
        subTrack: MediaTrack,
        activeAudioTrackId: Int,
        onProgress: ((String) -> Unit)? = null
    ): SubtitleSyncResult = coroutineScope {
        if (subTrack.external && subTrack.externalFilename.isNotBlank() && File(subTrack.externalFilename).exists()) {
            val fp = getOrExtractVoiceFingerprint(context, videoUriOrPath, videoDurationSeconds, activeAudioTrackId, onProgress)
            onProgress?.invoke("Aligning external subtitle to speech...")
            return@coroutineScope withContext(Dispatchers.Default) {
                val text = readSubtitleFileSmart(File(subTrack.externalFilename))
                val ext = subTrack.externalFilename.substringAfterLast('.', "srt")
                val cues = parseAnySubtitleCues(text, ".$ext")
                analyzeSubtitleCues(cues, fp)
            }
        }

        // Embedded subtitle track: extract voice fingerprint AND embedded subtitle cues in parallel!
        val analyzeEnd = if (videoDurationSeconds > 5.0) min(videoDurationSeconds, MAX_ANALYZE_SECONDS) else MAX_ANALYZE_SECONDS
        val fpDeferred = async(Dispatchers.IO) {
            getOrExtractVoiceFingerprint(context, videoUriOrPath, videoDurationSeconds, activeAudioTrackId, onProgress)
        }
        val cuesDeferred = async(Dispatchers.IO) {
            extractEmbeddedSubtitleCues(context, videoUriOrPath, subTrack.id, analyzeEnd)
        }

        val fp = fpDeferred.await()
        val cues = cuesDeferred.await()

        if (cues.size < 4 && subTrack.codec.lowercase(Locale.US) in BITMAP_CODECS) {
            return@coroutineScope SubtitleSyncResult(
                succeeded = false,
                cueCount = cues.size,
                summary = "Image subtitle (PGS/VobSub) cannot be auto-synced"
            )
        }

        onProgress?.invoke("Aligning embedded subtitle to speech...")
        withContext(Dispatchers.Default) {
            analyzeSubtitleCues(cues, fp)
        }
    }

    suspend fun getOrExtractVoiceFingerprint(
        context: Context,
        videoUriOrPath: String,
        videoDurationSeconds: Double,
        audioTrackNumber: Int = 0,
        onProgress: ((String) -> Unit)? = null
    ): VoiceFingerprint = withContext(Dispatchers.IO) {
        val fileSize = getSourceSize(context, videoUriOrPath)
        synchronized(cacheLock) {
            val c = cachedFingerprint
            if (c != null && c.sourceKey == videoUriOrPath && c.fileSize == fileSize && c.audioTrackIndex == audioTrackNumber) {
                return@withContext c
            }
        }

        onProgress?.invoke("Analyzing video speech audio (300–1800 Hz)...")
        val fp = extractVoiceFingerprintMediaCodec(context, videoUriOrPath, fileSize, videoDurationSeconds, audioTrackNumber)
        synchronized(cacheLock) {
            cachedFingerprint = fp
        }
        fp
    }

    private fun getSourceSize(context: Context, uriOrPath: String): Long {
        return try {
            if (uriOrPath.startsWith("content://", true)) {
                context.contentResolver.openAssetFileDescriptor(Uri.parse(uriOrPath), "r")?.use { it.length } ?: 0L
            } else {
                File(uriOrPath).length()
            }
        } catch (_: Throwable) {
            0L
        }
    }

    /**
     * Native hardware-accelerated Android MediaExtractor + MediaCodec PCM voice extractor
     * with real-time 2nd-order Biquad Bandpass (300-1800 Hz) -> 10 Hz speech energy bins.
     */
    private fun extractVoiceFingerprintMediaCodec(
        context: Context,
        uriOrPath: String,
        fileSize: Long,
        videoDurationSeconds: Double,
        audioTrackNumber: Int
    ): VoiceFingerprint {
        val analyzeEndSec = if (videoDurationSeconds > 5.0) min(videoDurationSeconds, MAX_ANALYZE_SECONDS) else MAX_ANALYZE_SECONDS
        val analyzeEndUs = (analyzeEndSec * 1_000_000.0).toLong()

        val extractor = MediaExtractor()
        var pfd: android.os.ParcelFileDescriptor? = null
        var codec: MediaCodec? = null

        try {
            if (uriOrPath.startsWith("content://", true)) {
                pfd = context.contentResolver.openFileDescriptor(Uri.parse(uriOrPath), "r")
                    ?: throw IllegalStateException("Cannot open media URI for audio analysis.")
                extractor.setDataSource(pfd.fileDescriptor)
            } else {
                val clean = if (uriOrPath.startsWith("file://", true)) Uri.parse(uriOrPath).path ?: uriOrPath else uriOrPath
                extractor.setDataSource(clean)
            }

            // Pick requested audio track (1-based audioTrackNumber -> 0-based audio ordinal) or first audio track
            var selectedTrack = -1
            var selectedFormat: MediaFormat? = null
            var audioOrdinal = 0
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioOrdinal++
                    if (selectedTrack < 0 || (audioTrackNumber > 0 && audioOrdinal == audioTrackNumber)) {
                        selectedTrack = i
                        selectedFormat = fmt
                    }
                }
            }
            if (selectedTrack < 0 || selectedFormat == null) {
                throw IllegalStateException("No audio track found in this video.")
            }

            extractor.selectTrack(selectedTrack)
            val mime = selectedFormat.getString(MediaFormat.KEY_MIME)!!
            var sampleRate = if (selectedFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                selectedFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else 48000
            var channelCount = if (selectedFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                selectedFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else 2

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(selectedFormat, null, null, 0)
            codec.start()

            val maxBins = ceil(analyzeEndSec / BIN_SECONDS).toInt().coerceAtLeast(300)
            val binSumSq = DoubleArray(maxBins)
            val binCountSamples = IntArray(maxBins)
            var maxObservedBin = 0

            // 2nd-order Biquad Bandpass filter centered on human speech (f0=850 Hz, Q=0.8 -> ~300-1800 Hz passband)
            var bp = SpeechBandpassFilter(sampleRate)

            val bufInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false

            while (!outputDone) {
                if (Thread.currentThread().isInterrupted) throw CancellationException()

                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(5000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        val readSize = extractor.readSampleData(inBuf, 0)
                        val ptsUs = extractor.sampleTime
                        if (readSize < 0 || ptsUs > analyzeEndUs) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, readSize, ptsUs, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufInfo, 5000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            bp = SpeechBandpassFilter(sampleRate)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channelCount = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        }
                    }
                    outIdx >= 0 -> {
                        if (bufInfo.size > 0 && bufInfo.presentationTimeUs <= analyzeEndUs) {
                            val outBuf = codec.getOutputBuffer(outIdx)
                            if (outBuf != null) {
                                outBuf.position(bufInfo.offset)
                                outBuf.limit(bufInfo.offset + bufInfo.size)
                                val shortBuf = outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                                val totalShorts = shortBuf.remaining()
                                val frames = totalShorts / channelCount
                                val baseSec = bufInfo.presentationTimeUs / 1_000_000.0
                                val invSr = 1.0 / sampleRate
                                val invCh = 1.0 / (channelCount * 32768.0)

                                for (f in 0 until frames) {
                                    var mono = 0.0
                                    for (c in 0 until channelCount) {
                                        mono += shortBuf.get().toDouble()
                                    }
                                    val filtered = bp.process(mono * invCh)
                                    val tSec = baseSec + f * invSr
                                    val b = (tSec / BIN_SECONDS).toInt()
                                    if (b in 0 until maxBins) {
                                        binSumSq[b] += filtered * filtered
                                        binCountSamples[b]++
                                        if (b > maxObservedBin) maxObservedBin = b
                                    }
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            val totalBins = maxObservedBin + 1
            if (totalBins < 30) {
                throw IllegalStateException("Audio track is too short for automatic synchronization.")
            }

            val logEnergy = DoubleArray(totalBins) { b ->
                val cnt = binCountSamples[b]
                val rms = if (cnt > 0) sqrt(binSumSq[b] / cnt) else 0.0
                log10(rms + 1e-5)
            }

            val activity = buildAdaptiveSpeechActivity(logEnergy)
            return VoiceFingerprint(
                sourceKey = uriOrPath,
                fileSize = fileSize,
                audioTrackIndex = audioTrackNumber,
                binSeconds = BIN_SECONDS,
                analyzedDurationSeconds = totalBins * BIN_SECONDS,
                speechActivity = activity
            )
        } finally {
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            try { extractor.release() } catch (_: Throwable) {}
            try { pfd?.close() } catch (_: Throwable) {}
        }
    }

    private class SpeechBandpassFilter(sampleRate: Int) {
        private val b0: Double
        private val b1: Double
        private val b2: Double
        private val a1: Double
        private val a2: Double
        private var x1 = 0.0
        private var x2 = 0.0
        private var y1 = 0.0
        private var y2 = 0.0

        init {
            val sr = sampleRate.coerceAtLeast(8000).toDouble()
            val f0 = 850.0
            val q = 0.75
            val w0 = 2.0 * PI * f0 / sr
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha
            b0 = alpha / a0
            b1 = 0.0
            b2 = -alpha / a0
            a1 = (-2.0 * cos(w0)) / a0
            a2 = (1.0 - alpha) / a0
        }

        fun process(x: Double): Double {
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = x
            y2 = y1; y1 = y
            return y
        }
    }

    /**
     * Extracts embedded subtitle timestamps natively using a headless secondary MPV instance.
     */
    private fun extractEmbeddedSubtitleCues(
        context: Context,
        uriOrPath: String,
        subTrackId: Int,
        maxAnalyzeSeconds: Double
    ): List<SubtitleCue> {
        val cues = mutableListOf<SubtitleCue>()
        val seen = HashSet<Long>()
        val doneLatch = CountDownLatch(1)
        val resolved = MediaLibraryService.resolveForMpv(context, uriOrPath)

        val cfg = File(context.cacheDir, "mpv_sub_cfg").apply { mkdirs() }.absolutePath
        val cch = File(context.cacheDir, "mpv_sub_cch").apply { mkdirs() }.absolutePath
        val m = MPV(context, cfg, cch)

        try {
            m.setOptionString("vo", "null")
            m.setOptionString("ao", "null")
            m.setOptionString("aid", "no")
            m.setOptionString("sid", max(1, subTrackId).toString())
            m.setOptionString("untimed", "yes")
            m.setOptionString("vd-lavc-fast", "yes")
            m.setOptionString("vd-lavc-skiploopfilter", "all")
            m.setOptionString("vd-lavc-skipframe", "nonref")
            m.setOptionString("end", String.format(Locale.US, "%.3f", maxAnalyzeSeconds + 95.0))
            m.setOptionString("config", "no")
            m.setOptionString("load-scripts", "no")
            m.setPropertyBoolean("pause", false)

            val observer = object : MPV.EventObserver {
                override fun eventProperty(property: String) {}
                override fun eventProperty(property: String, value: Long) {}
                override fun eventProperty(property: String, value: Boolean) {}
                override fun eventProperty(property: String, value: String) {}
                override fun eventProperty(property: String, value: MPVNode) {}
                override fun eventProperty(property: String, value: Double) {
                    if (property == "sub-start" && value >= 0.0) {
                        val endVal = m.getPropertyDouble("sub-end")?.takeIf { it > value } ?: (value + 2.5)
                        if (endVal - value < 45.0) {
                            val key = (round(value * 100.0).toLong() shl 24) xor round(endVal * 100.0).toLong()
                            synchronized(cues) {
                                if (seen.add(key)) {
                                    cues.add(SubtitleCue(cues.size + 1, value, endVal))
                                }
                            }
                        }
                    }
                }
                override fun event(eventId: Int, data: MPVNode) {
                    if (eventId == MPV.mpvEvent.MPV_EVENT_END_FILE || eventId == MPV.mpvEvent.MPV_EVENT_SHUTDOWN) {
                        doneLatch.countDown()
                    }
                }
            }

            m.addObserver(observer)
            m.observeProperty("sub-start", MPV.mpvFormat.MPV_FORMAT_DOUBLE)
            m.command("loadfile", resolved.mpvPath, "replace")
            m.setPropertyBoolean("pause", false)
            doneLatch.await(18, TimeUnit.SECONDS)
            m.removeObserver(observer)
        } catch (_: Throwable) {
        } finally {
            try { m.close() } catch (_: Throwable) {}
        }

        cues.sortBy { it.startSec }
        return cues
    }

    internal fun buildAdaptiveSpeechActivity(logEnergy: DoubleArray): FloatArray {
        val n = logEnergy.size
        val sorted = logEnergy.clone().apply { sort() }
        val globalFloor = sorted[(n * 0.35).toInt().coerceIn(0, n - 1)]
        val globalHigh = sorted[(n * 0.85).toInt().coerceIn(0, n - 1)]
        val globalSpan = max(0.25, globalHigh - globalFloor)

        val prefix = DoubleArray(n + 1)
        for (i in 0 until n) prefix[i + 1] = prefix[i] + logEnergy[i]

        val rawVad = FloatArray(n)
        val halfWin = 150 // +/- 15s
        var mean = 0.0

        for (i in 0 until n) {
            val lo = max(0, i - halfWin)
            val hi = min(n, i + halfWin + 1)
            val localAvg = (prefix[hi] - prefix[lo]) / (hi - lo)
            val threshold = (localAvg * 0.55) + ((globalFloor + globalSpan * 0.38) * 0.45)
            val delta = ((logEnergy[i] - threshold) / (globalSpan * 0.22)).coerceIn(-8.0, 8.0)
            val prob = 1.0 / (1.0 + exp(-delta))
            rawVad[i] = prob.toFloat()
            mean += prob
        }

        mean /= n
        val zeroMean = FloatArray(n)
        for (i in 0 until n) {
            var v = rawVad[i]
            if (i in 1 until (n - 1)) {
                v = (rawVad[i - 1] + rawVad[i] * 2f + rawVad[i + 1]) * 0.25f
            }
            zeroMean[i] = v - mean.toFloat()
        }
        return zeroMean
    }

    fun readSubtitleFileSmart(file: File): String = decodeSubtitleBytesSmart(file.readBytes())

    fun decodeSubtitleBytesSmart(bytes: ByteArray, langHint: String = "", encodingHint: String = ""): String {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }

        // Strict UTF-8 check first (never corrupt already-valid UTF-8!)
        try {
            val dec = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            return dec.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Throwable) {
        }

        val charsetName = when {
            langHint.equals("ara", true) || encodingHint.contains("1256", true) -> "windows-1256"
            langHint.equals("tur", true) || encodingHint.contains("1254", true) -> "windows-1254"
            langHint.equals("rus", true) || encodingHint.contains("1251", true) -> "windows-1251"
            else -> {
                var highCount = 0
                var arabicRange = 0
                for (b in bytes) {
                    val u = b.toInt() and 0xFF
                    if (u >= 0x80) {
                        highCount++
                        if (u in 0xC1..0xED) arabicRange++
                    }
                }
                if (highCount > 0 && arabicRange.toDouble() / highCount >= 0.45) "windows-1256" else "windows-1252"
            }
        }
        return try {
            String(bytes, Charset.forName(charsetName))
        } catch (_: Throwable) {
            String(bytes, Charsets.UTF_8)
        }
    }

    fun analyzeSubtitleText(subtitleText: String, fingerprint: VoiceFingerprint, extensionHint: String? = null): SubtitleSyncResult {
        val cues = parseAnySubtitleCues(subtitleText, extensionHint)
        return analyzeSubtitleCues(cues, fingerprint)
    }

    fun analyzeSubtitleCues(cues: List<SubtitleCue>, fingerprint: VoiceFingerprint): SubtitleSyncResult {
        if (cues.size < 4) {
            return SubtitleSyncResult(succeeded = false, cueCount = cues.size, summary = "Too few subtitle cues to sync.")
        }

        val audio = fingerprint.speechActivity
        val nAudio = audio.size
        var audioNorm = 0.0
        for (i in 0 until nAudio) audioNorm += audio[i] * audio[i]
        if (audioNorm < 1e-6) {
            return SubtitleSyncResult(succeeded = false, cueCount = cues.size, summary = "Video audio is silent.")
        }

        val scales = doubleArrayOf(1.0, 23.976 / 25.0, 25.0 / 23.976)
        val maxLagBins = (MAX_SEARCH_OFFSET_SECONDS / BIN_SECONDS).toInt()

        data class ScaleResult(val scale: Double, val offsetSec: Double, val corr: Double, val zScore: Double)
        val scaleResults = mutableListOf<ScaleResult>()

        for (scale in scales) {
            val subVec = buildSubtitleSpeechVector(cues, scale, nAudio)
            var subNorm = 0.0
            for (v in subVec) subNorm += v * v
            if (subNorm < 1e-6) continue

            val denom = sqrt(audioNorm * subNorm)
            val coarseScores = mutableListOf<Pair<Int, Double>>()
            var sum = 0.0
            var sumSq = 0.0

            var lag = -maxLagBins
            while (lag <= maxLagBins) {
                val r = computeCorrelation(audio, subVec, lag, denom)
                if (r > -0.99) {
                    coarseScores.add(lag to r)
                    sum += r
                    sumSq += r * r
                }
                lag += 3
            }
            if (coarseScores.isEmpty()) continue

            val mean = sum / coarseScores.size
            val variance = max(1e-9, (sumSq / coarseScores.size) - (mean * mean))
            val std = sqrt(variance)

            val topPeaks = coarseScores.sortedByDescending { it.second }.take(4)
            var bestLag = 0
            var bestCorr = Double.NEGATIVE_INFINITY

            for ((peakLag, _) in topPeaks) {
                val lo = max(-maxLagBins, peakLag - 5)
                val hi = min(maxLagBins, peakLag + 5)
                for (l in lo..hi) {
                    val r = computeCorrelation(audio, subVec, l, denom)
                    if (r > bestCorr) {
                        bestCorr = r
                        bestLag = l
                    }
                }
            }

            var refinedLag = bestLag.toDouble()
            if (bestLag > -maxLagBins && bestLag < maxLagBins) {
                val rL = computeCorrelation(audio, subVec, bestLag - 1, denom)
                val rC = bestCorr
                val rR = computeCorrelation(audio, subVec, bestLag + 1, denom)
                val d = rL - 2.0 * rC + rR
                if (abs(d) > 1e-9) {
                    val shift = (0.5 * (rL - rR) / d).coerceIn(-0.5, 0.5)
                    refinedLag = bestLag + shift
                }
            }

            val zScore = (bestCorr - mean) / std
            scaleResults.add(ScaleResult(scale, refinedLag * BIN_SECONDS, bestCorr, zScore))
        }

        if (scaleResults.isEmpty()) {
            return SubtitleSyncResult(succeeded = false, cueCount = cues.size, summary = "Could not correlate subtitle.")
        }

        val unit = scaleResults.first { abs(it.scale - 1.0) < 0.001 }
        var chosen = unit
        for (cand in scaleResults) {
            if (abs(cand.scale - 1.0) > 0.001 && cand.corr > unit.corr * 1.18 && cand.zScore >= 4.5) {
                if (cand.corr > chosen.corr) chosen = cand
            }
        }

        val confident = chosen.zScore >= 3.2 && chosen.corr >= 0.07
        val offsetRounded = round(chosen.offsetSec * 100.0) / 100.0
        val needsModify = confident && (abs(offsetRounded) >= 0.25 || abs(chosen.scale - 1.0) > 0.001)

        val summary = when {
            !confident -> String.format(Locale.US, "Low speech match (Z=%.1f) — kept original timing", chosen.zScore)
            !needsModify -> String.format(Locale.US, "Already in sync ✓ (Z=%.1f)", chosen.zScore)
            else -> {
                val fpsNote = if (abs(chosen.scale - 1.0) > 0.001) {
                    if (chosen.scale < 1.0) " + FPS 25→23.976" else " + FPS 23.976→25"
                } else ""
                String.format(Locale.US, "Auto-Synced %+.1fs%s ✓ (Z=%.1f)", offsetRounded, fpsNote, chosen.zScore)
            }
        }

        return SubtitleSyncResult(
            succeeded = confident,
            offsetSeconds = if (needsModify) offsetRounded else 0.0,
            speedScale = if (needsModify) chosen.scale else 1.0,
            correlation = chosen.corr,
            confidenceZ = chosen.zScore,
            cueCount = cues.size,
            wasModified = needsModify,
            summary = summary
        )
    }

    fun saveSyncedSrtFile(srtFile: File, speedScale: Double, offsetSeconds: Double) {
        val text = readSubtitleFileSmart(srtFile)
        val synced = transformSrtTimestamps(text, speedScale, offsetSeconds)
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        srtFile.writeBytes(bom + synced.toByteArray(Charsets.UTF_8))
    }

    fun transformSrtTimestamps(srtText: String, scale: Double, offsetSeconds: Double): String {
        return SRT_TIME_REGEX.replace(srtText) { m ->
            val s = parseHmsMatch(m, 1)
            val e = parseHmsMatch(m, 5)
            val ns = max(0.0, s * scale + offsetSeconds)
            val ne = max(ns + 0.1, e * scale + offsetSeconds)
            "${formatSrtTime(ns)} --> ${formatSrtTime(ne)}"
        }
    }

    fun parseAnySubtitleCues(text: String, extensionHint: String? = null): List<SubtitleCue> {
        val list = mutableListOf<SubtitleCue>()
        if (text.isBlank()) return list

        val preferAss = extensionHint != null &&
            (extensionHint.equals(".ass", true) || extensionHint.equals(".ssa", true))

        if (!preferAss) {
            for (m in SRT_TIME_REGEX.findAll(text)) {
                val s = parseHmsMatch(m, 1)
                val e = parseHmsMatch(m, 5)
                if (e > s && e - s < 45.0) list.add(SubtitleCue(list.size + 1, s, e))
            }
            if (list.size < 4) {
                for (m in VTT_SHORT_REGEX.findAll(text)) {
                    val s = parseShortVttMatch(m, 1)
                    val e = parseShortVttMatch(m, 4)
                    if (e > s && e - s < 45.0) list.add(SubtitleCue(list.size + 1, s, e))
                }
            }
        }
        if (list.size < 4) {
            for (m in ASS_DIALOGUE_REGEX.findAll(text)) {
                val s = parseAssMatch(m, 1)
                val e = parseAssMatch(m, 5)
                if (e > s && e - s < 45.0) list.add(SubtitleCue(list.size + 1, s, e))
            }
        }
        list.sortBy { it.startSec }
        return list
    }

    private fun buildSubtitleSpeechVector(cues: List<SubtitleCue>, scale: Double, lengthBins: Int): FloatArray {
        val vec = FloatArray(lengthBins)
        var activeCount = 0.0
        for (cue in cues) {
            val s = cue.startSec * scale
            val e = cue.endSec * scale
            if (e <= 0.0) continue
            if (s >= lengthBins * BIN_SECONDS) break
            val b0 = floor(s / BIN_SECONDS).toInt().coerceIn(0, lengthBins - 1)
            val b1 = ceil(e / BIN_SECONDS).toInt().coerceIn(b0 + 1, lengthBins)
            for (b in b0 until b1) {
                if (vec[b] == 0f) {
                    vec[b] = 1f
                    activeCount++
                }
            }
        }
        val mean = (activeCount / lengthBins).toFloat()
        for (i in 0 until lengthBins) vec[i] -= mean
        return vec
    }

    private fun computeCorrelation(audio: FloatArray, sub: FloatArray, lag: Int, denom: Double): Double {
        val n = audio.size
        val startA = max(0, lag)
        val endA = min(n, n + lag)
        if (endA - startA < 50) return -1.0
        var dot = 0.0
        for (i in startA until endA) dot += audio[i] * sub[i - lag]
        return dot / denom
    }

    private fun parseHmsMatch(m: MatchResult, offset: Int): Double {
        val h = m.groupValues[offset].toInt()
        val min = m.groupValues[offset + 1].toInt()
        val sec = m.groupValues[offset + 2].toInt()
        val ms = m.groupValues[offset + 3].padEnd(3, '0').substring(0, 3).toInt()
        return h * 3600.0 + min * 60.0 + sec + ms / 1000.0
    }

    private fun parseShortVttMatch(m: MatchResult, offset: Int): Double {
        val min = m.groupValues[offset].toInt()
        val sec = m.groupValues[offset + 1].toInt()
        val ms = m.groupValues[offset + 2].padEnd(3, '0').substring(0, 3).toInt()
        return min * 60.0 + sec + ms / 1000.0
    }

    private fun parseAssMatch(m: MatchResult, offset: Int): Double {
        val h = m.groupValues[offset].toInt()
        val min = m.groupValues[offset + 1].toInt()
        val sec = m.groupValues[offset + 2].toInt()
        val cs = m.groupValues[offset + 3].padEnd(2, '0').substring(0, 2).toInt()
        return h * 3600.0 + min * 60.0 + sec + cs / 100.0
    }

    private fun formatSrtTime(seconds: Double): String {
        val totalMs = max(0L, round(seconds * 1000.0).toLong())
        val h = totalMs / 3_600_000L
        val m = (totalMs % 3_600_000L) / 60_000L
        val s = (totalMs % 60_000L) / 1000L
        val ms = totalMs % 1000L
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", h, m, s, ms)
    }
}
