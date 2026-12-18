package org.matrixgeo.matrix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BeaconTest {
    private val fix = Fix(GeoPoint(55.7558, 37.6173, 12.0), 1_700_000_000_123)

    @Test
    fun beaconRoundTripKeepsFixTimeAndRelation() {
        val json = Beacon.beaconContent("\$info", fix).toString()
        val parsed = Beacon.parseBeacon(json)!!
        assertEquals("\$info", parsed.beaconInfoId)
        assertEquals(fix.ts, parsed.fixes.single().ts)
        assertEquals(55.7558, parsed.fixes.single().point.lat, 1e-6)
        assertEquals(12.0, parsed.fixes.single().point.accuracyM!!, 0.5)
    }

    @Test
    fun batteryTravelsInBeaconAndTrack() {
        val charged = fix.copy(battery = 57)
        assertEquals(
            57,
            Beacon.parseBeacon(Beacon.beaconContent("\$info", charged).toString())!!.fixes.single().battery,
        )
        val track = Beacon.parseTrack(Beacon.trackContent("\$info", listOf(charged, fix)).toString())!!
        assertEquals(listOf(57, null), track.fixes.map { it.battery })
    }

    @Test
    fun beaconWithoutBatteryHasNoBatteryField() {
        assertFalse(Beacon.beaconContent("\$info", fix).has(Beacon.BATTERY_KEY))
        assertNull(Beacon.parseBeacon(Beacon.beaconContent("\$info", fix).toString())!!.fixes.single().battery)
    }

    @Test
    fun beaconHasReferenceRelationAsMsc3672Requires() {
        val c = Beacon.beaconContent("\$info", fix)
        assertEquals("m.reference", c.getJSONObject("m.relates_to").getString("rel_type"))
    }

    @Test
    fun trackRoundTripKeepsOrder() {
        val fixes = (0 until 5).map { Fix(GeoPoint(55.0 + it * 0.001, 37.0, 5.0), 1000L + it) }
        val parsed = Beacon.parseTrack(Beacon.trackContent("\$info", fixes).toString())!!
        assertEquals(fixes.map { it.ts }, parsed.fixes.map { it.ts })
    }

    @Test
    fun infoLivenessDependsOnTimeout() {
        val info = Beacon.parseInfo("\$e", "@a:b", Beacon.infoContent(true, 1_000, 60_000, "x").toString())!!
        assertTrue(info.isLiveAt(30_000))
        assertFalse(info.isLiveAt(61_000))
        val stopped = Beacon.parseInfo("\$e", "@a:b", Beacon.infoContent(false, 1_000, 60_000, "x").toString())!!
        assertFalse(stopped.isLiveAt(30_000))
    }

    @Test
    fun endlessFlagRoundTripsAndIsAbsentByDefault() {
        val endless = Beacon.infoContent(true, 1_000, 60_000, "x", endless = true)
        assertTrue(Beacon.parseInfo("\$e", "@a:b", endless.toString())!!.endless)
        val plain = Beacon.infoContent(true, 1_000, 60_000, "x")
        assertFalse(plain.has(Beacon.ENDLESS_KEY))
        assertFalse(Beacon.parseInfo("\$e", "@a:b", plain.toString())!!.endless)
    }

    @Test
    fun silenceCountsFromLastPointOrFromStart() {
        val info = Beacon.parseInfo("\$e", "@a:b", Beacon.infoContent(true, 1_000, 60_000, "x").toString())!!
        assertEquals(9_000L, info.silenceMs(latestTs = null, now = 10_000))
        assertEquals(9_000L, info.silenceMs(latestTs = 500, now = 10_000))
        assertEquals(4_000L, info.silenceMs(latestTs = 6_000, now = 10_000))
    }

    @Test
    fun sendTrackCommandKeepsSince() {
        val cmd = Beacon.parseCommand(
            Beacon.commandContent(Beacon.CMD_SEND_TRACK, "r2", since = 1_734_000_000_000).toString(),
        )!!
        assertEquals(Beacon.CMD_SEND_TRACK, cmd.action)
        assertEquals(1_734_000_000_000, cmd.since)
        assertNull(Beacon.parseCommand(Beacon.commandContent(Beacon.CMD_LOCATE_NOW, "r3").toString())!!.since)
    }

    @Test
    fun commandRoundTrip() {
        val cmd = Beacon.parseCommand(Beacon.commandContent(Beacon.CMD_LOCATE_NOW, "r1").toString())!!
        assertEquals(Beacon.CMD_LOCATE_NOW, cmd.action)
        assertEquals("r1", cmd.requestId)
    }

    @Test
    fun locationMessageTakesMsc3488UriOrFallsBackToGeoUri() {
        val ts = "\"org.matrix.msc3488.ts\":1734000000000"
        val msc3488 = Beacon.parseLocationMessage(
            "{\"msgtype\":\"m.location\",\"geo_uri\":\"geo:1,2\"," +
                "\"org.matrix.msc3488.location\":{\"uri\":\"geo:55.75,37.61;u=12\"},$ts}",
        )!!
        assertNull(msc3488.beaconInfoId)
        assertEquals(GeoPoint(55.75, 37.61, 12.0), msc3488.fixes.single().point)
        val plain = Beacon.parseLocationMessage("{\"msgtype\":\"m.location\",\"geo_uri\":\"geo:55.75,37.61\",$ts}")!!
        assertEquals(1_734_000_000_000, plain.fixes.single().ts)
        assertEquals(GeoPoint(55.75, 37.61, null), plain.fixes.single().point)
        assertNull(Beacon.parseLocationMessage("{\"msgtype\":\"m.text\",\"geo_uri\":\"geo:55.75,37.61\",$ts}"))
    }

    @Test
    fun garbageIsRejected() {
        assertNull(Beacon.parseBeacon("{}"))
        assertNull(Beacon.parseBeacon("not json"))
        assertNull(Beacon.parseTrack("{\"points\":[]}"))
        assertNull(Beacon.parseInfo(null, "@a:b", "{}"))
    }
}
