package io.github.hyird.evcam.media.camera

import android.content.Context
import android.os.SystemClock
import io.github.hyird.evcam.media.jni.GlesNative
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.storage.StoragePathHelper
import io.github.hyird.evcam.platform.storage.StoragePathHelper.RecordingTarget
import io.github.hyird.evcam.platform.storage.StoragePathHelper.StorageLocation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import java.io.File
import java.util.function.BooleanSupplier

/** Snapshot inputs only. Never borrow the compositor or read a changing session on the I/O lane. */
internal class StoragePreparation(
    val target: RecordingTarget,
    val writable: Boolean,
    val ready: Boolean,
    val publication: Boolean?,
) {
    companion object {
        suspend fun prepare(context: Context, work: RecordingOperation.Probe, latest: File?): StoragePreparation {
            val startedMs = SystemClock.elapsedRealtime()
            val owner = currentCoroutineContext().job
            val candidate = StoragePathHelper.recordingTarget(context, work.storage, work.location)
            val target = if (candidate.location == StorageLocation.USB && candidate.directory in work.excludedUsb) {
                StoragePathHelper.recordingTarget(context, work.storage, StorageLocation.INTERNAL)
            } else candidate
            val current = work.current
            val writable = current?.location != StorageLocation.USB || current.directory.canWrite()
            owner.ensureActive()
            // A new route must pass the actual publication primitive. Routine USB health
            // checks must not create files or run cleanup on an already tested destination.
            val newRoute = (target != current && target != work.queued) ||
                (work.refreshUsb && target.location == StorageLocation.USB)
            val publication = if (writable && target.location == StorageLocation.USB && newRoute) {
                GlesNative.probePublication(target.directory.absolutePath)
            } else null
            owner.ensureActive()
            val stats = work.stats
            val ready = when {
                !writable || publication == false -> false
                !newRoute && stats == null -> true
                else -> {
                    val remaining = if (!newRoute && current == target) stats?.remainingMs ?: 0L else 0L
                    val latestPath = latest?.takeIf { it.parentFile == target.directory }?.absolutePath
                    // Cancellation revokes synchronous JNI cleanup before its next unlink.
                    val cleanup = if (work.reserve > 0) BooleanSupplier { owner.isActive } else null
                    GlesNative.prepareStorage(
                        target.directory.absolutePath, maxOf(work.profile.bitrate, stats?.bitrate ?: 0),
                        work.durationMs, work.reserve, stats?.observedBytesPerSecond ?: 0L, remaining, latestPath, cleanup,
                    ).also {
                        owner.ensureActive()
                        if (!it) AppLog.w("RecordingStorage", GlesNative.getLastError())
                    }
                }
            }
            val elapsedMs = SystemClock.elapsedRealtime() - startedMs
            if (elapsedMs >= 200L) {
                AppLog.perf(
                    "RecordingStorage", "prepareSlow", elapsedMs,
                    "location=${target.location} writable=$writable ready=$ready dir=${target.directory}",
                )
            }
            return StoragePreparation(target, writable, ready, publication)
        }
    }
}
