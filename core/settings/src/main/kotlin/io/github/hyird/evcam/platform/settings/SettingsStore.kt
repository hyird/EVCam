package io.github.hyird.evcam.platform.settings

import android.app.Application
import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.platform.log.AppLog
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

interface SettingsOwner {
    val settings: SettingsStore
}

val Context.settingsStore: SettingsStore
    get() = (applicationContext as SettingsOwner).settings

/** Construction starts one cold read. No component or UI waiter owns the read or the disk writer. */
class SettingsStore internal constructor(
    scope: CoroutineScope,
    open: () -> InputStream?,
    persist: suspend (SettingsRecord) -> Unit,
    reportFailure: (SettingsFailure) -> Unit,
) {
    constructor(app: Application) : this(SettingsFile(app))

    private constructor(file: SettingsFile) : this(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        open = file::open,
        persist = file::persist,
        reportFailure = { AppLog.e("SettingsStore", "Automatic restart blocked: ${it.message}", it) },
    )

    @Volatile private var loaded: SettingsWriter? = null
    private val loading = scope.async {
        val writer = SettingsWriter(scope, SettingsCodec.load(open), persist)
        scope.launch {
            writer.persistence.collect { status -> status.failure?.let(reportFailure) }
        }
        loaded = writer
        writer
    }

    suspend fun initialize() {
        loading.await()
    }

    // Synchronous Android callbacks racing startup must wait for the same read, never use provisional defaults.
    private val writer: SettingsWriter
        get() = loaded ?: runBlocking { loading.await() }

    val flow: StateFlow<SettingsSnapshot.All> get() = writer.flow
    val current: SettingsSnapshot.All get() = flow.value
    val persistence: StateFlow<SettingsPersistence> get() = writer.persistence

    fun update(transform: (SettingsSnapshot.All) -> SettingsSnapshot.All): SettingsSnapshot.All =
        writer.update(transform)

    fun commit(transform: (SettingsSnapshot.All) -> SettingsSnapshot.All): SettingsCommit =
        writer.commit(transform)
}

private class SettingsFile(app: Application) {
    // Resolve filesDir on the reader's IO thread, within SettingsCodec's protected read.
    private val atomic by lazy(LazyThreadSafetyMode.NONE) { AtomicFile(File(app.filesDir, "evcam-settings.bin")) }

    fun open(): InputStream? {
        val file = atomic.baseFile
        if (file.parentFile?.isDirectory != true) throw IOException("Settings directory unavailable")
        // exists() also reports false on access errors. Let AtomicFile recover its backup.
        return if (Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            Files.notExists(File(file.path + ".bak").toPath(), LinkOption.NOFOLLOW_LINKS)
        ) null else atomic.openRead().buffered()
    }

    fun persist(record: SettingsRecord) {
        val stream = atomic.startWrite()
        var finished = false
        try {
            SettingsCodec.encode(record, stream.buffered())
            // AtomicFile logs fsync and rename failures instead of propagating them.
            stream.fd.sync()
            val written = Os.fstat(stream.fd)
            atomic.finishWrite(stream)
            finished = true
            val published = Os.stat(atomic.baseFile.path)
            if (written.st_dev != published.st_dev || written.st_ino != published.st_ino) {
                throw IOException("Settings replacement did not publish revision ${record.revision}")
            }
            val directory = Os.open(requireNotNull(atomic.baseFile.parent), OsConstants.O_RDONLY, 0)
            try {
                if (!OsConstants.S_ISDIR(Os.fstat(directory).st_mode)) throw IOException("Settings directory replaced")
                Os.fsync(directory)
            } finally {
                Os.close(directory)
            }
        } catch (error: ErrnoException) {
            throw IOException("Cannot verify settings replacement", error)
        } finally {
            if (!finished) atomic.failWrite(stream)
        }
    }
}
