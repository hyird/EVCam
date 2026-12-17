package io.github.hyird.evcam.media.playback

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.system.Os
import io.github.hyird.evcam.domain.storage.PlaybackEdit
import io.github.hyird.evcam.domain.storage.PlaybackEditResult
import io.github.hyird.evcam.media.jni.NativePlayback
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.storage.StoragePathHelper
import kotlinx.coroutines.CompletableDeferred
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

object PlaybackImages {
    private val timestamp = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.US)
    private const val WIDTH = 320
    private const val HEIGHT = 180
    private const val QUALITY = 82
    private val frameTimesUs = longArrayOf(2_000_000L, 4_000_000L, 1_000_000L, 0L)
    private val generating = ConcurrentHashMap<File, CompletableDeferred<Boolean>>()

    // A sidecar is a read-through optimization. Image workers must never replace a
    // list entry with stale lock metadata or resurrect a concurrently deleted video.
    suspend fun ensureThumbnail(context: Context, video: File): File? {
        if (!NativePlayback.isLoaded) return null
        val root = video.parent ?: return null
        if (root !in PlaybackListCache.videoRoots(context)) return null
        val roots = arrayOf(root)
        val paths = arrayOf(video.absolutePath)
        val entry = NativePlayback.scan(roots, photos = false, selection = paths).singleOrNull() ?: return null
        entry.thumbnailPath?.let { return File(it) }
        if (!generateOnce(video)) return null
        return NativePlayback.scan(roots, photos = false, selection = paths).singleOrNull()?.thumbnailPath?.let(::File)
    }

    // The segment callback and a visible row can request the same JPEG at once.
    // Only that file shares a result; unrelated retrievers run on the shared decoder budget.
    private suspend fun generateOnce(video: File): Boolean {
        val result = CompletableDeferred<Boolean>()
        generating.putIfAbsent(video, result)?.let { return it.await() }
        var success = false
        try {
            success = generateThumbnail(video)
            return success
        } finally {
            result.complete(success)
            generating.remove(video)
        }
    }

    internal fun saveCapturedThumbnail(context: Context, video: File, rgba: ByteArray): Boolean {
        if (rgba.size != WIDTH * HEIGHT * 4) return false
        val root = video.parent ?: return false
        if (root !in PlaybackListCache.videoRoots(context)) return false
        return withImageIo(video) {
            val target = File(video.parentFile, video.nameWithoutExtension + ".jpg").toPath()
            if (Files.exists(target, NOFOLLOW_LINKS)) {
                return@withImageIo Files.isRegularFile(target, NOFOLLOW_LINKS) && Files.size(target) > 0
            }
            val frame = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
            frame.copyPixelsFromBuffer(ByteBuffer.wrap(rgba))
            saveJpeg(frame, target, QUALITY, video)
        }
    }

    internal fun generateThumbnail(video: File): Boolean = withImageIo(video) {
        val target = File(video.parentFile, video.nameWithoutExtension + ".jpg").toPath()
        if (Files.exists(target, NOFOLLOW_LINKS)) {
            return@withImageIo Files.isRegularFile(target, NOFOLLOW_LINKS) && Files.size(target) > 0
        }
        saveJpeg(extract(video) ?: return@withImageIo false, target, QUALITY, video)
    }

    // The ordered edit queue owns snapshot naming and serialization with video deletion.
    internal fun saveSnapshot(context: Context, roots: Array<String>, edit: PlaybackEdit.Snapshot): PlaybackEditResult {
        val expected = edit.target
        val current = NativePlayback.scan(roots, false, arrayOf(expected.path)).singleOrNull()
            ?: return PlaybackEditResult.MISSING
        if (current.identity != expected) return PlaybackEditResult.STALE
        val video = File(expected.path)
        val saved = withImageIo(video) {
            FileInputStream(video).use { input ->
                // A replacement between the scan and open must not supply the snapshot.
                val file = Os.fstat(input.fd)
                if (file.st_dev != expected.device || file.st_ino != expected.inode || file.st_size != expected.length ||
                    file.st_mtim.tv_sec != expected.modifiedSeconds || file.st_mtim.tv_nsec != expected.modifiedNanos ||
                    file.st_ctim.tv_sec != expected.changedSeconds || file.st_ctim.tv_nsec != expected.changedNanos
                ) return PlaybackEditResult.STALE
                saveFrame(context, input, edit.positionMs)
            }
        }
        return if (saved) PlaybackEditResult.APPLIED else PlaybackEditResult.IO
    }

    private fun saveFrame(context: Context, input: FileInputStream, positionMs: Int): Boolean {
        val directory = StoragePathHelper.photoDir(context).toPath()
        val stem = timestamp.format(LocalDateTime.now()) + "_snapshot"
        var target = directory.resolve("$stem.jpg")
        var index = 0
        while (Files.exists(target, NOFOLLOW_LINKS)) {
            if (++index > 999) return false
            target = directory.resolve(String.format(Locale.US, "%s_%03d.jpg", stem, index))
        }
        val retriever = MediaMetadataRetriever()
        val frame = try {
            retriever.setDataSource(input.fd)
            retriever.getFrameAtTime(positionMs.coerceAtLeast(0) * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
        } finally {
            retriever.release()
        }
        return saveJpeg(frame ?: return false, target, 95)
    }

    private inline fun withImageIo(video: File, action: () -> Boolean): Boolean = try {
        action()
    } catch (error: IOException) {
        AppLog.w("PlaybackImages", "Cannot save image for ${video.name}", error)
        false
    } catch (error: RuntimeException) {
        AppLog.w("PlaybackImages", "Cannot extract image from ${video.name}", error)
        false
    }

    private fun saveJpeg(frame: Bitmap, target: Path, quality: Int, thumbnailOf: File? = null): Boolean {
        try {
            val temp = Files.createTempFile(target.parent, ".evcam-", ".tmp")
            try {
                val written = Files.newOutputStream(temp).use {
                    frame.compress(Bitmap.CompressFormat.JPEG, quality, it)
                }
                if (!written) return false
                if (thumbnailOf != null && !Files.isRegularFile(thumbnailOf.toPath(), NOFOLLOW_LINKS)) return false
                Files.move(temp, target)
                return true
            } finally {
                Files.deleteIfExists(temp)
            }
        } finally {
            frame.recycle()
        }
    }

    private fun extract(video: File): Bitmap? {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(video.absolutePath)
            for (timeUs in frameTimesUs) {
                // Decode a single sync frame rather than dozens of intermediate P-frames.
                val option = MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                try {
                    retriever.getScaledFrameAtTime(timeUs, option, WIDTH, HEIGHT)?.let { return it }
                } catch (_: RuntimeException) {
                    // Some vendor decoders support the unscaled API only.
                }
                val frame = try {
                    retriever.getFrameAtTime(timeUs, option)
                } catch (_: RuntimeException) {
                    continue
                } ?: continue
                val scale = minOf(WIDTH.toDouble() / frame.width, HEIGHT.toDouble() / frame.height)
                if (scale >= 1.0) return frame
                try {
                    return Bitmap.createScaledBitmap(frame, (frame.width * scale).toInt().coerceAtLeast(1),
                        (frame.height * scale).toInt().coerceAtLeast(1), true)
                } finally {
                    frame.recycle()
                }
            }
            return null
        } finally {
            retriever.release()
        }
    }
}
