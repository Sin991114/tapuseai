package com.tapuseai.adb

import com.tapuseai.stealth.IVirtualDisplayService
import com.tapuseai.stealth.StealthAdbTransport
import com.tapuseai.stealth.StealthBinderHandle
import com.tapuseai.stealth.StealthBridgeCoordinator
import com.tapuseai.stealth.StealthConnectionState
import com.tapuseai.stealth.StealthDaemonControlClient
import com.tapuseai.stealth.StealthDiscoverySource
import java.lang.reflect.Proxy
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AdbEdgeCaseRegressionTest {

    @Test
    fun concurrentEnsureConnectedServiceCallsCoalesceToSingleRebind() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val savedAuth = "a".repeat(64)
            val savedRebind = "b".repeat(64)
            val storage = InMemoryAdbKeyStorage().apply {
                putString("stealth_paired", "true")
                putString("stealth_active_auth_token", savedAuth)
                putString("stealth_rebind_token", savedRebind)
                putString("stealth_rebind_port", "54321")
            }

            val rebindCount = AtomicInteger(0)
            val rebindStarted = CompletableDeferred<Unit>()
            val allowRebindFinish = CompletableDeferred<Unit>()
            val fakeHandle = FakeBinderHandle(displayId = 9)
            lateinit var coordinator: StealthBridgeCoordinator

            val controlClient = object : StealthDaemonControlClient {
                override suspend fun sendPing(port: Int, rebindToken: String): Boolean = true
                override suspend fun sendShutdown(port: Int, rebindToken: String): Boolean = true
                override suspend fun sendRebind(port: Int, rebindToken: String): Boolean {
                    rebindCount.incrementAndGet()
                    rebindStarted.complete(Unit)
                    allowRebindFinish.await()
                    coordinator.onBinderRegistered(
                        handle = fakeHandle,
                        versionCode = 12,
                        pid = 24001,
                        rebindPort = 54321,
                        authToken = savedAuth
                    )
                    return true
                }
            }

            coordinator = StealthBridgeCoordinator(
                storage = storage,
                keyManager = AdbKeyManager(storage),
                transport = UnusedTransport,
                discovery = EmptyDiscovery,
                controlClient = controlClient,
                packageNameProvider = { "com.tapuseai" },
                expectedVersionCodeProvider = { 12 },
                scope = scope
            )

            val services = withTimeout(5_000L) {
                val callers = (1..6).map {
                    async { coordinator.ensureConnectedService(timeoutMs = 3_000L) }
                }
                rebindStarted.await()
                allowRebindFinish.complete(Unit)
                callers.awaitAll()
            }

            assertEquals(1, rebindCount.get())
            services.forEach { svc -> assertNotNull(svc) }
            assertEquals(StealthConnectionState.ACTIVE, coordinator.status.value.connectionState)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cancelledBackgroundRebindDuringManualReactivationPreservesNewSession() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val staleAuth = "1".repeat(64)
            val staleRebind = "2".repeat(64)
            val storage = InMemoryAdbKeyStorage().apply {
                putString("stealth_paired", "true")
                putString("stealth_active_auth_token", staleAuth)
                putString("stealth_rebind_token", staleRebind)
                putString("stealth_rebind_port", "54321")
            }

            val oldRebindInFlight = CompletableDeferred<Unit>()
            val neverTriggeredGate = CompletableDeferred<Unit>()
            val oldRebindReturned = CompletableDeferred<Unit>()
            val newHandle = FakeBinderHandle(displayId = 17)
            lateinit var coordinator: StealthBridgeCoordinator
            var newAuthToken = ""

            val controlClient = object : StealthDaemonControlClient {
                override suspend fun sendPing(port: Int, rebindToken: String): Boolean = false
                override suspend fun sendShutdown(port: Int, rebindToken: String): Boolean = true
                override suspend fun sendRebind(port: Int, rebindToken: String): Boolean {
                    oldRebindInFlight.complete(Unit)
                    try {
                        neverTriggeredGate.await()
                        return false
                    } finally {
                        oldRebindReturned.complete(Unit)
                    }
                }
            }

            val transport = object : StealthAdbTransport {
                override suspend fun pair(host: String, port: Int, pairingCode: String, timeoutMs: Long): PairingResult =
                    error("unused")

                override suspend fun exec(host: String, port: Int, command: String, timeoutMs: Long): ShellExecResult {
                    val regex = Regex("printf '%s\\\\n%s\\\\n%s\\\\n%d\\\\n' '([0-9a-fA-F]+)' '([0-9a-fA-F]+)' '[^']+' (\\d+)")
                    val match = regex.find(command) ?: error("Unexpected command: $command")
                    newAuthToken = match.groupValues[1]
                    val versionCode = match.groupValues[3].toInt()
                    coordinator.onBinderRegistered(
                        handle = newHandle,
                        versionCode = versionCode,
                        pid = 25001,
                        rebindPort = 55555,
                        authToken = newAuthToken
                    )
                    return ShellExecResult(0, "", "")
                }
            }

            coordinator = StealthBridgeCoordinator(
                storage = storage,
                keyManager = AdbKeyManager(storage),
                transport = transport,
                discovery = EmptyDiscovery,
                controlClient = controlClient,
                packageNameProvider = { "com.tapuseai" },
                expectedVersionCodeProvider = { 12 },
                scope = scope
            )

            withTimeout(5_000L) {
                coordinator.ensureInitialized()
                oldRebindInFlight.await()

                val result = coordinator.reactivateOverWifi(manualConnectPort = 41234)
                assertTrue(result.isSuccess)
                oldRebindReturned.await()
            }

            assertEquals(StealthConnectionState.ACTIVE, coordinator.status.value.connectionState)
            assertTrue(coordinator.canAttemptFastRebind())
            assertTrue(coordinator.verifyAuthToken(newAuthToken))
            assertEquals("55555", storage.getString("stealth_rebind_port"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun lateNonCancellableRebindFailureDoesNotClobberNewManualReactivationSession() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val staleAuth = "3".repeat(64)
            val staleRebind = "4".repeat(64)
            val storage = InMemoryAdbKeyStorage().apply {
                putString("stealth_paired", "true")
                putString("stealth_active_auth_token", staleAuth)
                putString("stealth_rebind_token", staleRebind)
                putString("stealth_rebind_port", "54321")
            }

            val rebindInFlight = CompletableDeferred<Unit>()
            val releaseRebindAsFailed = CompletableDeferred<Unit>()
            val rebindFinished = CompletableDeferred<Unit>()
            val newHandle = FakeBinderHandle(displayId = 19)
            lateinit var coordinator: StealthBridgeCoordinator
            var newAuthToken = ""

            val controlClient = object : StealthDaemonControlClient {
                override suspend fun sendPing(port: Int, rebindToken: String): Boolean = false
                override suspend fun sendShutdown(port: Int, rebindToken: String): Boolean = true
                override suspend fun sendRebind(port: Int, rebindToken: String): Boolean {
                    return withContext(NonCancellable) {
                        rebindInFlight.complete(Unit)
                        try {
                            releaseRebindAsFailed.await()
                            false
                        } finally {
                            rebindFinished.complete(Unit)
                        }
                    }
                }
            }

            val transport = object : StealthAdbTransport {
                override suspend fun pair(host: String, port: Int, pairingCode: String, timeoutMs: Long): PairingResult =
                    error("unused")

                override suspend fun exec(host: String, port: Int, command: String, timeoutMs: Long): ShellExecResult {
                    val regex = Regex("printf '%s\\\\n%s\\\\n%s\\\\n%d\\\\n' '([0-9a-fA-F]+)' '([0-9a-fA-F]+)' '[^']+' (\\d+)")
                    val match = regex.find(command) ?: error("Unexpected command: $command")
                    newAuthToken = match.groupValues[1]
                    val versionCode = match.groupValues[3].toInt()
                    coordinator.onBinderRegistered(
                        handle = newHandle,
                        versionCode = versionCode,
                        pid = 25002,
                        rebindPort = 56666,
                        authToken = newAuthToken
                    )
                    return ShellExecResult(0, "", "")
                }
            }

            coordinator = StealthBridgeCoordinator(
                storage = storage,
                keyManager = AdbKeyManager(storage),
                transport = transport,
                discovery = EmptyDiscovery,
                controlClient = controlClient,
                packageNameProvider = { "com.tapuseai" },
                expectedVersionCodeProvider = { 12 },
                scope = scope
            )

            withTimeout(5_000L) {
                // Start an ensureConnectedService() call (not tracked as background rebindJob)
                // whose sendRebind runs non-cancellably and returns false AFTER manual reactivation.
                val lateCaller = async { coordinator.ensureConnectedService(timeoutMs = 2_000L) }
                rebindInFlight.await()

                val reactivateResult = coordinator.reactivateOverWifi(manualConnectPort = 41234)
                assertTrue(reactivateResult.isSuccess)
                assertEquals(StealthConnectionState.ACTIVE, coordinator.status.value.connectionState)

                releaseRebindAsFailed.complete(Unit)
                rebindFinished.await()
                assertNull(lateCaller.await())
                delay(25)
            }

            assertTrue(
                "Late non-cancellable REBIND failure must not clobber newly activated session",
                coordinator.canAttemptFastRebind()
            )
            assertTrue(
                "Late non-cancellable REBIND failure must not wipe new activeAuthToken",
                coordinator.verifyAuthToken(newAuthToken)
            )
            assertEquals("56666", storage.getString("stealth_rebind_port"))
            assertEquals(StealthConnectionState.ACTIVE, coordinator.status.value.connectionState)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun rsaModulusBitLengthEdgeCasesAreHandledSafely() {
        val manager = AdbKeyManager(InMemoryAdbKeyStorage())

        // 1. > 2048-bit RSA modulus (e.g. 4096-bit) must be rejected cleanly
        val kpg4096 = KeyPairGenerator.getInstance("RSA").apply { initialize(4096) }
        val pub4096 = kpg4096.generateKeyPair().public as RSAPublicKey
        try {
            manager.encodeAdbRsaPublicKey(pub4096)
            fail("Expected IllegalArgumentException for 4096-bit RSA modulus")
        } catch (_: IllegalArgumentException) {
            // Expected
        }

        // 2. < 2048-bit modulus (e.g. 2047-bit odd modulus) must still encode to 524 bytes with 0-padded top bit
        val mod2047 = BigInteger.ONE.shiftLeft(2046).add(BigInteger.valueOf(65539L))
        val fake2047Pub = object : RSAPublicKey {
            override fun getModulus(): BigInteger = mod2047
            override fun getPublicExponent(): BigInteger = BigInteger.valueOf(65537L)
            override fun getAlgorithm(): String = "RSA"
            override fun getFormat(): String = "X.509"
            override fun getEncoded(): ByteArray = ByteArray(0)
        }
        val encodedLine = manager.encodeAdbRsaPublicKey(fake2047Pub, "test@host")
        val raw = Base64.getDecoder().decode(encodedLine.substringBefore(" "))
        assertEquals(524, raw.size)
        val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(64, buf.getInt())
        buf.getInt() // n0inv
        val modWords = IntArray(64) { buf.getInt() }
        assertFalse((modWords[63] ushr 31) != 0)
    }

    @Test
    fun failedFirstTimePairingWithPersistedKeyRemainsUnpairedAfterRestart() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val storage = InMemoryAdbKeyStorage()
            val keyManager = AdbKeyManager(storage)
            // First-time pair() generates and persists an RSA keypair before network/code auth fails
            keyManager.getOrCreateIdentity()
            assertTrue(keyManager.hasPersistedIdentity())

            // Simulate app restart with persisted RSA key but no stealth_paired="true" flag
            val restartedCoordinator = StealthBridgeCoordinator(
                storage = storage,
                keyManager = AdbKeyManager(storage),
                transport = UnusedTransport,
                discovery = EmptyDiscovery,
                controlClient = object : StealthDaemonControlClient {
                    override suspend fun sendPing(port: Int, rebindToken: String): Boolean = false
                    override suspend fun sendRebind(port: Int, rebindToken: String): Boolean = false
                    override suspend fun sendShutdown(port: Int, rebindToken: String): Boolean = false
                },
                packageNameProvider = { "com.tapuseai" },
                expectedVersionCodeProvider = { 13 },
                scope = scope
            )
            restartedCoordinator.ensureInitialized()

            val status = restartedCoordinator.status.value
            assertFalse("Unpaired keypair must not report paired=true after restart", status.paired)
            assertEquals(StealthConnectionState.UNPAIRED, status.connectionState)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun staleDaemonBinderRegistrationCannotHijackPendingReactivation() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val staleAuth = "5".repeat(64)
            val staleRebind = "6".repeat(64)
            val storage = InMemoryAdbKeyStorage().apply {
                putString("stealth_paired", "true")
                putString("stealth_active_auth_token", staleAuth)
                putString("stealth_rebind_token", staleRebind)
                putString("stealth_rebind_port", "54321")
            }

            val staleHandle = FakeBinderHandle(displayId = 3)
            val freshHandle = FakeBinderHandle(displayId = 22)
            lateinit var coordinator: StealthBridgeCoordinator
            var freshAuth = ""

            val transport = object : StealthAdbTransport {
                override suspend fun pair(host: String, port: Int, pairingCode: String, timeoutMs: Long): PairingResult =
                    error("unused")

                override suspend fun exec(host: String, port: Int, command: String, timeoutMs: Long): ShellExecResult {
                    val regex = Regex("printf '%s\\\\n%s\\\\n%s\\\\n%d\\\\n' '([0-9a-fA-F]+)' '([0-9a-fA-F]+)' '[^']+' (\\d+)")
                    val match = regex.find(command) ?: error("Unexpected command: $command")
                    freshAuth = match.groupValues[1]
                    val versionCode = match.groupValues[3].toInt()

                    // Dying old daemon races in with its stale authToken first: must be rejected/ignored
                    assertFalse("Stale daemon token must be rejected while awaiting fresh token", coordinator.verifyAuthToken(staleAuth))
                    coordinator.onBinderRegistered(
                        handle = staleHandle,
                        versionCode = versionCode,
                        pid = 24999,
                        rebindPort = 54321,
                        authToken = staleAuth
                    )

                    // Fresh daemon now registers with the pending token
                    assertTrue(coordinator.verifyAuthToken(freshAuth))
                    coordinator.onBinderRegistered(
                        handle = freshHandle,
                        versionCode = versionCode,
                        pid = 25005,
                        rebindPort = 57777,
                        authToken = freshAuth
                    )
                    return ShellExecResult(0, "", "")
                }
            }

            coordinator = StealthBridgeCoordinator(
                storage = storage,
                keyManager = AdbKeyManager(storage),
                transport = transport,
                discovery = EmptyDiscovery,
                controlClient = object : StealthDaemonControlClient {
                    override suspend fun sendPing(port: Int, rebindToken: String): Boolean = false
                    override suspend fun sendRebind(port: Int, rebindToken: String): Boolean = false
                    override suspend fun sendShutdown(port: Int, rebindToken: String): Boolean = true
                },
                packageNameProvider = { "com.tapuseai" },
                expectedVersionCodeProvider = { 13 },
                scope = scope
            )

            val res = withTimeout(5_000L) {
                coordinator.reactivateOverWifi(manualConnectPort = 41234)
            }
            assertTrue(res.isSuccess)
            assertEquals(22, coordinator.status.value.activeDisplayId)
            assertEquals("57777", storage.getString("stealth_rebind_port"))
            assertTrue(coordinator.verifyAuthToken(freshAuth))
            assertFalse(coordinator.verifyAuthToken(staleAuth))
        } finally {
            scope.cancel()
        }
    }

    private class FakeBinderHandle(private val displayId: Int) : StealthBinderHandle {
        private val proxyService: IVirtualDisplayService = Proxy.newProxyInstance(
            IVirtualDisplayService::class.java.classLoader,
            arrayOf(IVirtualDisplayService::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getDisplayId" -> displayId
                "asBinder" -> null
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> true
                    Int::class.javaPrimitiveType -> 0
                    String::class.java -> "fake-diagnostics"
                    else -> null
                }
            }
        } as IVirtualDisplayService

        override fun pingBinder(): Boolean = true
        override fun linkToDeath(onDeath: () -> Unit): Boolean = true
        override fun unlinkToDeath() {}
        override fun asService(): IVirtualDisplayService = proxyService
        override fun getDisplayId(): Int = displayId
        override fun releaseDisplay() {}
        override fun destroy() {}
    }

    private object UnusedTransport : StealthAdbTransport {
        override suspend fun pair(host: String, port: Int, pairingCode: String, timeoutMs: Long): PairingResult =
            error("Unexpected pair() call")

        override suspend fun exec(host: String, port: Int, command: String, timeoutMs: Long): ShellExecResult =
            error("Unexpected exec() call")
    }

    private object EmptyDiscovery : StealthDiscoverySource {
        override suspend fun discoverConnectCandidates(timeoutMs: Long): List<DiscoveredAdbService> = emptyList()
    }
}
