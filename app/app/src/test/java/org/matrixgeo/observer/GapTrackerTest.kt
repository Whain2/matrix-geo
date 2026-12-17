package org.matrixgeo.observer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GapTrackerTest {
    @Test
    fun eventArrivedBeforeCheckIsNotRequested() {
        val g = GapTracker()
        assertTrue(g.onPushed("\$a", latestTs = 100, now = 1_000))
        g.markSeen("\$a")
        assertFalse(g.collectMissing(dueBefore = 1_000))
        assertNull(g.takeRequest())
    }

    @Test
    fun pushForAlreadySeenEventIsIgnored() {
        val g = GapTracker()
        g.markSeen("\$a")
        assertFalse(g.onPushed("\$a", latestTs = 100, now = 1_000))
        assertFalse(g.collectMissing(dueBefore = 1_000))
    }

    @Test
    fun missingEventRequestsTrackFromLatestPointBeforePush() {
        val g = GapTracker()
        g.onPushed("\$a", latestTs = 100, now = 1_000)
        assertTrue(g.collectMissing(dueBefore = 1_000))
        assertEquals(GapTracker.Request(since = 100, missing = 1), g.takeRequest())
        assertNull(g.takeRequest())
    }

    @Test
    fun pushNotYetDueStaysExpected() {
        val g = GapTracker()
        g.onPushed("\$a", latestTs = 100, now = 2_000)
        assertFalse(g.collectMissing(dueBefore = 1_999))
        assertTrue(g.collectMissing(dueBefore = 2_000))
    }

    @Test
    fun missingEventsAccumulateFromEarliestUntilTaken() {
        val g = GapTracker()
        g.onPushed("\$a", latestTs = 300, now = 1_000)
        g.onPushed("\$b", latestTs = 200, now = 1_100)
        g.collectMissing(dueBefore = 1_000)
        g.collectMissing(dueBefore = 1_100)
        g.onPushed("\$c", latestTs = 500, now = 1_200)
        g.collectMissing(dueBefore = 1_200)
        assertEquals(GapTracker.Request(since = 200, missing = 3), g.takeRequest())
    }

    @Test
    fun oldestSeenIdsAreForgotten() {
        val g = GapTracker(seenMax = 2)
        g.markSeen("\$a")
        g.markSeen("\$b")
        g.markSeen("\$c")
        assertTrue(g.onPushed("\$a", latestTs = 0, now = 0))
        assertFalse(g.onPushed("\$c", latestTs = 0, now = 0))
    }
}
