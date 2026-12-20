package com.visor.rapido

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import uniffi.photo_core.PhotoEngine
import uniffi.photo_core.PhotoEntry
import java.io.File
import java.util.concurrent.ConcurrentHashMap

object EngineHolder {
    @Volatile
    private var engine: PhotoEngine? = null

    @Volatile
    var currentPhotos: List<PhotoEntry> = emptyList()

    val recentlyDeletedIds: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    val appIoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun get(context: Context): PhotoEngine {
        return engine ?: synchronized(this) {
            engine ?: run {
                val cacheDir = File(context.applicationContext.cacheDir, "photo_core").absolutePath
                PhotoEngine(cacheDir, 280u).also { engine = it }
            }
        }
    }
}
