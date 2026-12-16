package com.tapuseai.adb

import android.net.ssl.SSLSockets
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class PairingAuthException(message: String, cause: Throwable? = null) : IOException(message, cause)

class PairingProtocolException(message: String, cause: Throwable? = null) : IOException(message, cause)

data class PairingPacketHeader(
    val version: Int,
    val type: Int,
    val payloadSize: Int
)

data class PairingResult(
    val deviceGuid: String,
    val adbPublicKeyLine: String
)

fun interface EkmExtractor {
    fun exportKeyingMaterial(
        socket: SSLSocket,
        label: String,
        context: ByteArray?,
        length: Int
    ): ByteArray
}

object AndroidEkmExtractor : EkmExtractor {
    override fun exportKeyingMaterial(
        socket: SSLSocket,
        label: String,
        context: ByteArray?,
        length: Int
    ): ByteArray {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            return exportKeyingMaterialApi35(socket, label, context, length)
        }
        return exportKeyingMaterialViaReflection(socket, label, context, length)
    }

    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    private fun exportKeyingMaterialApi35(
        socket: SSLSocket,
        label: String,
        context: ByteArray?,
        length: Int
    ): ByteArray {
        return SSLSockets.exportKeyingMaterial(socket, label, context, length)
            ?: throw PairingProtocolException("SSLSockets.exportKeyingMaterial returned null")
    }

    private fun exportKeyingMaterialViaReflection(
        socket: SSLSocket,
        label: String,
        context: ByteArray?,
        length: Int
    ): ByteArray {
        val conscryptClasses = listOf(
            "com.android.org.conscrypt.Conscrypt",
            "org.conscrypt.Conscrypt"
        )
        for (className in conscryptClasses) {
            val result = runCatching {
                val clazz = Class.forName(className)
                val method = clazz.getMethod(
                    "exportKeyingMaterial",
                    SSLSocket::class.java,
                    String::class.java,
                    ByteArray::class.java,
                    Int::class.javaPrimitiveType
                )
                method.invoke(null, socket, label, context, length) as? ByteArray
            }.getOrNull()
            if (result != null) return result
        }

        val socketMethodResult = runCatching {
            val method = socket.javaClass.getMethod(
                "exportKeyingMaterial",
                String::class.java,
                ByteArray::class.java,
                Int::class.javaPrimitiveType
            )
            method.invoke(socket, label, context, length) as? ByteArray
        }.getOrNull()

        return socketMethodResult
            ?: throw PairingProtocolException("TLS exportKeyingMaterial is unavailable on this runtime")
    }
}

interface PairingSocketConnection : Closeable {
    val inputStream: InputStream
    val outputStream: OutputStream
    fun exportKeyingMaterial(label: String, context: ByteArray?, length: Int): ByteArray
}

fun interface PairingSocketConnector {
    fun connect(
        host: String,
        port: Int,
        sslContext: SSLContext,
        timeoutMs: Int,
        ekmExtractor: EkmExtractor
    ): PairingSocketConnection
}

object DefaultPairingSocketConnector : PairingSocketConnector {
    override fun connect(
        host: String,
        port: Int,
        sslContext: SSLContext,
        timeoutMs: Int,
        ekmExtractor: EkmExtractor
    ): PairingSocketConnection = connectCancellable(host, port, sslContext, timeoutMs, ekmExtractor, job = null)

    internal fun connectCancellable(
        host: String,
        port: Int,
        sslContext: SSLContext,
        timeoutMs: Int,
        ekmExtractor: EkmExtractor,
        job: Job?
    ): PairingSocketConnection {
        val rawSocket = Socket()
        val activeSocketRef = AtomicReference<Socket>(rawSocket)
        val cancelHandle = job?.invokeOnCompletion { cause ->
            if (cause != null) {
                runCatching { activeSocketRef.get().close() }
                runCatching { rawSocket.close() }
            }
        }
        try {
            rawSocket.connect(InetSocketAddress(host, port), timeoutMs)
            rawSocket.soTimeout = timeoutMs
            val sslSocket = sslContext.socketFactory.createSocket(rawSocket, host, port, true) as SSLSocket
            activeSocketRef.set(sslSocket)
            sslSocket.soTimeout = timeoutMs
            val preferred = listOf("TLSv1.3", "TLSv1.2").filter { it in sslSocket.supportedProtocols }
            if (preferred.isNotEmpty()) {
                sslSocket.enabledProtocols = preferred.toTypedArray()
            }
            sslSocket.startHandshake()
            return object : PairingSocketConnection {
                override val inputStream: InputStream get() = sslSocket.inputStream
                override val outputStream: OutputStream get() = sslSocket.outputStream
                override fun exportKeyingMaterial(
                    label: String,
                    context: ByteArray?,
                    length: Int
                ): ByteArray = ekmExtractor.exportKeyingMaterial(sslSocket, label, context, length)

                override fun close() {
                    runCatching { sslSocket.close() }
                    runCatching { rawSocket.close() }
                }
            }
        } catch (t: Throwable) {
            runCatching { activeSocketRef.get().close() }
            runCatching { rawSocket.close() }
            throw t
        } finally {
            cancelHandle?.dispose()
        }
    }
}

object AdbPairingCrypto {
    const val PAIRING_PACKET_VERSION: Byte = 1
    const val PACKET_TYPE_SPAKE2_MSG: Byte = 0
    const val PACKET_TYPE_PEER_INFO: Byte = 1
    const val PEER_INFO_SIZE: Int = 8192
    const val PEER_INFO_TYPE_RSA_PUB_KEY: Byte = 0
    const val PEER_INFO_TYPE_DEVICE_GUID: Byte = 1
    const val HEADER_SIZE: Int = 6
    const val MAX_PAIRING_PAYLOAD_SIZE: Int = 16384
    const val SPAKE2_KEY_MATERIAL_SIZE: Int = 64

    private const val GCM_TAG_BITS = 128
    private const val NONCE_SIZE = 12
    private val HKDF_INFO = "adb pairing_auth aes-128-gcm key".toByteArray(StandardCharsets.US_ASCII)

    fun deriveAes128GcmKey(sharedSecret64: ByteArray): ByteArray {
        require(sharedSecret64.size == SPAKE2_KEY_MATERIAL_SIZE) {
            "sharedSecret64 must be $SPAKE2_KEY_MATERIAL_SIZE bytes, got ${sharedSecret64.size}"
        }
        val hmac = Mac.getInstance("HmacSHA256")
        hmac.init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
        val prk = hmac.doFinal(sharedSecret64)

        hmac.init(SecretKeySpec(prk, "HmacSHA256"))
        val infoWithCounter = ByteArray(HKDF_INFO.size + 1)
        System.arraycopy(HKDF_INFO, 0, infoWithCounter, 0, HKDF_INFO.size)
        infoWithCounter[HKDF_INFO.size] = 0x01
        return hmac.doFinal(infoWithCounter).copyOfRange(0, 16)
    }

    fun buildNonce(sequence: Long): ByteArray {
        return ByteBuffer.allocate(NONCE_SIZE)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putLong(sequence)
            .putInt(0)
            .array()
    }

    fun encryptAes128Gcm(key16: ByteArray, nonce12: ByteArray, plaintext: ByteArray): ByteArray {
        require(key16.size == 16) { "AES-128-GCM key must be 16 bytes" }
        require(nonce12.size == NONCE_SIZE) { "AES-GCM nonce must be 12 bytes" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key16, "AES"),
            GCMParameterSpec(GCM_TAG_BITS, nonce12)
        )
        return cipher.doFinal(plaintext)
    }

    fun decryptAes128Gcm(key16: ByteArray, nonce12: ByteArray, ciphertext: ByteArray): ByteArray {
        require(key16.size == 16) { "AES-128-GCM key must be 16 bytes" }
        require(nonce12.size == NONCE_SIZE) { "AES-GCM nonce must be 12 bytes" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key16, "AES"),
            GCMParameterSpec(GCM_TAG_BITS, nonce12)
        )
        return cipher.doFinal(ciphertext)
    }

    fun encodePairingPacket(
        type: Byte,
        payload: ByteArray,
        version: Byte = PAIRING_PACKET_VERSION
    ): ByteArray {
        val buf = ByteBuffer.allocate(HEADER_SIZE + payload.size).order(ByteOrder.BIG_ENDIAN)
        buf.put(version)
        buf.put(type)
        buf.putInt(payload.size)
        buf.put(payload)
        return buf.array()
    }

    fun decodePairingHeader(header6: ByteArray): PairingPacketHeader {
        require(header6.size == HEADER_SIZE) {
            "Pairing packet header must be 6 bytes, got ${header6.size}"
        }
        val buf = ByteBuffer.wrap(header6).order(ByteOrder.BIG_ENDIAN)
        val version = buf.get().toInt() and 0xFF
        val type = buf.get().toInt() and 0xFF
        val payloadSize = buf.getInt()
        if (version != (PAIRING_PACKET_VERSION.toInt() and 0xFF)) {
            throw PairingProtocolException("Unsupported ADB pairing protocol version: $version")
        }
        if (payloadSize < 0 || payloadSize > MAX_PAIRING_PAYLOAD_SIZE) {
            throw PairingProtocolException("Invalid ADB pairing payload size: $payloadSize")
        }
        return PairingPacketHeader(version = version, type = type, payloadSize = payloadSize)
    }

    fun encodePeerInfoRsaKey(adbPublicKeyLine: String): ByteArray {
        val keyBytes = adbPublicKeyLine.toByteArray(StandardCharsets.US_ASCII)
        require(keyBytes.size <= PEER_INFO_SIZE - 2) {
            "ADB public key exceeds PeerInfo capacity (${keyBytes.size} bytes)"
        }
        val out = ByteArray(PEER_INFO_SIZE)
        out[0] = PEER_INFO_TYPE_RSA_PUB_KEY
        System.arraycopy(keyBytes, 0, out, 1, keyBytes.size)
        return out
    }

    fun decodePeerInfo(plaintext8192: ByteArray): Pair<Byte, String> {
        if (plaintext8192.size != PEER_INFO_SIZE) {
            throw PairingProtocolException(
                "Expected $PEER_INFO_SIZE-byte PeerInfo plaintext, got ${plaintext8192.size}"
            )
        }
        val type = plaintext8192[0]
        var end = 1
        while (end < plaintext8192.size && plaintext8192[end] != 0.toByte()) {
            end++
        }
        val text = String(plaintext8192, 1, end - 1, StandardCharsets.US_ASCII)
        return type to text
    }
}

class AdbPairingClient(
    private val keyManager: AdbKeyManager,
    private val ekmExtractor: EkmExtractor = AndroidEkmExtractor,
    private val socketConnector: PairingSocketConnector = DefaultPairingSocketConnector
) {
    suspend fun pair(
        host: String,
        port: Int,
        pairingCode: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): PairingResult {
        val trimmedCode = pairingCode.trim()
        require(trimmedCode.isNotEmpty()) { "Pairing code must not be empty" }
        require(port in 1..65535) { "Invalid pairing port: $port" }
        require(timeoutMs > 0L) { "Timeout must be positive" }

        return withTimeout(timeoutMs) {
            withContext(Dispatchers.IO) {
                val identity = keyManager.getOrCreateIdentity()
                val sslContext = keyManager.createSslContext(identity)
                val job = coroutineContext[Job]
                val timeoutInt = timeoutMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                val conn = if (socketConnector === DefaultPairingSocketConnector) {
                    DefaultPairingSocketConnector.connectCancellable(
                        host = host,
                        port = port,
                        sslContext = sslContext,
                        timeoutMs = timeoutInt,
                        ekmExtractor = ekmExtractor,
                        job = job
                    )
                } else {
                    socketConnector.connect(
                        host = host,
                        port = port,
                        sslContext = sslContext,
                        timeoutMs = timeoutInt,
                        ekmExtractor = ekmExtractor
                    )
                }
                val cancelHandle = job?.invokeOnCompletion { cause ->
                    if (cause != null) {
                        runCatching { conn.close() }
                    }
                }
                try {
                    performPairing(conn, identity, trimmedCode)
                } finally {
                    cancelHandle?.dispose()
                    runCatching { conn.close() }
                }
            }
        }
    }

    private fun performPairing(
        conn: PairingSocketConnection,
        identity: AdbIdentity,
        pairingCode: String
    ): PairingResult {
        val ekm = conn.exportKeyingMaterial(ADB_EKM_LABEL, null, ADB_EKM_LENGTH)
        if (ekm.size != ADB_EKM_LENGTH) {
            throw PairingProtocolException("Expected $ADB_EKM_LENGTH-byte EKM, got ${ekm.size}")
        }

        val codeBytes = pairingCode.toByteArray(StandardCharsets.US_ASCII)
        val password = ByteArray(codeBytes.size + ekm.size)
        System.arraycopy(codeBytes, 0, password, 0, codeBytes.size)
        System.arraycopy(ekm, 0, password, codeBytes.size, ekm.size)

        val spake2 = Spake2Context(
            role = Spake2Role.CLIENT,
            myName = CLIENT_NAME,
            theirName = SERVER_NAME
        )
        val aliceMsg = spake2.generateMessage(password)
        password.fill(0)

        val input = DataInputStream(conn.inputStream)
        val output = conn.outputStream

        output.write(AdbPairingCrypto.encodePairingPacket(AdbPairingCrypto.PACKET_TYPE_SPAKE2_MSG, aliceMsg))
        output.flush()

        val spakeHeader = readPairingHeader(input)
        if (spakeHeader.type != AdbPairingCrypto.PACKET_TYPE_SPAKE2_MSG.toInt()) {
            throw PairingProtocolException("Expected SPAKE2_MSG packet, got type ${spakeHeader.type}")
        }
        if (spakeHeader.payloadSize != SPAKE2_MSG_SIZE) {
            throw PairingProtocolException("Expected 32-byte SPAKE2 message, got ${spakeHeader.payloadSize}")
        }
        val bobMsg = ByteArray(SPAKE2_MSG_SIZE)
        readFully(input, bobMsg)

        val sharedSecret = try {
            spake2.processMessage(bobMsg)
        } catch (e: IllegalArgumentException) {
            throw PairingProtocolException("Invalid server SPAKE2 message", e)
        }
        val aesKey = AdbPairingCrypto.deriveAes128GcmKey(sharedSecret)

        val clientPeerInfo = AdbPairingCrypto.encodePeerInfoRsaKey(identity.adbPublicKeyLine)
        val clientEncrypted = AdbPairingCrypto.encryptAes128Gcm(
            key16 = aesKey,
            nonce12 = AdbPairingCrypto.buildNonce(0L),
            plaintext = clientPeerInfo
        )
        output.write(AdbPairingCrypto.encodePairingPacket(AdbPairingCrypto.PACKET_TYPE_PEER_INFO, clientEncrypted))
        output.flush()

        val peerInfoHeader = readPairingHeader(input)
        if (peerInfoHeader.type != AdbPairingCrypto.PACKET_TYPE_PEER_INFO.toInt()) {
            throw PairingProtocolException("Expected PEER_INFO packet, got type ${peerInfoHeader.type}")
        }
        if (peerInfoHeader.payloadSize < GCM_TAG_BYTES) {
            throw PairingProtocolException("PeerInfo ciphertext too short: ${peerInfoHeader.payloadSize}")
        }
        val serverEncrypted = ByteArray(peerInfoHeader.payloadSize)
        readFully(input, serverEncrypted)

        val serverPlaintext = try {
            AdbPairingCrypto.decryptAes128Gcm(
                key16 = aesKey,
                nonce12 = AdbPairingCrypto.buildNonce(0L),
                ciphertext = serverEncrypted
            )
        } catch (e: AEADBadTagException) {
            throw PairingAuthException(
                "Pairing code rejected — check the 6-digit code shown in Wireless Debugging",
                e
            )
        } finally {
            aesKey.fill(0)
            sharedSecret.fill(0)
        }

        val (peerType, deviceGuid) = AdbPairingCrypto.decodePeerInfo(serverPlaintext)
        if (peerType != AdbPairingCrypto.PEER_INFO_TYPE_DEVICE_GUID && deviceGuid.isBlank()) {
            throw PairingProtocolException("Unexpected server PeerInfo type: $peerType")
        }

        return PairingResult(
            deviceGuid = deviceGuid,
            adbPublicKeyLine = identity.adbPublicKeyLine
        )
    }

    private fun readPairingHeader(input: DataInputStream): PairingPacketHeader {
        val headerBytes = ByteArray(AdbPairingCrypto.HEADER_SIZE)
        readFully(input, headerBytes)
        return AdbPairingCrypto.decodePairingHeader(headerBytes)
    }

    private fun readFully(input: DataInputStream, target: ByteArray) {
        try {
            input.readFully(target)
        } catch (e: EOFException) {
            throw PairingProtocolException("Pairing stream closed unexpectedly by peer", e)
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 10_000L
        private const val ADB_EKM_LABEL = "adb-label\u0000"
        private const val ADB_EKM_LENGTH = 64
        private const val SPAKE2_MSG_SIZE = 32
        private const val GCM_TAG_BYTES = 16
        // AOSP packages/modules/adb/pairing_auth/pairing_auth.cpp passes sizeof(kClientName)
        // and sizeof(kServerName), which includes the trailing NUL byte (16 bytes each).
        private val CLIENT_NAME = "adb pair client\u0000".toByteArray(StandardCharsets.US_ASCII)
        private val SERVER_NAME = "adb pair server\u0000".toByteArray(StandardCharsets.US_ASCII)
    }
}
