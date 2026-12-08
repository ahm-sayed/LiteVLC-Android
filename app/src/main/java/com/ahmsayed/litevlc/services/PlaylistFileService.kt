package com.ahmsayed.litevlc.services

import com.ahmsayed.litevlc.models.PlaylistItem
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Loads and saves VLC-compatible XSPF (.xspf) and M3U / M3U8 (.m3u / .m3u8) playlists.
 */
object PlaylistFileService {

    fun isPlaylistFileName(nameOrPath: String): Boolean {
        val ext = nameOrPath.substringBefore('?').substringAfterLast('.', "").lowercase(Locale.US)
        return ext == "xspf" || ext == "m3u8" || ext == "m3u"
    }

    fun parseFromStream(input: InputStream, fileNameHint: String, baseDirPath: String? = null): List<PlaylistItem> {
        val text = input.bufferedReader(Charsets.UTF_8).readText()
        return parseText(text, fileNameHint, baseDirPath)
    }

    fun parseText(text: String, fileNameHint: String, baseDirPath: String? = null): List<PlaylistItem> {
        val ext = fileNameHint.substringAfterLast('.', "").lowercase(Locale.US)
        return if (ext == "xspf" || text.trimStart().startsWith("<")) {
            parseXspf(text, baseDirPath)
        } else {
            parseM3u(text, baseDirPath)
        }
    }

    fun serialize(items: List<PlaylistItem>, asXspf: Boolean): String {
        return if (asXspf) serializeXspf(items) else serializeM3u8(items)
    }

    fun writeToStream(items: List<PlaylistItem>, output: OutputStream, asXspf: Boolean) {
        output.write(serialize(items, asXspf).toByteArray(Charsets.UTF_8))
        output.flush()
    }

    private fun serializeXspf(items: List<PlaylistItem>): String {
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<playlist xmlns=\"http://xspf.org/ns/0/\" version=\"1\">\n")
        sb.append("  <title>LiteVLC Playlist</title>\n")
        sb.append("  <trackList>\n")
        for (item in items) {
            val loc = toLocationUri(item.uri)
            sb.append("    <track>\n")
            sb.append("      <location>").append(escapeXml(loc)).append("</location>\n")
            sb.append("      <title>").append(escapeXml(item.title)).append("</title>\n")
            if (item.durationMs > 0L) {
                sb.append("      <duration>").append(item.durationMs).append("</duration>\n")
            }
            sb.append("    </track>\n")
        }
        sb.append("  </trackList>\n")
        sb.append("</playlist>\n")
        return sb.toString()
    }

    private fun serializeM3u8(items: List<PlaylistItem>): String {
        val sb = StringBuilder()
        sb.append("#EXTM3U\n")
        for (item in items) {
            val sec = if (item.durationMs > 0L) item.durationMs / 1000L else -1L
            sb.append("#EXTINF:").append(sec).append(',').append(item.title).append('\n')
            sb.append(item.uri).append('\n')
        }
        return sb.toString()
    }

    private fun parseXspf(xml: String, baseDirPath: String?): List<PlaylistItem> {
        val result = mutableListOf<PlaylistItem>()
        try {
            val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = false }
            val doc = factory.newDocumentBuilder().parse(xml.byteInputStream(Charsets.UTF_8))
            val tracks = doc.getElementsByTagName("track")
            for (i in 0 until tracks.length) {
                val node = tracks.item(i)
                val children = node.childNodes
                var loc = ""
                var title = ""
                var durationMs = 0L
                for (j in 0 until children.length) {
                    val ch = children.item(j)
                    when (ch.nodeName.lowercase(Locale.US)) {
                        "location" -> loc = ch.textContent?.trim().orEmpty()
                        "title" -> title = ch.textContent?.trim().orEmpty()
                        "duration" -> durationMs = ch.textContent?.trim()?.toLongOrNull() ?: 0L
                    }
                }
                if (loc.isNotBlank()) {
                    val resolved = fromLocationUri(loc, baseDirPath)
                    val display = title.ifBlank { extractDisplayTitle(resolved) }
                    result.add(PlaylistItem(uri = resolved, title = display, durationMs = durationMs))
                }
            }
        } catch (_: Throwable) {
        }
        return result
    }

    private fun parseM3u(text: String, baseDirPath: String?): List<PlaylistItem> {
        val result = mutableListOf<PlaylistItem>()
        var pendingTitle: String? = null
        var pendingDurMs = 0L

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim().removePrefix("\uFEFF")
            if (line.isEmpty()) continue
            if (line.startsWith("#EXTINF:", ignoreCase = true)) {
                val body = line.substringAfter(':')
                val comma = body.indexOf(',')
                if (comma >= 0) {
                    val sec = body.substring(0, comma).trim().toDoubleOrNull() ?: -1.0
                    pendingDurMs = if (sec > 0) (sec * 1000.0).toLong() else 0L
                    pendingTitle = body.substring(comma + 1).trim().takeIf { it.isNotEmpty() }
                }
                continue
            }
            if (line.startsWith("#")) continue

            val resolved = fromLocationUri(line, baseDirPath)
            val title = pendingTitle ?: extractDisplayTitle(resolved)
            result.add(PlaylistItem(uri = resolved, title = title, durationMs = pendingDurMs))
            pendingTitle = null
            pendingDurMs = 0L
        }
        return result
    }

    private fun toLocationUri(pathOrUri: String): String {
        if (pathOrUri.contains("://")) return pathOrUri
        val encoded = pathOrUri.split('/').joinToString("/") { seg ->
            if (seg.isEmpty()) "" else URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
        }
        return if (encoded.startsWith("/")) "file://$encoded" else "file:///$encoded"
    }

    private fun fromLocationUri(raw: String, baseDirPath: String?): String {
        if (raw.startsWith("http://", true) ||
            raw.startsWith("https://", true) ||
            raw.startsWith("rtsp://", true) ||
            raw.startsWith("content://", true)
        ) {
            return raw
        }
        if (raw.startsWith("file://", true)) {
            return try {
                URI(raw).path ?: URLDecoder.decode(raw.removePrefix("file://"), "UTF-8")
            } catch (_: Throwable) {
                try {
                    URLDecoder.decode(raw.removePrefix("file://"), "UTF-8")
                } catch (_: Throwable) {
                    raw.removePrefix("file://")
                }
            }
        }
        if (!raw.startsWith("/") && !baseDirPath.isNullOrBlank()) {
            return File(baseDirPath, raw).absolutePath
        }
        return raw
    }

    private fun extractDisplayTitle(uri: String): String {
        val clean = uri.substringBefore('?').substringBefore('#')
        val decoded = try { URLDecoder.decode(clean, "UTF-8") } catch (_: Throwable) { clean }
        return decoded.substringAfterLast('/').substringAfterLast('\\').ifBlank { uri }
    }

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")
}
