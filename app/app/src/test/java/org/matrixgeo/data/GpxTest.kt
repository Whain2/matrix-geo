package org.matrixgeo.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.matrixgeo.matrix.Fix
import org.matrixgeo.matrix.GeoPoint
import java.util.Locale

class GpxTest {
    private val a = Fix(GeoPoint(55.7558, 37.6173, 12.4), 1_765_900_000_000, battery = 57)
    private val b = Fix(GeoPoint(55.7560, 37.6180, null), 1_765_900_010_500)

    @Test
    fun pointsGoOldestFirstWithUtcTime() {
        val gpx = Gpx.toString("трек", listOf(b, a))
        val first = gpx.indexOf("lat=\"55.7558000\"")
        val second = gpx.indexOf("lat=\"55.7560000\"")
        assertTrue(first in 0 until second)
        assertTrue(gpx.contains("<time>2025-12-16T15:46:40Z</time>"))
        assertTrue(gpx.contains("<time>2025-12-16T15:46:50.500Z</time>"))
    }

    @Test
    fun accuracyAndBatteryGoToExtensions() {
        val gpx = Gpx.toString("трек", listOf(a, b))
        assertTrue(gpx.contains("<extensions><mg:acc>12.4</mg:acc><mg:battery>57</mg:battery></extensions>"))
        assertEquals(1, Regex("<extensions>").findAll(gpx).count())
    }

    @Test
    fun numbersUseDotInRussianLocale() {
        val saved = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("ru-RU"))
        try {
            val gpx = Gpx.toString("трек", listOf(a))
            assertTrue(gpx.contains("lon=\"37.6173000\""))
            assertTrue(gpx.contains("<mg:acc>12.4</mg:acc>"))
        } finally {
            Locale.setDefault(saved)
        }
    }

    @Test
    fun nameIsEscaped() {
        assertTrue(Gpx.toString("a<b & \"c\"", emptyList()).contains("<name>a&lt;b &amp; &quot;c&quot;</name>"))
    }
}
