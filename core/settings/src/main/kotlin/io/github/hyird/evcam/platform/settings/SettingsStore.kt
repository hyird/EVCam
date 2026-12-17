package io.github.hyird.evcam.platform.settings

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.platform.log.AppLog
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/** One process, one cold read and one disk owner. All edits publish immediately in memory. */
object SettingsStore {
    private const val TAG = "SettingsStore"
    private const val FILE_NAME = "evcam-settings.bin"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loading: Deferred<SettingsWriter>? = null
    @Volatile private var instance: SettingsWriter? = null

    @Synchronized
    private fun load(context: Context): Deferred<SettingsWriter> {
        loading?.let { return it }
        val app = context.applicationContext
        return scope.async {
            val atomic by lazy(LazyThreadSafetyMode.NONE) { AtomicFile(File(app.filesDir, FILE_NAME)) }
            val initial = SettingsCodec.load {
                val file = atomic.baseFile
                if (file.parentFile?.isDirectory != true) throw IOException("Settings directory unavailable")
                // exists() also reports false on access errors. Let AtomicFile recover its backup.
                if (Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                    Files.notExists(File(file.path + ".bak").toPath(), LinkOption.NOFOLLOW_LINKS)
                ) null else atomic.openRead().buffered()
            }
            val writer = SettingsWriter(scope, initial) { record -> persist(atomic, record) }
            scope.launch {
                writer.persistence.collect { status ->
                    status.failure?.let { AppLog.e(TAG, "Automatic restart blocked: ${it.message}", it) }
                }
            }
            instance = writer
            writer
        }.also { loading = it }
    }

    suspend fun initialize(context: Context) {
        load(context).await()
    }

    // Synchronous component callbacks must not see provisional defaults before the cold read.
    private fun writer(context: Context): SettingsWriter =
        instance ?: runBlocking { load(context).await() }

    fun flow(context: Context): StateFlow<SettingsSnapshot.All> = writer(context).flow

    fun current(context: Context): SettingsSnapshot.All = flow(context).value

    fun persistence(context: Context): StateFlow<SettingsPersistence> = writer(context).persistence

    fun update(
        context: Context,
        transform: (SettingsSnapshot.All) -> SettingsSnapshot.All,
    ): SettingsSnapshot.All = writer(context).update(transform)

    fun commit(
        context: Context,
        transform: (SettingsSnapshot.All) -> SettingsSnapshot.All,
    ): SettingsCommit = writer(context).commit(transform)

    private fun persist(atomic: AtomicFile, record: SettingsRecord) {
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
