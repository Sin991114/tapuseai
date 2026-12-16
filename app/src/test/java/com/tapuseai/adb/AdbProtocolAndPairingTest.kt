package com.tapuseai.adb

import java.io.DataInputStream
import java.io.EOFException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateKey
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AdbProtocolAndPairingTest {

    // -------------------------------------------------------------------------
    // 1. AdbPairingCrypto unit tests
    // -------------------------------------------------------------------------

    @Test
    fun pairingCryptoDerivesHkdfKeyAndFormatsLittleEndianNonce() {
        val sharedSecret = ByteArray(64) { i -> (i * 7 + 3).toByte() }
        val derived = AdbPairingCrypto.deriveAes128GcmKey(sharedSecret)
        assertEquals(16, derived.size)

        // Independent RFC 5869 HKDF-SHA256 verification (salt = 32 zero bytes, info = "adb pairing_auth aes-128-gcm key")
        val hmac = Mac.getInstance("HmacSHA256")
        hmac.init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
        val prk = hmac.doFinal(sharedSecret)
        hmac.init(SecretKeySpec(prk, "HmacSHA256"))
        val info = "adb pairing_auth aes-128-gcm key".toByteArray(StandardCharsets.US_ASCII) + byteArrayOf(0x01)
        val expectedKey = hmac.doFinal(info).copyOfRange(0, 16)
        assertArrayEquals(expectedKey, derived)

        try {
            AdbPairingCrypto.deriveAes128GcmKey(ByteArray(32))
            fail("Expected IllegalArgumentException for 32-byte sharedSecret")
        } catch (_: IllegalArgumentException) {
            // Expected
        }

        assertArrayEquals(ByteArray(12), AdbPairingCrypto.buildNonce(0L))
        val seqNonce = AdbPairingCrypto.buildNonce(0x0102030405060708L)
        assertArrayEquals(
            byteArrayOf(0x08, 0x07, 0x06, 0x05, 0x04, 0x03, 0x02, 0x01, 0x00, 0x00, 0x00, 0x00),
            seqNonce
        )
    }

    @Test
    fun pairingCryptoAes128GcmRoundtripAndAuthenticationFailures() {
        val key = ByteArray(16) { i -> (0xA0 + i).toByte() }
        val nonce = AdbPairingCrypto.buildNonce(0L)
        val peerInfo = AdbPairingCrypto.encodePeerInfoRsaKey("AAAA_TEST_KEY tapuseai@android")

        val ciphertext = AdbPairingCrypto.encryptAes128Gcm(key, nonce, peerInfo)
        assertEquals(AdbPairingCrypto.PEER_INFO_SIZE + 16, ciphertext.size)

        val decrypted = AdbPairingCrypto.decryptAes128Gcm(key, nonce, ciphertext)
        assertArrayEquals(peerInfo, decrypted)

        // Wrong key -> AEADBadTagException
        val wrongKey = key.copyOf().apply { this[0] = (this[0].toInt() xor 0x01).toByte() }
        try {
            AdbPairingCrypto.decryptAes128Gcm(wrongKey, nonce, ciphertext)
            fail("Expected AEADBadTagException for wrong key")
        } catch (_: AEADBadTagException) {
            // Expected
        }

        // Corrupted GCM tag -> AEADBadTagException
        val tamperedTag = ciphertext.copyOf().apply {
            this[lastIndex] = (this[lastIndex].toInt() xor 0xFF).toByte()
        }
        try {
            AdbPairingCrypto.decryptAes128Gcm(key, nonce, tamperedTag)
            fail("Expected AEADBadTagException for corrupted tag")
        } catch (_: AEADBadTagException) {
            // Expected
        }
    }

    @Test
    fun pairingPacketHeaderAndPeerInfoEncodeDecode() {
        val payload = byteArrayOf(1, 2, 3, 4, 5)
        val packet = AdbPairingCrypto.encodePairingPacket(
            type = AdbPairingCrypto.PACKET_TYPE_SPAKE2_MSG,
            payload = payload
        )
        assertEquals(6 + payload.size, packet.size)
        // Verify big-endian payload length at bytes 2..5
        assertEquals(0, packet[2].toInt())
        assertEquals(0, packet[3].toInt())
        assertEquals(0, packet[4].toInt())
        assertEquals(5, packet[5].toInt())

        val header = AdbPairingCrypto.decodePairingHeader(packet.copyOfRange(0, 6))
        assertEquals(1, header.version)
        assertEquals(AdbPairingCrypto.PACKET_TYPE_SPAKE2_MSG.toInt(), header.type)
        assertEquals(5, header.payloadSize)

        // Unsupported version
        val badVersion = packet.copyOfRange(0, 6).apply { this[0] = 2 }
        try {
            AdbPairingCrypto.decodePairingHeader(badVersion)
            fail("Expected PairingProtocolException for unsupported version")
        } catch (_: PairingProtocolException) {
            // Expected
        }

        // Oversized payload
        val hugeHeader = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN)
            .put(1)
            .put(1)
            .putInt(AdbPairingCrypto.MAX_PAIRING_PAYLOAD_SIZE + 1)
            .array()
        try {
            AdbPairingCrypto.decodePairingHeader(hugeHeader)
            fail("Expected PairingProtocolException for oversized payload")
        } catch (_: PairingProtocolException) {
            // Expected
        }

        // PeerInfo 8192-byte encode/decode
        val adbLine = "BASE64PUBKEY== tapuseai@android"
        val encodedPeerInfo = AdbPairingCrypto.encodePeerInfoRsaKey(adbLine)
        assertEquals(AdbPairingCrypto.PEER_INFO_SIZE, encodedPeerInfo.size)
        assertEquals(AdbPairingCrypto.PEER_INFO_TYPE_RSA_PUB_KEY, encodedPeerInfo[0])
        assertEquals(0.toByte(), encodedPeerInfo[1 + adbLine.length])
        assertEquals(0.toByte(), encodedPeerInfo[encodedPeerInfo.lastIndex])

        val (decodedType, decodedText) = AdbPairingCrypto.decodePeerInfo(encodedPeerInfo)
        assertEquals(AdbPairingCrypto.PEER_INFO_TYPE_RSA_PUB_KEY, decodedType)
        assertEquals(adbLine, decodedText)

        try {
            AdbPairingCrypto.decodePeerInfo(ByteArray(100))
            fail("Expected PairingProtocolException for non-8192 PeerInfo")
        } catch (_: PairingProtocolException) {
            // Expected
        }
    }

    // -------------------------------------------------------------------------
    // 2. Mock TLS/TCP protocol tests for AdbPairingClient.pair(...)
    // -------------------------------------------------------------------------

    @Test
    fun pairingClientSucceedsAndExchangesPublicKeyAndGuidOverTls(): Unit = runBlocking<Unit> {
        val keyManager = AdbKeyManager(InMemoryAdbKeyStorage())
        val expectedIdentity = keyManager.getOrCreateIdentity()
        val fixedEkm = ByteArray(64) { i -> (i * 13 + 5).toByte() }
        val pairingCode = "482913"
        val expectedGuid = "adb-SM-F966B-9f8e7d6c"

        val serverSslContext = createServerSslContext(keyManager)
        val serverSocket = (serverSslContext.serverSocketFactory
            .createServerSocket(0, 1, InetAddress.getLoopbackAddress()) as SSLServerSocket).apply {
            soTimeout = 5_000
        }

        val executor = Executors.newSingleThreadExecutor()
        try {
            val serverFuture = executor.submit<String> {
                runMockPairingServer(
                    serverSocket = serverSocket,
                    serverCode = pairingCode,
                    ekm = fixedEkm,
                    deviceGuid = expectedGuid
                )
            }

            val ekmExtractor = EkmExtractor { _, label, context, length ->
                assertEquals("adb-label\u0000", label)
                assertNull(context)
                assertEquals(64, length)
                fixedEkm
            }
            val client = AdbPairingClient(
                keyManager = keyManager,
                ekmExtractor = ekmExtractor,
                socketConnector = DefaultPairingSocketConnector
            )

            val result = client.pair(
                host = "127.0.0.1",
                port = serverSocket.localPort,
                pairingCode = pairingCode,
                timeoutMs = 5_000L
            )

            assertEquals(expectedGuid, result.deviceGuid)
            assertEquals(expectedIdentity.adbPublicKeyLine, result.adbPublicKeyLine)

            val receivedPubKey = serverFuture.get(5, TimeUnit.SECONDS)
            assertEquals(expectedIdentity.adbPublicKeyLine, receivedPubKey)
        } finally {
            runCatching { serverSocket.close() }
            executor.shutdownNow()
        }
    }

    @Test
    fun pairingClientRejectsWrongPairingCodeWithPairingAuthExceptionWithoutLeakingSecrets(): Unit = runBlocking<Unit> {
        val keyManager = AdbKeyManager(InMemoryAdbKeyStorage())
        val identity = keyManager.getOrCreateIdentity()
        val fixedEkm = ByteArray(64) { i -> (i * 19 + 1).toByte() }
        val serverCode = "112233"
        val wrongClientCode = "998877"

        val serverSslContext = createServerSslContext(keyManager)
        val serverSocket = (serverSslContext.serverSocketFactory
            .createServerSocket(0, 1, InetAddress.getLoopbackAddress()) as SSLServerSocket).apply {
            soTimeout = 5_000
        }

        val executor = Executors.newSingleThreadExecutor()
        try {
            val serverFuture = executor.submit<Unit> {
                runCatching {
                    runMockPairingServer(
                        serverSocket = serverSocket,
                        serverCode = serverCode,
                        ekm = fixedEkm,
                        deviceGuid = "adb-ignored"
                    )
                }
            }

            val client = AdbPairingClient(
                keyManager = keyManager,
                ekmExtractor = EkmExtractor { _, _, _, _ -> fixedEkm },
                socketConnector = DefaultPairingSocketConnector
            )

            try {
                client.pair(
                    host = "127.0.0.1",
                    port = serverSocket.localPort,
                    pairingCode = wrongClientCode,
                    timeoutMs = 5_000L
                )
                fail("Expected PairingAuthException for wrong pairing code")
            } catch (e: PairingAuthException) {
                val msg = e.message.orEmpty()
                assertFalse("Error message must not leak pairing code", msg.contains(wrongClientCode))
                assertFalse("Error message must not leak server code", msg.contains(serverCode))
                assertFalse(
                    "Error message must not leak public key",
                    msg.contains(identity.adbPublicKeyLine.take(16))
                )
            }

            serverFuture.get(5, TimeUnit.SECONDS)
        } finally {
            runCatching { serverSocket.close() }
            executor.shutdownNow()
        }
    }

    // -------------------------------------------------------------------------
    // 3. Mock TCP/TLS protocol tests for AdbTlsClient
    // -------------------------------------------------------------------------

    @Test
    fun adbCommandConstantsMatchLittleEndianAsciiAndAcceptSkipChecksumZero() {
        fun leAscii(cmd: Int): String {
            val bytes = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(cmd).array()
            return String(bytes, StandardCharsets.US_ASCII)
        }
        assertEquals("CNXN", leAscii(AdbTlsClient.A_CNXN))
        assertEquals("STLS", leAscii(AdbTlsClient.A_STLS))
        assertEquals("AUTH", leAscii(AdbTlsClient.A_AUTH))
        assertEquals("OPEN", leAscii(AdbTlsClient.A_OPEN))
        assertEquals("OKAY", leAscii(AdbTlsClient.A_OKAY))
        assertEquals("WRTE", leAscii(AdbTlsClient.A_WRTE))
        assertEquals("CLSE", leAscii(AdbTlsClient.A_CLSE))

        // Protocol >= 0x01000001 (A_VERSION_SKIP_CHECKSUM) sends data_check = 0 for non-empty payloads
        val payload = "device::features=shell_v2\u0000".toByteArray(StandardCharsets.UTF_8)
        val skipChecksumRaw = ByteBuffer.allocate(24 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(AdbTlsClient.A_CNXN)
            .putInt(AdbTlsClient.A_VERSION)
            .putInt(1048576)
            .putInt(payload.size)
            .putInt(0) // data_check == 0 (skip checksum)
            .putInt(AdbTlsClient.A_CNXN xor -1)
            .put(payload)
            .array()
        val parsed = AdbPacket.readFrom(DataInputStream(skipChecksumRaw.inputStream()))
        assertEquals(AdbTlsClient.A_CNXN, parsed.command)
        assertArrayEquals(payload, parsed.data)

        // Non-zero mismatched checksum must still be rejected
        val badChecksumRaw = skipChecksumRaw.copyOf()
        ByteBuffer.wrap(badChecksumRaw).order(ByteOrder.LITTLE_ENDIAN).putInt(16, 12345)
        try {
            AdbPacket.readFrom(DataInputStream(badChecksumRaw.inputStream()))
            fail("Expected IOException for non-zero mismatched checksum")
        } catch (_: java.io.IOException) {
            // Expected
        }
    }

    @Test
    fun tlsClientUpgradesViaStlsAndReassemblesFragmentedShellV2SubPackets(): Unit = runBlocking<Unit> {
        val keyManager = AdbKeyManager(InMemoryAdbKeyStorage())
        val identity = keyManager.getOrCreateIdentity()
        val serverSslContext = createServerSslContext(keyManager)
        val serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).apply {
            soTimeout = 5_000
        }

        val executor = Executors.newSingleThreadExecutor()
        try {
            val serverFuture = executor.submit<List<Int>> {
                serverSocket.accept().use { raw ->
                    raw.soTimeout = 5_000
                    val plainIn = DataInputStream(raw.getInputStream())
                    val plainOut = raw.getOutputStream()

                    val clientCnxn = AdbPacket.readFrom(plainIn)
                    assertEquals(AdbTlsClient.A_CNXN, clientCnxn.command)

                    // Respond A_STLS, expect client A_STLS, then upgrade to TLS
                    plainOut.write(AdbPacket(AdbTlsClient.A_STLS, AdbTlsClient.A_STLS_VERSION, 0).encode())
                    plainOut.flush()

                    val stlsAck = AdbPacket.readFrom(plainIn)
                    assertEquals(AdbTlsClient.A_STLS, stlsAck.command)

                    val sslSocket = (serverSslContext.socketFactory.createSocket(
                        raw,
                        raw.inetAddress.hostAddress,
                        raw.port,
                        true
                    ) as SSLSocket).apply {
                        useClientMode = false
                        needClientAuth = true
                        soTimeout = 5_000
                        startHandshake()
                    }

                    // Verify mutual TLS presented the persisted client certificate
                    assertArrayEquals(identity.certificate.encoded, sslSocket.session.peerCertificates[0].encoded)

                    val tlsIn = DataInputStream(sslSocket.inputStream)
                    val tlsOut = sslSocket.outputStream

                    val serverCnxn = AdbPacket(
                        command = AdbTlsClient.A_CNXN,
                        arg0 = AdbTlsClient.A_VERSION,
                        arg1 = 65536,
                        data = "device::features=shell_v2,cmd\u0000".toByteArray(StandardCharsets.UTF_8)
                    )
                    tlsOut.write(serverCnxn.encode())
                    tlsOut.flush()

                    val openPkt = AdbPacket.readFrom(tlsIn)
                    assertEquals(AdbTlsClient.A_OPEN, openPkt.command)
                    val localId = openPkt.arg0
                    val serviceStr = String(openPkt.data, StandardCharsets.UTF_8)
                    assertEquals("shell,v2:echo hello && err\u0000", serviceStr)

                    val remoteId = 77
                    tlsOut.write(AdbPacket(AdbTlsClient.A_OKAY, remoteId, localId).encode())
                    tlsOut.flush()

                    // Build STDOUT + STDERR + EXIT sub-packets and split across arbitrary boundaries
                    val combinedStream = buildShellV2SubPacket(1, "hello world\n".toByteArray(StandardCharsets.UTF_8)) +
                        buildShellV2SubPacket(2, "warn-msg\n".toByteArray(StandardCharsets.UTF_8)) +
                        buildShellV2SubPacket(3, byteArrayOf(42))

                    val splitPoints = intArrayOf(0, 3, 14, 19, 25, combinedStream.size)
                    val ackCommands = mutableListOf<Int>()
                    for (i in 0 until splitPoints.size - 1) {
                        val chunk = combinedStream.copyOfRange(splitPoints[i], splitPoints[i + 1])
                        tlsOut.write(AdbPacket(AdbTlsClient.A_WRTE, remoteId, localId, chunk).encode())
                        tlsOut.flush()
                        val ack = AdbPacket.readFrom(tlsIn)
                        assertEquals(AdbTlsClient.A_OKAY, ack.command)
                        assertEquals(localId, ack.arg0)
                        assertEquals(remoteId, ack.arg1)
                        ackCommands.add(ack.command)
                    }

                    tlsOut.write(AdbPacket(AdbTlsClient.A_CLSE, remoteId, localId).encode())
                    tlsOut.flush()
                    val clseAck = AdbPacket.readFrom(tlsIn)
                    assertEquals(AdbTlsClient.A_CLSE, clseAck.command)
                    ackCommands
                }
            }

            val client = AdbTlsClient(keyManager)
            val result = client.connectAndExec(
                host = "127.0.0.1",
                port = serverSocket.localPort,
                command = "echo hello && err",
                timeoutMs = 5_000L
            )

            assertEquals(42, result.exitCode)
            assertEquals("hello world\n", result.stdout)
            assertEquals("warn-msg\n", result.stderr)
            assertEquals(5, serverFuture.get(5, TimeUnit.SECONDS).size)
        } finally {
            runCatching { serverSocket.close() }
            executor.shutdownNow()
        }
    }

    @Test
    fun tlsClientCancelOrTimeoutDuringPostStlsReadDoesNotMisclassifyAsAuthRejected(): Unit = runBlocking<Unit> {
        val keyManager = AdbKeyManager(InMemoryAdbKeyStorage())
        keyManager.getOrCreateIdentity()
        val serverSslContext = createServerSslContext(keyManager)
        val serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).apply {
            soTimeout = 5_000
        }
        val handshakeDone = java.util.concurrent.CountDownLatch(1)

        val executor = Executors.newSingleThreadExecutor()
        try {
            executor.submit {
                runCatching {
                    serverSocket.accept().use { raw ->
                        raw.soTimeout = 5_000
                        val plainIn = DataInputStream(raw.getInputStream())
                        val plainOut = raw.getOutputStream()
                        AdbPacket.readFrom(plainIn)
                        plainOut.write(AdbPacket(AdbTlsClient.A_STLS, AdbTlsClient.A_STLS_VERSION, 0).encode())
                        plainOut.flush()
                        AdbPacket.readFrom(plainIn)

                        val sslSocket = (serverSslContext.socketFactory.createSocket(
                            raw,
                            raw.inetAddress.hostAddress,
                            raw.port,
                            true
                        ) as SSLSocket).apply {
                            useClientMode = false
                            needClientAuth = true
                            soTimeout = 5_000
                            startHandshake()
                        }
                        handshakeDone.countDown()
                        // Stall without sending post-TLS A_CNXN while client is cancelled mid-TLS read
                        Thread.sleep(2_500)
                        sslSocket.close()
                    }
                }
            }

            val client = AdbTlsClient(keyManager)
            var thrown: Throwable? = null
            val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
                try {
                    client.connect(
                        host = "127.0.0.1",
                        port = serverSocket.localPort,
                        timeoutMs = 5_000L
                    ).close()
                } catch (t: Throwable) {
                    thrown = t
                }
            }
            assertTrue("TLS handshake did not complete in time", handshakeDone.await(3, TimeUnit.SECONDS))
            kotlinx.coroutines.delay(80)
            job.cancel()
            job.join()

            assertFalse(
                "Cancelled post-STLS read must NOT be misclassified as AdbAuthRejectedException: $thrown",
                thrown is AdbAuthRejectedException
            )
            assertTrue(
                "Expected CancellationException on cancel, got: $thrown",
                thrown is kotlinx.coroutines.CancellationException
            )
        } finally {
            runCatching { serverSocket.close() }
            executor.shutdownNow()
        }
    }

    @Test
    fun tlsClientPreservesShellResultWhenPeerClosesImmediatelyAfterClse(): Unit = runBlocking<Unit> {
        val keyManager = AdbKeyManager(InMemoryAdbKeyStorage())
        val serverSslContext = createServerSslContext(keyManager)
        val serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).apply {
            soTimeout = 5_000
        }

        val executor = Executors.newSingleThreadExecutor()
        try {
            val serverFuture = executor.submit {
                serverSocket.accept().use { raw ->
                    raw.soTimeout = 5_000
                    val plainIn = DataInputStream(raw.getInputStream())
                    val plainOut = raw.getOutputStream()

                    assertEquals(AdbTlsClient.A_CNXN, AdbPacket.readFrom(plainIn).command)
                    plainOut.write(AdbPacket(AdbTlsClient.A_STLS, AdbTlsClient.A_STLS_VERSION, 0).encode())
                    plainOut.flush()
                    assertEquals(AdbTlsClient.A_STLS, AdbPacket.readFrom(plainIn).command)

                    val sslSocket = (serverSslContext.socketFactory.createSocket(
                        raw,
                        raw.inetAddress.hostAddress,
                        raw.port,
                        true
                    ) as SSLSocket).apply {
                        useClientMode = false
                        needClientAuth = true
                        soTimeout = 5_000
                        startHandshake()
                    }
                    val tlsIn = DataInputStream(sslSocket.inputStream)
                    val tlsOut = sslSocket.outputStream

                    tlsOut.write(
                        AdbPacket(
                            AdbTlsClient.A_CNXN,
                            AdbTlsClient.A_VERSION,
                            65536,
                            "device::features=shell_v2\u0000".toByteArray(StandardCharsets.UTF_8)
                        ).encode()
                    )
                    tlsOut.flush()

                    val openPkt = AdbPacket.readFrom(tlsIn)
                    val localId = openPkt.arg0
                    val remoteId = 88
                    tlsOut.write(AdbPacket(AdbTlsClient.A_OKAY, remoteId, localId).encode())
                    tlsOut.flush()

                    val payload = buildShellV2SubPacket(1, "done\n".toByteArray(StandardCharsets.UTF_8)) +
                        buildShellV2SubPacket(3, byteArrayOf(0))
                    tlsOut.write(AdbPacket(AdbTlsClient.A_WRTE, remoteId, localId, payload).encode())
                    tlsOut.flush()
                    assertEquals(AdbTlsClient.A_OKAY, AdbPacket.readFrom(tlsIn).command)

                    // Send A_CLSE and immediately tear down the socket without waiting for client's A_CLSE ack
                    tlsOut.write(AdbPacket(AdbTlsClient.A_CLSE, remoteId, localId).encode())
                    tlsOut.flush()
                    sslSocket.close()
                }
            }

            val client = AdbTlsClient(keyManager)
            val result = client.connectAndExec(
                host = "127.0.0.1",
                port = serverSocket.localPort,
                command = "echo done",
                timeoutMs = 5_000L
            )
            serverFuture.get(5, TimeUnit.SECONDS)
            assertEquals(0, result.exitCode)
            assertEquals("done\n", result.stdout)
            assertEquals("", result.stderr)
        } finally {
            runCatching { serverSocket.close() }
            executor.shutdownNow()
        }
    }

    @Test
    fun tlsClientFallsBackToLegacyShellStreamWhenShellV2OpenReceivesClose(): Unit = runBlocking<Unit> {
        val keyManager = AdbKeyManager(InMemoryAdbKeyStorage())
        val serverSslContext = createServerSslContext(keyManager)
        val serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).apply {
            soTimeout = 5_000
        }

        val executor = Executors.newSingleThreadExecutor()
        try {
            val serverFuture = executor.submit<List<String>> {
                val openedServices = mutableListOf<String>()
                serverSocket.accept().use { raw ->
                    raw.soTimeout = 5_000
                    val plainIn = DataInputStream(raw.getInputStream())
                    val plainOut = raw.getOutputStream()

                    AdbPacket.readFrom(plainIn) // A_CNXN
                    plainOut.write(AdbPacket(AdbTlsClient.A_STLS, AdbTlsClient.A_STLS_VERSION, 0).encode())
                    plainOut.flush()
                    AdbPacket.readFrom(plainIn) // A_STLS

                    val sslSocket = (serverSslContext.socketFactory.createSocket(
                        raw,
                        raw.inetAddress.hostAddress,
                        raw.port,
                        true
                    ) as SSLSocket).apply {
                        useClientMode = false
                        soTimeout = 5_000
                        startHandshake()
                    }
                    val tlsIn = DataInputStream(sslSocket.inputStream)
                    val tlsOut = sslSocket.outputStream

                    tlsOut.write(
                        AdbPacket(AdbTlsClient.A_CNXN, AdbTlsClient.A_VERSION, 65536, "device::\u0000".toByteArray()).encode()
                    )
                    tlsOut.flush()

                    // 1. Reject shell,v2: with A_CLSE(remoteId=0, localId)
                    val v2Open = AdbPacket.readFrom(tlsIn)
                    openedServices.add(String(v2Open.data, StandardCharsets.UTF_8))
                    tlsOut.write(AdbPacket(AdbTlsClient.A_CLSE, 0, v2Open.arg0).encode())
                    tlsOut.flush()

                    // 2. Accept fallback shell: stream
                    val v1Open = AdbPacket.readFrom(tlsIn)
                    openedServices.add(String(v1Open.data, StandardCharsets.UTF_8))
                    val localId = v1Open.arg0
                    val remoteId = 91
                    tlsOut.write(AdbPacket(AdbTlsClient.A_OKAY, remoteId, localId).encode())
                    tlsOut.flush()

                    tlsOut.write(
                        AdbPacket(
                            AdbTlsClient.A_WRTE,
                            remoteId,
                            localId,
                            "legacy-stdout\n".toByteArray(StandardCharsets.UTF_8)
                        ).encode()
                    )
                    tlsOut.flush()
                    assertEquals(AdbTlsClient.A_OKAY, AdbPacket.readFrom(tlsIn).command)

                    tlsOut.write(AdbPacket(AdbTlsClient.A_CLSE, remoteId, localId).encode())
                    tlsOut.flush()
                    assertEquals(AdbTlsClient.A_CLSE, AdbPacket.readFrom(tlsIn).command)
                }
                openedServices
            }

            val client = AdbTlsClient(keyManager)
            val result = client.connectAndExec("127.0.0.1", serverSocket.localPort, "id", 5_000L)

            assertEquals(0, result.exitCode)
            assertEquals("legacy-stdout\n", result.stdout)
            assertEquals("", result.stderr)

            val services = serverFuture.get(5, TimeUnit.SECONDS)
            assertEquals(listOf("shell,v2:id\u0000", "shell:id\u0000"), services)
        } finally {
            runCatching { serverSocket.close() }
            executor.shutdownNow()
        }
    }

    @Test
    fun tlsClientThrowsAdbAuthRejectedExceptionWhenServerClosesPostStlsStream(): Unit = runBlocking<Unit> {
        val keyManager = AdbKeyManager(InMemoryAdbKeyStorage())
        val serverSslContext = createServerSslContext(keyManager)
        val serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).apply {
            soTimeout = 5_000
        }

        val executor = Executors.newSingleThreadExecutor()
        try {
            val serverFuture = executor.submit<Unit> {
                serverSocket.accept().use { raw ->
                    raw.soTimeout = 5_000
                    val plainIn = DataInputStream(raw.getInputStream())
                    val plainOut = raw.getOutputStream()

                    AdbPacket.readFrom(plainIn) // A_CNXN
                    plainOut.write(AdbPacket(AdbTlsClient.A_STLS, AdbTlsClient.A_STLS_VERSION, 0).encode())
                    plainOut.flush()
                    AdbPacket.readFrom(plainIn) // A_STLS

                    val sslSocket = (serverSslContext.socketFactory.createSocket(
                        raw,
                        raw.inetAddress.hostAddress,
                        raw.port,
                        true
                    ) as SSLSocket).apply {
                        useClientMode = false
                        needClientAuth = true
                        soTimeout = 5_000
                        startHandshake()
                    }
                    // Simulate adbd rejecting unknown client certificate after TLS 1.3 handshake by closing immediately
                    sslSocket.close()
                }
            }

            val client = AdbTlsClient(keyManager)
            try {
                client.connectAndExec("127.0.0.1", serverSocket.localPort, "id", 5_000L)
                fail("Expected AdbAuthRejectedException on post-STLS EOF")
            } catch (_: AdbAuthRejectedException) {
                // Expected
            }

            serverFuture.get(5, TimeUnit.SECONDS)
        } finally {
            runCatching { serverSocket.close() }
            executor.shutdownNow()
        }
    }

    @Test
    fun tlsClientHandlesBoundedAuthFallbackAndFailsFastOnRepeatedRejection(): Unit = runBlocking<Unit> {
        val keyManager = AdbKeyManager(InMemoryAdbKeyStorage())
        val identity = keyManager.getOrCreateIdentity()

        // Case 1: TOKEN -> SIGNATURE (verified) -> TOKEN -> RSAPUBLICKEY -> CNXN
        val serverSocket1 = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).apply { soTimeout = 5_000 }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val token = ByteArray(20) { i -> (i + 10).toByte() }
            val future1 = executor.submit<Unit> {
                serverSocket1.accept().use { raw ->
                    raw.soTimeout = 5_000
                    val input = DataInputStream(raw.getInputStream())
                    val output = raw.getOutputStream()

                    assertEquals(AdbTlsClient.A_CNXN, AdbPacket.readFrom(input).command)

                    // Challenge 1: TOKEN -> expect SIGNATURE
                    output.write(AdbPacket(AdbTlsClient.A_AUTH, AdbTlsClient.AUTH_TOKEN, 0, token).encode())
                    output.flush()
                    val sigPkt = AdbPacket.readFrom(input)
                    assertEquals(AdbTlsClient.A_AUTH, sigPkt.command)
                    assertEquals(AdbTlsClient.AUTH_SIGNATURE, sigPkt.arg0)

                    // Verify RSA PKCS#1 v1.5 SHA-1 DigestInfo signature
                    val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
                    cipher.init(Cipher.DECRYPT_MODE, identity.publicKey)
                    val decryptedDigestInfo = cipher.doFinal(sigPkt.data)
                    val sha1Prefix = byteArrayOf(
                        0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2B, 0x0E,
                        0x03, 0x02, 0x1A, 0x05, 0x00, 0x04, 0x14
                    )
                    assertArrayEquals(sha1Prefix + token, decryptedDigestInfo)

                    // Challenge 2: TOKEN -> expect RSAPUBLICKEY
                    output.write(AdbPacket(AdbTlsClient.A_AUTH, AdbTlsClient.AUTH_TOKEN, 0, token).encode())
                    output.flush()
                    val pubPkt = AdbPacket.readFrom(input)
                    assertEquals(AdbTlsClient.A_AUTH, pubPkt.command)
                    assertEquals(AdbTlsClient.AUTH_RSAPUBLICKEY, pubPkt.arg0)
                    assertEquals(identity.adbPublicKeyLine + "\u0000", String(pubPkt.data, StandardCharsets.US_ASCII))

                    // Accept connection
                    output.write(
                        AdbPacket(
                            AdbTlsClient.A_CNXN,
                            AdbTlsClient.A_VERSION,
                            65536,
                            "device::features=shell_v2\u0000".toByteArray(StandardCharsets.UTF_8)
                        ).encode()
                    )
                    output.flush()

                    val open = AdbPacket.readFrom(input)
                    assertEquals(AdbTlsClient.A_OPEN, open.command)
                    output.write(AdbPacket(AdbTlsClient.A_OKAY, 55, open.arg0).encode())
                    output.write(
                        AdbPacket(
                            AdbTlsClient.A_WRTE,
                            55,
                            open.arg0,
                            buildShellV2SubPacket(1, "ok\n".toByteArray(StandardCharsets.UTF_8)) +
                                buildShellV2SubPacket(3, byteArrayOf(0))
                        ).encode()
                    )
                    output.flush()
                    assertEquals(AdbTlsClient.A_OKAY, AdbPacket.readFrom(input).command)
                    output.write(AdbPacket(AdbTlsClient.A_CLSE, 55, open.arg0).encode())
                    output.flush()
                    assertEquals(AdbTlsClient.A_CLSE, AdbPacket.readFrom(input).command)
                }
            }

            val client = AdbTlsClient(keyManager)
            val result = client.connectAndExec("127.0.0.1", serverSocket1.localPort, "true", 5_000L)
            assertEquals(0, result.exitCode)
            assertEquals("ok\n", result.stdout)
            future1.get(5, TimeUnit.SECONDS)

            // Case 2: 3rd TOKEN challenge after RSAPUBLICKEY must fail fast with AdbAuthRejectedException
            val serverSocket2 = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).apply { soTimeout = 5_000 }
            try {
                val authCountFuture = executor.submit<Int> {
                    var clientAuthMessages = 0
                    serverSocket2.accept().use { raw ->
                        raw.soTimeout = 5_000
                        val input = DataInputStream(raw.getInputStream())
                        val output = raw.getOutputStream()
                        AdbPacket.readFrom(input) // A_CNXN

                        for (round in 1..3) {
                            output.write(AdbPacket(AdbTlsClient.A_AUTH, AdbTlsClient.AUTH_TOKEN, 0, token).encode())
                            output.flush()
                            try {
                                val reply = AdbPacket.readFrom(input)
                                if (reply.command == AdbTlsClient.A_AUTH) {
                                    clientAuthMessages++
                                }
                            } catch (_: EOFException) {
                                break
                            }
                        }
                    }
                    clientAuthMessages
                }

                try {
                    client.connectAndExec("127.0.0.1", serverSocket2.localPort, "true", 5_000L)
                    fail("Expected AdbAuthRejectedException on 3rd A_AUTH challenge")
                } catch (_: AdbAuthRejectedException) {
                    // Expected
                }

                // Client must have sent at most 2 A_AUTH packets (type=2, type=3) and stopped immediately
                assertEquals(2, authCountFuture.get(5, TimeUnit.SECONDS))
            } finally {
                runCatching { serverSocket2.close() }
            }
        } finally {
            runCatching { serverSocket1.close() }
            executor.shutdownNow()
        }
    }

    // -------------------------------------------------------------------------
    // 4. AdbMdnsDiscovery local-filtering & ordering unit tests
    // -------------------------------------------------------------------------

    @Test
    fun mdnsDiscoveryFiltersLocalDevicesAndPrefersLoopbackAndMostRecent() {
        val localWifi = InetAddress.getByName("192.168.1.42")
        val localIpv6 = InetAddress.getByName("fe80::1")
        val loopback = InetAddress.getByName("127.0.0.1")
        val remoteDevice = InetAddress.getByName("192.168.1.99")
        val localInterfaces = setOf(localWifi, loopback)

        assertTrue(AdbMdnsDiscovery.isLocalServiceAddresses(listOf(loopback), emptySet()))
        assertTrue(AdbMdnsDiscovery.isLocalServiceAddresses(listOf(remoteDevice, localWifi), localInterfaces))
        assertFalse(AdbMdnsDiscovery.isLocalServiceAddresses(listOf(remoteDevice), localInterfaces))
        assertFalse(AdbMdnsDiscovery.isLocalServiceAddresses(emptyList(), localInterfaces))

        val orderedLocal = AdbMdnsDiscovery.orderAddressesForConnection(
            serviceAddresses = listOf(localIpv6, localWifi),
            isLocalDevice = true
        )
        assertEquals("127.0.0.1", orderedLocal.first())
        assertTrue(orderedLocal.contains("192.168.1.42"))

        val orderedRemote = AdbMdnsDiscovery.orderAddressesForConnection(
            serviceAddresses = listOf(remoteDevice),
            isLocalDevice = false
        )
        assertEquals(listOf("192.168.1.99"), orderedRemote)

        val olderLocal = AdbMdnsDiscovery.buildDiscoveredService(
            serviceName = "adb-old",
            serviceType = "_adb-tls-connect._tcp",
            port = 37111,
            serviceAddresses = listOf(localWifi),
            localInterfaceAddresses = localInterfaces,
            resolvedAtMs = 1_000L
        )
        val newerLocal = AdbMdnsDiscovery.buildDiscoveredService(
            serviceName = "adb-new",
            serviceType = "_adb-tls-connect._tcp.",
            port = 41222,
            serviceAddresses = listOf(localWifi),
            localInterfaceAddresses = localInterfaces,
            resolvedAtMs = 2_000L
        )
        val duplicateOlderPort = AdbMdnsDiscovery.buildDiscoveredService(
            serviceName = "adb-new-stale",
            serviceType = "_adb-tls-connect._tcp.",
            port = 41222,
            serviceAddresses = listOf(localWifi),
            localInterfaceAddresses = localInterfaces,
            resolvedAtMs = 1_500L
        )
        val remoteLan = AdbMdnsDiscovery.buildDiscoveredService(
            serviceName = "other-phone",
            serviceType = "_adb-tls-connect._tcp.",
            port = 39999,
            serviceAddresses = listOf(remoteDevice),
            localInterfaceAddresses = localInterfaces,
            resolvedAtMs = 9_999L
        )

        assertNotNull(olderLocal)
        assertNotNull(newerLocal)
        assertNotNull(duplicateOlderPort)
        assertNotNull(remoteLan)
        assertFalse(remoteLan!!.isLocalDevice)
        assertEquals("_adb-tls-connect._tcp.", olderLocal!!.serviceType)
        assertEquals("127.0.0.1", olderLocal.host)

        val prioritized = AdbMdnsDiscovery.prioritizeLocalCandidates(
            listOf(olderLocal, remoteLan, duplicateOlderPort!!, newerLocal!!)
        )
        assertEquals(2, prioritized.size)
        assertEquals(41222, prioritized[0].port)
        assertEquals("adb-new", prioritized[0].serviceName)
        assertEquals(37111, prioritized[1].port)
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun buildShellV2SubPacket(id: Int, payload: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(5 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(id.toByte())
        buf.putInt(payload.size)
        buf.put(payload)
        return buf.array()
    }

    private fun runMockPairingServer(
        serverSocket: SSLServerSocket,
        serverCode: String,
        ekm: ByteArray,
        deviceGuid: String
    ): String {
        serverSocket.accept().use { accepted ->
            val sslSocket = accepted as SSLSocket
            sslSocket.soTimeout = 5_000
            sslSocket.startHandshake()

            val input = DataInputStream(sslSocket.inputStream)
            val output = sslSocket.outputStream

            val clientHeaderBytes = ByteArray(AdbPairingCrypto.HEADER_SIZE)
            input.readFully(clientHeaderBytes)
            val clientHeader = AdbPairingCrypto.decodePairingHeader(clientHeaderBytes)
            assertEquals(AdbPairingCrypto.PACKET_TYPE_SPAKE2_MSG.toInt(), clientHeader.type)
            val aliceMsg = ByteArray(clientHeader.payloadSize)
            input.readFully(aliceMsg)

            val serverSpake = Spake2Context(
                role = Spake2Role.SERVER,
                myName = "adb pair server\u0000".toByteArray(StandardCharsets.US_ASCII),
                theirName = "adb pair client\u0000".toByteArray(StandardCharsets.US_ASCII)
            )
            val serverPassword = serverCode.toByteArray(StandardCharsets.US_ASCII) + ekm
            val bobMsg = serverSpake.generateMessage(serverPassword)

            output.write(AdbPairingCrypto.encodePairingPacket(AdbPairingCrypto.PACKET_TYPE_SPAKE2_MSG, bobMsg))
            output.flush()

            val sharedSecret = serverSpake.processMessage(aliceMsg)
            val aesKey = AdbPairingCrypto.deriveAes128GcmKey(sharedSecret)

            val peerInfoHeaderBytes = ByteArray(AdbPairingCrypto.HEADER_SIZE)
            input.readFully(peerInfoHeaderBytes)
            val peerInfoHeader = AdbPairingCrypto.decodePairingHeader(peerInfoHeaderBytes)
            assertEquals(AdbPairingCrypto.PACKET_TYPE_PEER_INFO.toInt(), peerInfoHeader.type)
            val clientEncrypted = ByteArray(peerInfoHeader.payloadSize)
            input.readFully(clientEncrypted)

            // Encrypt and send server PeerInfo (if codes mismatch, client decryption will fail with AEADBadTagException)
            val serverPeerInfo = ByteArray(AdbPairingCrypto.PEER_INFO_SIZE)
            serverPeerInfo[0] = AdbPairingCrypto.PEER_INFO_TYPE_DEVICE_GUID
            val guidBytes = deviceGuid.toByteArray(StandardCharsets.US_ASCII)
            System.arraycopy(guidBytes, 0, serverPeerInfo, 1, guidBytes.size)
            val serverEncrypted = AdbPairingCrypto.encryptAes128Gcm(
                key16 = aesKey,
                nonce12 = AdbPairingCrypto.buildNonce(0L),
                plaintext = serverPeerInfo
            )
            output.write(AdbPairingCrypto.encodePairingPacket(AdbPairingCrypto.PACKET_TYPE_PEER_INFO, serverEncrypted))
            output.flush()

            val clientPlaintext = AdbPairingCrypto.decryptAes128Gcm(
                key16 = aesKey,
                nonce12 = AdbPairingCrypto.buildNonce(0L),
                ciphertext = clientEncrypted
            )
            val (peerType, receivedPubKey) = AdbPairingCrypto.decodePeerInfo(clientPlaintext)
            assertEquals(AdbPairingCrypto.PEER_INFO_TYPE_RSA_PUB_KEY, peerType)
            return receivedPubKey
        }
    }

    private fun createServerSslContext(helperKeyManager: AdbKeyManager): SSLContext {
        val kpg = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val kp = kpg.generateKeyPair()
        val cert = helperKeyManager.buildSelfSignedX509Certificate(kp)
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("server", kp.private as RSAPrivateKey, charArrayOf(), arrayOf(cert))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(ks, charArrayOf())
        }
        val permissiveTrust = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        return SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, arrayOf<TrustManager>(permissiveTrust), null)
        }
    }
}
