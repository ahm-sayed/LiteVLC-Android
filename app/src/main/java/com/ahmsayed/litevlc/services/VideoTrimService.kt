package com.ahmsayed.litevlc.services

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.max

/**
 * Non-destructive, lossless, ultra-fast Android clip trimmer powered by native MediaExtractor + MediaMuxer.
 * Never modifies the original video; saves new trimmed clips cleanly into Movies/LiteVLC (or Music/LiteVLC)
 * via MediaStore so they appear immediately in the device's Gallery!
 */
object VideoTrimService {

    data class TrimResult(
        val displayName: String,
        val savedLocation: String
    )

    suspend fun trimClip(
        context: Context,
        inputUriOrPath: String,
        baseTitle: String,
        startSeconds: Double,
        endSeconds: Double,
        onProgress: (Float) -> Unit
    ): TrimResult = withContext(Dispatchers.IO) {
        require(endSeconds > startSeconds + 0.1) { "End time must be greater than start time." }

        val startUs = (startSeconds * 1_000_000.0).toLong().coerceAtLeast(0L)
        val endUs = (endSeconds * 1_000_000.0).toLong()
        val spanUs = max(1L, endUs - startUs)

        val extractor = MediaExtractor()
        var inPfd: android.os.ParcelFileDescriptor? = null
        var muxer: MediaMuxer? = null
        val tempOut = File(context.cacheDir, "trim_${System.currentTimeMillis()}.mp4")

        try {
            var rotationDeg = 0
            val mmr = MediaMetadataRetriever()
            try {
                if (inputUriOrPath.startsWith("content://", true)) {
                    mmr.setDataSource(context, Uri.parse(inputUriOrPath))
                } else {
                    mmr.setDataSource(inputUriOrPath)
                }
                rotationDeg = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            } catch (_: Throwable) {
            } finally {
                try { mmr.release() } catch (_: Throwable) {}
            }

            if (inputUriOrPath.startsWith("content://", true)) {
                inPfd = context.contentResolver.openFileDescriptor(Uri.parse(inputUriOrPath), "r")
                    ?: throw IllegalStateException("Cannot read input media.")
                extractor.setDataSource(inPfd.fileDescriptor)
            } else {
                extractor.setDataSource(inputUriOrPath)
            }

            muxer = MediaMuxer(tempOut.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (rotationDeg != 0) muxer.setOrientationHint(rotationDeg)

            val trackIndexMap = HashMap<Int, Int>()
            var hasVideo = false
            var maxBufferSize = 512 * 1024

            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    try {
                        val dstTrack = muxer.addTrack(fmt)
                        trackIndexMap[i] = dstTrack
                        extractor.selectTrack(i)
                        if (mime.startsWith("video/")) hasVideo = true
                        if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                            maxBufferSize = max(maxBufferSize, fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                        }
                    } catch (_: Throwable) {
                        // Skip tracks incompatible with MP4 muxer (e.g. subtitle/unsupported codec)
                    }
                }
            }

            if (trackIndexMap.isEmpty()) {
                throw IllegalStateException("This file's codec cannot be losslessly muxed into MP4.")
            }

            muxer.start()
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val buffer = ByteBuffer.allocate(maxBufferSize.coerceIn(256 * 1024, 4 * 1024 * 1024))
            val info = MediaCodec.BufferInfo()
            var firstPtsUs = -1L

            while (true) {
                if (Thread.currentThread().isInterrupted) throw CancellationException()

                info.offset = 0
                info.size = extractor.readSampleData(buffer, 0)
                if (info.size < 0) break

                val samplePtsUs = extractor.sampleTime
                if (samplePtsUs > endUs) break

                val srcTrack = extractor.sampleTrackIndex
                val dstTrack = trackIndexMap[srcTrack]
                if (dstTrack != null) {
                    if (firstPtsUs < 0L) firstPtsUs = samplePtsUs
                    info.presentationTimeUs = max(0L, samplePtsUs - firstPtsUs)
                    info.flags = extractor.sampleFlags
                    muxer.writeSampleData(dstTrack, buffer, info)
                    val pct = ((samplePtsUs - startUs).toFloat() / spanUs.toFloat()).coerceIn(0f, 0.98f)
                    onProgress(pct)
                }

                extractor.advance()
            }

            muxer.stop()
            muxer.release()
            muxer = null

            val cleanBase = baseTitle.substringBeforeLast('.').replace(Regex("""[^\w\-. ]+"""), "_").trim().ifBlank { "LiteVLC_Clip" }
            val ext = if (hasVideo) "mp4" else "m4a"
            val outName = "${cleanBase}_clip_${System.currentTimeMillis() % 100000}.$ext"
            val savedPath = publishToGallery(context, tempOut, outName, hasVideo)
            onProgress(1f)
            TrimResult(outName, savedPath)
        } finally {
            try { muxer?.release() } catch (_: Throwable) {}
            try { extractor.release() } catch (_: Throwable) {}
            try { inPfd?.close() } catch (_: Throwable) {}
            try { tempOut.delete() } catch (_: Throwable) {}
        }
    }

    private fun publishToGallery(context: Context, tempFile: File, fileName: String, isVideo: Boolean): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = if (isVideo) {
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            }
            val relPath = if (isVideo) "${Environment.DIRECTORY_MOVIES}/LiteVLC" else "${Environment.DIRECTORY_MUSIC}/LiteVLC"
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, if (isVideo) "video/mp4" else "audio/mp4")
                put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(collection, values)
                ?: throw IllegalStateException("Failed to save clip into MediaStore.")
            context.contentResolver.openOutputStream(uri)?.use { out ->
                tempFile.inputStream().use { it.copyTo(out) }
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            context.contentResolver.update(uri, values, null, null)
            return "$relPath/$fileName"
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(
                    if (isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_MUSIC
                ),
                "LiteVLC"
            ).apply { mkdirs() }
            val dest = File(dir, fileName)
            tempFile.copyTo(dest, overwrite = true)
            return dest.absolutePath
        }
    }
}
