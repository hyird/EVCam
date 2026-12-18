package io.github.hyird.evcam.media.camera

import io.github.hyird.evcam.platform.storage.StoragePathHelper.RecordingTarget

/** IDs name destinations within ONE session, not segments or the order of their completion. */
internal class SegmentDestinations private constructor(
    private val first: Entry,
    private val last: Entry,
    private val written: Entry?,
    private val attempting: Entry,
) {
    private class Entry(val id: Long, val target: RecordingTarget, val older: Entry? = null)
    private constructor(first: Entry) : this(first, first, null, first)
    constructor(initial: RecordingTarget) : this(Entry(0, initial))

    val queuedId get() = last.id
    val activeId get() = written?.id ?: -1L
    val currentId get() = written?.id ?: first.id
    val current get() = (written ?: first).target
    val active get() = written?.target
    val attempt get() = attempting.target
    val queued get() = last.target
    val pending get() = queued.takeUnless { last === written }

    // Append without copying the session's history. Only a superseded attempt or a
    // delayed publication needs to walk past the three live entries.
    private fun entry(id: Long): Entry {
        if (id == last.id) return last
        if (id == attempting.id) return attempting
        if (written != null && id == written.id) return written
        if (id == first.id) return first
        var entry = last
        while (entry.id != id) entry = checkNotNull(entry.older)
        return entry
    }

    operator fun get(id: Long) = entry(id).target

    fun queue(target: RecordingTarget, freshMount: Boolean = false): SegmentDestinations {
        if (!freshMount && queued == target) return this
        // A -> B -> A and a remount at A's path are new identities, not aliases for A.
        return SegmentDestinations(first, Entry(last.id + 1, target, last), written, attempting)
    }

    fun observe(writtenId: Long, attemptId: Long): SegmentDestinations {
        val next = if (writtenId < 0) written else entry(writtenId)
        if (next === written && attemptId == attempting.id) return this
        return SegmentDestinations(first, last, next, entry(attemptId))
    }
}
