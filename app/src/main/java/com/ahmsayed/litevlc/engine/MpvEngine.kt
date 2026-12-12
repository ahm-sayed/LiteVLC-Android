package com.ahmsayed.litevlc.engine

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import com.ahmsayed.litevlc.models.AspectMode
import com.ahmsayed.litevlc.models.MediaProbeInfo
import com.ahmsayed.litevlc.models.MediaTrack
import com.ahmsayed.litevlc.models.PlaybackStats
import com.ahmsayed.litevlc.services.MediaLibraryService
import `is`.xyz.mpv.MPV
import `is`.xyz.mpv.MPVNode
import org.json.JSONArray
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.round

/**
 * Native libmpv Android media engine with full parity to LiteVLC Windows:
 * - Zero-lag ±10s seeking (leading+trailing 70ms live seek preview + RAM demuxer cache + keyframe fast-seek)
 * - Loud 200% audio + zero-latency acompressor/alimiter Boost (~5ms latency vs dynaudnorm's 1.2s lag!)
 * - Smart audio-stream-silence (on during seeks, released after 5s pause) + automatic ao-reload recovery
 * - Full HarfBuzz/FriBidi Arabic subtitle rendering + live sub-delay & sub-speed sync
 */
class MpvEngine(private val appContext: Context) : MPV.EventObserver {

    interface Listener {
        fun onPositionChanged(positionSec: Double) {}
        fun onDurationChanged(durationSec: Double) {}
        fun onCacheDurationChanged(cacheSec: Double) {}
        fun onPauseChanged(paused: Boolean) {}
        fun onVolumeChanged(volume: Double) {}
        fun onMuteChanged(muted: Boolean) {}
        fun onSpeedChanged(speed: Double) {}
        fun onMediaTitleChanged(title: String) {}
        fun onFileLoaded() {}
        fun onVideoOutputChanged(hasVideo: Boolean) {}
        fun onFileLoadFailed() {}
        fun onFileEnded(isEof: Boolean) {}
        fun onTracksChanged() {}
        fun onSubtitleTrackChanged() {}
        fun onSeekPreview(accumulatedDelta: Double, predictedPos: Double) {}
        fun onSeekCompleted(elapsedMs: Double) {}
    }

    companion object {
        private const val ZERO_LAG_BOOST_FILTER =
            "lavfi=[acompressor=threshold=-22dB:ratio=3.5:attack=5:release=100:makeup=2.2,alimiter=limit=0.95:attack=2:release=40]"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<Listener>()
    private val lock = Any()

    @Volatile
    private var mpv: MPV? = null
    @Volatile
    private var initialized = false
    @Volatile
    private var hasSurface = false

    // Live throttled seek coalescing state (70ms leading + trailing)
    private val seekLock = Any()
    private var osdAccumulatedDelta = 0.0
    private var liveSeekTarget = 0.0
    private var lastDispatchedSeekTarget = Double.NaN
    private var lastSeekDispatchMs = 0L
    private var lastSeekInputMs = 0L
    private var hasTrailingSeek = false
    private var seekStartNs = 0L
    private val flushSeekRunnable = Runnable { flushPendingSeek() }

    // Audio resilience after long pauses / device changes
    private var pausedAtMs = 0L
    private var lastAudioReloadMs = 0L
    @Volatile
    private var audioNeedsReload = false
    private var lastTimeUiPushMs = 0L

    private val pauseSilenceReleaseRunnable = Runnable {
        val m = mpv
        if (initialized && m != null && isPaused) {
            try { m.setPropertyString("audio-stream-silence", "no") } catch (_: Throwable) {}
        }
    }

    // Live cached state
    @Volatile var position: Double = 0.0; private set
    @Volatile var duration: Double = 0.0; private set
    @Volatile var cacheDuration: Double = 0.0; private set
    @Volatile var isPaused: Boolean = true; private set
    @Volatile var isMuted: Boolean = false; private set
    @Volatile var volume: Double = 100.0; private set
    @Volatile var speed: Double = 1.0; private set
    @Volatile var fastSeekEnabled: Boolean = true; private set
    @Volatile var audioBoostEnabled: Boolean = true; private set
    @Volatile var subDelay: Double = 0.0; private set
    @Volatile var subSpeed: Double = 1.0; private set
    @Volatile var hasMedia: Boolean = false; private set
    @Volatile var hasVideo: Boolean = false; private set
    @Volatile var currentTitle: String = ""; private set
    @Volatile var currentOriginalUri: String = ""; private set
    @Volatile var currentDirectPath: String? = null; private set
    @Volatile var lastSeekMs: Double = 0.0; private set
    @Volatile var aspectMode: AspectMode = AspectMode.FIT; private set

    fun addListener(l: Listener) {
        if (!listeners.contains(l)) listeners.add(l)
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    fun ensureInitialized(initialVolume: Double = 100.0, fastSeek: Boolean = true, audioBoost: Boolean = true) {
        synchronized(lock) {
            if (initialized && mpv != null) return

            val configDir = File(appContext.filesDir, "mpv_config").apply { mkdirs() }.absolutePath
            val cacheDir = File(appContext.cacheDir, "mpv_cache").apply { mkdirs() }.absolutePath
            val m = MPV(appContext, configDir, cacheDir)

            fastSeekEnabled = fastSeek
            audioBoostEnabled = audioBoost
            volume = initialVolume.coerceIn(0.0, 200.0)

            // Video pipeline: OpenGL ES GPU renderer + Android MediaCodec hardware decode
            m.setOptionString("vo", "null") // Switched to "gpu" once Surface attaches (prevents black/crash before surface!)
            m.setOptionString("gpu-context", "android")
            m.setOptionString("opengl-es", "yes")
            m.setOptionString("hwdec", "mediacodec-copy")
            m.setOptionString("hwdec-codecs", "all")
            m.setOptionString("framedrop", "vo")

            // Loud, crisp zero-lag Android audio pipeline
            m.setOptionString("ao", "audiotrack,opensles")
            m.setOptionString("audio-stream-silence", "yes")
            m.setOptionString("audio-fallback-to-null", "yes")
            m.setOptionString("audio-buffer", "0.1")
            m.setOptionString("audio-wait-open", "0")
            m.setOptionString("video-sync", "audio")
            m.setOptionString("audio-pitch-correction", "yes")
            m.setOptionString("audio-normalize-downmix", "yes")
            m.setOptionString("ad-lavc-downmix", "yes")
            m.setOptionString("replaygain", "no")
            m.setOptionString("volume-max", "200")
            m.setOptionString("volume-gain", if (audioBoost) "6.0" else "4.5")
            if (audioBoost) {
                m.setOptionString("af", ZERO_LAG_BOOST_FILTER)
            }
            m.setOptionString("volume", String.format(Locale.US, "%.1f", volume))

            // Smart RAM cache so ±10s / +20s seeks hit RAM instantaneously
            m.setOptionString("cache", "yes")
            m.setOptionString("demuxer-max-bytes", "48MiB")
            m.setOptionString("demuxer-max-back-bytes", "20MiB")
            m.setOptionString("demuxer-readahead-secs", "20")

            // Zero-lag keyframe seek by default
            m.setOptionString("hr-seek", if (fastSeek) "no" else "yes")
            m.setOptionString("hr-seek-framedrop", "yes")

            // Clean embedded behavior
            m.setOptionString("idle", "yes")
            m.setOptionString("keep-open", "yes")
            m.setOptionString("osc", "no")
            m.setOptionString("osd-level", "0")
            m.setOptionString("config", "no")
            m.setOptionString("load-scripts", "no")
            m.setOptionString("ytdl", "no")
            m.setOptionString("save-position-on-quit", "no")

            // Arabic & Unicode subtitle styling (HarfBuzz + FriBidi built into mpv-android-lib)
            m.setOptionString("sub-auto", "fuzzy")
            m.setOptionString("sub-font-size", "38")
            m.setOptionString("sub-margin-y", "32")
            m.setOptionString("sub-border-size", "2.2")
            m.setOptionString("sub-shadow-offset", "1")
            m.setOptionString("sub-codepage", "auto")

            // Note: MPV(context, configDir, cacheDir) already calls nativeCreate, nativeInit, and initSession.
            m.addObserver(this)

            // Observe reactive properties (zero polling!)
            m.observeProperty("time-pos", MPV.mpvFormat.MPV_FORMAT_DOUBLE)
            m.observeProperty("duration", MPV.mpvFormat.MPV_FORMAT_DOUBLE)
            m.observeProperty("demuxer-cache-duration", MPV.mpvFormat.MPV_FORMAT_DOUBLE)
            m.observeProperty("pause", MPV.mpvFormat.MPV_FORMAT_FLAG)
            m.observeProperty("volume", MPV.mpvFormat.MPV_FORMAT_DOUBLE)
            m.observeProperty("mute", MPV.mpvFormat.MPV_FORMAT_FLAG)
            m.observeProperty("speed", MPV.mpvFormat.MPV_FORMAT_DOUBLE)
            m.observeProperty("media-title", MPV.mpvFormat.MPV_FORMAT_STRING)
            m.observeProperty("track-list/count", MPV.mpvFormat.MPV_FORMAT_INT64)
            m.observeProperty("sid", MPV.mpvFormat.MPV_FORMAT_STRING)

            mpv = m
            initialized = true
        }
    }

    fun attachSurface(surface: Surface) {
        val m = mpv ?: return
        synchronized(lock) {
            hasSurface = true
            m.attachSurface(surface)
            m.setOptionString("force-window", "yes")
            m.setPropertyString("vo", "gpu")
            m.setPropertyString("vid", "auto")
        }
    }

    fun setSurfaceSize(width: Int, height: Int) {
        val m = mpv ?: return
        if (width > 0 && height > 0) {
            m.setPropertyString("android-surface-size", "${width}x${height}")
        }
    }

    fun detachSurface() {
        val m = mpv ?: return
        synchronized(lock) {
            if (!hasSurface) return
            hasSurface = false
            // Disable video track first so MediaCodec never reopens on a null surface, while audio keeps playing smoothly!
            m.setPropertyString("vid", "no")
            m.setPropertyString("vo", "null")
            m.setOptionString("force-window", "no")
            m.detachSurface()
        }
    }

    fun loadMedia(uriOrPath: String, fallbackTitle: String? = null, resumeSeconds: Double? = null) {
        val m = mpv ?: return
        cancelPendingSeek()
        resetSubDelay()

        val resolved = MediaLibraryService.resolveForMpv(appContext, uriOrPath, fallbackTitle)
        currentOriginalUri = uriOrPath
        currentDirectPath = resolved.directFilePath
        currentTitle = resolved.displayName
        hasMedia = true
        position = 0.0
        duration = 0.0
        cacheDuration = 0.0

        if (resumeSeconds != null && resumeSeconds > 2.0) {
            val startOpt = String.format(Locale.US, "start=%.3f", resumeSeconds)
            m.command("loadfile", resolved.mpvPath, "replace", "-1", startOpt)
        } else {
            m.command("loadfile", resolved.mpvPath, "replace")
        }
        setPause(false)
        notifyAll { it.onMediaTitleChanged(currentTitle) }
    }

    fun stop() {
        val m = mpv ?: return
        cancelPendingSeek()
        resetSubDelay()
        hasMedia = false
        hasVideo = false
        position = 0.0
        duration = 0.0
        cacheDuration = 0.0
        m.command("stop")
    }

    fun togglePause() {
        if (!hasMedia) return
        setPause(!isPaused)
    }

    fun setPause(paused: Boolean) {
        val m = mpv ?: return
        if (paused && pausedAtMs == 0L) {
            pausedAtMs = SystemClock.elapsedRealtime()
        }
        m.setPropertyBoolean("pause", paused)
    }

    fun seekRelative(deltaSeconds: Double) {
        val m = mpv ?: return
        if (!hasMedia) return

        val accumulated: Double
        val target: Double
        val dispatchNow: Boolean

        synchronized(seekLock) {
            val now = SystemClock.elapsedRealtime()
            val isBurst = (now - lastSeekInputMs) <= 650L && !lastDispatchedSeekTarget.isNaN()
            lastSeekInputMs = now

            if (!isBurst) {
                osdAccumulatedDelta = 0.0
                liveSeekTarget = position
            }

            osdAccumulatedDelta += deltaSeconds
            liveSeekTarget = if (duration > 0.0) {
                (liveSeekTarget + deltaSeconds).coerceIn(0.0, duration)
            } else {
                (liveSeekTarget + deltaSeconds).coerceAtLeast(0.0)
            }

            accumulated = osdAccumulatedDelta
            target = liveSeekTarget

            if (now - lastSeekDispatchMs >= 70L) {
                lastSeekDispatchMs = now
                lastDispatchedSeekTarget = target
                hasTrailingSeek = false
                mainHandler.removeCallbacks(flushSeekRunnable)
                dispatchNow = true
            } else {
                hasTrailingSeek = true
                val remaining = (70L - (now - lastSeekDispatchMs)).coerceIn(20L, 70L)
                mainHandler.removeCallbacks(flushSeekRunnable)
                mainHandler.postDelayed(flushSeekRunnable, remaining)
                dispatchNow = false
            }
        }

        notifyAll { it.onSeekPreview(accumulated, target) }

        if (dispatchNow) {
            dispatchAbsoluteSeek(m, target, forceFast = true)
        }
    }

    private fun flushPendingSeek() {
        val m = mpv ?: return
        val target: Double
        synchronized(seekLock) {
            if (!hasTrailingSeek || !initialized) return
            target = liveSeekTarget
            hasTrailingSeek = false
            if (!lastDispatchedSeekTarget.isNaN() && abs(target - lastDispatchedSeekTarget) < 0.05) return
            lastSeekDispatchMs = SystemClock.elapsedRealtime()
            lastDispatchedSeekTarget = target
        }
        dispatchAbsoluteSeek(m, target, forceFast = false)
    }

    private fun dispatchAbsoluteSeek(m: MPV, targetSeconds: Double, forceFast: Boolean) {
        seekStartNs = System.nanoTime()
        val mode = if (forceFast || fastSeekEnabled) "absolute+keyframes" else "absolute+exact"
        m.command("seek", String.format(Locale.US, "%.3f", targetSeconds), mode)
    }

    private fun cancelPendingSeek() {
        synchronized(seekLock) {
            mainHandler.removeCallbacks(flushSeekRunnable)
            osdAccumulatedDelta = 0.0
            hasTrailingSeek = false
            lastDispatchedSeekTarget = Double.NaN
        }
    }

    fun seekAbsolute(targetSeconds: Double, forceFast: Boolean = false) {
        val m = mpv ?: return
        if (!hasMedia) return
        cancelPendingSeek()
        val clamped = if (duration > 0.0) targetSeconds.coerceIn(0.0, duration) else targetSeconds.coerceAtLeast(0.0)
        dispatchAbsoluteSeek(m, clamped, forceFast)
    }

    fun setFastSeek(enabled: Boolean) {
        fastSeekEnabled = enabled
        mpv?.setPropertyString("hr-seek", if (enabled) "no" else "yes")
    }

    fun setVolume(vol: Double) {
        val clamped = vol.coerceIn(0.0, 200.0)
        volume = clamped
        mpv?.setPropertyDouble("volume", clamped)
    }

    fun adjustVolume(delta: Double) = setVolume(volume + delta)

    fun toggleMute() {
        mpv?.setPropertyBoolean("mute", !isMuted)
    }

    fun setAudioBoost(enabled: Boolean) {
        audioBoostEnabled = enabled
        val m = mpv ?: return
        m.setPropertyString("volume-gain", if (enabled) "6.0" else "4.5")
        m.setPropertyString("af", if (enabled) ZERO_LAG_BOOST_FILTER else "")
    }

    fun markAudioNeedsReload() {
        if (!initialized || !hasMedia) return
        audioNeedsReload = true
        if (!isPaused) {
            mainHandler.postDelayed({ reloadAudioOutput() }, 400L)
        }
    }

    fun reloadAudioOutput(bypassCooldown: Boolean = false) {
        val m = mpv ?: return
        if (!initialized || !hasMedia) return
        val now = SystemClock.elapsedRealtime()
        if (!bypassCooldown && now - lastAudioReloadMs < 1500L) return
        lastAudioReloadMs = now
        audioNeedsReload = false
        try {
            m.command("ao-reload")
            m.setPropertyDouble("volume", volume)
        } catch (_: Throwable) {
        }
    }

    fun setSpeed(newSpeed: Double) {
        val clamped = round(newSpeed.coerceIn(0.25, 4.0) * 100.0) / 100.0
        speed = clamped
        mpv?.setPropertyDouble("speed", clamped)
    }

    fun adjustSubDelay(deltaSeconds: Double): Double {
        val next = round((subDelay + deltaSeconds) * 100.0) / 100.0
        setSubSync(next, subSpeed)
        return subDelay
    }

    fun setSubSync(delaySeconds: Double, speedScale: Double = 1.0) {
        subDelay = round(delaySeconds * 100.0) / 100.0
        subSpeed = speedScale.coerceIn(0.5, 2.0)
        val m = mpv ?: return
        m.setPropertyDouble("sub-speed", subSpeed)
        m.setPropertyDouble("sub-delay", subDelay)
    }

    fun resetSubDelay() = setSubSync(0.0, 1.0)

    fun reloadExternalSubtitles() {
        mpv?.command("sub-reload")
    }

    fun setAudioTrack(trackId: Int?) {
        mpv?.setPropertyString("aid", trackId?.toString() ?: "no")
        notifyAll { it.onTracksChanged() }
    }

    fun setSubtitleTrack(trackId: Int?) {
        mpv?.setPropertyString("sid", trackId?.toString() ?: "no")
        notifyAll { it.onTracksChanged() }
    }

    fun addExternalSubtitle(subtitlePath: String) {
        val m = mpv ?: return
        if (subtitlePath.isBlank()) return
        m.command("sub-add", subtitlePath, "select")
        notifyAll { it.onTracksChanged() }
    }

    fun setAspectMode(mode: AspectMode) {
        aspectMode = mode
        val m = mpv ?: return
        m.setPropertyString("keepaspect", if (mode.keepAspect) "yes" else "no")
        m.setPropertyString("video-aspect-override", mode.overrideValue)
        m.setPropertyDouble("panscan", mode.panScan)
    }

    fun takeScreenshot(outFile: File): Boolean {
        val m = mpv ?: return false
        if (!hasMedia) return false
        outFile.parentFile?.mkdirs()
        return m.command("screenshot-to-file", outFile.absolutePath, "subtitles") >= 0
    }

    fun getTracks(): List<MediaTrack> {
        val m = mpv ?: return emptyList()
        val jsonStr = try {
            m.getPropertyNode("track-list")?.toJson() ?: m.getPropertyString("track-list")
        } catch (_: Throwable) {
            null
        } ?: return emptyList()

        val list = mutableListOf<MediaTrack>()
        try {
            val arr = JSONArray(jsonStr)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                list.add(
                    MediaTrack(
                        id = obj.optInt("id", 0),
                        type = obj.optString("type", ""),
                        title = obj.optString("title", ""),
                        lang = obj.optString("lang", ""),
                        codec = obj.optString("codec", ""),
                        selected = obj.optBoolean("selected", false),
                        external = obj.optBoolean("external", false),
                        externalFilename = obj.optString("external-filename", ""),
                        ffIndex = obj.optInt("ff-index", -1)
                    )
                )
            }
        } catch (_: Throwable) {
        }
        return list
    }

    fun getActiveSubtitleTrack(): MediaTrack? = getTracks().firstOrNull { it.type == "sub" && it.selected }
    fun getActiveAudioTrack(): MediaTrack? = getTracks().firstOrNull { it.type == "audio" && it.selected }

    fun getStatsSnapshot(): PlaybackStats {
        val m = mpv
        if (m == null || !hasMedia) {
            return PlaybackStats(cacheSeconds = cacheDuration, lastSeekMs = lastSeekMs, fastSeekEnabled = fastSeekEnabled)
        }
        val w = m.getPropertyLong("width") ?: 0L
        val h = m.getPropertyLong("height") ?: 0L
        val hw = m.getPropertyString("hwdec-current").orEmpty().let { if (it.isBlank() || it == "no") "software" else it }
        return PlaybackStats(
            videoCodec = m.getPropertyString("video-codec-name") ?: m.getPropertyString("video-format") ?: "—",
            audioCodec = m.getPropertyString("audio-codec-name") ?: "—",
            hwDec = hw,
            resolution = if (w > 0 && h > 0) "${w}×${h}" else "—",
            fps = m.getPropertyDouble("estimated-vf-fps") ?: 0.0,
            cacheSeconds = cacheDuration,
            avSyncMs = (m.getPropertyDouble("avsync") ?: 0.0) * 1000.0,
            droppedFrames = m.getPropertyLong("frame-drop-count") ?: 0L,
            lastSeekMs = lastSeekMs,
            fastSeekEnabled = fastSeekEnabled
        )
    }

    fun getMediaProbeInfo(): MediaProbeInfo {
        val m = mpv
        if (m == null || !hasMedia) return MediaProbeInfo()
        var fpsVal = m.getPropertyDouble("container-fps") ?: 0.0
        if (fpsVal <= 1.0) fpsVal = m.getPropertyDouble("estimated-vf-fps") ?: 0.0
        return MediaProbeInfo(
            width = m.getPropertyLong("width") ?: 0L,
            height = m.getPropertyLong("height") ?: 0L,
            fps = if (fpsVal > 0) round(fpsVal * 1000.0) / 1000.0 else 0.0,
            durationSeconds = if (duration > 0.0) duration else (m.getPropertyDouble("duration") ?: 0.0),
            videoCodec = m.getPropertyString("video-codec-name") ?: m.getPropertyString("video-format") ?: "",
            videoBitrateKbps = (m.getPropertyDouble("video-bitrate") ?: 0.0) / 1000.0,
            audioChannels = m.getPropertyLong("audio-params/channel-count") ?: 0L,
            embeddedTitle = (m.getPropertyString("metadata/by-key/title") ?: "").trim(),
            embeddedEncoder = (m.getPropertyString("metadata/by-key/encoder")
                ?: m.getPropertyString("metadata/by-key/comment") ?: "").trim()
        )
    }

    fun destroy() {
        synchronized(lock) {
            mainHandler.removeCallbacksAndMessages(null)
            val m = mpv ?: return
            mpv = null
            initialized = false
            hasSurface = false
            try { m.removeObserver(this) } catch (_: Throwable) {}
            try { m.close() } catch (_: Throwable) {}
        }
    }

    // ==================== MPV.EventObserver callbacks ====================

    override fun eventProperty(property: String) {}

    override fun eventProperty(property: String, value: Long) {
        if (property == "track-list/count") {
            notifyAll { it.onTracksChanged() }
        }
    }

    override fun eventProperty(property: String, value: Boolean) {
        when (property) {
            "pause" -> {
                val wasPaused = isPaused
                isPaused = value
                if (value) {
                    if (pausedAtMs == 0L) pausedAtMs = SystemClock.elapsedRealtime()
                    mainHandler.removeCallbacks(pauseSilenceReleaseRunnable)
                    mainHandler.postDelayed(pauseSilenceReleaseRunnable, 5000L)
                } else if (wasPaused && hasMedia) {
                    mainHandler.removeCallbacks(pauseSilenceReleaseRunnable)
                    try { mpv?.setPropertyString("audio-stream-silence", "yes") } catch (_: Throwable) {}

                    val pausedMs = if (pausedAtMs > 0L) SystemClock.elapsedRealtime() - pausedAtMs else 0L
                    pausedAtMs = 0L
                    val currentAo = try { mpv?.getPropertyString("current-ao") } catch (_: Throwable) { null }
                    val aoDead = currentAo.isNullOrBlank() || currentAo.equals("null", ignoreCase = true)
                    if (audioNeedsReload || aoDead || pausedMs >= 15_000L) {
                        reloadAudioOutput()
                    }
                } else {
                    mainHandler.removeCallbacks(pauseSilenceReleaseRunnable)
                    pausedAtMs = 0L
                }
                notifyAll { it.onPauseChanged(value) }
            }
            "mute" -> {
                isMuted = value
                notifyAll { it.onMuteChanged(value) }
            }
        }
    }

    override fun eventProperty(property: String, value: Double) {
        when (property) {
            "time-pos" -> {
                position = value
                val now = SystemClock.elapsedRealtime()
                if (now - lastTimeUiPushMs >= 65L) {
                    lastTimeUiPushMs = now
                    notifyAll { it.onPositionChanged(value) }
                }
            }
            "duration" -> {
                duration = value
                notifyAll { it.onDurationChanged(value) }
            }
            "demuxer-cache-duration" -> {
                cacheDuration = value
                notifyAll { it.onCacheDurationChanged(value) }
            }
            "volume" -> {
                volume = value
                notifyAll { it.onVolumeChanged(value) }
            }
            "speed" -> {
                speed = value
                notifyAll { it.onSpeedChanged(value) }
            }
        }
    }

    override fun eventProperty(property: String, value: String) {
        when (property) {
            "media-title" -> {
                if (value.isNotBlank() && !value.startsWith("fdclose://")) {
                    currentTitle = value
                    notifyAll { it.onMediaTitleChanged(value) }
                }
            }
            "sid" -> notifyAll { it.onSubtitleTrackChanged() }
        }
    }

    override fun eventProperty(property: String, value: MPVNode) {}

    override fun event(eventId: Int, data: MPVNode) {
        when (eventId) {
            MPV.mpvEvent.MPV_EVENT_FILE_LOADED -> {
                hasMedia = true
                val w = mpv?.getPropertyLong("width") ?: 0L
                val h = mpv?.getPropertyLong("height") ?: 0L
                hasVideo = w > 0L && h > 0L
                notifyAll {
                    it.onFileLoaded()
                    it.onVideoOutputChanged(hasVideo)
                    it.onTracksChanged()
                }
            }
            MPV.mpvEvent.MPV_EVENT_VIDEO_RECONFIG -> {
                val w = mpv?.getPropertyLong("width") ?: 0L
                val h = mpv?.getPropertyLong("height") ?: 0L
                val nowHasVid = w > 0L && h > 0L
                if (hasVideo != nowHasVid) {
                    hasVideo = nowHasVid
                    notifyAll { it.onVideoOutputChanged(nowHasVid) }
                }
            }
            MPV.mpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                val start = seekStartNs
                if (start > 0L) {
                    seekStartNs = 0L
                    val ms = (System.nanoTime() - start) / 1_000_000.0
                    lastSeekMs = round(ms * 10.0) / 10.0
                    notifyAll { it.onSeekCompleted(lastSeekMs) }
                }
            }
            MPV.mpvEvent.MPV_EVENT_END_FILE -> {
                hasVideo = false
                val reason = try { data.get("reason")?.asInt()?.toInt() } catch (_: Throwable) { null }
                    ?: try { data.asInt()?.toInt() } catch (_: Throwable) { null }
                    ?: 0
                val isEof = reason == 0
                if (reason == 2 || reason == 4) hasMedia = false
                if (reason == 4) notifyAll { it.onFileLoadFailed() }
                notifyAll { it.onFileEnded(isEof) }
            }
        }
    }

    private inline fun notifyAll(crossinline action: (Listener) -> Unit) {
        mainHandler.post {
            for (l in listeners) {
                try { action(l) } catch (_: Throwable) {}
            }
        }
    }
}
