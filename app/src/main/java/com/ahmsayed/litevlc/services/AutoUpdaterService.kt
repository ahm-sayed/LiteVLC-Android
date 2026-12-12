package com.ahmsayed.litevlc.services

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.ahmsayed.litevlc.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

data class SemVer(val major: Int, val minor: Int, val patch: Int) : Comparable<SemVer> {
    override fun compareTo(other: SemVer): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        return patch.compareTo(other.patch)
    }

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        fun parse(raw: String?): SemVer? {
            if (raw.isNullOrBlank()) return null
            val clean = raw.trim().trimStart('v', 'V').substringBefore('-').substringBefore('+')
            val parts = clean.split('.')
            val maj = parts.getOrNull(0)?.toIntOrNull() ?: return null
            val min = parts.getOrNull(1)?.toIntOrNull() ?: 0
            val pat = parts.getOrNull(2)?.toIntOrNull() ?: 0
            return SemVer(maj, min, pat)
        }
    }
}

data class UpdateCheckResult(
    val updateAvailable: Boolean,
    val currentVersion: SemVer,
    val latestVersion: SemVer,
    val tagName: String = "",
    val releaseNotes: String = "",
    val apkUrl: String = "",
    val apkFileName: String = "",
    val apkSizeBytes: Long = 0L,
    val errorMessage: String? = null
)

/**
 * GitHub Auto-Updater for LiteVLC-Android (same seamless flow as LiteVLC Windows):
 * - Always queries the full recent GitHub releases list with strict no-cache headers and picks strictly highest SemVer.
 * - Automatically matches the phone's CPU ABI (arm64-v8a / armeabi-v7a / x86_64) or universal APK.
 * - Handles cross-host GitHub CDN redirects cleanly, downloads with live MB/% progress, checks Android 8+ install
 *   permission, and auto-resumes installing the downloaded APK immediately upon returning from Settings.
 */
object AutoUpdaterService {
    private const val REPO_OWNER = "ahm-sayed"
    private const val REPO_NAME = "LiteVLC-Android"

    @Volatile
    var pendingInstallApk: File? = null

    fun getCurrentVersion(): SemVer = SemVer.parse(BuildConfig.VERSION_NAME) ?: SemVer(1, 0, 0)

    fun canInstallPackages(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()
    }

    fun openUnknownAppSourcesSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    suspend fun checkForUpdate(): UpdateCheckResult = withContext(Dispatchers.IO) {
        val current = getCurrentVersion()
        try {
            val url = "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases?per_page=15&_=${System.currentTimeMillis()}"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 12_000
                setRequestProperty("User-Agent", "LiteVLC-Android/$current")
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("Cache-Control", "no-cache, no-store, must-revalidate")
                setRequestProperty("Pragma", "no-cache")
            }

            try {
                if (conn.responseCode !in 200..299) {
                    return@withContext UpdateCheckResult(
                        updateAvailable = false,
                        currentVersion = current,
                        latestVersion = current,
                        errorMessage = "GitHub returned HTTP ${conn.responseCode}"
                    )
                }

                val json = conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
                val arr = JSONArray(json)
                val candidates = mutableListOf<UpdateCheckResult>()

                for (i in 0 until arr.length()) {
                    val rel = arr.optJSONObject(i) ?: continue
                    if (rel.optBoolean("draft", false) || rel.optBoolean("prerelease", false)) continue
                    val parsed = parseRelease(rel, current)
                    if (parsed != null && parsed.apkUrl.isNotBlank()) candidates.add(parsed)
                }

                val newest = candidates.maxByOrNull { it.latestVersion }
                newest ?: UpdateCheckResult(
                    updateAvailable = false,
                    currentVersion = current,
                    latestVersion = current
                )
            } finally {
                conn.disconnect()
            }
        } catch (ex: Throwable) {
            UpdateCheckResult(
                updateAvailable = false,
                currentVersion = current,
                latestVersion = current,
                errorMessage = ex.message ?: "Network error"
            )
        }
    }

    internal fun selectBestApkAsset(assets: List<Triple<String, String, Long>>, deviceAbis: Array<String>): Triple<String, String, Long>? {
        val apks = assets.filter { it.first.endsWith(".apk", ignoreCase = true) }
        if (apks.isEmpty()) return null
        for (abi in deviceAbis) {
            val hit = apks.firstOrNull { it.first.contains(abi, ignoreCase = true) }
            if (hit != null) return hit
        }
        return apks.firstOrNull { it.first.contains("universal", ignoreCase = true) } ?: apks.first()
    }

    private fun parseRelease(rel: JSONObject, current: SemVer): UpdateCheckResult? {
        val tag = rel.optString("tag_name", "")
        val ver = SemVer.parse(tag) ?: return null
        val notes = rel.optString("body", "")
        val assetsArr = rel.optJSONArray("assets") ?: return null
        val list = mutableListOf<Triple<String, String, Long>>()
        for (i in 0 until assetsArr.length()) {
            val a = assetsArr.optJSONObject(i) ?: continue
            list.add(
                Triple(
                    a.optString("name", ""),
                    a.optString("browser_download_url", ""),
                    a.optLong("size", 0L)
                )
            )
        }
        val best = selectBestApkAsset(list, Build.SUPPORTED_ABIS ?: arrayOf("arm64-v8a")) ?: return null
        return UpdateCheckResult(
            updateAvailable = ver > current,
            currentVersion = current,
            latestVersion = ver,
            tagName = tag,
            releaseNotes = notes,
            apkFileName = best.first,
            apkUrl = best.second,
            apkSizeBytes = best.third
        )
    }

    suspend fun downloadApk(
        context: Context,
        update: UpdateCheckResult,
        onProgress: (downloaded: Long, total: Long) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { if (it.name.endsWith(".apk", true)) it.delete() }

        val dest = File(dir, update.apkFileName.ifBlank { "LiteVLC-Android-${update.latestVersion}.apk" })
        var currentUrl = update.apkUrl
        var hops = 0
        var conn: HttpURLConnection? = null

        try {
            while (true) {
                val c = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 60_000
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", "LiteVLC-Android/${update.currentVersion}")
                }
                val code = c.responseCode
                if (code in setOf(301, 302, 303, 307, 308)) {
                    val loc = c.getHeaderField("Location")
                    c.disconnect()
                    if (loc.isNullOrBlank() || ++hops > 6) {
                        throw IllegalStateException("Too many redirects (HTTP $code)")
                    }
                    currentUrl = URL(URL(currentUrl), loc).toString()
                    continue
                }
                conn = c
                if (code !in 200..299) {
                    throw IllegalStateException("Download failed (HTTP $code)")
                }
                break
            }

            val active = conn ?: throw IllegalStateException("No active download connection")
            val total = active.contentLengthLong.takeIf { it > 0L } ?: update.apkSizeBytes
            val buf = ByteArray(65536)
            var downloaded = 0L
            var lastEmit = 0L
            active.inputStream.use { input ->
                FileOutputStream(dest).use { out ->
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastEmit >= 80L || (total > 0 && downloaded >= total)) {
                            lastEmit = now
                            onProgress(downloaded, total)
                        }
                    }
                }
            }
            if (!dest.exists() || dest.length() < 100_000L) {
                throw IllegalStateException("Downloaded APK appears incomplete")
            }
            dest
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Launches Android's native Package Installer directly, or guides the user to allow
     * "Install unknown apps" for LiteVLC first (saving pendingInstallApk to resume automatically on return).
     * Returns true if the installer opened immediately, false if Settings opened to grant install permission.
     */
    fun installOrRequestPermission(context: Context, apkFile: File): Boolean {
        if (!canInstallPackages(context)) {
            pendingInstallApk = apkFile
            openUnknownAppSourcesSettings(context)
            return false
        }
        pendingInstallApk = null
        launchApkInstaller(context, apkFile)
        return true
    }

    fun launchApkInstaller(context: Context, apkFile: File) {
        val uri = FileProvider.getUriForFile(context, "${BuildConfig.APPLICATION_ID}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
    }

    fun formatMb(bytes: Long): String = String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
}
