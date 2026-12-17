package org.matrixgeo.matrix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.matrixgeo.matrix.PairingMac.Side

class PairingSessionTest {
    private val secret = ByteArray(PairingCode.SECRET_BYTES) { it.toByte() }
    private val shower = "@observer:matrix-geo.local"
    private val scanner = "@phone:matrix-geo.local"
    private val sas = "Dog Cat Lion Horse Unicorn Pig Elephant"

    private fun session(side: Side) = PairingSession(secret, side, shower, scanner, until = 1_000)

    @Test
    fun peerMacOverSameEmojisIsAccepted() {
        val a = session(Side.SHOWER)
        val b = session(Side.SCANNER)
        val macA = a.onOwnSas(sas)!!
        val macB = b.onOwnSas(sas)!!
        a.onPeerMac(macB)
        b.onPeerMac(macA)
        assertEquals(PairingSession.Verdict.MATCH, a.decide())
        assertEquals(PairingSession.Verdict.MATCH, b.decide())
    }

    @Test
    fun reflectedOwnMacIsRejected() {
        val a = session(Side.SHOWER)
        val own = a.onOwnSas(sas)!!
        a.onPeerMac(own)
        assertEquals(PairingSession.Verdict.MISMATCH, a.decide())
    }

    @Test
    fun peerMacOverOtherEmojisIsRejected() {
        val a = session(Side.SHOWER)
        val b = session(Side.SCANNER)
        a.onOwnSas(sas)
        a.onPeerMac(b.onOwnSas("$sas Pig")!!)
        assertEquals(PairingSession.Verdict.MISMATCH, a.decide())
    }

    @Test
    fun peerMacBeforeEmojisWaitsForEmojis() {
        val a = session(Side.SHOWER)
        val b = session(Side.SCANNER)
        a.onPeerMac(b.onOwnSas(sas)!!)
        assertNull(a.decide())
        a.onOwnSas(sas)
        assertEquals(PairingSession.Verdict.MATCH, a.decide())
    }

    @Test
    fun verdictIsGivenOnce() {
        val a = session(Side.SHOWER)
        val b = session(Side.SCANNER)
        a.onOwnSas(sas)
        a.onPeerMac(b.onOwnSas(sas)!!)
        assertNotNull(a.decide())
        assertNull(a.decide())
    }

    @Test
    fun ownMacIsReturnedOnlyForFirstEmojis() {
        val a = session(Side.SHOWER)
        assertNotNull(a.onOwnSas(sas))
        assertNull(a.onOwnSas(sas))
    }

    @Test
    fun laterPeerMacDoesNotReplaceFirst() {
        val a = session(Side.SHOWER)
        val b = session(Side.SCANNER)
        a.onOwnSas(sas)
        a.onPeerMac("подделка")
        a.onPeerMac(b.onOwnSas(sas)!!)
        assertEquals(PairingSession.Verdict.MISMATCH, a.decide())
    }

    @Test
    fun codeExpiresAfterDeadline() {
        val a = session(Side.SHOWER)
        assertTrue(a.isActiveAt(1_000))
        assertFalse(a.isActiveAt(1_001))
    }
}
