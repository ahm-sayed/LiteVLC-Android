package com.ahmsayed.litevlc.services

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.widget.ImageView
import com.ahmsayed.litevlc.models.LibraryItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.WeakHashMap

/**
 * Lightweight, silky-smooth async video thumbnail & audio album-art loader with LRU memory cache.
 */
object ThumbnailLoader {
    private val cacheBytes = (Runtime.getRuntime().maxMemory() / 12L).coerceIn(8L * 1024L * 1024L, 28L * 1024L * 1024L).toInt()
    private val cache = object : LruCache<String, Bitmap>(cacheBytes) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(2))
    private val activeJobs = WeakHashMap<ImageView, Job>()
    private val failedKeys = java.util.Collections.synchronizedSet(HashSet<String>())

    fun load(context: Context, item: LibraryItem, imageView: ImageView, fallbackResId: Int) {
        val key = "${if (item.isAudio) "A" else "V"}:${item.filePath ?: item.uri}"
        imageView.tag = key
        activeJobs.remove(imageView)?.cancel()

        cache.get(key)?.let { bmp ->
            imageView.scaleType = ImageView.ScaleType.CENTER_CROP
            imageView.setPadding(0, 0, 0, 0)
            imageView.setImageBitmap(bmp)
            return
        }

        // Show crisp placeholder immediately
        imageView.scaleType = ImageView.ScaleType.CENTER_INSIDE
        val pad = (imageView.resources.displayMetrics.density * 14).toInt()
        imageView.setPadding(pad, pad, pad, pad)
        imageView.setImageResource(fallbackResId)

        if (key in failedKeys) return

        val appCtx = context.applicationContext
        val job = scope.launch {
            val bmp = try {
                if (item.isAudio) decodeAudioArt(appCtx, item) else decodeVideoThumb(appCtx, item)
            } catch (_: Throwable) {
                null
            }
            if (bmp != null) {
                cache.put(key, bmp)
                withContext(Dispatchers.Main) {
                    if (imageView.tag == key) {
                        imageView.scaleType = ImageView.ScaleType.CENTER_CROP
                        imageView.setPadding(0, 0, 0, 0)
                        imageView.setImageBitmap(bmp)
                    }
                }
            } else {
                failedKeys.add(key)
            }
        }
        activeJobs[imageView] = job
    }

    private fun decodeVideoThumb(context: Context, item: LibraryItem): Bitmap? {
        // 1. Ultra-fast OS thumbnail cache (Android 10+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && item.uri.startsWith("content://", true)) {
            try {
                return context.contentResolver.loadThumbnail(Uri.parse(item.uri), Size(320, 180), null)
            } catch (_: Throwable) {}
        }

        // 2. Direct file path via ThumbnailUtils / MediaMetadataRetriever
        val path = item.filePath?.takeIf { File(it).canRead() }
        if (path != null) {
            try {
                val bmp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ThumbnailUtils.createVideoThumbnail(File(path), Size(320, 180), null)
                } else {
                    @Suppress("DEPRECATION")
                    ThumbnailUtils.createVideoThumbnail(path, MediaStore.Images.Thumbnails.MINI_KIND)
                }
                if (bmp != null) return bmp
            } catch (_: Throwable) {}

            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(path)
                val frame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    mmr.getScaledFrameAtTime(2_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 320, 180)
                } else {
                    mmr.getFrameAtTime(2_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                }
                if (frame != null) return frame
            } catch (_: Throwable) {
            } finally {
                try { mmr.release() } catch (_: Throwable) {}
            }
        }

        // 3. Content URI fallback via MediaMetadataRetriever
        if (item.uri.startsWith("content://", true)) {
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(context, Uri.parse(item.uri))
                val frame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    mmr.getScaledFrameAtTime(2_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 320, 180)
                } else {
                    mmr.getFrameAtTime(2_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                }
                if (frame != null) return frame
            } catch (_: Throwable) {
            } finally {
                try { mmr.release() } catch (_: Throwable) {}
            }
        }
        return null
    }

    private fun decodeAudioArt(context: Context, item: LibraryItem): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && item.uri.startsWith("content://", true)) {
            try {
                return context.contentResolver.loadThumbnail(Uri.parse(item.uri), Size(160, 160), null)
            } catch (_: Throwable) {}
        }

        val mmr = MediaMetadataRetriever()
        return try {
            val path = item.filePath?.takeIf { File(it).canRead() }
            if (path != null) mmr.setDataSource(path)
            else if (item.uri.startsWith("content://", true)) mmr.setDataSource(context, Uri.parse(item.uri))
            else return null

            val pic = mmr.embeddedPicture ?: return null
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(pic, 0, pic.size, opts)
            var sample = 1
            while (opts.outWidth / sample > 240 || opts.outHeight / sample > 240) sample *= 2
            val decOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(pic, 0, pic.size, decOpts)
        } catch (_: Throwable) {
            null
        } finally {
            try { mmr.release() } catch (_: Throwable) {}
        }
    }
}
