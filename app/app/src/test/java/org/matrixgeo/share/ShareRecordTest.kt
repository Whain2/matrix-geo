package org.matrixgeo.share

import org.junit.Assert.assertEquals
import org.junit.Test

class ShareRecordTest {
    private fun record(timeoutMs: Long) =
        ShareRecord("!r", "\$b", startTs = 0, timeoutMs = timeoutMs, strategy = Strategy.ADAPTIVE, endless = true)

    @Test
    fun dayLongSegmentRenewsHalfHourBeforeEnd() {
        val day = 24 * 60 * 60_000L
        assertEquals(day - ShareRecord.RENEW_AHEAD_MS, record(day).renewAt)
    }

    @Test
    fun shortSegmentRenewsAtTwoThirds() {
        assertEquals(120_000L, record(180_000L).renewAt)
    }
}
