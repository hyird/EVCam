package io.github.hyird.evcam.platform.settings

import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

sealed class SettingsFailure(message: String, cause: Throwable? = null) : IOException(message, cause) {
    class Corrupt(message: String, cause: Throwable? = null) : SettingsFailure(message, cause)
    class NewerVersion(version: Int) : SettingsFailure("Unsupported settings version $version")
    class Read(cause: Throwable) : SettingsFailure("Cannot read settings", cause)
    class Write(cause: Throwable) : SettingsFailure("Cannot persist settings", cause)
}

/** One coherent view for both main-thread and worker launch decisions. */
data class SettingsPersistence(
    val runtime: SettingsSnapshot.RuntimeFence,
    val exitFromThisProcess: Boolean,
    val restartEnabled: Boolean,
    val failure: SettingsFailure?,
)

/** Cancelling an observer does not cancel a process-owned disk write. */
class SettingsCommit internal constructor(val revision: Long, val runtime: SettingsSnapshot.RuntimeFence) {
    private val completion = CompletableDeferred<Result<Unit>>()

    suspend fun await(): Result<Unit> = completion.await()

    internal fun finish(error: SettingsFailure?) {
        completion.complete(if (error == null) Result.success(Unit) else Result.failure(error))
    }
}

internal data class SettingsRecord(val revision: Long, val snapshot: SettingsSnapshot.All)

internal sealed interface SettingsLoad {
    data object Missing : SettingsLoad
    data class Loaded(val record: SettingsRecord) : SettingsLoad
    data class Protected(val failure: SettingsFailure) : SettingsLoad
}

/**
 * Only the consumer touches storage. The monitor orders edits and transfers immutable records;
 * it never spans I/O or confirmation callbacks. Critical records absorb older debounced edits.
 */
internal class SettingsWriter(
    scope: CoroutineScope,
    initial: SettingsLoad,
    private val persist: suspend (SettingsRecord) -> Unit,
) {
    private data class Write(val record: SettingsRecord, val commit: SettingsCommit? = null)

    private val loadFailure = (initial as? SettingsLoad.Protected)?.failure
    private var current = when (initial) {
        is SettingsLoad.Loaded -> initial.record
        SettingsLoad.Missing -> SettingsRecord(0, SettingsSnapshot.All())
        is SettingsLoad.Protected -> SettingsRecord(0, SettingsSnapshot.All(startup = SettingsSnapshot.Startup(autoStartOnBoot = false)))
    }
    private val originalExitGeneration = current.snapshot.runtime.manualExitGeneration
    private var confirmed = current.revision
    private var required = confirmed
    private var failure: SettingsFailure? = loadFailure
    private val state = MutableStateFlow(current.snapshot)
    private val safety = MutableStateFlow(persistenceState())
    val flow = state.asStateFlow()
    val persistence = safety.asStateFlow()

    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val critical = ArrayDeque<Write>()
    private var delayed: SettingsRecord? = null

    init {
        if (loadFailure == null) scope.launch {
            for (signal in wake) {
                while (true) {
                    val write = nextWrite() ?: break
                    val error = try {
                        persist(write.record)
                        null
                    } catch (error: IOException) {
                        SettingsFailure.Write(error)
                    } catch (error: SecurityException) {
                        SettingsFailure.Write(error)
                    }
                    synchronized(this@SettingsWriter) {
                        if (error == null) confirmed = write.record.revision
                        failure = error
                        safety.value = persistenceState()
                    }
                    write.commit?.finish(error)
                }
            }
        }
    }

    private fun persistenceState() = SettingsPersistence(
        runtime = current.snapshot.runtime,
        exitFromThisProcess = current.snapshot.runtime.manualExitGeneration != originalExitGeneration,
        restartEnabled = failure == null && confirmed >= required && current.snapshot.startup.autoStartOnBoot,
        failure = failure,
    )

    private suspend fun nextWrite(): Write? {
        while (true) {
            val candidate = synchronized(this) {
                critical.removeFirstOrNull()?.let { return it }
                delayed ?: return null
            }
            // A new ordinary edit resets the quiet period. A critical commit bypasses it.
            if (withTimeoutOrNull(300L) { wake.receive() } != null) continue
            synchronized(this) {
                if (delayed === candidate) {
                    delayed = null
                    return Write(candidate)
                }
            }
        }
    }

    @Synchronized
    fun update(transform: (SettingsSnapshot.All) -> SettingsSnapshot.All): SettingsSnapshot.All {
        val previous = current.snapshot
        val next = transform(previous)
        if (next == previous) return previous
        require(next.runtime == previous.runtime && next.startup.autoStartOnBoot == previous.startup.autoStartOnBoot) {
            "Lifecycle changes require a commit"
        }
        current = SettingsRecord(current.revision + 1, next)
        if (loadFailure == null) {
            delayed = current
            wake.trySend(Unit)
        }
        state.value = next
        return next
    }

    @Synchronized
    fun commit(transform: (SettingsSnapshot.All) -> SettingsSnapshot.All): SettingsCommit {
        val next = transform(current.snapshot)
        current = SettingsRecord(current.revision + 1, next)
        required = current.revision
        val commit = SettingsCommit(required, next.runtime)
        if (loadFailure == null) {
            delayed = null
            critical.addLast(Write(current, commit))
            wake.trySend(Unit)
        } else {
            commit.finish(loadFailure)
        }
        safety.value = persistenceState()
        state.value = current.snapshot
        return commit
    }
}
