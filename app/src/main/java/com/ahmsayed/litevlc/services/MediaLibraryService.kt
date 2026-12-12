package com.ahmsayed.litevlc.services

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import com.ahmsayed.litevlc.models.LibraryItem
import com.ahmsayed.litevlc.models.MediaFolder
import java.io.File
import java.net.URLDecoder
import java.util.ArrayDeque
import java.util.Locale

object MediaLibraryService {

    val VIDEO_EXTENSIONS = setOf(
        "mp4", "mkv", "avi", "mov", "webm", "flv", "wmv", "ts", "m2ts", "mts",
        "m4v", "3gp", "3g2", "mpg", "mpeg", "vob", "ogv", "rmvb", "asf", "divx", "f4v"
    )

    val AUDIO_EXTENSIONS = setOf(
        "mp3", "m4a", "aac", "flac", "wav", "ogg", "opus", "wma", "amr", "m4b",
        "aiff", "alac", "ac3", "eac3", "oga", "mka"
    )

    private val SKIP_DIR_NAMES = setOf(
        "ringtones", "notifications", "alarms", "cache", "tmp", "temp", ".thumbnails",
        ".trash", ".trashed", "lost.dir", "obb", "data", "system"
    )

    private val ALWAYS_SCAN_DIRS = setOf(
        "download", "downloads", "movies", "video", "videos", "music", "audio",
        "dcim", "whatsapp", "telegram", "podcasts", "audiobooks", "recordings", "snaptube", "vidmate"
    )

    data class ResolvedMpvSource(
        val mpvPath: String,
        val directFilePath: String?,
        val displayName: String,
        val isLocal: Boolean
    )

    data class ScanResult(
        val videos: List<LibraryItem>,
        val audio: List<LibraryItem>
    )

    // ==================== PERMISSION HELPERS ====================

    fun hasAllFilesAccess(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()
    }

    fun requiredRuntimePermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    fun hasFullMediaPermissions(context: Context): Boolean {
        if (hasAllFilesAccess()) return true
        return requiredRuntimePermissions().all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun hasAnyMediaPermission(context: Context): Boolean {
        if (hasAllFilesAccess()) return true
        if (requiredRuntimePermissions().any {
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
            }
        ) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
                ) == PackageManager.PERMISSION_GRANTED
            ) return true
        }
        return false
    }

    fun isPartialAccessOnly(context: Context): Boolean {
        if (hasAllFilesAccess()) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        val partial = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        ) == PackageManager.PERMISSION_GRANTED
        val fullVideo = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_MEDIA_VIDEO
        ) == PackageManager.PERMISSION_GRANTED
        return partial && !fullVideo
    }

    // ==================== MPV SOURCE RESOLUTION ====================

    fun resolveForMpv(context: Context, uriOrPath: String, fallbackTitle: String? = null): ResolvedMpvSource {
        if (uriOrPath.startsWith("http://", true) ||
            uriOrPath.startsWith("https://", true) ||
            uriOrPath.startsWith("rtsp://", true) ||
            uriOrPath.startsWith("rtmp://", true)
        ) {
            return ResolvedMpvSource(
                mpvPath = uriOrPath,
                directFilePath = null,
                displayName = fallbackTitle?.takeIf { it.isNotBlank() } ?: uriOrPath,
                isLocal = false
            )
        }

        if (uriOrPath.startsWith("file://", true)) {
            val decoded = try {
                Uri.parse(uriOrPath).path ?: URLDecoder.decode(uriOrPath.removePrefix("file://"), "UTF-8")
            } catch (_: Throwable) {
                uriOrPath.removePrefix("file://")
            }
            val file = File(decoded)
            return ResolvedMpvSource(
                mpvPath = decoded,
                directFilePath = decoded.takeIf { file.exists() && file.canRead() },
                displayName = fallbackTitle?.takeIf { it.isNotBlank() } ?: file.name,
                isLocal = true
            )
        }

        if (!uriOrPath.startsWith("content://", true)) {
            val file = File(uriOrPath)
            return ResolvedMpvSource(
                mpvPath = uriOrPath,
                directFilePath = uriOrPath.takeIf { file.exists() && file.canRead() },
                displayName = fallbackTitle?.takeIf { it.isNotBlank() } ?: file.name,
                isLocal = true
            )
        }

        val uri = Uri.parse(uriOrPath)
        val displayName = queryDisplayName(context, uri)
            ?: fallbackTitle?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')
            ?: "Media"

        // Prefer readable direct path so libmpv automatically loads sibling .srt subtitle files
        val directPath = queryDirectFilePath(context, uri)?.takeIf { File(it).exists() && File(it).canRead() }
        if (directPath != null) {
            return ResolvedMpvSource(
                mpvPath = directPath,
                directFilePath = directPath,
                displayName = displayName,
                isLocal = true
            )
        }

        // Scoped Storage / SAF universal path: hand off detached FD to libmpv via fdclose://
        val pfd = try {
            context.contentResolver.openFileDescriptor(uri, "r")
        } catch (_: Throwable) {
            null
        }
        val mpvPath = if (pfd != null) "fdclose://${pfd.detachFd()}" else uriOrPath
        return ResolvedMpvSource(
            mpvPath = mpvPath,
            directFilePath = null,
            displayName = displayName,
            isLocal = true
        )
    }

    fun queryDisplayName(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Throwable) {
            null
        }
    }

    @Suppress("DEPRECATION")
    fun queryDirectFilePath(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(MediaStore.MediaColumns.DATA)
                    if (idx >= 0) c.getString(idx) else null
                } else null
            }
        } catch (_: Throwable) {
            null
        }
    }

    // ==================== DUAL MEDIASTORE + FILESYSTEM SCANNER ====================

    fun scanAllMedia(context: Context): ScanResult {
        val videoMap = LinkedHashMap<String, LibraryItem>()
        val audioMap = LinkedHashMap<String, LibraryItem>()

        // 1. Query MediaStore Video & Audio (safe columns — never crashes on OEM ROMs)
        for (item in queryMediaStoreVideos(context)) {
            mergeItem(videoMap, item)
        }
        for (item in queryMediaStoreAudio(context)) {
            mergeItem(audioMap, item)
        }

        // 2. Query MediaStore.Files to catch MKV/AVI/FLV/TS/OPUS/FLAC uncategorized by MediaStore
        queryMediaStoreFilesFallback(context, videoMap, audioMap)

        // 3. Direct filesystem walk (catches Downloads, Telegram, WhatsApp, Movies, SD cards, MKVs immediately!)
        val roots = collectReadableStorageRoots(context)
        for (root in roots) {
            scanDirectoryTree(root, videoMap, audioMap)
        }

        val sortedVideos = videoMap.values.sortedByDescending { it.dateModifiedSec }
        val sortedAudio = audioMap.values.sortedByDescending { it.dateModifiedSec }
        return ScanResult(sortedVideos, sortedAudio)
    }

    fun scanVideos(context: Context): List<LibraryItem> = scanAllMedia(context).videos

    fun scanAudio(context: Context): List<LibraryItem> = scanAllMedia(context).audio

    fun groupIntoFolders(items: List<LibraryItem>): List<MediaFolder> {
        val grouped = LinkedHashMap<String, MutableList<LibraryItem>>()
        val names = HashMap<String, String>()
        for (item in items) {
            val key = item.folderPath.ifBlank { item.folderName }.lowercase(Locale.US)
            grouped.getOrPut(key) { mutableListOf() }.add(item)
            if (key !in names) names[key] = item.folderName.ifBlank { "Device Storage" }
        }
        return grouped.entries.map { (key, list) ->
            MediaFolder(
                name = names[key] ?: "Folder",
                path = list.firstOrNull()?.folderPath ?: key,
                items = list
            )
        }.sortedByDescending { it.latestItem?.dateModifiedSec ?: 0L }
    }

    internal fun classifyExtension(fileName: String): Int {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        if (ext.isEmpty() || ext == fileName.lowercase(Locale.US)) return 0
        return when (ext) {
            in VIDEO_EXTENSIONS -> 1
            in AUDIO_EXTENSIONS -> 2
            else -> 0
        }
    }

    internal fun dedupeKey(filePath: String?, uri: String): String {
        val p = filePath?.trim()
        if (!p.isNullOrEmpty()) return p.replace('\\', '/').lowercase(Locale.US)
        return uri.trim().lowercase(Locale.US)
    }

    internal fun mergeItem(target: MutableMap<String, LibraryItem>, candidate: LibraryItem) {
        val key = dedupeKey(candidate.filePath, candidate.uri)
        val existing = target[key]
        if (existing == null) {
            target[key] = candidate
            return
        }
        // Merge best fields from both MediaStore and Filesystem records
        val bestUri = if (existing.uri.startsWith("content://", true)) existing.uri else candidate.uri
        val bestPath = existing.filePath?.takeIf { it.isNotBlank() } ?: candidate.filePath
        val bestDur = if (existing.durationMs > 0L) existing.durationMs else candidate.durationMs
        val bestSize = if (existing.sizeBytes > 0L) existing.sizeBytes else candidate.sizeBytes
        val bestArtist = existing.artist.ifBlank { candidate.artist }
        val bestAlbumId = if (existing.albumId > 0L) existing.albumId else candidate.albumId
        val bestMod = maxOf(existing.dateModifiedSec, candidate.dateModifiedSec)
        val bestFolder = existing.folderName.ifBlank { candidate.folderName }
        val bestFolderPath = existing.folderPath.ifBlank { candidate.folderPath }
        target[key] = existing.copy(
            uri = bestUri,
            filePath = bestPath,
            durationMs = bestDur,
            sizeBytes = bestSize,
            artist = bestArtist,
            albumId = bestAlbumId,
            dateModifiedSec = bestMod,
            folderName = bestFolder,
            folderPath = bestFolderPath
        )
    }

    @Suppress("DEPRECATION")
    private fun queryMediaStoreVideos(context: Context): List<LibraryItem> {
        val list = mutableListOf<LibraryItem>()
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        val projection = mutableListOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Video.Media.DATE_MODIFIED,
            MediaStore.Video.Media.DATA
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            projection.add(MediaStore.Video.Media.RELATIVE_PATH)
        }

        try {
            context.contentResolver.query(
                collection,
                projection.toTypedArray(),
                null,
                null,
                "${MediaStore.Video.Media.DATE_MODIFIED} DESC"
            )?.use { c ->
                val idCol = c.getColumnIndex(MediaStore.Video.Media._ID)
                val nameCol = c.getColumnIndex(MediaStore.Video.Media.DISPLAY_NAME)
                val durCol = c.getColumnIndex(MediaStore.Video.Media.DURATION)
                val sizeCol = c.getColumnIndex(MediaStore.Video.Media.SIZE)
                val bucketCol = c.getColumnIndex(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
                val modCol = c.getColumnIndex(MediaStore.Video.Media.DATE_MODIFIED)
                val dataCol = c.getColumnIndex(MediaStore.Video.Media.DATA)
                val relCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    c.getColumnIndex(MediaStore.Video.Media.RELATIVE_PATH)
                } else -1

                if (idCol < 0) return list
                while (c.moveToNext()) {
                    val id = c.getLong(idCol)
                    val path = if (dataCol >= 0) c.getString(dataCol) else null
                    val size = if (sizeCol >= 0) c.getLong(sizeCol) else 0L
                    if (size in 1L..8191L) continue
                    if (isHiddenOrAppCachePath(path)) continue

                    val name = (if (nameCol >= 0) c.getString(nameCol) else null)
                        ?: path?.substringAfterLast('/')
                        ?: "Video"
                    if (name.startsWith(".trashed", ignoreCase = true) || name.startsWith(".")) continue

                    val dur = if (durCol >= 0) c.getLong(durCol) else 0L
                    val mod = if (modCol >= 0) c.getLong(modCol) else 0L
                    val relPath = if (relCol >= 0) c.getString(relCol).orEmpty() else ""
                    val folder = (if (bucketCol >= 0) c.getString(bucketCol) else null)
                        ?.takeIf { it.isNotBlank() }
                        ?: extractFolderName(path, relPath, "Videos")
                    val folderPath = path?.substringBeforeLast('/', "") ?: relPath.trimEnd('/')

                    list.add(
                        LibraryItem(
                            uri = ContentUris.withAppendedId(collection, id).toString(),
                            filePath = path,
                            title = name,
                            folderName = folder,
                            durationMs = dur,
                            sizeBytes = size,
                            isAudio = false,
                            dateModifiedSec = mod,
                            folderPath = folderPath
                        )
                    )
                }
            }
        } catch (_: Throwable) {
        }
        return list
    }

    @Suppress("DEPRECATION")
    private fun queryMediaStoreAudio(context: Context): List<LibraryItem> {
        val list = mutableListOf<LibraryItem>()
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        }
        val projection = mutableListOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.ALBUM_ID,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.DATE_MODIFIED,
            MediaStore.Audio.Media.IS_RINGTONE,
            MediaStore.Audio.Media.IS_NOTIFICATION,
            MediaStore.Audio.Media.IS_ALARM,
            MediaStore.Audio.Media.DATA
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            projection.add(MediaStore.Audio.Media.RELATIVE_PATH)
        }

        try {
            context.contentResolver.query(
                collection,
                projection.toTypedArray(),
                null,
                null,
                "${MediaStore.Audio.Media.DATE_MODIFIED} DESC"
            )?.use { c ->
                val idCol = c.getColumnIndex(MediaStore.Audio.Media._ID)
                val nameCol = c.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME)
                val titleCol = c.getColumnIndex(MediaStore.Audio.Media.TITLE)
                val artistCol = c.getColumnIndex(MediaStore.Audio.Media.ARTIST)
                val albumCol = c.getColumnIndex(MediaStore.Audio.Media.ALBUM)
                val albumIdCol = c.getColumnIndex(MediaStore.Audio.Media.ALBUM_ID)
                val durCol = c.getColumnIndex(MediaStore.Audio.Media.DURATION)
                val sizeCol = c.getColumnIndex(MediaStore.Audio.Media.SIZE)
                val modCol = c.getColumnIndex(MediaStore.Audio.Media.DATE_MODIFIED)
                val ringCol = c.getColumnIndex(MediaStore.Audio.Media.IS_RINGTONE)
                val notifCol = c.getColumnIndex(MediaStore.Audio.Media.IS_NOTIFICATION)
                val alarmCol = c.getColumnIndex(MediaStore.Audio.Media.IS_ALARM)
                val dataCol = c.getColumnIndex(MediaStore.Audio.Media.DATA)
                val relCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    c.getColumnIndex(MediaStore.Audio.Media.RELATIVE_PATH)
                } else -1

                if (idCol < 0) return list
                while (c.moveToNext()) {
                    val id = c.getLong(idCol)
                    val path = if (dataCol >= 0) c.getString(dataCol) else null
                    val size = if (sizeCol >= 0) c.getLong(sizeCol) else 0L
                    val dur = if (durCol >= 0) c.getLong(durCol) else 0L
                    val isSystemTone = (if (ringCol >= 0) c.getInt(ringCol) else 0) != 0 ||
                        (if (notifCol >= 0) c.getInt(notifCol) else 0) != 0 ||
                        (if (alarmCol >= 0) c.getInt(alarmCol) else 0) != 0

                    // Skip system notification/alarm blips and tiny < 16 KB UI sounds, but NEVER drop real music with dur == 0!
                    if (isSystemTone && !isUserMediaFolder(path)) continue
                    if (size in 1L..16_383L) continue
                    if (dur in 1L..1_500L && size < 40_000L) continue
                    if (isHiddenOrAppCachePath(path)) continue

                    val displayName = (if (nameCol >= 0) c.getString(nameCol) else null)
                        ?: path?.substringAfterLast('/')
                        ?: (if (titleCol >= 0) c.getString(titleCol) else null)
                        ?: "Audio"
                    if (displayName.startsWith(".trashed", ignoreCase = true) || displayName.startsWith(".")) continue

                    val rawArtist = (if (artistCol >= 0) c.getString(artistCol) else null).orEmpty()
                    val artist = if (rawArtist.equals("<unknown>", true)) "" else rawArtist.trim()
                    val rawAlbum = (if (albumCol >= 0) c.getString(albumCol) else null).orEmpty()
                    val relPath = if (relCol >= 0) c.getString(relCol).orEmpty() else ""
                    val folder = extractFolderName(path, relPath, rawAlbum.ifBlank { "Music" })
                    val folderPath = path?.substringBeforeLast('/', "") ?: relPath.trimEnd('/')
                    val albumId = if (albumIdCol >= 0) c.getLong(albumIdCol) else 0L
                    val mod = if (modCol >= 0) c.getLong(modCol) else 0L

                    list.add(
                        LibraryItem(
                            uri = ContentUris.withAppendedId(collection, id).toString(),
                            filePath = path,
                            title = displayName,
                            folderName = folder,
                            durationMs = dur,
                            sizeBytes = size,
                            isAudio = true,
                            artist = artist,
                            albumId = albumId,
                            dateModifiedSec = mod,
                            folderPath = folderPath
                        )
                    )
                }
            }
        } catch (_: Throwable) {
        }
        return list
    }

    @Suppress("DEPRECATION")
    private fun queryMediaStoreFilesFallback(
        context: Context,
        videoMap: MutableMap<String, LibraryItem>,
        audioMap: MutableMap<String, LibraryItem>
    ) {
        val collection = MediaStore.Files.getContentUri("external")
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.SIZE,
            MediaStore.Files.FileColumns.DATE_MODIFIED,
            MediaStore.Files.FileColumns.DATA
        )
        try {
            context.contentResolver.query(
                collection,
                projection,
                "${MediaStore.Files.FileColumns.SIZE} > 16384",
                null,
                "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC"
            )?.use { c ->
                val idCol = c.getColumnIndex(MediaStore.Files.FileColumns._ID)
                val nameCol = c.getColumnIndex(MediaStore.Files.FileColumns.DISPLAY_NAME)
                val sizeCol = c.getColumnIndex(MediaStore.Files.FileColumns.SIZE)
                val modCol = c.getColumnIndex(MediaStore.Files.FileColumns.DATE_MODIFIED)
                val dataCol = c.getColumnIndex(MediaStore.Files.FileColumns.DATA)
                if (idCol < 0) return

                while (c.moveToNext()) {
                    val path = if (dataCol >= 0) c.getString(dataCol) else null
                    val name = (if (nameCol >= 0) c.getString(nameCol) else null)
                        ?: path?.substringAfterLast('/')
                        ?: continue
                    if (name.startsWith(".")) continue
                    val kind = classifyExtension(name)
                    if (kind == 0) continue
                    if (isHiddenOrAppCachePath(path)) continue

                    val id = c.getLong(idCol)
                    val size = if (sizeCol >= 0) c.getLong(sizeCol) else 0L
                    val mod = if (modCol >= 0) c.getLong(modCol) else 0L
                    val folder = extractFolderName(path, "", if (kind == 1) "Videos" else "Music")
                    val folderPath = path?.substringBeforeLast('/', "") ?: ""
                    val contentUri = ContentUris.withAppendedId(collection, id).toString()

                    val item = LibraryItem(
                        uri = contentUri,
                        filePath = path,
                        title = name,
                        folderName = folder,
                        durationMs = 0L,
                        sizeBytes = size,
                        isAudio = (kind == 2),
                        dateModifiedSec = mod,
                        folderPath = folderPath
                    )
                    if (kind == 1) mergeItem(videoMap, item) else mergeItem(audioMap, item)
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun collectReadableStorageRoots(context: Context): List<File> {
        val roots = LinkedHashSet<File>()
        try {
            val primary = Environment.getExternalStorageDirectory()
            if (primary != null && primary.exists() && primary.canRead()) {
                roots.add(primary)
            }
        } catch (_: Throwable) {}

        // Also detect removable SD cards from externalFilesDirs (/storage/XXXX-XXXX/Android/data/...)
        try {
            for (ext in context.getExternalFilesDirs(null)) {
                val p = ext?.absolutePath ?: continue
                val idx = p.indexOf("/Android/")
                if (idx > 0) {
                    val volRoot = File(p.substring(0, idx))
                    if (volRoot.exists() && volRoot.canRead()) roots.add(volRoot)
                }
            }
        } catch (_: Throwable) {}

        return roots.toList()
    }

    private fun scanDirectoryTree(
        root: File,
        videoMap: MutableMap<String, LibraryItem>,
        audioMap: MutableMap<String, LibraryItem>
    ) {
        val queue = ArrayDeque<Pair<File, Int>>()
        queue.add(root to 0)
        var visitedDirs = 0

        while (queue.isNotEmpty() && visitedDirs < 600) {
            val (dir, depth) = queue.removeFirst()
            if (depth > 6) continue
            visitedDirs++

            val children = try {
                dir.listFiles()
            } catch (_: Throwable) {
                null
            } ?: continue

            val dirNameLow = dir.name.lowercase(Locale.US)
            if (depth > 0 && dirNameLow !in ALWAYS_SCAN_DIRS) {
                val hasNoMedia = children.any { it.name.equals(".nomedia", ignoreCase = true) }
                if (hasNoMedia) continue
            }

            for (child in children) {
                val name = child.name
                if (name.startsWith(".")) continue
                if (child.isDirectory) {
                    val low = name.lowercase(Locale.US)
                    if (low in SKIP_DIR_NAMES) continue
                    // Skip Android/data & Android/obb, but ALLOW Android/media (WhatsApp/Telegram live there on Android 11+!)
                    if (dirNameLow == "android" && low != "media") continue
                    queue.add(child to (depth + 1))
                } else if (child.isFile) {
                    val kind = classifyExtension(name)
                    if (kind == 0) continue
                    val len = child.length()
                    if (len < 16_384L) continue
                    val path = child.absolutePath
                    val parentName = child.parentFile?.name?.takeIf { it.isNotBlank() } ?: "Storage"
                    val parentPath = child.parentFile?.absolutePath.orEmpty()
                    val modSec = child.lastModified() / 1000L
                    val item = LibraryItem(
                        uri = Uri.fromFile(child).toString(),
                        filePath = path,
                        title = name,
                        folderName = parentName,
                        durationMs = 0L,
                        sizeBytes = len,
                        isAudio = (kind == 2),
                        dateModifiedSec = modSec,
                        folderPath = parentPath
                    )
                    if (kind == 1) mergeItem(videoMap, item) else mergeItem(audioMap, item)
                }
            }
        }
    }

    private fun isHiddenOrAppCachePath(path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        val low = path.lowercase(Locale.US)
        if (low.contains("/android/data/") || low.contains("/android/obb/")) return true
        if (low.contains("/.thumbnails/") || low.contains("/.trash")) return true
        return false
    }

    private fun isUserMediaFolder(path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        val low = path.lowercase(Locale.US)
        return ALWAYS_SCAN_DIRS.any { low.contains("/$it/") }
    }

    private fun extractFolderName(path: String?, relativePath: String, fallback: String): String {
        if (!path.isNullOrBlank()) {
            val parent = File(path).parentFile?.name
            if (!parent.isNullOrBlank() && parent != "0" && parent != "emulated") return parent
        }
        if (relativePath.isNotBlank()) {
            val clean = relativePath.trimEnd('/').substringAfterLast('/')
            if (clean.isNotBlank()) return clean
        }
        return fallback
    }
}
