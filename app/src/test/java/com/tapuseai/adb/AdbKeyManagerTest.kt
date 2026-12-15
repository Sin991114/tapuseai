package com.tapuseai.adb

import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.security.SignatureException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AdbKeyManagerTest {

    @Test
    fun generatesPersistsReloadsAndClearsRsa2048Identity() {
        val storage = InMemoryAdbKeyStorage()
        val manager1 = AdbKeyManager(storage)

        assertFalse(manager1.hasPersistedIdentity())

        val created = manager1.getOrCreateIdentity()
        assertTrue(manager1.hasPersistedIdentity())
        assertEquals(2048, created.publicKey.modulus.bitLength())
        assertEquals(BigInteger.valueOf(65537L), created.publicKey.publicExponent)
        assertEquals(created.publicKey.modulus, (created.certificate.publicKey as RSAPublicKey).modulus)

        // Reload through a fresh AdbKeyManager sharing the same storage
        val manager2 = AdbKeyManager(storage)
        assertTrue(manager2.hasPersistedIdentity())
        val reloaded = manager2.getOrCreateIdentity()

        assertArrayEquals(created.privateKey.encoded, reloaded.privateKey.encoded)
        assertArrayEquals(created.publicKey.encoded, reloaded.publicKey.encoded)
        assertArrayEquals(created.certificate.encoded, reloaded.certificate.encoded)
        assertEquals(created.adbPublicKeyLine, reloaded.adbPublicKeyLine)

        // clearIdentity() wipes persisted material and forces fresh generation
        manager2.clearIdentity()
        assertFalse(manager2.hasPersistedIdentity())
        assertFalse(manager1.hasPersistedIdentity())

        val regenerated = manager2.getOrCreateIdentity()
        assertTrue(manager2.hasPersistedIdentity())
        assertNotEquals(created.publicKey.modulus, regenerated.publicKey.modulus)
        assertNotEquals(created.adbPublicKeyLine, regenerated.adbPublicKeyLine)
    }

    @Test
    fun selfSignedX509V3CertificateIsValidAndVerifiesSignature() {
        val storage = InMemoryAdbKeyStorage()
        val manager = AdbKeyManager(storage)
        val identity = manager.getOrCreateIdentity()

        val parsed = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(identity.certificate.encoded)) as X509Certificate

        assertEquals(3, parsed.version)
        assertEquals("SHA256withRSA", parsed.sigAlgName)
        assertEquals(parsed.issuerX500Principal, parsed.subjectX500Principal)
        assertTrue(parsed.subjectX500Principal.name.contains("CN=TapUseAI"))
        assertEquals(-1, parsed.basicConstraints) // BasicConstraints CA=false
        assertNotNull(parsed.keyUsage)
        assertTrue(parsed.keyUsage[0]) // digitalSignature
        parsed.checkValidity()
        parsed.verify(parsed.publicKey)

        // Verify signature check fails if a byte in the signature is corrupted
        val certBytes = parsed.encoded.copyOf()
        certBytes[certBytes.lastIndex] = (certBytes[certBytes.lastIndex].toInt() xor 0xFF).toByte()
        val corrupted = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate
        try {
            corrupted.verify(parsed.publicKey)
            fail("Expected SignatureException for corrupted certificate signature")
        } catch (_: SignatureException) {
            // Expected
        }
    }

    @Test
    fun encodes524ByteAdbRsaPublicKeyWithExactMontgomeryStructure() {
        val storage = InMemoryAdbKeyStorage()
        val manager = AdbKeyManager(storage)
        val identity = manager.getOrCreateIdentity()

        val line = identity.adbPublicKeyLine
        assertTrue("Expected default comment suffix, got: $line", line.endsWith(" tapuseai@android"))

        val parts = line.split(" ")
        assertEquals(2, parts.size)
        assertEquals("tapuseai@android", parts[1])

        val raw = Base64.getDecoder().decode(parts[0])
        assertEquals(524, raw.size)

        val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val rsaNumWords = buf.getInt()
        assertEquals(64, rsaNumWords)

        val n0inv = buf.getInt().toLong() and 0xFFFF_FFFFL
        val modulusWords = IntArray(64) { buf.getInt() }
        val rrWords = IntArray(64) { buf.getInt() }
        val exponent = buf.getInt().toLong() and 0xFFFF_FFFFL

        assertEquals(65537L, exponent)

        val modulus = identity.publicKey.modulus
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n0 = modulus.mod(r32)
        // n0inv == -n0^(-1) mod 2^32  =>  (n0 * n0inv) mod 2^32 == 2^32 - 1 (wait: -1 mod 2^32 = 2^32 - 1)
        val expectedN0Inv = r32.subtract(n0.modInverse(r32)).mod(r32).toLong()
        assertEquals(expectedN0Inv, n0inv)
        assertEquals(r32.subtract(BigInteger.ONE), n0.multiply(BigInteger.valueOf(n0inv)).mod(r32))

        val decodedModulus = wordsToLittleEndianBigInteger(modulusWords)
        assertEquals(modulus, decodedModulus)

        val r = BigInteger.ONE.shiftLeft(2048)
        val expectedRr = r.modPow(BigInteger.valueOf(2), modulus)
        val decodedRr = wordsToLittleEndianBigInteger(rrWords)
        assertEquals(expectedRr, decodedRr)

        // Custom comment and blank comment variants
        val customLine = manager.encodeAdbRsaPublicKey(identity.publicKey, "  custom@host  ")
        assertTrue(customLine.endsWith(" custom@host"))
        assertEquals(parts[0], customLine.substringBefore(" "))

        val noCommentLine = manager.encodeAdbRsaPublicKey(identity.publicKey, "   ")
        assertEquals(parts[0], noCommentLine)
    }

    @Test
    fun createSslContextCompletesMutualTlsHandshakeAndPresentsClientCertificate() {
        val manager = AdbKeyManager(InMemoryAdbKeyStorage())
        val identity = manager.getOrCreateIdentity()
        val clientSslContext = manager.createSslContext(identity)

        // Build an independent ephemeral server SSLContext requiring mutual client auth
        val serverKpg = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val serverKp = serverKpg.generateKeyPair()
        val serverCert = manager.buildSelfSignedX509Certificate(serverKp)
        val ks = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("server", serverKp.private as RSAPrivateKey, charArrayOf(), arrayOf(serverCert))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(ks, charArrayOf())
        }
        val permissiveTrust = object : javax.net.ssl.X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val serverSslContext = javax.net.ssl.SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, arrayOf<javax.net.ssl.TrustManager>(permissiveTrust), null)
        }

        val serverSocket = (serverSslContext.serverSocketFactory
            .createServerSocket(0, 1, InetAddress.getLoopbackAddress()) as SSLServerSocket).apply {
            needClientAuth = true
            soTimeout = 5_000
        }

        val executor = Executors.newSingleThreadExecutor()
        try {
            val serverFuture = executor.submit<ByteArray> {
                serverSocket.accept().use { accepted ->
                    val sslAccepted = accepted as SSLSocket
                    sslAccepted.soTimeout = 5_000
                    sslAccepted.startHandshake()
                    val peerCerts = sslAccepted.session.peerCertificates
                    assertTrue(peerCerts.isNotEmpty())
                    peerCerts[0].encoded
                }
            }

            (clientSslContext.socketFactory.createSocket(
                InetAddress.getLoopbackAddress(),
                serverSocket.localPort
            ) as SSLSocket).use { clientSocket ->
                clientSocket.soTimeout = 5_000
                clientSocket.startHandshake()
                assertTrue(clientSocket.session.isValid)
            }

            val receivedClientCertBytes = serverFuture.get(5, TimeUnit.SECONDS)
            assertArrayEquals(identity.certificate.encoded, receivedClientCertBytes)
        } finally {
            runCatching { serverSocket.close() }
            executor.shutdownNow()
        }
    }

    private fun wordsToLittleEndianBigInteger(words: IntArray): BigInteger {
        val be = ByteArray(words.size * 4)
        for (i in words.indices) {
            val w = words[i]
            val offset = be.size - (i + 1) * 4
            be[offset] = ((w ushr 24) and 0xFF).toByte()
            be[offset + 1] = ((w ushr 16) and 0xFF).toByte()
            be[offset + 2] = ((w ushr 8) and 0xFF).toByte()
            be[offset + 3] = (w and 0xFF).toByte()
        }
        return BigInteger(1, be)
    }
}
