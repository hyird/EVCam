package io.github.hyird.evcam.media.camera

import android.content.Context
import android.os.SystemClock
import io.github.hyird.evcam.media.jni.GlesNative
import io.github.hyird.evcam.media.recording.RecordingMetrics
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.storage.StoragePathHelper
import io.github.hyird.evcam.platform.storage.StoragePathHelper.RecordingTarget
import io.github.hyird.evcam.platform.storage.StoragePathHelper.StorageLocation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import java.io.File
import java.util.function.BooleanSupplier

/** Snapshot inputs only. Never borrow the compositor or read a changing session on the I/O lane. */
internal class StoragePreparation(
    val target: RecordingTarget,
    val checked: RecordingTarget?,
    val writable: Boolean,
    val ready: Boolean,
    val publication: Boolean?,
) {
    companion object {
        suspend fun prepare(
            context: Context,
            location: StorageLocation,
            current: RecordingTarget?,
            destination: RecordingTarget?,
            excludedUsb: File?,
            bitrate: Int,
            durationMs: Long,
            reserve: Long,
            stats: RecordingMetrics?,
            latest: File?,
        ): StoragePreparation = withContext(Dispatchers.IO) {
            // Native serializes budgets by the opened directory, not by the preferred
            // route. A stalled USB call cannot occupy the lane of a replacement disk.
            val startedMs = SystemClock.elapsedRealtime()
            val candidate = StoragePathHelper.recordingTarget(context, location)
            val target = if (candidate.location == StorageLocation.USB && candidate.directory == excludedUsb) {
                StoragePathHelper.recordingTarget(context, StorageLocation.INTERNAL)
            } else candidate
            val writable = current?.location != StorageLocation.USB || current.directory.canWrite()
            ensureActive()
            // Test the actual publication primitive before opening or queuing a USB
            // writer. Routine 5 s health checks must not create files or run cleanup.
            val publication = if (target.location == StorageLocation.USB && target != current && target != destination) {
                GlesNative.probePublication(target.directory.absolutePath)
            } else null
            ensureActive()
            val ready = if (!writable || publication == false) false else if (current != null && stats == null) true else {
                val remaining = if (current == target) stats?.remainingMs ?: 0L else 0L
                val latestPath = latest?.takeIf { it.parentFile == target.directory }?.absolutePath
                // Cancellation reaches this Job while the synchronous JNI call is
                // still running. Completion handlers would run too late to revoke it.
                val owner = coroutineContext.job
                val cleanup = if (reserve > 0) BooleanSupplier { owner.isActive } else null
                GlesNative.prepareStorage(target.directory.absolutePath, bitrate, durationMs, reserve,
                    stats?.observedBytesPerSecond ?: 0L, remaining, latestPath, cleanup).also {
                    ensureActive()
                    if (!it) AppLog.w("RecordingStorage", GlesNative.getLastError())
                }
            }
            val elapsedMs = SystemClock.elapsedRealtime() - startedMs
            if (elapsedMs >= 200L) {
                AppLog.perf(
                    "RecordingStorage",
                    "prepareSlow",
                    elapsedMs,
                    "location=${target.location} writable=$writable ready=$ready dir=${target.directory}",
                )
            }
            StoragePreparation(target, current, writable, ready, publication)
        }
    }
}
