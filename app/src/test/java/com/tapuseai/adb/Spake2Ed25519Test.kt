package com.tapuseai.adb

import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class Spake2Ed25519Test {

    private val clientName = "adb pair client".toByteArray(StandardCharsets.US_ASCII)
    private val serverName = "adb pair server".toByteArray(StandardCharsets.US_ASCII)

    @Test
    fun groupGeneratorsHavePrimeOrderLAndGroupLawsHold() {
        val b = Ed25519SpakeGroup.POINT_B
        val m = Ed25519SpakeGroup.POINT_M
        val n = Ed25519SpakeGroup.POINT_N
        val l = Ed25519SpakeGroup.ORDER_L

        assertFalse(b.isIdentity())
        assertFalse(m.isIdentity())
        assertFalse(n.isIdentity())

        assertTrue("L * B must equal identity", Ed25519SpakeGroup.scalarMult(b, l).isIdentity())
        assertTrue("L * M must equal identity", Ed25519SpakeGroup.scalarMult(m, l).isIdentity())
        assertTrue("L * N must equal identity", Ed25519SpakeGroup.scalarMult(n, l).isIdentity())

        // Point + (-Point) == IDENTITY
        assertTrue(Ed25519SpakeGroup.add(b, Ed25519SpakeGroup.negate(b)).isIdentity())
        assertTrue(Ed25519SpakeGroup.add(m, Ed25519SpakeGroup.negate(m)).isIdentity())
        assertTrue(Ed25519SpakeGroup.add(n, Ed25519SpakeGroup.negate(n)).isIdentity())

        // Encode/decode roundtrip preserves generators
        assertArrayEquals(b.encode(), Ed25519SpakeGroup.decodePoint(b.encode()).encode())
        assertArrayEquals(m.encode(), Ed25519SpakeGroup.decodePoint(m.encode()).encode())
        assertArrayEquals(n.encode(), Ed25519SpakeGroup.decodePoint(n.encode()).encode())
    }

    @Test
    fun aliceAndBobAgreeOnIdentical32ByteSecretForMatchingPassword() {
        val fakeEkm = ByteArray(64) { i -> ((i * 37 + 11) and 0xFF).toByte() }
        val password = "482913".toByteArray(StandardCharsets.US_ASCII) + fakeEkm

        val alice = Spake2Context(Spake2Role.CLIENT, clientName, serverName)
        val bob = Spake2Context(Spake2Role.SERVER, serverName, clientName)

        val aliceMsg = alice.generateMessage(password)
        val bobMsg = bob.generateMessage(password)

        assertEquals(32, aliceMsg.size)
        assertEquals(32, bobMsg.size)
        assertFalse(aliceMsg.contentEquals(bobMsg))

        val aliceSecret = alice.processMessage(bobMsg)
        val bobSecret = bob.processMessage(aliceMsg)

        assertEquals(32, aliceSecret.size)
        assertArrayEquals(aliceSecret, bobSecret)
    }

    @Test
    fun aliceAndBobDeriveDifferentSecretsForMismatchedPasswords() {
        val fakeEkm = ByteArray(64) { i -> (i xor 0x5A).toByte() }
        val alicePassword = "123456".toByteArray(StandardCharsets.US_ASCII) + fakeEkm
        val bobPassword = "123457".toByteArray(StandardCharsets.US_ASCII) + fakeEkm

        val fixedAliceRand = ByteArray(32) { i -> (i + 1).toByte() }
        val fixedBobRand = ByteArray(32) { i -> (i + 33).toByte() }

        val alice = Spake2Context(Spake2Role.CLIENT, clientName, serverName, randomBytes32 = fixedAliceRand)
        val bob = Spake2Context(Spake2Role.SERVER, serverName, clientName, randomBytes32 = fixedBobRand)

        val aliceMsg = alice.generateMessage(alicePassword)
        val bobMsg = bob.generateMessage(bobPassword)

        val aliceSecret = alice.processMessage(bobMsg)
        val bobSecret = bob.processMessage(aliceMsg)

        assertEquals(32, aliceSecret.size)
        assertEquals(32, bobSecret.size)
        assertFalse(aliceSecret.contentEquals(bobSecret))
    }

    @Test
    fun producesDeterministicOutputWithFixed32ByteScalars() {
        val password = "998877".toByteArray(StandardCharsets.US_ASCII) + ByteArray(64) { 0x42 }
        val aliceRand = ByteArray(32) { i -> (0x10 + i).toByte() }
        val bobRand = ByteArray(32) { i -> (0x80 + i).toByte() }

        val alice1 = Spake2Context(Spake2Role.CLIENT, clientName, serverName, randomBytes32 = aliceRand)
        val bob1 = Spake2Context(Spake2Role.SERVER, serverName, clientName, randomBytes32 = bobRand)
        val aMsg1 = alice1.generateMessage(password)
        val bMsg1 = bob1.generateMessage(password)
        val aSec1 = alice1.processMessage(bMsg1)
        val bSec1 = bob1.processMessage(aMsg1)

        val alice2 = Spake2Context(Spake2Role.CLIENT, clientName, serverName, randomBytes32 = aliceRand)
        val bob2 = Spake2Context(Spake2Role.SERVER, serverName, clientName, randomBytes32 = bobRand)
        val aMsg2 = alice2.generateMessage(password)
        val bMsg2 = bob2.generateMessage(password)
        val aSec2 = alice2.processMessage(bMsg2)
        val bSec2 = bob2.processMessage(aMsg2)

        assertArrayEquals(aMsg1, aMsg2)
        assertArrayEquals(bMsg1, bMsg2)
        assertArrayEquals(aSec1, aSec2)
        assertArrayEquals(bSec1, bSec2)
        assertArrayEquals(aSec1, bSec1)
    }

    @Test
    fun rejectsNonCanonicalAndInvalidPointEncodingsAndIdentityShare() {
        val p = Ed25519SpakeGroup.FIELD_P

        // 1. y == p (non-canonical encoding >= p)
        val encodedP = Ed25519SpakeGroup.encodeLittleEndian32(p)
        assertRejectsPoint("y == p", encodedP)

        // 2. y == 2^255 - 1 (> p)
        val maxY = ByteArray(32) { 0xFF.toByte() }
        maxY[31] = 0x7F
        assertRejectsPoint("y == 2^255 - 1", maxY)

        // 3. Non-canonical zero x (y = 1, xSign = 1)
        val nonCanonicalZeroX = ByteArray(32)
        nonCanonicalZeroX[0] = 0x01
        nonCanonicalZeroX[31] = 0x80.toByte()
        assertRejectsPoint("non-canonical zero x", nonCanonicalZeroX)

        // 4. Valid y < p that does not lie on the curve (Euler non-residue)
        val nonCurveY = findFirstNonCurveY(p)
        assertRejectsPoint("non-curve y=$nonCurveY", Ed25519SpakeGroup.encodeLittleEndian32(nonCurveY))

        // 5. processMessage rejects wrong-length peer message
        val alice = Spake2Context(Spake2Role.CLIENT, clientName, serverName)
        val password = "654321".toByteArray(StandardCharsets.US_ASCII) + ByteArray(64) { 0x07 }
        alice.generateMessage(password)
        try {
            alice.processMessage(ByteArray(31))
            fail("Expected IllegalArgumentException for 31-byte peer message")
        } catch (_: IllegalArgumentException) {
            // Expected
        }

        // 6. Identity point attack: if peer sends w * N, Alice unmasks S = (w*N) - (w*N) = O,
        //    so K = x * O = O, which processMessage MUST reject.
        val pwHash = MessageDigest.getInstance("SHA-512").digest(password)
        val w = Ed25519SpakeGroup.decodeLittleEndian(pwHash).mod(Ed25519SpakeGroup.ORDER_L)
        val maliciousPeerMsg = Ed25519SpakeGroup.scalarMult(Ed25519SpakeGroup.POINT_N, w).encode()
        try {
            alice.processMessage(maliciousPeerMsg)
            fail("Expected IllegalArgumentException when K evaluates to identity point")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    private fun assertRejectsPoint(label: String, encoded: ByteArray) {
        try {
            Ed25519SpakeGroup.decodePoint(encoded)
            fail("Expected IllegalArgumentException for $label")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    private fun findFirstNonCurveY(p: BigInteger): BigInteger {
        val exp = p.subtract(BigInteger.ONE).shiftRight(1)
        var y = BigInteger.TWO
        while (y < BigInteger.valueOf(1000L)) {
            val y2 = y.multiply(y).mod(p)
            val u = y2.subtract(BigInteger.ONE).mod(p)
            val v = Ed25519SpakeGroup.CURVE_D.multiply(y2).add(BigInteger.ONE).mod(p)
            val ratio = u.multiply(v.modInverse(p)).mod(p)
            if (ratio != BigInteger.ZERO && ratio.modPow(exp, p) != BigInteger.ONE) {
                return y
            }
            y = y.add(BigInteger.ONE)
        }
        error("Failed to find non-curve y coordinate")
    }
}
