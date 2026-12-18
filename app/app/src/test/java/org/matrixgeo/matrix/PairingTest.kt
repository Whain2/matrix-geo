package org.matrixgeo.matrix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.matrixgeo.matrix.PairingMac.Side

class PairingTest {
    private val secret = ByteArray(PairingCode.SECRET_BYTES) { it.toByte() }
    private val code = PairingCode("https://matrix.example.org", "@observer:example.org", Role.OBSERVER, secret)
    private val sas = "Dog Cat Lion Horse Unicorn Pig Elephant"

    @Test
    fun codeSurvivesUriRoundTrip() {
        val uri = code.toUri()
        assertTrue(uri.startsWith("matrixgeo://pair?v=1&"))
        assertEquals(code, PairingCode.parse(uri))
    }

    @Test
    fun serverWithPathAndPortSurvivesEncoding() {
        val c = code.copy(homeserver = "https://matrix.example.org:8448/base?x=1&y=2")
        assertEquals(c, PairingCode.parse(c.toUri()))
    }

    @Test
    fun foreignOrBrokenLinksAreRejected() {
        val good = code.toUri()
        assertNull(PairingCode.parse(good.replace("matrixgeo://", "https://")))
        assertNull(PairingCode.parse(good.replace("://pair", "://other")))
        assertNull(PairingCode.parse(good.replace("v=1", "v=2")))
        assertNull(PairingCode.parse(good.replace("r=observer", "r=admin")))
        assertNull(PairingCode.parse(good.replace("%40observer", "observer")))
        assertNull(PairingCode.parse(good.substringBefore("&s=")))
        assertNull(PairingCode.parse(good.substringBefore("&s=") + "&s=AAAA"))
        assertNull(PairingCode.parse(good.replace("https%3A%2F%2F", "file%3A%2F%2F")))
        assertNull(PairingCode.parse("не ссылка"))
    }

    @Test
    fun codeIsFoundInsideMessageText() {
        assertEquals(code, PairingCode.find("Код для связывания:\n${code.toUri()}\nдействует 10 минут"))
        assertEquals(code, PairingCode.find("  ${code.toUri()}  "))
    }

    @Test
    fun punctuationAfterCodeIsNotPartOfIt() {
        val uri = code.toUri()
        assertEquals(code, PairingCode.find("Код: $uri."))
        assertEquals(code, PairingCode.find("(ссылка $uri), действует 10 минут"))
        assertEquals(code, PairingCode.find("\"$uri\","))
        assertEquals(code, PairingCode.find("«$uri»"))
    }

    @Test
    fun textWithoutCodeGivesNothing() {
        assertNull(PairingCode.find("matrixgeo://pair"))
        assertNull(PairingCode.find("https://example.org/?v=1"))
        assertNull(PairingCode.find(""))
    }

    @Test
    fun secretIsNotPrinted() {
        assertFalse(code.toString().contains(code.toUri().substringAfter("&s=")))
    }

    @Test
    fun macDiffersBetweenSides() {
        val shower = PairingMac.compute(secret, Side.SHOWER, code.userId, "@phone:example.org", sas)
        val scanner = PairingMac.compute(secret, Side.SCANNER, code.userId, "@phone:example.org", sas)
        assertNotEquals(shower, scanner)
    }

    @Test
    fun macDependsOnEmojisUsersAndSecret() {
        val base = PairingMac.compute(secret, Side.SCANNER, code.userId, "@phone:example.org", sas)
        assertEquals(
            base,
            PairingMac.compute(secret.copyOf(), Side.SCANNER, code.userId, "@phone:example.org", sas),
        )
        assertNotEquals(
            base,
            PairingMac.compute(secret, Side.SCANNER, code.userId, "@phone:example.org", "$sas Pig"),
        )
        assertNotEquals(base, PairingMac.compute(secret, Side.SCANNER, code.userId, "@evil:example.org", sas))
        val other = secret.copyOf().also { it[0] = 99 }
        assertNotEquals(base, PairingMac.compute(other, Side.SCANNER, code.userId, "@phone:example.org", sas))
    }

    @Test
    fun matchesComparesWholeMac() {
        val mac = PairingMac.compute(secret, Side.SHOWER, code.userId, "@phone:example.org", sas)
        assertTrue(PairingMac.matches(mac, mac))
        assertFalse(PairingMac.matches(mac, mac.dropLast(1)))
        assertFalse(PairingMac.matches(mac, ""))
    }
}
