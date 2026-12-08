package com.ahmsayed.litevlc.services

import android.content.Context
import com.ahmsayed.litevlc.models.AppPersistedState
import com.ahmsayed.litevlc.models.RecentItem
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
            val root = JSONObject(file.readText(Charsets.UTF_8))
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
            state
        } catch (_: Throwable) {
            AppPersistedState()
        }
    }

    fun save(context: Context, state: AppPersistedState) = synchronized(lock) {
        try {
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
            }

            val file = File(context.filesDir, FILE_NAME)
            val tmp = File(context.filesDir, "$FILE_NAME.tmp")
            tmp.writeText(root.toString(2), Charsets.UTF_8)
            tmp.renameTo(file)
        } catch (_: Throwable) {
        }
    }
}
