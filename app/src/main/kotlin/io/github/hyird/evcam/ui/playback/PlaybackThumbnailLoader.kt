package io.github.hyird.evcam.ui.playback

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.util.LruCache
import io.github.hyird.evcam.domain.storage.PlaybackListEntry
import io.github.hyird.evcam.media.playback.PlaybackImages
import io.github.hyird.evcam.platform.concurrent.MediaParallelism
import io.github.hyird.evcam.platform.log.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

internal class PlaybackThumbnailLoader(context: Context, private val scope: CoroutineScope) {
    private data class Image(val entry: PlaybackListEntry, val photo: Boolean, val preview: Boolean)

    private val app = context.applicationContext
    private val screenWidth = context.resources.displayMetrics.widthPixels
    private val screenHeight = context.resources.displayMetrics.heightPixels
    private val queue = PlaybackImageQueue<Image, Bitmap>(MediaParallelism.thumbnails, ::decode)
    private val cache = object : LruCache<PlaybackListEntry, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: PlaybackListEntry, value: Bitmap) = value.allocationByteCount
    }
    private var started = false

    fun thumbnail(group: VideoGroup, show: (Bitmap) -> Unit): (() -> Unit)? {
        if (started) cache.get(group.entry)?.let {
            show(it)
            return null
        }
        return queue.request(Image(group.entry, group.isPhoto, preview = false), preview = false) {
            if (it != null) show(it)
        }
    }

    fun preview(group: VideoGroup, show: (Bitmap?) -> Unit): (() -> Unit)? =
        queue.request(Image(group.entry, photo = true, preview = true), preview = true, show)

    fun start() {
        started = true
        queue.start()
    }

    fun stop() {
        started = false
        queue.stop()
        cache.evictAll()
    }

    fun close() {
        queue.close()
        cache.evictAll()
    }

    private fun decode(image: Image) {
        scope.launch {
            val bitmap = withContext(MediaParallelism.thumbnailIo) {
                try {
                    load(image)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    AppLog.w("PlaybackImages", "Cannot decode image", error)
                    null
                }
            }
            if (started && !image.preview && bitmap != null) cache.put(image.entry, bitmap)
            queue.finish(image, bitmap)
        }
    }

    private suspend fun load(image: Image): Bitmap? {
        val entry = image.entry
        val file = if (image.photo) File(entry.path) else {
            entry.thumbnailPath?.let(::File)?.takeIf { it.isFile }
                ?: PlaybackImages.ensureThumbnail(app, File(entry.path))
                ?: return null
        }
        val width = if (image.preview) screenWidth else 320
        val height = if (image.preview) screenHeight else 180
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
            val size = info.size
            val scale = minOf(width.toDouble() / size.width, height.toDouble() / size.height)
            if (scale < 1.0) decoder.setTargetSize(
                (size.width * scale).toInt().coerceAtLeast(1),
                (size.height * scale).toInt().coerceAtLeast(1),
            )
        }
    }
}
