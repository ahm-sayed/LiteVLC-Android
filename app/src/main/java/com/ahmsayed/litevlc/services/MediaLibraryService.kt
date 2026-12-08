package com.ahmsayed.litevlc.services

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.ahmsayed.litevlc.models.LibraryItem
import java.io.File
import java.net.URLDecoder

object MediaLibraryService {

    data class ResolvedMpvSource(
        val mpvPath: String,
        val directFilePath: String?,
        val displayName: String,
        val isLocal: Boolean
    )

    /**
     * Resolves any Android content:// URI, file:// URI, filesystem path, or network URL into
     * the cleanest source string for libmpv (preferring readable direct path for auto sidecar .srt,
     * falling back seamlessly to fdclose:// for Android scoped-storage SAF URIs!).
     */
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

        // Try direct readable file path first so libmpv's fuzzy external subtitle loader can see sibling .srt files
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

    @Suppress("DEPRECATION")
    fun scanVideos(context: Context): List<LibraryItem> {
        val list = mutableListOf<LibraryItem>()
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Video.Media.DATA
        )
        try {
            context.contentResolver.query(
                collection,
                projection,
                null,
                null,
                "${MediaStore.Video.Media.DATE_MODIFIED} DESC"
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val durCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                val sizeCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                val bucketCol = c.getColumnIndex(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
                val dataCol = c.getColumnIndex(MediaStore.Video.Media.DATA)

                while (c.moveToNext()) {
                    val id = c.getLong(idCol)
                    val contentUri = ContentUris.withAppendedId(collection, id).toString()
                    val name = c.getString(nameCol) ?: "Video"
                    val dur = c.getLong(durCol)
                    val size = c.getLong(sizeCol)
                    val bucket = if (bucketCol >= 0) (c.getString(bucketCol) ?: "Videos") else "Videos"
                    val path = if (dataCol >= 0) c.getString(dataCol) else null
                    list.add(
                        LibraryItem(
                            uri = contentUri,
                            filePath = path,
                            title = name,
                            folderName = bucket,
                            durationMs = dur,
                            sizeBytes = size,
                            isAudio = false
                        )
                    )
                }
            }
        } catch (_: Throwable) {
        }
        return list
    }

    @Suppress("DEPRECATION")
    fun scanAudio(context: Context): List<LibraryItem> {
        val list = mutableListOf<LibraryItem>()
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        }
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DATA
        )
        try {
            context.contentResolver.query(
                collection,
                projection,
                "${MediaStore.Audio.Media.DURATION} > 2000",
                null,
                "${MediaStore.Audio.Media.DATE_MODIFIED} DESC"
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val durCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val sizeCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                val albumCol = c.getColumnIndex(MediaStore.Audio.Media.ALBUM)
                val dataCol = c.getColumnIndex(MediaStore.Audio.Media.DATA)

                while (c.moveToNext()) {
                    val id = c.getLong(idCol)
                    val contentUri = ContentUris.withAppendedId(collection, id).toString()
                    val name = c.getString(nameCol) ?: "Audio"
                    val dur = c.getLong(durCol)
                    val size = c.getLong(sizeCol)
                    val album = if (albumCol >= 0) (c.getString(albumCol) ?: "Audio") else "Audio"
                    val path = if (dataCol >= 0) c.getString(dataCol) else null
                    list.add(
                        LibraryItem(
                            uri = contentUri,
                            filePath = path,
                            title = name,
                            folderName = album,
                            durationMs = dur,
                            sizeBytes = size,
                            isAudio = true
                        )
                    )
                }
            }
        } catch (_: Throwable) {
        }
        return list
    }
}
