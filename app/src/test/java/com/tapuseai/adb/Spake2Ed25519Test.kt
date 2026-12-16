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

    private val clientName = "adb pair client\u0000".toByteArray(StandardCharsets.US_ASCII)
    private val serverName = "adb pair server\u0000".toByteArray(StandardCharsets.US_ASCII)

    @Test
    fun groupGeneratorsMatchBoringSslAndGroupLawsHold() {
        val b = Ed25519SpakeGroup.POINT_B
        val m = Ed25519SpakeGroup.POINT_M
        val n = Ed25519SpakeGroup.POINT_N
        val l = Ed25519SpakeGroup.ORDER_L
        val eightL = l.shiftLeft(3)

        assertFalse(b.isIdentity())
        assertFalse(m.isIdentity())
        assertFalse(n.isIdentity())

        // Exact affine (x, y) coordinates from BoringSSL crypto/curve25519/spake25519.cc
        assertEquals(
            BigInteger("31406539342727633121250288103050113562375374900226415211311216773867585644232"),
            m.x
        )
        assertEquals(
            BigInteger("21177308356423958466833845032658859666296341766942662650232962324899758529114"),
            m.y
        )
        assertEquals(
            BigInteger("49918732221787544735331783592030787422991506689877079631459872391322455579424"),
            n.x
        )
        assertEquals(
            BigInteger("54629554431565467720832445949441049581317094546788069926228343916274969994000"),
            n.y
        )

        assertTrue("L * B must equal identity", Ed25519SpakeGroup.scalarMult(b, l).isIdentity())
        assertTrue("8L * M must equal identity", Ed25519SpakeGroup.scalarMult(m, eightL).isIdentity())
        assertTrue("8L * N must equal identity", Ed25519SpakeGroup.scalarMult(n, eightL).isIdentity())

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
    fun aliceAndBobAgreeOnIdentical64ByteSecretForMatchingPassword() {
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

        assertEquals(64, aliceSecret.size)
        assertArrayEquals(aliceSecret, bobSecret)
    }

    @Test
    fun matchesBoringSslSpake25519AndAospHkdfReferenceVector() {
        val password = "745343".toByteArray(StandardCharsets.US_ASCII) + ByteArray(64) { 0x42 }
        val aliceRand = ByteArray(32) { i -> (0x10 + i).toByte() }
        val bobRand = ByteArray(32) { i -> (0x80 + i).toByte() }

        val alice = Spake2Context(Spake2Role.CLIENT, clientName, serverName, randomBytes32 = aliceRand)
        val bob = Spake2Context(Spake2Role.SERVER, serverName, clientName, randomBytes32 = bobRand)

        val aliceMsg = alice.generateMessage(password)
        val bobMsg = bob.generateMessage(password)
        val aliceSecret = alice.processMessage(bobMsg)
        val bobSecret = bob.processMessage(aliceMsg)
        val aesKey = AdbPairingCrypto.deriveAes128GcmKey(aliceSecret)

        assertEquals("d043a4ae774ba6f1fe0bee3649cde5fe2b62967dd3fa1f65355d7686f45cf905", aliceMsg.toHex())
        assertEquals("d33ff8cc66ae1ab72a670935a4659d638a214f23876a3976b453196c9929a67f", bobMsg.toHex())
        assertArrayEquals(aliceSecret, bobSecret)
        assertEquals(
            "9cf93a426aeb97ce87582351129059df26096e6d58fc9355f5c85a36afedb216" +
                "42c7c6f604961e25e7cf4c68a0498eac8dfab10a10b98796b425ed3b5bf8cf00",
            aliceSecret.toHex()
        )
        assertEquals("ef12c59d72291a7308642c0f0a15e33e", aesKey.toHex())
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

        assertEquals(64, aliceSecret.size)
        assertEquals(64, bobSecret.size)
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
        var w = Ed25519SpakeGroup.decodeLittleEndian(pwHash).mod(Ed25519SpakeGroup.ORDER_L)
        if (w.testBit(0)) w = w.add(Ed25519SpakeGroup.ORDER_L)
        if (w.testBit(1)) w = w.add(Ed25519SpakeGroup.ORDER_L.shiftLeft(1))
        if (w.testBit(2)) w = w.add(Ed25519SpakeGroup.ORDER_L.shiftLeft(2))
        val maliciousPeerMsg = Ed25519SpakeGroup.scalarMult(Ed25519SpakeGroup.POINT_N, w).encode()
        try {
            alice.processMessage(maliciousPeerMsg)
            fail("Expected IllegalArgumentException when K evaluates to identity point")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }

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
