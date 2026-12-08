package com.ahmsayed.litevlc.services

import android.content.Context
import android.net.Uri
import com.ahmsayed.litevlc.models.MediaProbeInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.zip.GZIPInputStream
import kotlin.math.abs

data class ParsedMediaQuery(
    var title: String = "",
    var season: Int? = null,
    var episode: Int? = null,
    var year: Int? = null,
    val releaseTokens: MutableSet<String> = linkedSetOf(),
    var movieHash: String? = null,
    var fileSize: Long? = null,
    var probe: MediaProbeInfo? = null
) {
    val isSeries: Boolean get() = season != null || episode != null
}

data class SubtitleCandidate(
    val id: String,
    val fileName: String,
    val releaseName: String,
    val languageCode: String,
    val languageName: String,
    val format: String = "SRT",
    val downloadUrl: String,
    val encodingHint: String = "",
    val source: String = "",
    val movieFps: Double = 0.0,
    val movieTimeMs: Long = 0L,
    var fpsMatched: Boolean = false,
    var fpsMismatched: Boolean = false,
    var qualityMatched: Boolean = false,
    var matchBadge: String = "MATCH",
    var downloads: Int = 0,
    var rating: Double = 0.0,
    val isExactHash: Boolean = false,
    var score: Int = 0
) {
    val displayTitle: String get() = fileName.ifBlank { releaseName }
    val metaLine: String
        get() {
            val parts = mutableListOf(languageName, format.uppercase(Locale.US))
            if (movieFps > 1.0) {
                val fpsStr = String.format(Locale.US, "%.3f", movieFps).trimEnd('0').trimEnd('.')
                parts.add(when {
                    fpsMatched -> "$fpsStr fps ✓"
                    fpsMismatched -> "$fpsStr fps ⚠"
                    else -> "$fpsStr fps"
                })
            }
            if (qualityMatched) parts.add("Quality ✓")
            if (downloads > 0) parts.add("$downloads dl")
            if (rating > 0.0) parts.add(String.format(Locale.US, "★ %.1f", rating))
            if (source.isNotBlank()) parts.add(source)
            return parts.joinToString("  •  ")
        }
}

data class SubtitleSearchResponse(
    val results: List<SubtitleCandidate>,
    val resolvedImdbInfo: String?
)

/**
 * Multi-tier Online Subtitle Search Engine (100% parity with LiteVLC Windows):
 * 64-bit OpenSubtitles MovieHash + Cinemeta IMDB Resolver + OpenSubtitles REST + OpenSubtitles v3 Stremio.
 */
object SubtitleSearchService {

    private val KNOWN_RELEASE_TAGS = listOf(
        "2160p", "4k", "1080p", "720p", "480p", "bluray", "bdrip", "brrip", "remux",
        "web-dl", "webdl", "webrip", "web", "hdrip", "hdtv", "dvdrip", "cam", "ts",
        "x264", "h264", "x265", "h265", "hevc", "av1", "10bit", "hdr", "dv",
        "yts", "yify", "rarbg", "psa", "ntb", "flux", "ion10", "evo", "sparks", "geckos",
        "nf", "netflix", "amzn", "amazon", "dsnp", "hmax", "atvp", "extended", "unrated", "directors", "proper", "repack"
    )

    fun computeOpenSubtitlesHash(context: Context?, mediaUriOrPath: String?): Pair<String?, Long?> {
        if (mediaUriOrPath.isNullOrBlank()) return null to null
        if (mediaUriOrPath.startsWith("http://", true) || mediaUriOrPath.startsWith("https://", true) || mediaUriOrPath.startsWith("rtsp://", true)) {
            return null to null
        }

        val chunkSize = 65536
        return try {
            if (mediaUriOrPath.startsWith("content://", true) && context != null) {
                context.contentResolver.openFileDescriptor(Uri.parse(mediaUriOrPath), "r")?.use { pfd ->
                    FileInputStream(pfd.fileDescriptor).use { fis ->
                        val ch = fis.channel
                        val size = ch.size()
                        if (size < chunkSize * 2L) return null to size
                        val head = ByteBuffer.allocate(chunkSize).order(ByteOrder.LITTLE_ENDIAN)
                        ch.read(head, 0L)
                        val tail = ByteBuffer.allocate(chunkSize).order(ByteOrder.LITTLE_ENDIAN)
                        ch.read(tail, size - chunkSize)
                        val hash = computeHashFromChunks(size, head.array(), tail.array())
                        String.format(Locale.US, "%016x", hash) to size
                    }
                } ?: (null to null)
            } else {
                val file = File(mediaUriOrPath)
                if (!file.exists() || !file.canRead()) return null to null
                val size = file.length()
                if (size < chunkSize * 2L) return null to size
                FileInputStream(file).use { fis ->
                    val ch = fis.channel
                    val head = ByteBuffer.allocate(chunkSize)
                    ch.read(head, 0L)
                    val tail = ByteBuffer.allocate(chunkSize)
                    ch.read(tail, size - chunkSize)
                    val hash = computeHashFromChunks(size, head.array(), tail.array())
                    String.format(Locale.US, "%016x", hash) to size
                }
            }
        } catch (_: Throwable) {
            null to null
        }
    }

    private fun computeHashFromChunks(fileSize: Long, head: ByteArray, tail: ByteArray): Long {
        var hash = fileSize
        val hb = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
        while (hb.remaining() >= 8) hash += hb.long
        val tb = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)
        while (tb.remaining() >= 8) hash += tb.long
        return hash
    }

    fun parseMediaFile(
        context: Context?,
        mediaUriOrPath: String?,
        fallbackTitle: String? = null,
        probe: MediaProbeInfo? = null
    ): ParsedMediaQuery {
        val parsed = ParsedMediaQuery(probe = probe)
        var rawName = fallbackTitle.orEmpty()
        var parentName = ""
        var grandParentName = ""

        if (!mediaUriOrPath.isNullOrBlank() && !mediaUriOrPath.startsWith("http", true) && !mediaUriOrPath.startsWith("rtsp", true)) {
            if (!mediaUriOrPath.startsWith("content://", true)) {
                val f = File(mediaUriOrPath)
                rawName = f.nameWithoutExtension
                parentName = f.parentFile?.name.orEmpty()
                grandParentName = f.parentFile?.parentFile?.name.orEmpty()
            } else if (rawName.isBlank() && context != null) {
                rawName = MediaLibraryService.queryDisplayName(context, Uri.parse(mediaUriOrPath))?.substringBeforeLast('.') ?: ""
            } else {
                rawName = rawName.substringBeforeLast('.')
            }
            val (h, sz) = computeOpenSubtitlesHash(context, mediaUriOrPath)
            parsed.movieHash = h
            parsed.fileSize = sz
        } else {
            rawName = rawName.substringBeforeLast('.')
        }

        val embeddedTitle = probe?.embeddedTitle.orEmpty()
        val embeddedEncoder = probe?.embeddedEncoder.orEmpty()
        val tagCorpus = "$rawName $embeddedTitle $embeddedEncoder".lowercase(Locale.US)

        for (tag in KNOWN_RELEASE_TAGS) {
            if (Regex("""(^|[^a-z0-9])${Regex.escape(tag)}([^a-z0-9]|$)""").containsMatchIn(tagCorpus)) {
                parsed.releaseTokens.add(tag)
            }
        }

        if (probe != null) {
            if (probe.qualityLabel.isNotEmpty()) {
                parsed.releaseTokens.add(probe.qualityLabel)
                if (probe.qualityLabel == "2160p") parsed.releaseTokens.add("4k")
            }
            if (probe.codecToken.isNotEmpty()) {
                parsed.releaseTokens.add(probe.codecToken)
                if (probe.codecToken == "x265") parsed.releaseTokens.add("hevc")
            }
        }

        if ((rawName.length <= 2 || Regex("""^(movie|video|film|clip|ep|episode|\d+)$""", RegexOption.IGNORE_CASE).matches(rawName)) &&
            embeddedTitle.length >= 3
        ) {
            rawName = embeddedTitle
        }

        var normalized = rawName.replace(Regex("""[._]+"""), " ")
        normalized = normalized.replace(Regex("""\[[^\]]*]"""), " ")

        val mSe = Regex("""\bS(\d{1,2})\s*\.?\s*E(\d{1,3})\b""", RegexOption.IGNORE_CASE).find(normalized)
            ?: Regex("""\b(\d{1,2})x(\d{1,3})\b""", RegexOption.IGNORE_CASE).find(normalized)
            ?: Regex("""\bSeason\s*(\d{1,2})\s*[-–]?\s*Episode\s*(\d{1,3})\b""", RegexOption.IGNORE_CASE).find(normalized)

        var titleSource = normalized
        if (mSe != null) {
            parsed.season = mSe.groupValues[1].toIntOrNull()
            parsed.episode = mSe.groupValues[2].toIntOrNull()
            titleSource = normalized.substring(0, mSe.range.first)
        } else {
            val mEp = Regex("""\b(?:Episode|Ep|E)\s*(\d{1,3})\b""", RegexOption.IGNORE_CASE).find(normalized)
            if (mEp != null) {
                parsed.episode = mEp.groupValues[1].toIntOrNull()
                titleSource = normalized.substring(0, mEp.range.first)
                val mParentS = Regex("""(?:Season\s*|S)(\d{1,2})\b""", RegexOption.IGNORE_CASE).find(parentName)
                parsed.season = mParentS?.groupValues?.get(1)?.toIntOrNull() ?: 1
            }
        }

        val mYear = Regex("""\b(19[3-9]\d|20[0-3]\d)\b""").find(titleSource)
        if (mYear != null) {
            parsed.year = mYear.groupValues[1].toIntOrNull()
            if (mYear.range.first > 1) titleSource = titleSource.substring(0, mYear.range.first)
        }

        val mCut = Regex(
            """\b(2160p|1080p|720p|480p|4k|bluray|bdrip|brrip|web-?dl|webrip|hdrip|hdtv|dvdrip|x264|x265|hevc|10bit|remux)\b""",
            RegexOption.IGNORE_CASE
        ).find(titleSource)
        if (mCut != null && mCut.range.first > 1) {
            titleSource = titleSource.substring(0, mCut.range.first)
        }

        var cleanTitle = titleSource.replace(Regex("""[()\-–_]+$"""), " ").replace(Regex("""\s{2,}"""), " ").trim()
        if (cleanTitle.length < 2 && parentName.isNotBlank()) {
            var fc = if (Regex("""^(Season\s*\d+|S\d{1,2})$""", RegexOption.IGNORE_CASE).matches(parentName)) grandParentName else parentName
            fc = fc.replace(Regex("""[._]+"""), " ")
            val fCut = Regex("""\b(S\d{1,2}|Season\s*\d+|2160p|1080p|720p|bluray|web-?dl|webrip|19[3-9]\d|20[0-3]\d)\b""", RegexOption.IGNORE_CASE).find(fc)
            if (fCut != null && fCut.range.first > 1) fc = fc.substring(0, fCut.range.first)
            cleanTitle = fc.replace(Regex("""\s{2,}"""), " ").trim(' ', '-', '(', ')')
        }

        parsed.title = cleanTitle
        return parsed
    }

    suspend fun search(
        queryTitle: String,
        season: Int?,
        episode: Int?,
        year: Int?,
        langCode: String,
        localFileInfo: ParsedMediaQuery?
    ): SubtitleSearchResponse = coroutineScope {
        val isSeries = season != null || episode != null
        val langs = if (langCode == "all") listOf("all") else langCode.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val tasks = mutableListOf<kotlinx.coroutines.Deferred<List<SubtitleCandidate>>>()
        var resolvedImdbInfo: String? = null

        // Tier 1: Exact 64-bit OpenSubtitles File Hash
        if (localFileInfo?.movieHash?.length == 16 && (localFileInfo.fileSize ?: 0L) > 0L) {
            for (l in langs) {
                tasks.add(async(Dispatchers.IO) {
                    searchOpenSubtitlesRestHash(localFileInfo.movieHash!!, localFileInfo.fileSize!!, l)
                })
            }
        }

        // Tier 2: Cinemeta IMDB ID -> REST IMDB + Stremio OpenSubtitles v3
        if (queryTitle.isNotBlank()) {
            val imdb = withContext(Dispatchers.IO) { resolveImdb(queryTitle, isSeries, year) }
            if (imdb != null) {
                resolvedImdbInfo = "${imdb.name}${if (imdb.year.isNotBlank()) " (${imdb.year})" else ""}  [${imdb.imdbId}]"
                for (l in langs) {
                    tasks.add(async(Dispatchers.IO) { searchOpenSubtitlesRestByImdb(imdb.imdbId, season, episode, l) })
                }
                tasks.add(async(Dispatchers.IO) { searchOpenSubtitlesV3(imdb.imdbId, season, episode, langs) })
            }
            for (l in langs) {
                tasks.add(async(Dispatchers.IO) { searchOpenSubtitlesRestByQuery(queryTitle, season, episode, l) })
            }
        }

        val all = tasks.awaitAll().flatten()
        val dedup = LinkedHashMap<String, SubtitleCandidate>()
        for (c in all) {
            if (c.downloadUrl.isBlank()) continue
            val key = c.downloadUrl.lowercase(Locale.US)
            val existing = dedup[key]
            if (existing == null || (c.isExactHash && !existing.isExactHash) || c.downloads > existing.downloads) {
                dedup[key] = c
            }
        }

        val scored = dedup.values.map { scoreCandidate(it, localFileInfo) }
            .sortedWith(compareByDescending<SubtitleCandidate> { it.isExactHash }.thenByDescending { it.score }.thenByDescending { it.downloads })
            .take(40)

        SubtitleSearchResponse(scored, resolvedImdbInfo)
    }

    private data class ImdbMatch(val imdbId: String, val name: String, val year: String)

    private fun resolveImdb(title: String, isSeries: Boolean, year: Int?): ImdbMatch? {
        val types = if (isSeries) listOf("series", "movie") else listOf("movie", "series")
        val q = URLEncoder.encode(title, "UTF-8").replace("+", "%20")
        for (type in types) {
            try {
                val json = httpGetText("https://v3-cinemeta.strem.io/catalog/$type/top/search=$q.json") ?: continue
                val metas = JSONObject(json).optJSONArray("metas") ?: continue
                var best: ImdbMatch? = null
                var bestScore = Int.MIN_VALUE
                for (i in 0 until minOf(metas.length(), 8)) {
                    val m = metas.optJSONObject(i) ?: continue
                    val id = m.optString("imdb_id", "").ifBlank { m.optString("id", "") }
                    if (!id.startsWith("tt")) continue
                    val name = m.optString("name", "")
                    val yr = m.optString("releaseInfo", "").take(4)
                    var sc = 0
                    if (name.equals(title, true)) sc += 50
                    else if (name.contains(title, true)) sc += 20
                    if (year != null && yr == year.toString()) sc += 40
                    sc -= i * 3
                    if (sc > bestScore) {
                        bestScore = sc
                        best = ImdbMatch(id, name, yr)
                    }
                }
                if (best != null) return best
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private fun searchOpenSubtitlesRestHash(hash: String, size: Long, lang: String): List<SubtitleCandidate> {
        val langSeg = if (lang == "all") "" else "/sublanguageid-$lang"
        return parseOpenSubtitlesRest(
            "https://rest.opensubtitles.org/search/moviebytesize-$size/moviehash-$hash$langSeg",
            isExactHash = true,
            source = "OS Hash"
        )
    }

    private fun searchOpenSubtitlesRestByImdb(imdbId: String, season: Int?, episode: Int?, lang: String): List<SubtitleCandidate> {
        val numId = imdbId.removePrefix("tt")
        val sb = StringBuilder("https://rest.opensubtitles.org/search")
        if (episode != null) sb.append("/episode-").append(episode)
        sb.append("/imdbid-").append(numId)
        if (season != null) sb.append("/season-").append(season)
        if (lang != "all") sb.append("/sublanguageid-").append(lang)
        return parseOpenSubtitlesRest(sb.toString(), isExactHash = false, source = "OpenSubtitles")
    }

    private fun searchOpenSubtitlesRestByQuery(query: String, season: Int?, episode: Int?, lang: String): List<SubtitleCandidate> {
        val q = URLEncoder.encode(query.lowercase(Locale.US), "UTF-8").replace("+", "%20")
        val sb = StringBuilder("https://rest.opensubtitles.org/search")
        if (episode != null) sb.append("/episode-").append(episode)
        sb.append("/query-").append(q)
        if (season != null) sb.append("/season-").append(season)
        if (lang != "all") sb.append("/sublanguageid-").append(lang)
        return parseOpenSubtitlesRest(sb.toString(), isExactHash = false, source = "OS Query")
    }

    private fun parseOpenSubtitlesRest(url: String, isExactHash: Boolean, source: String): List<SubtitleCandidate> {
        val out = mutableListOf<SubtitleCandidate>()
        try {
            val body = httpGetText(url, userAgent = "VLSub 0.11.1") ?: return out
            if (!body.trimStart().startsWith("[")) return out
            val arr = JSONArray(body)
            for (i in 0 until arr.length()) {
                val el = arr.optJSONObject(i) ?: continue
                val dl = el.optString("SubDownloadLink", "")
                if (dl.isBlank()) continue
                val langCode = el.optString("SubLanguageID", "")
                out.add(
                    SubtitleCandidate(
                        id = el.optString("IDSubtitleFile", ""),
                        fileName = el.optString("SubFileName", ""),
                        releaseName = el.optString("MovieReleaseName", ""),
                        languageCode = langCode,
                        languageName = el.optString("LanguageName", "").ifBlank { langCodeToName(langCode) },
                        format = el.optString("SubFormat", "srt").ifBlank { "srt" },
                        downloadUrl = dl,
                        encodingHint = el.optString("SubEncoding", ""),
                        source = source,
                        movieFps = el.optString("MovieFPS", "").toDoubleOrNull() ?: 0.0,
                        movieTimeMs = el.optString("MovieTimeMS", "").toLongOrNull() ?: 0L,
                        downloads = el.optString("SubDownloadsCnt", "").toIntOrNull() ?: 0,
                        rating = el.optString("SubRating", "").toDoubleOrNull() ?: 0.0,
                        isExactHash = isExactHash || el.optString("MatchedBy", "").equals("moviehash", true)
                    )
                )
            }
        } catch (_: Throwable) {
        }
        return out
    }

    private fun searchOpenSubtitlesV3(imdbId: String, season: Int?, episode: Int?, langs: List<String>): List<SubtitleCandidate> {
        val out = mutableListOf<SubtitleCandidate>()
        val isSeries = season != null && episode != null
        val url = if (isSeries) {
            "https://opensubtitles-v3.strem.io/subtitles/series/$imdbId:$season:$episode.json"
        } else {
            "https://opensubtitles-v3.strem.io/subtitles/movie/$imdbId.json"
        }
        try {
            val body = httpGetText(url) ?: return out
            val subs = JSONObject(body).optJSONArray("subtitles") ?: return out
            val wantAll = langs.contains("all")
            for (i in 0 until subs.length()) {
                val el = subs.optJSONObject(i) ?: continue
                val lang = el.optString("lang", "")
                if (!wantAll && langs.none { it.equals(lang, true) }) continue
                val dl = el.optString("url", "")
                if (dl.isBlank()) continue
                val id = el.optString("id", "v3_$i")
                out.add(
                    SubtitleCandidate(
                        id = id,
                        fileName = "${langCodeToName(lang)} Subtitle #$id.srt",
                        releaseName = "",
                        languageCode = lang,
                        languageName = langCodeToName(lang),
                        format = "srt",
                        downloadUrl = dl,
                        source = "OS v3"
                    )
                )
            }
        } catch (_: Throwable) {
        }
        return out
    }

    private fun scoreCandidate(c: SubtitleCandidate, ctx: ParsedMediaQuery?): SubtitleCandidate {
        var score = 0
        if (c.isExactHash) score += 200
        if (c.format.equals("srt", true)) score += 25
        if (c.downloads > 0) score += minOf(30, kotlin.math.ln(c.downloads.toDouble() + 1.0).toInt() * 4)

        val corpus = "${c.fileName} ${c.releaseName}".lowercase(Locale.US)
        val probe = ctx?.probe
        var qualityHit = false

        if (ctx != null) {
            for (tok in ctx.releaseTokens) {
                if (Regex("""(^|[^a-z0-9])${Regex.escape(tok)}([^a-z0-9]|$)""").containsMatchIn(corpus)) {
                    score += 22
                    if (tok in listOf("2160p", "1080p", "720p", "bluray", "web-dl", "webrip")) qualityHit = true
                }
            }
        }

        if (probe != null && probe.fps > 1.0 && c.movieFps > 1.0) {
            val diff = abs(probe.fps - c.movieFps)
            if (diff <= 0.08) {
                c.fpsMatched = true
                score += 65
            } else if (diff >= 0.4) {
                c.fpsMismatched = true
                score -= 70
            }
        }
        if (probe != null && probe.durationSeconds > 60.0 && c.movieTimeMs > 60_000L) {
            val diffSec = abs(probe.durationSeconds - c.movieTimeMs / 1000.0)
            if (diffSec <= 4.0) score += 45
            else if (diffSec >= 30.0) score -= 45
        }

        c.qualityMatched = qualityHit
        c.score = score
        c.matchBadge = when {
            c.isExactHash -> "EXACT HASH"
            c.fpsMismatched -> "FPS MISMATCH ⚠"
            c.fpsMatched && qualityHit -> "PERFECT SYNC"
            c.fpsMatched -> "FPS MATCH"
            qualityHit -> "QUALITY MATCH"
            else -> "MATCH"
        }
        return c
    }

    suspend fun downloadSubtitleText(sub: SubtitleCandidate): Pair<String, String> = withContext(Dispatchers.IO) {
        var raw = httpGetBytes(sub.downloadUrl)
            ?: throw IllegalStateException("Download failed from ${sub.source}")
        if (raw.size >= 2 && raw[0] == 0x1F.toByte() && raw[1] == 0x8B.toByte()) {
            raw = GZIPInputStream(ByteArrayInputStream(raw)).use { it.readBytes() }
        }
        val text = SubtitleAutoSyncService.decodeSubtitleBytesSmart(raw, sub.languageCode, sub.encodingHint)
        var ext = sub.format.trimStart('.').lowercase(Locale.US)
        if (ext !in setOf("srt", "ass", "ssa", "vtt", "sub")) ext = "srt"
        text to ext
    }

    fun saveSubtitleText(context: Context, text: String, ext: String, sub: SubtitleCandidate, directVideoPath: String?): File {
        val langTag = sub.languageCode.lowercase(Locale.US).ifBlank { "sub" }
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val payload = bom + text.toByteArray(Charsets.UTF_8)

        // Try saving right next to the video file if writable (so future opens auto-load it!)
        if (!directVideoPath.isNullOrBlank()) {
            try {
                val vidFile = File(directVideoPath)
                val parent = vidFile.parentFile
                if (parent != null && parent.canWrite()) {
                    val out = File(parent, "${vidFile.nameWithoutExtension}.$langTag.$ext")
                    out.writeBytes(payload)
                    return out
                }
            } catch (_: Throwable) {
            }
        }

        // Clean app-private subtitles directory fallback (100% reliable on Android 11-16 Scoped Storage!)
        val subDir = File(context.filesDir, "subtitles").apply { mkdirs() }
        val safeName = sub.displayTitle.replace(Regex("""[^\w\-.]+"""), "_").trim('_').ifBlank {
            "subtitle_${System.currentTimeMillis()}"
        }.let { if (it.endsWith(".$ext", true)) it else "$it.$ext" }
        val out = File(subDir, safeName)
        out.writeBytes(payload)
        return out
    }

    private fun httpGetText(urlStr: String, userAgent: String = "LiteVLC-Android/1.0"): String? {
        val bytes = httpGetBytes(urlStr, userAgent) ?: return null
        return String(bytes, Charsets.UTF_8)
    }

    private fun httpGetBytes(urlStr: String, userAgent: String = "LiteVLC-Android/1.0"): ByteArray? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 12_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", userAgent)
                setRequestProperty("Accept-Encoding", "gzip")
            }
            if (conn.responseCode !in 200..299) return null
            val stream = if ("gzip".equals(conn.contentEncoding, true)) GZIPInputStream(conn.inputStream) else conn.inputStream
            stream.use { it.readBytes() }
        } catch (_: Throwable) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun langCodeToName(code: String): String = when (code.lowercase(Locale.US)) {
        "ara" -> "Arabic"
        "eng" -> "English"
        "fre", "fra" -> "French"
        "spa" -> "Spanish"
        "ger", "deu" -> "German"
        "tur" -> "Turkish"
        "ita" -> "Italian"
        "rus" -> "Russian"
        "por" -> "Portuguese"
        else -> code.uppercase(Locale.US)
    }
}
