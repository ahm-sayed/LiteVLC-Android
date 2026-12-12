package com.ahmsayed.litevlc.services

import android.content.Context
import com.ahmsayed.litevlc.models.AppPersistedState
import com.ahmsayed.litevlc.models.PlaylistItem
import com.ahmsayed.litevlc.models.RecentItem
import com.ahmsayed.litevlc.models.SavedPlaylist
import com.ahmsayed.litevlc.models.SavedSubtitleSync
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object StateStore {
    private const val FILE_NAME = "state.json"
    private val lock = Any()

    fun load(context: Context): AppPersistedState = synchronized(lock) {
        val file = File(context.filesDir, FILE_NAME)
        if (!file.exists()) return AppPersistedState()
        try {
            fromJsonString(file.readText(Charsets.UTF_8))
        } catch (_: Throwable) {
            AppPersistedState()
        }
    }

    fun save(context: Context, state: AppPersistedState) = synchronized(lock) {
        try {
            val json = toJsonString(state)
            val file = File(context.filesDir, FILE_NAME)
            val tmp = File(context.filesDir, "$FILE_NAME.tmp")
            tmp.writeText(json, Charsets.UTF_8)
            tmp.renameTo(file)
        } catch (_: Throwable) {
        }
    }

    internal fun fromJsonString(raw: String): AppPersistedState {
        val root = JSONObject(raw)
        val state = AppPersistedState(
            volume = root.optDouble("volume", 100.0).coerceIn(0.0, 200.0),
            fastSeek = root.optBoolean("fastSeek", true),
            rememberPosition = root.optBoolean("rememberPosition", true),
            audioBoost = root.optBoolean("audioBoost", true),
            autoSyncSubtitles = root.optBoolean("autoSyncSubtitles", true),
            preferredSubLang = root.optString("preferredSubLang", "ara").ifBlank { "ara" }
        )

        root.optJSONArray("recentItems")?.let { arr ->
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val uri = obj.optString("uri", "")
                val title = obj.optString("title", "")
                if (uri.isNotBlank()) state.recentItems.add(RecentItem(uri, title.ifBlank { uri }))
            }
        }

        root.optJSONObject("resumePositions")?.let { map ->
            val keys = map.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = map.optDouble(k, -1.0)
                if (v > 0.0) state.resumePositions[k] = v
            }
        }

        root.optJSONObject("subtitleSyncCache")?.let { map ->
            val keys = map.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val obj = map.optJSONObject(k) ?: continue
                state.subtitleSyncCache[k] = SavedSubtitleSync(
                    offsetSeconds = obj.optDouble("offsetSeconds", 0.0),
                    speedScale = obj.optDouble("speedScale", 1.0),
                    confidenceZ = obj.optDouble("confidenceZ", 0.0)
                )
            }
        }

        root.optJSONArray("savedPlaylists")?.let { arr ->
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "").ifBlank { continue }
                val name = obj.optString("name", "Playlist").ifBlank { "Playlist" }
                val defaultShuffle = obj.optBoolean("defaultShuffle", false)
                val createdAt = obj.optLong("createdAtMs", System.currentTimeMillis())
                val items = mutableListOf<PlaylistItem>()
                obj.optJSONArray("items")?.let { itemsArr ->
                    for (j in 0 until itemsArr.length()) {
                        val itObj = itemsArr.optJSONObject(j) ?: continue
                        val uri = itObj.optString("uri", "")
                        if (uri.isBlank()) continue
                        val title = itObj.optString("title", uri).ifBlank { uri }
                        val durMs = itObj.optLong("durationMs", 0L)
                        items.add(PlaylistItem(uri = uri, title = title, durationMs = durMs))
                    }
                }
                state.savedPlaylists.add(
                    SavedPlaylist(
                        id = id,
                        name = name,
                        items = items,
                        defaultShuffle = defaultShuffle,
                        createdAtMs = createdAt
                    )
                )
            }
        }

        root.optJSONArray("pinnedNotificationPlaylistIds")?.let { arr ->
            for (i in 0 until arr.length()) {
                val id = arr.optString(i, "")
                if (id.isNotBlank()) state.pinnedNotificationPlaylistIds.add(id)
            }
        }

        return state
    }

    internal fun toJsonString(state: AppPersistedState): String {
        while (state.recentItems.size > 12) {
            state.recentItems.removeAt(state.recentItems.lastIndex)
        }
        while (state.resumePositions.size > 200) {
            val first = state.resumePositions.keys.firstOrNull() ?: break
            state.resumePositions.remove(first)
        }
        while (state.subtitleSyncCache.size > 250) {
            val first = state.subtitleSyncCache.keys.firstOrNull() ?: break
            state.subtitleSyncCache.remove(first)
        }

        val root = JSONObject().apply {
            put("volume", state.volume)
            put("fastSeek", state.fastSeek)
            put("rememberPosition", state.rememberPosition)
            put("audioBoost", state.audioBoost)
            put("autoSyncSubtitles", state.autoSyncSubtitles)
            put("preferredSubLang", state.preferredSubLang)

            val recArr = JSONArray()
            for (r in state.recentItems) {
                recArr.put(JSONObject().put("uri", r.uri).put("title", r.title))
            }
            put("recentItems", recArr)

            val resObj = JSONObject()
            for ((k, v) in state.resumePositions) resObj.put(k, v)
            put("resumePositions", resObj)

            val subObj = JSONObject()
            for ((k, v) in state.subtitleSyncCache) {
                subObj.put(
                    k,
                    JSONObject()
                        .put("offsetSeconds", v.offsetSeconds)
                        .put("speedScale", v.speedScale)
                        .put("confidenceZ", v.confidenceZ)
                )
            }
            put("subtitleSyncCache", subObj)

            val plArr = JSONArray()
            for (pl in state.savedPlaylists) {
                val itArr = JSONArray()
                for (it in pl.items) {
                    itArr.put(
                        JSONObject()
                            .put("uri", it.uri)
                            .put("title", it.title)
                            .put("durationMs", it.durationMs)
                    )
                }
                plArr.put(
                    JSONObject()
                        .put("id", pl.id)
                        .put("name", pl.name)
                        .put("defaultShuffle", pl.defaultShuffle)
                        .put("createdAtMs", pl.createdAtMs)
                        .put("items", itArr)
                )
            }
            put("savedPlaylists", plArr)

            val pinArr = JSONArray()
            for (id in state.pinnedNotificationPlaylistIds) pinArr.put(id)
            put("pinnedNotificationPlaylistIds", pinArr)
        }
        return root.toString(2)
    }
}
