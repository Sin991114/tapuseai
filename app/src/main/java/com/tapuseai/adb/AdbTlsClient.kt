package com.tapuseai.adb

import java.io.ByteArrayOutputStream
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class AdbAuthRejectedException(message: String, cause: Throwable? = null) : IOException(message, cause)

data class ShellExecResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String
)

data class AdbPacket(
    val command: Int,
    val arg0: Int,
    val arg1: Int,
    val data: ByteArray = ByteArray(0)
) {
    fun encode(): ByteArray {
        val buf = ByteBuffer.allocate(HEADER_BYTES + data.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(command)
        buf.putInt(arg0)
        buf.putInt(arg1)
        buf.putInt(data.size)
        buf.putInt(computeChecksum(data))
        buf.putInt(command xor -1)
        if (data.isNotEmpty()) {
            buf.put(data)
        }
        return buf.array()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AdbPacket) return false
        return command == other.command &&
            arg0 == other.arg0 &&
            arg1 == other.arg1 &&
            data.contentEquals(other.data)
    }

    override fun hashCode(): Int {
        var result = command
        result = 31 * result + arg0
        result = 31 * result + arg1
        result = 31 * result + data.contentHashCode()
        return result
    }

    companion object {
        const val HEADER_BYTES = 24
        const val MAX_PACKET_PAYLOAD_BYTES = 4 * 1024 * 1024

        fun computeChecksum(data: ByteArray): Int {
            var sum = 0
            for (b in data) {
                sum += b.toInt() and 0xFF
            }
            return sum
        }

        fun readFrom(input: DataInputStream, maxPayloadBytes: Int = MAX_PACKET_PAYLOAD_BYTES): AdbPacket {
            val headerBytes = ByteArray(HEADER_BYTES)
            input.readFully(headerBytes)
            val buf = ByteBuffer.wrap(headerBytes).order(ByteOrder.LITTLE_ENDIAN)
            val command = buf.getInt()
            val arg0 = buf.getInt()
            val arg1 = buf.getInt()
            val dataLength = buf.getInt()
            val dataCheck = buf.getInt()
            val magic = buf.getInt()

            if (magic != (command xor -1)) {
                throw IOException(
                    "Invalid ADB packet magic: expected 0x${(command xor -1).toUInt().toString(16)}, " +
                        "got 0x${magic.toUInt().toString(16)}"
                )
            }
            if (dataLength < 0 || dataLength > maxPayloadBytes) {
                throw IOException("Invalid ADB packet payload length: $dataLength")
            }

            val data = ByteArray(dataLength)
            if (dataLength > 0) {
                input.readFully(data)
            }
            // AOSP ADB protocol >= 0x01000001 (A_VERSION_SKIP_CHECKSUM) sets data_check = 0
            // on all packets; only validate checksum when peer sends a non-zero data_check.
            if (dataCheck != 0) {
                val actualCheck = computeChecksum(data)
                if (actualCheck != dataCheck) {
                    throw IOException("ADB packet checksum mismatch: expected $dataCheck, got $actualCheck")
                }
            }
            return AdbPacket(command = command, arg0 = arg0, arg1 = arg1, data = data)
        }
    }
}

class ShellV2StreamParser {
    private var buffer = ByteArray(0)
    private var readOffset = 0
    private val stdoutOut = ByteArrayOutputStream()
    private val stderrOut = ByteArrayOutputStream()
    var exitCode: Int = 0
        private set

    fun feed(chunk: ByteArray) {
        if (chunk.isEmpty()) return
        val remaining = buffer.size - readOffset
        if (readOffset > 0) {
            if (remaining > 0) {
                System.arraycopy(buffer, readOffset, buffer, 0, remaining)
            }
            buffer = buffer.copyOf(remaining + chunk.size)
            readOffset = 0
            System.arraycopy(chunk, 0, buffer, remaining, chunk.size)
        } else {
            val oldLen = buffer.size
            buffer = buffer.copyOf(oldLen + chunk.size)
            System.arraycopy(chunk, 0, buffer, oldLen, chunk.size)
        }

        parseAvailable()
    }

    private fun parseAvailable() {
        while (buffer.size - readOffset >= SUBPACKET_HEADER_BYTES) {
            val id = buffer[readOffset].toInt() and 0xFF
            val payloadLen = ByteBuffer.wrap(buffer, readOffset + 1, 4)
                .order(ByteOrder.LITTLE_ENDIAN)
                .int
            if (payloadLen < 0 || payloadLen > MAX_SUBPACKET_PAYLOAD_BYTES) {
                throw IOException("Invalid shell,v2 sub-packet length: $payloadLen")
            }
            val totalNeeded = SUBPACKET_HEADER_BYTES + payloadLen
            if (buffer.size - readOffset < totalNeeded) {
                break
            }

            val payloadStart = readOffset + SUBPACKET_HEADER_BYTES
            when (id) {
                ID_STDOUT -> if (payloadLen > 0) stdoutOut.write(buffer, payloadStart, payloadLen)
                ID_STDERR -> if (payloadLen > 0) stderrOut.write(buffer, payloadStart, payloadLen)
                ID_EXIT -> if (payloadLen >= 1) {
                    exitCode = buffer[payloadStart].toInt() and 0xFF
                }
            }
            readOffset += totalNeeded
        }

        if (readOffset > 0) {
            val remaining = buffer.size - readOffset
            if (remaining == 0) {
                buffer = ByteArray(0)
                readOffset = 0
            } else if (readOffset >= COMPACT_THRESHOLD_BYTES) {
                buffer = buffer.copyOfRange(readOffset, buffer.size)
                readOffset = 0
            }
        }
    }

    fun toResult(): ShellExecResult = ShellExecResult(
        exitCode = exitCode,
        stdout = stdoutOut.toString(StandardCharsets.UTF_8.name()),
        stderr = stderrOut.toString(StandardCharsets.UTF_8.name())
    )

    companion object {
        const val ID_STDIN = 0
        const val ID_STDOUT = 1
        const val ID_STDERR = 2
        const val ID_EXIT = 3
        const val ID_CLOSE_STDIN = 4
        private const val SUBPACKET_HEADER_BYTES = 5
        private const val MAX_SUBPACKET_PAYLOAD_BYTES = 4 * 1024 * 1024
        private const val COMPACT_THRESHOLD_BYTES = 4096
    }
}

class AdbTlsSession internal constructor(
    private val closeAction: () -> Unit,
    private val setSoTimeoutAction: (Int) -> Unit,
    private val input: DataInputStream,
    private val output: OutputStream,
    val maxData: Int,
    val supportsShellV2: Boolean
) : Closeable {

    private val nextLocalId = AtomicInteger(1)

    suspend fun exec(command: String, timeoutMs: Long = AdbTlsClient.DEFAULT_TIMEOUT_MS): ShellExecResult {
        require(timeoutMs > 0L) { "Timeout must be positive" }
        return withTimeout(timeoutMs) {
            withContext(Dispatchers.IO) {
                val job = coroutineContext[Job]
                val cancelHandle = job?.invokeOnCompletion { close() }
                try {
                    setSoTimeoutAction(timeoutMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                    execBlocking(command)
                } finally {
                    cancelHandle?.dispose()
                }
            }
        }
    }

    private fun execBlocking(command: String): ShellExecResult {
        val v2LocalId = nextLocalId.getAndIncrement()
        val v2Open = openShellStream(service = "shell,v2:$command\u0000", localId = v2LocalId)
        if (v2Open != null) {
            return readShellStream(localId = v2LocalId, remoteId = v2Open, useShellV2 = true)
        }

        val v1LocalId = nextLocalId.getAndIncrement()
        val v1Open = openShellStream(service = "shell:$command\u0000", localId = v1LocalId)
            ?: throw IOException("Remote ADB daemon rejected shell stream")
        return readShellStream(localId = v1LocalId, remoteId = v1Open, useShellV2 = false)
    }

    private fun openShellStream(service: String, localId: Int): Int? {
        sendPacket(
            AdbPacket(
                command = AdbTlsClient.A_OPEN,
                arg0 = localId,
                arg1 = 0,
                data = service.toByteArray(StandardCharsets.UTF_8)
            )
        )
        while (true) {
            val packet = AdbPacket.readFrom(input, maxPayloadBytes = maxOf(AdbTlsClient.DEFAULT_MAX_DATA, maxData))
            when (packet.command) {
                AdbTlsClient.A_OKAY -> {
                    if (packet.arg1 == localId) {
                        return packet.arg0
                    }
                }
                AdbTlsClient.A_CLSE -> {
                    if (packet.arg1 == localId) {
                        if (packet.arg0 != 0) {
                            runCatching { sendPacket(AdbPacket(AdbTlsClient.A_CLSE, localId, packet.arg0)) }
                        }
                        return null
                    }
                }
            }
        }
    }

    private fun readShellStream(localId: Int, remoteId: Int, useShellV2: Boolean): ShellExecResult {
        val v2Parser = if (useShellV2) ShellV2StreamParser() else null
        val rawStdout = if (!useShellV2) ByteArrayOutputStream() else null
        val maxReadSize = maxOf(AdbTlsClient.DEFAULT_MAX_DATA, maxData)

        while (true) {
            val packet = AdbPacket.readFrom(input, maxPayloadBytes = maxReadSize)
            when (packet.command) {
                AdbTlsClient.A_WRTE -> {
                    if (packet.arg1 == localId) {
                        sendPacket(AdbPacket(AdbTlsClient.A_OKAY, localId, remoteId))
                        if (useShellV2) {
                            v2Parser!!.feed(packet.data)
                        } else if (packet.data.isNotEmpty()) {
                            rawStdout!!.write(packet.data)
                        }
                    }
                }
                AdbTlsClient.A_CLSE -> {
                    if (packet.arg1 == localId || packet.arg0 == remoteId) {
                        // Peer may immediately close the socket right after sending A_CLSE;
                        // never discard a completed shell result if the final CLSE ack fails.
                        runCatching { sendPacket(AdbPacket(AdbTlsClient.A_CLSE, localId, remoteId)) }
                        break
                    }
                }
                AdbTlsClient.A_OKAY -> {
                    // Flow-control acknowledgment from daemon; continue reading
                }
            }
        }

        return if (useShellV2) {
            v2Parser!!.toResult()
        } else {
            ShellExecResult(
                exitCode = 0,
                stdout = rawStdout!!.toString(StandardCharsets.UTF_8.name()),
                stderr = ""
            )
        }
    }

    private fun sendPacket(packet: AdbPacket) {
        output.write(packet.encode())
        output.flush()
    }

    override fun close() {
        closeAction()
    }
}

class AdbTlsClient(
    private val keyManager: AdbKeyManager
) {
    suspend fun connect(
        host: String,
        port: Int,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): AdbTlsSession {
        require(port in 1..65535) { "Invalid ADB port: $port" }
        require(timeoutMs > 0L) { "Timeout must be positive" }

        return withTimeout(timeoutMs) {
            withContext(Dispatchers.IO) {
                val timeoutInt = timeoutMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                val rawSocket = Socket()
                val activeSocketRef = AtomicReference<Socket>(rawSocket)
                val job = coroutineContext[Job]
                val cancelHandle = job?.invokeOnCompletion { cause ->
                    if (cause != null) {
                        runCatching { activeSocketRef.get().close() }
                        runCatching { rawSocket.close() }
                    }
                }
                try {
                    rawSocket.connect(InetSocketAddress(host, port), timeoutInt)
                    rawSocket.soTimeout = timeoutInt

                    val identity = keyManager.getOrCreateIdentity()
                    val sslContext = keyManager.createSslContext(identity)

                    var currentInput = DataInputStream(rawSocket.getInputStream())
                    var currentOutput: OutputStream = rawSocket.getOutputStream()

                    val clientCnxn = AdbPacket(
                        command = A_CNXN,
                        arg0 = A_VERSION,
                        arg1 = DEFAULT_MAX_DATA,
                        data = CLIENT_BANNER
                    )
                    currentOutput.write(clientCnxn.encode())
                    currentOutput.flush()

                    var response = AdbPacket.readFrom(currentInput)
                    if (response.command == A_STLS) {
                        val stlsAck = AdbPacket(
                            command = A_STLS,
                            arg0 = A_STLS_VERSION,
                            arg1 = 0
                        )
                        currentOutput.write(stlsAck.encode())
                        currentOutput.flush()

                        val sslSocket = try {
                            val upgraded = sslContext.socketFactory
                                .createSocket(rawSocket, host, port, true) as SSLSocket
                            activeSocketRef.set(upgraded)
                            upgraded.soTimeout = timeoutInt
                            val preferred = listOf("TLSv1.3", "TLSv1.2")
                                .filter { it in upgraded.supportedProtocols }
                            if (preferred.isNotEmpty()) {
                                upgraded.enabledProtocols = preferred.toTypedArray()
                            }
                            upgraded.startHandshake()
                            upgraded
                        } catch (e: SSLException) {
                            coroutineContext.ensureActive()
                            throw AdbAuthRejectedException(
                                "Device rejected saved ADB key — please re-pair in Settings",
                                e
                            )
                        } catch (e: EOFException) {
                            coroutineContext.ensureActive()
                            throw AdbAuthRejectedException(
                                "Device rejected saved ADB key — please re-pair in Settings",
                                e
                            )
                        }

                        currentInput = DataInputStream(sslSocket.inputStream)
                        currentOutput = sslSocket.outputStream

                        response = try {
                            AdbPacket.readFrom(currentInput)
                        } catch (e: SSLException) {
                            coroutineContext.ensureActive()
                            throw AdbAuthRejectedException(
                                "Device rejected saved ADB key — please re-pair in Settings",
                                e
                            )
                        } catch (e: EOFException) {
                            coroutineContext.ensureActive()
                            throw AdbAuthRejectedException(
                                "Device rejected saved ADB key — please re-pair in Settings",
                                e
                            )
                        }
                    }

                    if (response.command == A_AUTH) {
                        response = handleBoundedAuthFallback(
                            initialAuthPacket = response,
                            identity = identity,
                            input = currentInput,
                            output = currentOutput
                        )
                    }

                    if (response.command != A_CNXN) {
                        throw IOException(
                            "Expected A_CNXN from ADB daemon, got 0x${response.command.toUInt().toString(16)}"
                        )
                    }

                    val negotiatedMaxData = if (response.arg1 > 0) {
                        minOf(DEFAULT_MAX_DATA, response.arg1)
                    } else {
                        DEFAULT_MAX_DATA
                    }
                    val banner = String(response.data, StandardCharsets.UTF_8)
                    val supportsShellV2 = banner.contains("shell_v2")

                    AdbTlsSession(
                        closeAction = {
                            runCatching { activeSocketRef.get().close() }
                            runCatching { rawSocket.close() }
                        },
                        setSoTimeoutAction = { ms -> activeSocketRef.get().soTimeout = ms },
                        input = currentInput,
                        output = currentOutput,
                        maxData = negotiatedMaxData,
                        supportsShellV2 = supportsShellV2
                    )
                } catch (t: Throwable) {
                    runCatching { activeSocketRef.get().close() }
                    runCatching { rawSocket.close() }
                    coroutineContext.ensureActive()
                    throw t
                } finally {
                    cancelHandle?.dispose()
                }
            }
        }
    }

    suspend fun connectAndExec(
        host: String,
        port: Int,
        command: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): ShellExecResult {
        require(timeoutMs > 0L) { "Timeout must be positive" }
        val startMs = System.currentTimeMillis()
        return connect(host = host, port = port, timeoutMs = timeoutMs).use { session ->
            val elapsedMs = System.currentTimeMillis() - startMs
            val remainingMs = (timeoutMs - elapsedMs).coerceAtLeast(1L)
            session.exec(command = command, timeoutMs = remainingMs)
        }
    }

    private suspend fun handleBoundedAuthFallback(
        initialAuthPacket: AdbPacket,
        identity: AdbIdentity,
        input: DataInputStream,
        output: OutputStream
    ): AdbPacket {
        var packet = initialAuthPacket
        var sentSignature = false
        var sentPublicKey = false

        while (packet.command == A_AUTH) {
            if (packet.arg0 != AUTH_TOKEN) {
                throw AdbAuthRejectedException("Unexpected A_AUTH type ${packet.arg0} from ADB daemon")
            }

            if (!sentSignature) {
                val signature = signAdbToken(packet.data, identity)
                output.write(AdbPacket(A_AUTH, AUTH_SIGNATURE, 0, signature).encode())
                output.flush()
                sentSignature = true
            } else if (!sentPublicKey) {
                val pubPayload = (identity.adbPublicKeyLine + "\u0000").toByteArray(StandardCharsets.US_ASCII)
                output.write(AdbPacket(A_AUTH, AUTH_RSAPUBLICKEY, 0, pubPayload).encode())
                output.flush()
                sentPublicKey = true
            } else {
                throw AdbAuthRejectedException(
                    "Device rejected saved ADB key — please re-pair in Settings"
                )
            }

            packet = try {
                AdbPacket.readFrom(input)
            } catch (e: SSLException) {
                currentCoroutineContext().ensureActive()
                throw AdbAuthRejectedException(
                    "Device rejected saved ADB key — please re-pair in Settings",
                    e
                )
            } catch (e: EOFException) {
                currentCoroutineContext().ensureActive()
                throw AdbAuthRejectedException(
                    "Device rejected saved ADB key — please re-pair in Settings",
                    e
                )
            }
        }

        return packet
    }

    private fun signAdbToken(token: ByteArray, identity: AdbIdentity): ByteArray {
        val digestInfo = ByteArray(SHA1_DIGEST_INFO_PREFIX.size + token.size)
        System.arraycopy(SHA1_DIGEST_INFO_PREFIX, 0, digestInfo, 0, SHA1_DIGEST_INFO_PREFIX.size)
        System.arraycopy(token, 0, digestInfo, SHA1_DIGEST_INFO_PREFIX.size, token.size)

        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.ENCRYPT_MODE, identity.privateKey)
        return cipher.doFinal(digestInfo)
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 10_000L
        const val DEFAULT_MAX_DATA = 1048576

        const val A_CNXN = 0x4E584E43 // "CNXN" little-endian
        const val A_STLS = 0x534C5453 // "STLS" little-endian (AOSP adb.h)
        const val A_AUTH = 0x48545541 // "AUTH" little-endian
        const val A_OPEN = 0x4E45504F // "OPEN" little-endian
        const val A_OKAY = 0x59414B4F // "OKAY" little-endian
        const val A_WRTE = 0x45545257 // "WRTE" little-endian
        const val A_CLSE = 0x45534C43 // "CLSE" little-endian

        const val A_VERSION = 0x01000001
        const val A_STLS_VERSION = 0x01000000

        const val AUTH_TOKEN = 1
        const val AUTH_SIGNATURE = 2
        const val AUTH_RSAPUBLICKEY = 3

        private val CLIENT_BANNER = "host::features=shell_v2,cmd,stat_v2\u0000"
            .toByteArray(StandardCharsets.UTF_8)

        // ASN.1 DER DigestInfo prefix for SHA-1: 3021300906052b0e03021a05000414
        private val SHA1_DIGEST_INFO_PREFIX = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2B, 0x0E,
            0x03, 0x02, 0x1A, 0x05, 0x00, 0x04, 0x14
        )
    }
}
