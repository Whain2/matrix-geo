package org.matrixgeo.matrix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale

class GeoUriTest {
    @Test
    fun formatUsesDotEvenInRussianLocale() {
        val saved = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("ru-RU"))
        try {
            assertEquals("geo:55.755800,37.617300;u=12", GeoUri.format(GeoPoint(55.7558, 37.6173, 12.4)))
        } finally {
            Locale.setDefault(saved)
        }
    }

    @Test
    fun formatWithoutAccuracyHasNoUncertainty() {
        assertEquals("geo:-33.868800,151.209300", GeoUri.format(GeoPoint(-33.8688, 151.2093, null)))
    }

    @Test
    fun parseRoundTrip() {
        val p = GeoUri.parse("geo:55.755800,37.617300;u=12")!!
        assertEquals(55.7558, p.lat, 1e-9)
        assertEquals(37.6173, p.lon, 1e-9)
        assertEquals(12.0, p.accuracyM!!, 1e-9)
    }

    @Test
    fun parseAcceptsAltitudeAndOtherParams() {
        val p = GeoUri.parse("geo:48.2010,16.3695,183;crs=wgs84;u=40")!!
        assertEquals(48.2010, p.lat, 1e-9)
        assertEquals(40.0, p.accuracyM!!, 1e-9)
    }

    @Test
    fun parseRejectsGarbageAndOutOfRange() {
        assertNull(GeoUri.parse("https://example.org"))
        assertNull(GeoUri.parse("geo:abc,def"))
        assertNull(GeoUri.parse("geo:91.0,10.0"))
        assertNull(GeoUri.parse("geo:10.0"))
    }
}
