package io.github.hyird.evcam.platform.concurrent

import io.github.hyird.evcam.domain.camera.CAMERA_SLOT_COUNT
import kotlinx.coroutines.Dispatchers

/** Limits for independent work on shared dispatchers, not pools or CPU affinity. */
object MediaParallelism {
    private val cores = Runtime.getRuntime().availableProcessors()
    // Share each limit across all callers: creating another IO view would add another budget.
    val cameraIo = Dispatchers.IO.limitedParallelism((cores - 1).coerceIn(1, CAMERA_SLOT_COUNT))
    // Each decoder also uses GPU/codec resources and has several image buffers in flight.
    val thumbnails = (cores / 2).coerceIn(1, 3)
    val thumbnailIo = Dispatchers.IO.limitedParallelism(thumbnails)
}
