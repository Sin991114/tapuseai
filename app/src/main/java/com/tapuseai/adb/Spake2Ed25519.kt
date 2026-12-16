package com.tapuseai.adb

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom

enum class Spake2Role {
    CLIENT,
    SERVER
}

class Spake2Context(
    val role: Spake2Role,
    myName: ByteArray,
    theirName: ByteArray,
    randomBytes32: ByteArray? = null,
    private val secureRandom: SecureRandom = SecureRandom()
) {
    private val myNameCopy = myName.copyOf()
    private val theirNameCopy = theirName.copyOf()
    private val fixedRandom = randomBytes32?.copyOf()

    private var stateGenerated = false
    private var stateCompleted = false
    private var passwordHash: ByteArray = ByteArray(0)
    private var wScalar: BigInteger = BigInteger.ZERO
    private var xScalar: BigInteger = BigInteger.ZERO
    private var myMessage: ByteArray = ByteArray(0)

    init {
        require(fixedRandom == null || fixedRandom.size == 32) {
            "randomBytes32 must be exactly 32 bytes when provided"
        }
    }

    fun generateMessage(password: ByteArray): ByteArray {
        check(!stateGenerated) { "generateMessage() has already been called on this Spake2Context" }

        val sha512 = MessageDigest.getInstance("SHA-512")
        val pwHash = sha512.digest(password)
        var w = Ed25519SpakeGroup.decodeLittleEndian(pwHash).mod(Ed25519SpakeGroup.ORDER_L)
        // BoringSSL spake25519.cc password_scalar cofactor-clearing adjustment:
        // BoringSSL's M and N have order 8*L, so add multiples of L so (w & 7) == 0.
        if (w.testBit(0)) w = w.add(Ed25519SpakeGroup.ORDER_L)
        if (w.testBit(1)) w = w.add(Ed25519SpakeGroup.ORDER_L.shiftLeft(1))
        if (w.testBit(2)) w = w.add(Ed25519SpakeGroup.ORDER_L.shiftLeft(2))

        val x = if (fixedRandom != null) {
            val xBytes = fixedRandom.copyOf()
            // Curve25519/Ed25519 clamping ensures 8 | x (clears subgroup cofactor)
            xBytes[0] = (xBytes[0].toInt() and 0xF8).toByte()
            xBytes[31] = ((xBytes[31].toInt() and 0x3F) or 0x40).toByte()
            Ed25519SpakeGroup.decodeLittleEndian(xBytes)
        } else {
            // BoringSSL SPAKE2_generate_msg: 64 random bytes -> sc_reduce(mod L) -> left_shift_3 (*8)
            val rand64 = ByteArray(64).also { secureRandom.nextBytes(it) }
            Ed25519SpakeGroup.decodeLittleEndian(rand64)
                .mod(Ed25519SpakeGroup.ORDER_L)
                .shiftLeft(3)
        }

        val myMask = if (role == Spake2Role.CLIENT) Ed25519SpakeGroup.POINT_M else Ed25519SpakeGroup.POINT_N
        val xB = Ed25519SpakeGroup.scalarMult(Ed25519SpakeGroup.POINT_B, x)
        val wMask = Ed25519SpakeGroup.scalarMult(myMask, w)
        val tMy = Ed25519SpakeGroup.add(xB, wMask)
        val encoded = tMy.encode()

        this.passwordHash = pwHash
        this.wScalar = w
        this.xScalar = x
        this.myMessage = encoded
        this.stateGenerated = true

        return encoded.copyOf()
    }

    fun processMessage(peerMessage: ByteArray): ByteArray {
        check(stateGenerated) { "generateMessage() must be called before processMessage()" }
        check(!stateCompleted) { "processMessage() has already been called on this Spake2Context" }
        require(peerMessage.size == 32) { "peerMessage must be 32 bytes, got ${peerMessage.size}" }

        val tPeer = Ed25519SpakeGroup.decodePoint(peerMessage)
        val theirMask = if (role == Spake2Role.CLIENT) Ed25519SpakeGroup.POINT_N else Ed25519SpakeGroup.POINT_M
        val wMask = Ed25519SpakeGroup.scalarMult(theirMask, wScalar)
        val unmasked = Ed25519SpakeGroup.add(tPeer, Ed25519SpakeGroup.negate(wMask))
        val kPoint = Ed25519SpakeGroup.scalarMult(unmasked, xScalar)
        if (kPoint.isIdentity()) {
            throw IllegalArgumentException("SPAKE2 derived identity point (invalid peer share)")
        }
        val kBytes = kPoint.encode()

        val aliceName: ByteArray
        val bobName: ByteArray
        val aliceMsg: ByteArray
        val bobMsg: ByteArray
        if (role == Spake2Role.CLIENT) {
            aliceName = myNameCopy
            bobName = theirNameCopy
            aliceMsg = myMessage
            bobMsg = peerMessage
        } else {
            aliceName = theirNameCopy
            bobName = myNameCopy
            aliceMsg = peerMessage
            bobMsg = myMessage
        }

        val sha512 = MessageDigest.getInstance("SHA-512")
        updateLengthPrefixed(sha512, aliceName)
        updateLengthPrefixed(sha512, bobName)
        updateLengthPrefixed(sha512, aliceMsg)
        updateLengthPrefixed(sha512, bobMsg)
        updateLengthPrefixed(sha512, kBytes)
        updateLengthPrefixed(sha512, passwordHash)

        stateCompleted = true
        return sha512.digest()
    }

    private fun updateLengthPrefixed(digest: MessageDigest, item: ByteArray) {
        val lenBytes = ByteBuffer.allocate(8)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putLong(item.size.toLong())
            .array()
        digest.update(lenBytes)
        digest.update(item)
    }
}

object Ed25519SpakeGroup {
    val FIELD_P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19L))
    val ORDER_L: BigInteger = BigInteger.ONE.shiftLeft(252)
        .add(BigInteger("27742317777372353535851937790883648493"))
    val CURVE_D: BigInteger = BigInteger.valueOf(-121665L)
        .multiply(BigInteger.valueOf(121666L).modInverse(FIELD_P))
        .mod(FIELD_P)

    private val TWO = BigInteger.valueOf(2L)
    private val TWO_D = CURVE_D.multiply(TWO).mod(FIELD_P)
    private val P_MINUS_5_OVER_8 = FIELD_P.subtract(BigInteger.valueOf(5L)).shiftRight(3)
    private val SQRT_M1 = TWO.modPow(FIELD_P.subtract(BigInteger.ONE).shiftRight(2), FIELD_P)

    val IDENTITY: EdPoint = EdPoint(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

    // BoringSSL crypto/curve25519/spake25519.cc standard generators (32-byte compressed Ed25519 encodings)
    val POINT_B: EdPoint = decodePoint(
        hexToBytes("5866666666666666666666666666666666666666666666666666666666666666")
    )
    val POINT_M: EdPoint = decodePoint(
        hexToBytes("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e")
    )
    val POINT_N: EdPoint = decodePoint(
        hexToBytes("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778")
    )

    data class EdPoint(
        val x: BigInteger,
        val y: BigInteger,
        val z: BigInteger,
        val t: BigInteger
    ) {
        fun isIdentity(): Boolean {
            val zInv = z.modInverse(FIELD_P)
            val normX = x.multiply(zInv).mod(FIELD_P)
            val normY = y.multiply(zInv).mod(FIELD_P)
            return normX == BigInteger.ZERO && normY == BigInteger.ONE
        }

        fun encode(): ByteArray {
            val zInv = z.modInverse(FIELD_P)
            val normX = x.multiply(zInv).mod(FIELD_P)
            val normY = y.multiply(zInv).mod(FIELD_P)
            val out = encodeLittleEndian32(normY)
            if (normX.testBit(0)) {
                out[31] = (out[31].toInt() or 0x80).toByte()
            }
            return out
        }
    }

    fun negate(p: EdPoint): EdPoint = EdPoint(
        x = FIELD_P.subtract(p.x).mod(FIELD_P),
        y = p.y,
        z = p.z,
        t = FIELD_P.subtract(p.t).mod(FIELD_P)
    )

    fun add(p1: EdPoint, p2: EdPoint): EdPoint {
        val a = p1.y.subtract(p1.x).mod(FIELD_P)
            .multiply(p2.y.subtract(p2.x).mod(FIELD_P)).mod(FIELD_P)
        val b = p1.y.add(p1.x).mod(FIELD_P)
            .multiply(p2.y.add(p2.x).mod(FIELD_P)).mod(FIELD_P)
        val c = TWO_D.multiply(p1.t).mod(FIELD_P).multiply(p2.t).mod(FIELD_P)
        val d = TWO.multiply(p1.z).mod(FIELD_P).multiply(p2.z).mod(FIELD_P)
        val e = b.subtract(a).mod(FIELD_P)
        val f = d.subtract(c).mod(FIELD_P)
        val g = d.add(c).mod(FIELD_P)
        val h = b.add(a).mod(FIELD_P)
        return EdPoint(
            x = e.multiply(f).mod(FIELD_P),
            y = g.multiply(h).mod(FIELD_P),
            z = f.multiply(g).mod(FIELD_P),
            t = e.multiply(h).mod(FIELD_P)
        )
    }

    fun dbl(p: EdPoint): EdPoint {
        val a = p.x.multiply(p.x).mod(FIELD_P)
        val b = p.y.multiply(p.y).mod(FIELD_P)
        val c = TWO.multiply(p.z).mod(FIELD_P).multiply(p.z).mod(FIELD_P)
        val d = FIELD_P.subtract(a).mod(FIELD_P)
        val xy = p.x.add(p.y).mod(FIELD_P)
        val e = xy.multiply(xy).mod(FIELD_P).subtract(a).subtract(b).mod(FIELD_P)
        val g = d.add(b).mod(FIELD_P)
        val f = g.subtract(c).mod(FIELD_P)
        val h = d.subtract(b).mod(FIELD_P)
        return EdPoint(
            x = e.multiply(f).mod(FIELD_P),
            y = g.multiply(h).mod(FIELD_P),
            z = f.multiply(g).mod(FIELD_P),
            t = e.multiply(h).mod(FIELD_P)
        )
    }

    fun scalarMult(point: EdPoint, scalar: BigInteger): EdPoint {
        require(scalar.signum() >= 0) { "Scalar must be non-negative" }
        if (scalar.signum() == 0) return IDENTITY
        var acc = IDENTITY
        for (bit in scalar.bitLength() - 1 downTo 0) {
            acc = dbl(acc)
            if (scalar.testBit(bit)) {
                acc = add(acc, point)
            }
        }
        return acc
    }

    fun decodePoint(encoded: ByteArray): EdPoint {
        require(encoded.size == 32) { "Ed25519 encoded point must be 32 bytes, got ${encoded.size}" }
        val xSign = (encoded[31].toInt() ushr 7) and 1
        val yBytes = encoded.copyOf()
        yBytes[31] = (yBytes[31].toInt() and 0x7F).toByte()
        val y = decodeLittleEndian(yBytes)
        if (y >= FIELD_P) {
            throw IllegalArgumentException("Ed25519 y coordinate >= p")
        }

        val y2 = y.multiply(y).mod(FIELD_P)
        val u = y2.subtract(BigInteger.ONE).mod(FIELD_P)
        val v = CURVE_D.multiply(y2).add(BigInteger.ONE).mod(FIELD_P)
        val v2 = v.multiply(v).mod(FIELD_P)
        val v3 = v2.multiply(v).mod(FIELD_P)
        val v7 = v3.multiply(v3).mod(FIELD_P).multiply(v).mod(FIELD_P)
        val uv7 = u.multiply(v7).mod(FIELD_P)
        var x = u.multiply(v3).mod(FIELD_P)
            .multiply(uv7.modPow(P_MINUS_5_OVER_8, FIELD_P))
            .mod(FIELD_P)

        val vx2 = v.multiply(x).mod(FIELD_P).multiply(x).mod(FIELD_P)
        if (vx2 != u) {
            val negU = FIELD_P.subtract(u).mod(FIELD_P)
            if (vx2 == negU) {
                x = x.multiply(SQRT_M1).mod(FIELD_P)
            } else {
                throw IllegalArgumentException("Invalid Ed25519 point: no curve root")
            }
        }

        if (x == BigInteger.ZERO && xSign == 1) {
            throw IllegalArgumentException("Invalid Ed25519 point: non-canonical zero x")
        }
        if (x.testBit(0) != (xSign == 1)) {
            x = FIELD_P.subtract(x).mod(FIELD_P)
        }
        return EdPoint(x, y, BigInteger.ONE, x.multiply(y).mod(FIELD_P))
    }

    fun decodeLittleEndian(bytes: ByteArray): BigInteger {
        if (bytes.isEmpty()) return BigInteger.ZERO
        return BigInteger(1, bytes.reversedArray())
    }

    fun encodeLittleEndian32(value: BigInteger): ByteArray {
        val out = ByteArray(32)
        val be = value.toByteArray()
        var outIdx = 0
        for (i in be.lastIndex downTo 0) {
            if (outIdx >= 32) break
            out[outIdx++] = be[i]
        }
        return out
    }

    private fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0)
        return ByteArray(hex.length / 2) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }
}
