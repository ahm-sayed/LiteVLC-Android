package com.ahmsayed.litevlc

import android.app.Application
import com.ahmsayed.litevlc.engine.MpvEngine
import com.ahmsayed.litevlc.models.AppPersistedState
import com.ahmsayed.litevlc.models.PlaylistItem
import com.ahmsayed.litevlc.services.StateStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class LiteVlcApp : Application() {

    lateinit var state: AppPersistedState
        private set

    // Shared playback engine & active playlist so background audio & PiP survive Activity transitions seamlessly
    val engine: MpvEngine by lazy { MpvEngine(this) }
    val activePlaylist: MutableList<PlaylistItem> = mutableListOf()
    var activePlaylistIndex: Int = -1
    var activeLoopMode: com.ahmsayed.litevlc.models.LoopMode = com.ahmsayed.litevlc.models.LoopMode.OFF

    override fun onCreate() {
        super.onCreate()
        instance = this
        state = StateStore.load(this)

        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            logCrash("Uncaught[${thread.name}]", throwable)
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    fun saveState() {
        StateStore.save(this, state)
    }

    fun logCrash(stage: String, t: Throwable) {
        try {
            val f = File(filesDir, "crash.log")
            val ts = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(Date())
            f.appendText("[$ts] $stage: ${t.stackTraceToString()}\n\n")
        } catch (_: Throwable) {
        }
    }

    companion object {
        @Volatile
        lateinit var instance: LiteVlcApp
            private set
    }
}
