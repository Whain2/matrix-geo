package org.matrixgeo.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.matrixgeo.matrix.Fix
import org.matrixgeo.matrix.GeoPoint

class MotionPolicyTest {
    private val lat0 = 55.75
    private val lon0 = 37.62

    // Смещение на север в метрах.
    private fun fix(northM: Double, ts: Long, acc: Double? = 5.0) =
        Fix(GeoPoint(lat0 + northM / 111_195.0, lon0, acc), ts)

    @Test
    fun firstFixIsSentAndModeStartsMoving() {
        val p = MotionPolicy()
        assertEquals(Mode.MOVING, p.mode)
        assertTrue(p.onFix(fix(0.0, 0)).send)
    }

    @Test
    fun movingSendsAfterDistanceOrSilence() {
        val p = MotionPolicy()
        p.onFix(fix(0.0, 0))
        assertFalse(p.onFix(fix(5.0, 10_000)).send)
        assertTrue(p.onFix(fix(40.0, 20_000)).send)
        assertTrue(p.onFix(fix(40.0, 80_000)).send)
    }

    @Test
    fun movingIgnoresShiftSmallerThanAccuracy() {
        val p = MotionPolicy()
        p.onFix(fix(0.0, 0, acc = 60.0))
        assertFalse(p.onFix(fix(40.0, 10_000, acc = 60.0)).send)
        assertTrue(p.onFix(fix(70.0, 20_000, acc = 60.0)).send)
    }

    @Test
    fun fixWithoutAccuracyNeitherMovesAnchorNorIsSentBeforeSilence() {
        val p = MotionPolicy()
        p.onFix(fix(0.0, 0))
        assertFalse(p.onFix(fix(500.0, 10_000, acc = null)).send)
        assertTrue(p.onFix(fix(20.0, 20_000)).send)
        assertTrue(p.onFix(fix(500.0, 80_000, acc = null)).send)
    }

    @Test
    fun stationaryIsNotLeftByFixWithoutAccuracy() {
        val p = MotionPolicy()
        var ts = 0L
        while (ts <= 120_000) {
            p.onFix(fix(0.0, ts))
            ts += 10_000
        }
        assertEquals(Mode.STATIONARY, p.mode)
        assertFalse(p.onFix(fix(500.0, ts, acc = null)).modeChanged)
        assertEquals(Mode.STATIONARY, p.mode)
    }

    @Test
    fun switchesToStationaryAfterTwoMinutesInPlace() {
        val p = MotionPolicy()
        var ts = 0L
        while (ts < 120_000) {
            p.onFix(fix(3.0 * (ts % 20_000 / 10_000), ts))
            ts += 10_000
        }
        val d = p.onFix(fix(0.0, ts))
        assertTrue(d.modeChanged)
        assertTrue(d.send)
        assertEquals(Mode.STATIONARY, p.mode)
        assertTrue(p.request().passive)
        assertFalse(p.request().highAccuracy)
    }

    @Test
    fun stationarySendsOnlyHeartbeat() {
        val p = MotionPolicy()
        for (ts in 0L..130_000L step 10_000) p.onFix(fix(0.0, ts))
        assertEquals(Mode.STATIONARY, p.mode)
        assertFalse(p.onFix(fix(10.0, 250_000, acc = 40.0)).send)
        assertTrue(p.onFix(fix(10.0, 440_000, acc = 40.0)).send)
    }

    @Test
    fun networkJitterOnStationaryDoesNotWakeUp() {
        val p = MotionPolicy()
        for (ts in 0L..130_000L step 10_000) p.onFix(fix(0.0, ts))
        // 80 м при погрешности 60 м укладываются в порог 30 + 60 м.
        val d = p.onFix(fix(80.0, 250_000, acc = 60.0))
        assertFalse(d.modeChanged)
        assertEquals(Mode.STATIONARY, p.mode)
    }

    @Test
    fun leavingStationaryReturnsToMoving() {
        val p = MotionPolicy()
        for (ts in 0L..130_000L step 10_000) p.onFix(fix(0.0, ts))
        val d = p.onFix(fix(150.0, 250_000, acc = 20.0))
        assertTrue(d.modeChanged)
        assertTrue(d.send)
        assertEquals(Mode.MOVING, p.mode)
        assertTrue(p.request().highAccuracy)
    }

    @Test
    fun forcedFixIsSentEvenWhenStationary() {
        val p = MotionPolicy()
        for (ts in 0L..130_000L step 10_000) p.onFix(fix(0.0, ts))
        p.forceNext()
        assertTrue(p.onFix(fix(0.0, 140_000)).send)
        assertFalse(p.onFix(fix(0.0, 150_000)).send)
    }

    @Test
    fun forcedWaitsForAccurateFix() {
        val p = MotionPolicy()
        p.onFix(fix(0.0, 0))
        p.forceNext()
        assertFalse(p.onFix(fix(0.0, 1_000, acc = 80.0)).send)
        assertFalse(p.onFix(fix(0.0, 3_000, acc = 50.0)).send)
        val d = p.onFix(fix(0.0, 5_000, acc = 20.0))
        assertTrue(d.send)
        assertEquals(5_000L, d.sendFix!!.ts)
    }

    @Test
    fun forcedSendsBestFixAfterSettleTime() {
        val p = MotionPolicy()
        p.onFix(fix(0.0, 0))
        p.forceNext()
        assertFalse(p.onFix(fix(0.0, 1_000, acc = 80.0)).send)
        assertFalse(p.onFix(fix(0.0, 6_000, acc = 60.0)).send)
        val d = p.onFix(fix(0.0, 11_000, acc = 90.0))
        assertTrue(d.send)
        assertEquals(6_000L, d.sendFix!!.ts)
    }

    @Test
    fun endForcedReturnsBestFixOnce() {
        val p = MotionPolicy()
        p.onFix(fix(0.0, 0))
        p.forceNext()
        p.onFix(fix(0.0, 1_000, acc = 80.0))
        assertEquals(1_000L, p.endForced()!!.ts)
        assertEquals(null, p.endForced())
    }

    @Test
    fun coarseFixIsSkippedWhileGoodOneIsFresh() {
        val p = MotionPolicy()
        p.onFix(fix(0.0, 0, acc = 5.0))
        assertFalse(p.onFix(fix(300.0, 10_000, acc = 500.0)).send)
    }

    @Test
    fun continuousSendsEveryFix() {
        val p = MotionPolicy(Strategy.CONTINUOUS)
        assertEquals(5_000, p.request().intervalMs)
        for (ts in 0L..60_000L step 5_000) assertTrue(p.onFix(fix(0.0, ts)).send)
    }

    @Test
    fun distanceMatchesKnownValue() {
        // Один градус широты около 111,2 км.
        val d = MotionPolicy.distanceM(GeoPoint(55.0, 37.0, null), GeoPoint(56.0, 37.0, null))
        assertEquals(111_195.0, d, 50.0)
    }
}
