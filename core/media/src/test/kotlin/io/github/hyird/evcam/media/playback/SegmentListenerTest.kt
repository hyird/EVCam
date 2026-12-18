package io.github.hyird.evcam.media.playback

import io.github.hyird.evcam.domain.storage.PlaybackIdentity
import io.github.hyird.evcam.media.recording.RecordingStage
import io.github.hyird.evcam.media.recording.SegmentPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SegmentListenerTest {
    private val first = PlaybackIdentity("/usb/A.mp4", 4, 5, 4, 9, 512, 13, 0, 14, 0)
    private val pixels = byteArrayOf(1, 2, 3, 4)

    @Test fun staleAndDuplicateCallbacksCannotRetroactivelyPublishAFailedSegment() {
        val indexed = mutableListOf<PlaybackIdentity?>()
        val listener = SegmentListener(0x1_0000_0001L) { _, _, identity -> indexed.add(identity) }
        val session = listener.bindNativeSession()
        assertEquals(0L, listener.bindNativeSession())
        fun publish(id: Long, who: Long = session) = listener.onNativeSegmentResult(
            who, id, 0, SegmentPhase.PUBLISHED.code, RecordingStage.NONE.code, first.path, pixels, first,
        )
        publish(4, session - 1)
        listener.onNativeSegmentResult(session, 0, 0, SegmentPhase.PUBLISHING.code,
            RecordingStage.PUBLISH.code, first.path, pixels, first)
        publish(0)
        assertTrue(indexed.isEmpty())
        assertNull(listener.latest)
        publish(1)
        publish(1)
        assertEquals(listOf(first), indexed)
        assertEquals(File(first.path), listener.latest)
        assertEquals(1L, listener.lastResult?.segmentId)
        assertEquals(0L, listener.failedDestination())
        assertNull(listener.failedDestination())
    }

    @Test fun bothRetiredAndLastSegmentFailuresSurviveEvenAtTheSameDestination() {
        for (destination in listOf(0L, 0x1_0000_0001L)) {
            val listener = SegmentListener(71) { _, _, _ -> error("failed file indexed") }
            val session = listener.bindNativeSession()
            val retired = 0x1_0000_0001L
            listener.onNativeSegmentResult(session, retired, 0, SegmentPhase.FINALIZING.code,
                RecordingStage.INDEX.code, null, null, null)
            listener.onNativeSegmentResult(session, retired + 1, destination, SegmentPhase.VALIDATING.code,
                RecordingStage.PUBLISH.code, null, null, null)
            assertEquals(0L, listener.failedDestination())
            assertEquals(destination, listener.failedDestination())
            assertNull(listener.failedDestination())
            assertEquals(retired + 1, listener.lastResult?.segmentId)
            assertEquals(SegmentPhase.VALIDATING, listener.lastResult?.phase)
            assertNull(listener.latest)
        }
    }

    @Test fun failedPreparationOrWriteDoesNotQuarantineTheLastPublishedVolume() {
        for ((phase, fault) in listOf(
            SegmentPhase.PREPARING to RecordingStage.PREPARE,
            SegmentPhase.RESERVED to RecordingStage.PREPARE,
            SegmentPhase.STAGED to RecordingStage.WRITE,
            SegmentPhase.WRITING to RecordingStage.SYNC,
        )) {
            val indexed = mutableListOf<ByteArray?>()
            val listener = SegmentListener(11) { _, rgba, _ -> indexed.add(rgba) }
            val session = listener.bindNativeSession()
            listener.onNativeSegmentResult(session, 0, 0, SegmentPhase.PUBLISHED.code,
                RecordingStage.NONE.code, first.path, pixels, first)
            listener.onNativeSegmentResult(session, 1, 9, phase.code, fault.code, null, null, null)
            assertSame(pixels, indexed.single())
            assertEquals(File(first.path), listener.latest)
            assertEquals(9L, listener.lastResult?.destinationId)
            assertEquals(fault, listener.lastResult?.fault)
            assertNull(listener.failedDestination())
        }
    }

    @Test fun overlappingWritersDoNotAssociateTheOldCoverWithASamePathReplacement() {
        val indexed = mutableListOf<Pair<PlaybackIdentity?, ByteArray?>>()
        fun writer(session: Long) = SegmentListener(session) { _, rgba, identity -> indexed.add(identity to rgba) }
        val old = writer(1)
        val current = writer(2)
        val oldSession = old.bindNativeSession()
        val currentSession = current.bindNativeSession()
        val replacement = first.copy(directoryInode = 92, inode = 154)
        current.onNativeSegmentResult(currentSession, 0, 0, SegmentPhase.PUBLISHED.code,
            RecordingStage.NONE.code, replacement.path, pixels, replacement)
        old.onNativeSegmentResult(oldSession, 0, 0, SegmentPhase.PUBLISHED.code,
            RecordingStage.NONE.code, first.path, pixels, null)
        old.onNativeSegmentResult(oldSession, 1, 8, SegmentPhase.PUBLISHING.code,
            RecordingStage.PUBLISH.code, null, null, null)
        assertEquals(listOf(replacement to pixels, null to null), indexed)
        assertEquals(8L, old.failedDestination())
        assertNull(current.failedDestination())
        assertEquals(replacement, current.lastResult?.identity)
    }
}
