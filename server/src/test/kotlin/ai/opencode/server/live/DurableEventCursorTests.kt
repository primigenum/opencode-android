package ai.opencode.server.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A-4a durable identity parsing and per-aggregate cursor/gap behavior. */
class DurableEventCursorTests {
    private fun identity(aggregate: String, seq: Long, id: String? = "evt_$seq", version: Int? = 1) =
        DurableEventIdentity(id = id, aggregateID = aggregate, seq = seq, version = version)

    @Test
    fun firstFrameSetsTheBaseAndSequentialFramesAdvance() {
        val cursor = DurableEventCursor()
        assertEquals(DurableEventCursor.Observation.Accepted, cursor.observe(identity("ses_a", 7, "evt_7")))
        assertEquals(DurableEventCursor.Position(seq = 7, eventID = "evt_7", version = 1), cursor.position("ses_a"))
        assertEquals(DurableEventCursor.Observation.Accepted, cursor.observe(identity("ses_a", 8, "evt_8")))
        assertEquals(DurableEventCursor.Position(seq = 8, eventID = "evt_8", version = 1), cursor.position("ses_a"))
    }

    @Test
    fun duplicateAndOldFramesAreReportedWithoutMovingTheCursor() {
        val cursor = DurableEventCursor()
        cursor.observe(identity("ses_a", 3, "evt_3"))
        assertEquals(DurableEventCursor.Observation.Duplicate, cursor.observe(identity("ses_a", 3, "evt_3_again")))
        assertEquals(DurableEventCursor.Observation.Duplicate, cursor.observe(identity("ses_a", 2, "evt_2")))
        assertEquals(DurableEventCursor.Position(seq = 3, eventID = "evt_3", version = 1), cursor.position("ses_a"))
    }

    @Test
    fun gapReportsTheMissingRangeAndResumesFromTheObservedFrame() {
        val cursor = DurableEventCursor()
        cursor.observe(identity("ses_a", 1))
        val gap = cursor.observe(identity("ses_a", 4))
        assertEquals(DurableEventCursor.Observation.Gap(expectedSeq = 2, observedSeq = 4), gap)
        assertEquals(DurableEventCursor.Position(seq = 4, eventID = "evt_4", version = 1), cursor.position("ses_a"))
        assertEquals(DurableEventCursor.Observation.Accepted, cursor.observe(identity("ses_a", 5)))
        assertEquals(DurableEventCursor.Position(seq = 5, eventID = "evt_5", version = 1), cursor.position("ses_a"))
    }

    @Test
    fun aggregatesKeepIndependentCursors() {
        val cursor = DurableEventCursor()
        assertNull(cursor.position("ses_b"))
        assertEquals(DurableEventCursor.Observation.Accepted, cursor.observe(identity("ses_a", 1)))
        assertEquals(DurableEventCursor.Observation.Accepted, cursor.observe(identity("ses_b", 10)))
        assertEquals(DurableEventCursor.Observation.Accepted, cursor.observe(identity("ses_a", 2)))
        assertEquals(DurableEventCursor.Observation.Duplicate, cursor.observe(identity("ses_b", 10)))
        assertEquals(DurableEventCursor.Position(seq = 2, eventID = "evt_2", version = 1), cursor.position("ses_a"))
        assertEquals(DurableEventCursor.Position(seq = 10, eventID = "evt_10", version = 1), cursor.position("ses_b"))
    }
}
