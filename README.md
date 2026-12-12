# LiteVLC for Android

An ultra-fast, lightweight, native Android media player powered by **`libmpv` (OpenGL ES + MediaCodec HW Decode)** — built to bring 100% feature parity with [LiteVLC for Windows](https://github.com/ahm-sayed/LiteVLC) plus native mobile gestures, Background Audio, and Picture-in-Picture.

## Highlights

- **Ultra-Fast & Lightweight**: Native Kotlin + XML ViewBinding (no heavy webviews or Compose bloat) with lean per-ABI signed APKs (`arm64-v8a` ~26 MB).
- **Zero-Lag Seeking**: 70ms leading+trailing live seek coalescing + 48 MiB RAM demuxer cache (`20s` readahead) + Fast Seek (`hr-seek=no`) for instant ±10s double-tap skips and scrubbing without audio dropouts.
- **Loud, Crisp Audio (`0–200%`)**: Zero-latency `acompressor` + `alimiter` Boost filter (~5ms latency), smart `audio-stream-silence` release on pause, and automatic `ao-reload` recovery after long pauses or headphone disconnects.
- **Native Arabic & Unicode Subtitles**: Full HarfBuzz + FriBidi shaping, automatic `Windows-1256` Arabic encoding detection, live subtitle delay/speed controls, and 1-tap permanent `.srt` save.
- **Automatic Speech-Band Subtitle Auto-Sync**:
  - Dedicated per-video **`Sync`** pill + **`Auto: ON/OFF`** toggle.
  - Native Android `MediaExtractor` + `MediaCodec` + 300–1800 Hz Biquad Bandpass Voice Activity Detection + parabolic cross-correlation across `[-90s..+90s]` and `23.976 ↔ 25 fps` speed drift.
  - Works on both external `.srt`/`.ass`/`.vtt` files and embedded MKV/MP4 tracks.
- **Smart Online Subtitle Search**: 64-bit OpenSubtitles MovieHash + Cinemeta IMDB resolver + OpenSubtitles REST & v3 + live `MediaProbeInfo` scoring + 1-click **Auto-Find & Sync**.
- **Playlist Drawer + Mix**: Slide-over drawer with **`Mix`** (Fisher-Yates in-place shuffle without interrupting playback), `Loop: Off / All / One`, add/reorder/remove, and full VLC `.xspf` / `.m3u8` load & save.
- **Lossless Video/Audio Trimmer**: Instant keyframe-accurate clip cutting using Android `MediaExtractor` + `MediaMuxer` saved directly to `Movies/LiteVLC` or `Music/LiteVLC`.
- **Native Android UX**:
  - Double-tap Left/Right (`-10s` / `+10s`), Double-tap Center (`Play/Pause`), Vertical Swipe Left (`Brightness`), Vertical Swipe Right (`Volume 0–200%`), Horizontal Swipe (`Live Seek`).
  - **Screen Lock**, **Rotate**, **Picture-in-Picture (PiP)**, **Background Audio** foreground service with Media Notification controls, solid obsidian **Audio Now-Playing** stage, **Performance HUD**, and **Screenshots** (`Pictures/LiteVLC`).
- **Built-In GitHub Auto-Updater**: Always checks the highest SemVer release on `ahm-sayed/LiteVLC-Android`, selects the exact CPU ABI APK (`arm64-v8a`, `armeabi-v7a`, or `universal`), and launches Android's installer via `FileProvider`.

## Download

Grab the latest signed APK from [**Releases**](https://github.com/ahm-sayed/LiteVLC-Android/releases/latest):

| APK | Recommended For |
| --- | --- |
| `LiteVLC-Android-v1.1.0-arm64-v8a.apk` | **Recommended** — All modern 64-bit Android phones (~26.5 MB) |
| `LiteVLC-Android-v1.1.0-armeabi-v7a.apk` | Older 32-bit Android phones (~25.2 MB) |
| `LiteVLC-Android-v1.1.0-universal.apk` | Universal all-ABI APK (phones, tablets, emulators) |

## Building from Source

Requires Android SDK (API 36) and JDK 17:

```powershell
$env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr'
.\gradlew.bat testDebugUnitTest assembleRelease
```

> Release signing expects `keystore/litevlc-release.jks` (excluded from Git). Without a release keystore, build debug APKs with `.\gradlew.bat assembleDebug`.
