package io.github.hyird.evcam.media.camera

import io.github.hyird.evcam.platform.storage.StoragePathHelper.RecordingTarget

/** A queued target can be replaced while the muxer already prepares its predecessor. */
internal class SegmentDestinations(initial: RecordingTarget) {
    private val targets = mutableListOf(initial)
    var queued = initial
        private set
    var active: RecordingTarget? = null
        private set
    var previous: RecordingTarget? = null
        private set
    var attempt = initial
        private set
    val current get() = active ?: targets.first()
    val pending get() = queued.takeUnless { it == active }

    fun queue(target: RecordingTarget): Long {
        queued = target
        val index = targets.indexOf(target)
        if (index >= 0) return index.toLong()
        targets.add(target)
        return targets.lastIndex.toLong()
    }

    fun observe(writtenId: Long, attemptId: Long) {
        attempt = targets[attemptId.toInt()]
        if (writtenId < 0) return
        val written = targets[writtenId.toInt()]
        if (active == written) return
        previous = active
        active = written
    }
}
