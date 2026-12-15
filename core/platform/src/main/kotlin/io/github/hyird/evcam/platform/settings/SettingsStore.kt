package io.github.hyird.evcam.platform.settings

import android.content.Context
import android.util.AtomicFile
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.platform.log.AppLog
import java.io.File
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch

/**
 * Single process-wide source of truth for application settings and lifecycle fences.
 * Readers observe an immutable in-memory [StateFlow] with zero disk I/O after cold load;
 * high-frequency UI slider edits coalesce into a single [AtomicFile] flush after [DEBOUNCE_MS].
 */
object SettingsStore {
    private const val TAG = "SettingsStore"
    private const val FILE_NAME = "evcam-settings.bin"
    private const val DEBOUNCE_MS = 300L

    private val initLock = Any()
    private val persistLock = Any()
    @Volatile private var loaded = false
    @Volatile private var backingFile: File? = null
    private val state = MutableStateFlow(SettingsSnapshot.All())
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val writerScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO.limitedParallelism(1) + CoroutineName("SettingsStore"),
    )

    init {
        writerScope.launch {
            for (signal in wake) {
                delay(DEBOUNCE_MS)
                flushNow(state.value)
            }
        }
    }

    fun flow(context: Context): StateFlow<SettingsSnapshot.All> {
        ensureLoaded(context)
        return state.asStateFlow()
    }

    fun current(context: Context): SettingsSnapshot.All {
        ensureLoaded(context)
        return state.value
    }

    fun update(
        context: Context,
        immediateFlush: Boolean = false,
        transform: (SettingsSnapshot.All) -> SettingsSnapshot.All,
    ): SettingsSnapshot.All {
        ensureLoaded(context)
        var changed = false
        val next = state.updateAndGet { current ->
            val candidate = transform(current)
            changed = candidate != current
            candidate
        }
        if (changed) {
            if (immediateFlush) flushNow(next) else wake.trySend(Unit)
        }
        return next
    }

    private fun ensureLoaded(context: Context) {
        if (loaded) return
        synchronized(initLock) {
            if (loaded) return
            val file = File(context.applicationContext.filesDir, FILE_NAME)
            backingFile = file
            if (file.exists()) {
                try {
                    AtomicFile(file).openRead().use { input ->
                        state.value = SettingsCodec.decode(input)
                    }
                } catch (error: Exception) {
                    AppLog.w(TAG, "Cannot load settings store, using defaults", error)
                }
            }
            loaded = true
        }
    }

    private fun flushNow(snapshot: SettingsSnapshot.All) {
        val target = backingFile ?: return
        synchronized(persistLock) {
            val atomic = AtomicFile(target)
            var stream: java.io.FileOutputStream? = null
            try {
                stream = atomic.startWrite()
                SettingsCodec.encode(snapshot, stream)
                atomic.finishWrite(stream)
            } catch (error: Exception) {
                if (stream != null) atomic.failWrite(stream)
                AppLog.w(TAG, "Cannot persist settings snapshot", error)
            }
        }
    }
}
