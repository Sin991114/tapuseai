package com.tapuseai.adb

import com.tapuseai.stealth.IVirtualDisplayService
import com.tapuseai.stealth.StealthAdbTransport
import com.tapuseai.stealth.StealthBinderHandle
import com.tapuseai.stealth.StealthBridgeCoordinator
import com.tapuseai.stealth.StealthConnectionState
import com.tapuseai.stealth.StealthDaemonControlClient
import com.tapuseai.stealth.StealthDaemonStatus
import com.tapuseai.stealth.StealthDiscoverySource
import java.lang.reflect.Proxy
import java.net.ConnectException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ShellBridgeStateMachineTest {

    @Test
    fun initialStateReflectsPersistedPairingMetadata() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            // 1. Fresh storage -> UNPAIRED
            val freshStorage = InMemoryAdbKeyStorage()
            val freshCoord = createCoordinator(storage = freshStorage, scope = scope)
            freshCoord.ensureInitialized()

            val freshStatus = freshCoord.status.value
            assertFalse(freshStatus.paired)
            assertFalse(freshStatus.isReady)
            assertEquals(StealthConnectionState.UNPAIRED, freshStatus.connectionState)

            // 2. Paired flag persisted -> PAIRED_NEEDS_REACTIVATION
            val pairedStorage = InMemoryAdbKeyStorage().apply {
                putString("stealth_paired", "true")
                putString("stealth_last_connect_port", "39123")
            }
            val pairedCoord = createCoordinator(storage = pairedStorage, scope = scope)
            pairedCoord.ensureInitialized()

            val pairedStatus = pairedCoord.status.value
            assertTrue(pairedStatus.paired)
            assertFalse(pairedStatus.isReady)
            assertEquals(StealthConnectionState.PAIRED_NEEDS_REACTIVATION, pairedStatus.connectionState)
            assertEquals(39123, pairedStatus.discoveredConnectPort)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun pairAndActivateTransitionsUnpairedToConnectingToActive() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val storage = InMemoryAdbKeyStorage()
            val keyManager = AdbKeyManager(storage)
            val observedStates = CopyOnWriteArrayList<StealthConnectionState>()
            lateinit var coordinator: StealthBridgeCoordinator
            val fakeHandle = FakeBinderHandle(displayId = 7)

            val transport = object : StealthAdbTransport {
                override suspend fun pair(
                    host: String,
                    port: Int,
                    pairingCode: String,
                    timeoutMs: Long
                ): PairingResult {
                    assertEquals("127.0.0.1", host)
                    assertEquals(37111, port)
                    assertEquals("482913", pairingCode)
                    observedStates.add(coordinator.status.value.connectionState)
                    return PairingResult(
                        deviceGuid = "adb-test-guid",
                        adbPublicKeyLine = "KEY tapuseai@android"
                    )
                }

                override suspend fun exec(
                    host: String,
                    port: Int,
                    command: String,
                    timeoutMs: Long
                ): ShellExecResult {
                    assertEquals("127.0.0.1", host)
                    assertEquals(41222, port)
                    observedStates.add(coordinator.status.value.connectionState)

                    val (authToken, _, versionCode) = extractBootSecretsFromCommand(command)
                    assertTrue(coordinator.verifyAuthToken(authToken))
                    coordinator.onBinderRegistered(
                        handle = fakeHandle,
                        versionCode = versionCode,
                        pid = 20001,
                        rebindPort = 51001,
                        authToken = authToken
                    )
                    return ShellExecResult(exitCode = 0, stdout = "", stderr = "")
                }
            }

            coordinator = createCoordinator(
                storage = storage,
                keyManager = keyManager,
                transport = transport,
                expectedVersionCode = 12,
                scope = scope
            )

            val result = coordinator.pairAndActivate(
                pairingHost = "127.0.0.1",
                pairingPort = 37111,
                pairingCode = "482913",
                connectPortOverride = 41222
            )

            assertTrue(result.isSuccess)
            assertTrue(observedStates.all { it == StealthConnectionState.CONNECTING })

            val finalStatus = result.getOrThrow()
            assertEquals(StealthConnectionState.ACTIVE, finalStatus.connectionState)
            assertTrue(finalStatus.paired)
            assertTrue(finalStatus.adbConnected)
            assertTrue(finalStatus.uid2000Alive)
            assertTrue(finalStatus.userServiceBound)
            assertTrue(finalStatus.isReady)
            assertEquals(7, finalStatus.activeDisplayId)
            assertEquals(12, finalStatus.serviceVersionCode)
            assertNull(finalStatus.lastError)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun pairAndActivateFailsCleanlyOnWrongPairingCodeWithoutLeakingSecrets() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val storage = InMemoryAdbKeyStorage()
            val secretCode = "654321"
            val transport = object : StealthAdbTransport {
                override suspend fun pair(
                    host: String,
                    port: Int,
                    pairingCode: String,
                    timeoutMs: Long
                ): PairingResult {
                    throw PairingAuthException(
                        "Pairing code rejected — check the 6-digit code shown in Wireless Debugging"
                    )
                }

                override suspend fun exec(
                    host: String,
                    port: Int,
                    command: String,
                    timeoutMs: Long
                ): ShellExecResult = error("exec() must not run after pairing auth failure")
            }

            val coordinator = createCoordinator(
                storage = storage,
                transport = transport,
                scope = scope
            )

            val result = coordinator.pairAndActivate(
                pairingPort = 37222,
                pairingCode = secretCode
            )

            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull() is PairingAuthException)

            val status = coordinator.status.value
            assertFalse(status.paired)
            assertFalse(status.isReady)
            assertEquals(StealthConnectionState.ERROR, status.connectionState)
            val err = status.lastError.orEmpty()
            assertTrue(err.isNotBlank())
            assertFalse("Error message must not leak pairing code", err.contains(secretCode))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun reactivateOverWifiSucceedsUsingDiscoveryCandidateOrderAndManualPort() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val storage = InMemoryAdbKeyStorage().apply {
                putString("stealth_paired", "true")
            }
            val attemptedEndpoints = mutableListOf<Pair<String, Int>>()
            val fakeHandle1 = FakeBinderHandle(displayId = 11)
            lateinit var coordinator1: StealthBridgeCoordinator

            val discovery = object : StealthDiscoverySource {
                override suspend fun discoverConnectCandidates(timeoutMs: Long): List<DiscoveredAdbService> {
                    return listOf(
                        DiscoveredAdbService(
                            serviceName = "adb-newest",
                            serviceType = AdbMdnsDiscovery.SERVICE_TYPE_CONNECT,
                            host = "127.0.0.1",
                            port = 40002,
                            allAddresses = listOf("127.0.0.1", "192.168.1.50"),
                            isLocalDevice = true,
                            resolvedAtMs = 2_000L
                        ),
                        DiscoveredAdbService(
                            serviceName = "adb-older",
                            serviceType = AdbMdnsDiscovery.SERVICE_TYPE_CONNECT,
                            host = "127.0.0.1",
                            port = 40001,
                            allAddresses = listOf("127.0.0.1"),
                            isLocalDevice = true,
                            resolvedAtMs = 1_000L
                        )
                    )
                }
            }

            val transport1 = object : StealthAdbTransport {
                override suspend fun pair(host: String, port: Int, pairingCode: String, timeoutMs: Long): PairingResult =
                    error("pair() should not be called during reactivation")

                override suspend fun exec(
                    host: String,
                    port: Int,
                    command: String,
                    timeoutMs: Long
                ): ShellExecResult {
                    attemptedEndpoints.add(host to port)
                    if (host == "127.0.0.1" && port == 40002) {
                        throw ConnectException("Connection refused on loopback")
                    }
                    assertEquals(StealthConnectionState.CONNECTING, coordinator1.status.value.connectionState)
                    val (authToken, _, versionCode) = extractBootSecretsFromCommand(command)
                    coordinator1.onBinderRegistered(fakeHandle1, versionCode, 20010, 52001, authToken)
                    return ShellExecResult(0, "", "")
                }
            }

            coordinator1 = createCoordinator(
                storage = storage,
                transport = transport1,
                discovery = discovery,
                expectedVersionCode = 12,
                scope = scope
            )
            coordinator1.ensureInitialized()
            assertEquals(StealthConnectionState.PAIRED_NEEDS_REACTIVATION, coordinator1.status.value.connectionState)

            val res1 = coordinator1.reactivateOverWifi(manualConnectPort = null)
            assertTrue(res1.isSuccess)
            assertEquals(
                listOf("127.0.0.1" to 40002, "192.168.1.50" to 40002),
                attemptedEndpoints
            )
            assertEquals(StealthConnectionState.ACTIVE, res1.getOrThrow().connectionState)
            assertEquals(11, res1.getOrThrow().activeDisplayId)

            // Manual connect port bypasses mDNS discovery and connects directly to 127.0.0.1:manualPort
            val manualStorage = InMemoryAdbKeyStorage().apply { putString("stealth_paired", "true") }
            val manualEndpoints = mutableListOf<Pair<String, Int>>()
            val fakeHandle2 = FakeBinderHandle(displayId = 15)
            lateinit var coordinator2: StealthBridgeCoordinator
            val failingDiscovery = object : StealthDiscoverySource {
                override suspend fun discoverConnectCandidates(timeoutMs: Long): List<DiscoveredAdbService> =
                    error("Discovery must not run when manualConnectPort is provided")
            }
            val transport2 = object : StealthAdbTransport {
                override suspend fun pair(host: String, port: Int, pairingCode: String, timeoutMs: Long): PairingResult =
                    error("unused")

                override suspend fun exec(host: String, port: Int, command: String, timeoutMs: Long): ShellExecResult {
                    manualEndpoints.add(host to port)
                    val (authToken, _, versionCode) = extractBootSecretsFromCommand(command)
                    coordinator2.onBinderRegistered(fakeHandle2, versionCode, 20011, 52002, authToken)
                    return ShellExecResult(0, "", "")
                }
            }
            coordinator2 = createCoordinator(
                storage = manualStorage,
                transport = transport2,
                discovery = failingDiscovery,
                expectedVersionCode = 12,
                scope = scope
            )
            val res2 = coordinator2.reactivateOverWifi(manualConnectPort = 43333)
            assertTrue(res2.isSuccess)
            assertEquals(listOf("127.0.0.1" to 43333), manualEndpoints)
            assertEquals(StealthConnectionState.ACTIVE, res2.getOrThrow().connectionState)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun reactivateOverWifiTransitionsToErrorAndClearsPairedWhenKeyRejected() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val storage = InMemoryAdbKeyStorage().apply {
                putString("stealth_paired", "true")
            }
            val transport = object : StealthAdbTransport {
                override suspend fun pair(host: String, port: Int, pairingCode: String, timeoutMs: Long): PairingResult =
                    error("unused")

                override suspend fun exec(host: String, port: Int, command: String, timeoutMs: Long): ShellExecResult {
                    throw AdbAuthRejectedException("Device rejected saved ADB key — please re-pair in Settings")
                }
            }

            val coordinator = createCoordinator(
                storage = storage,
                transport = transport,
                scope = scope
            )
            coordinator.ensureInitialized()

            val result = coordinator.reactivateOverWifi(manualConnectPort = 41234)
            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull() is AdbAuthRejectedException)

            val status = coordinator.status.value
            assertFalse(status.paired)
            assertFalse(status.isReady)
            assertEquals("false", storage.getString("stealth_paired"))
            assertEquals(StealthConnectionState.ERROR, status.connectionState)
            assertTrue(status.lastError.orEmpty().contains("re-pair", ignoreCase = true))
            assertFalse(coordinator.canAttemptFastRebind())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun fastRebindRecoversAcrossRestartAndRejectsInvalidTokenOrVersionMismatch() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val savedAuth = "a".repeat(64)
            val savedRebind = "b".repeat(64)
            val savedPort = 54321
            val storage = InMemoryAdbKeyStorage().apply {
                putString("stealth_paired", "true")
                putString("stealth_active_auth_token", savedAuth)
                putString("stealth_rebind_token", savedRebind)
                putString("stealth_rebind_port", savedPort.toString())
            }

            val fakeHandle = FakeBinderHandle(displayId = 21)
            lateinit var coordinator: StealthBridgeCoordinator
            val rebindRequests = mutableListOf<Pair<Int, String>>()

            val controlClient = object : StealthDaemonControlClient {
                override suspend fun sendPing(port: Int, rebindToken: String): Boolean = true
                override suspend fun sendRebind(port: Int, rebindToken: String): Boolean {
                    rebindRequests.add(port to rebindToken)
                    coordinator.onBinderRegistered(
                        handle = fakeHandle,
                        versionCode = 12,
                        pid = 21000,
                        rebindPort = savedPort,
                        authToken = savedAuth
                    )
                    return true
                }

                override suspend fun sendShutdown(port: Int, rebindToken: String): Boolean = true
            }

            coordinator = createCoordinator(
                storage = storage,
                controlClient = controlClient,
                expectedVersionCode = 12,
                scope = scope
            )
            coordinator.ensureInitialized()

            assertTrue(coordinator.canAttemptFastRebind())
            assertTrue(coordinator.verifyAuthToken(savedAuth))
            assertFalse(coordinator.verifyAuthToken("wrong_token"))
            assertFalse(coordinator.verifyAuthToken(null))
            assertFalse(coordinator.verifyAuthToken(""))

            val recoveredHandle = coordinator.ensureConnectedHandle()
            assertNotNull(recoveredHandle)
            val recoveredService = coordinator.ensureConnectedService()
            assertNotNull(recoveredService)
            assertEquals(listOf(savedPort to savedRebind), rebindRequests)
            assertEquals(StealthConnectionState.ACTIVE, coordinator.status.value.connectionState)
            assertEquals(21, coordinator.status.value.activeDisplayId)

            // Version mismatch during registration must releaseDisplay() + destroy() and enter ERROR
            val staleHandle = FakeBinderHandle(displayId = 99)
            coordinator.onBinderRegistered(
                handle = staleHandle,
                versionCode = 11, // stale version != expected 12
                pid = 21001,
                rebindPort = 54322,
                authToken = savedAuth
            )
            assertTrue(staleHandle.releaseDisplayCalled)
            assertTrue(staleHandle.destroyCalled)
            assertEquals(StealthConnectionState.ERROR, coordinator.status.value.connectionState)
            assertTrue(coordinator.status.value.lastError.orEmpty().contains("version mismatch", ignoreCase = true))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun binderDeathTransitionsActiveBackToPairedNeedsReactivation() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val storage = InMemoryAdbKeyStorage()
            val coordinator = createCoordinator(storage = storage, expectedVersionCode = 12, scope = scope)
            val fakeHandle = FakeBinderHandle(displayId = 5)
            val authToken = "c".repeat(64)

            coordinator.onBinderRegistered(
                handle = fakeHandle,
                versionCode = 12,
                pid = 22222,
                rebindPort = 55000,
                authToken = authToken
            )
            assertEquals(StealthConnectionState.ACTIVE, coordinator.status.value.connectionState)
            assertTrue(coordinator.status.value.isReady)

            // Simulate IBinder.DeathRecipient firing
            fakeHandle.triggerDeath()

            val status = coordinator.status.value
            assertTrue(fakeHandle.unlinked)
            assertTrue(status.paired)
            assertFalse(status.adbConnected)
            assertFalse(status.uid2000Alive)
            assertFalse(status.userServiceBound)
            assertFalse(status.isReady)
            assertEquals(-1, status.activeDisplayId)
            assertEquals(0, status.serviceVersionCode)
            assertEquals(StealthConnectionState.PAIRED_NEEDS_REACTIVATION, status.connectionState)
            assertFalse(coordinator.canAttemptFastRebind())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun resetPairingClearsPersistedIdentityTokensAndReturnsToUnpaired() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val storage = InMemoryAdbKeyStorage()
            val keyManager = AdbKeyManager(storage)
            keyManager.getOrCreateIdentity()
            assertTrue(keyManager.hasPersistedIdentity())

            val shutdownCalls = mutableListOf<Pair<Int, String>>()
            val controlClient = object : StealthDaemonControlClient {
                override suspend fun sendPing(port: Int, rebindToken: String): Boolean = true
                override suspend fun sendRebind(port: Int, rebindToken: String): Boolean = true
                override suspend fun sendShutdown(port: Int, rebindToken: String): Boolean {
                    shutdownCalls.add(port to rebindToken)
                    return true
                }
            }

            val coordinator = createCoordinator(
                storage = storage,
                keyManager = keyManager,
                controlClient = controlClient,
                expectedVersionCode = 12,
                scope = scope
            )
            val fakeHandle = FakeBinderHandle(displayId = 3)
            storage.putString("stealth_last_connect_port", "39876")
            coordinator.onBinderRegistered(
                handle = fakeHandle,
                versionCode = 12,
                pid = 23333,
                rebindPort = 56000,
                authToken = "d".repeat(64)
            )
            assertEquals(StealthConnectionState.ACTIVE, coordinator.status.value.connectionState)

            coordinator.resetPairing()

            assertTrue(fakeHandle.releaseDisplayCalled)
            assertTrue(fakeHandle.destroyCalled)
            assertFalse(keyManager.hasPersistedIdentity())
            assertFalse(coordinator.canAttemptFastRebind())
            assertNull(storage.getString("stealth_paired"))
            assertNull(storage.getString("stealth_active_auth_token"))
            assertNull(storage.getString("stealth_rebind_token"))
            assertNull(storage.getString("stealth_rebind_port"))
            assertNull(storage.getString("stealth_last_connect_port"))
            assertEquals(
                StealthDaemonStatus(
                    paired = false,
                    connectionState = StealthConnectionState.UNPAIRED
                ),
                coordinator.status.value
            )
            // Shutdown was requested for active rebind port if a rebind token was active;
            // either way, handle.destroy() was called synchronously.
            assertTrue(shutdownCalls.size <= 1)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun buildShellLaunchCommandCreatesAtomicBootFileAndAppProcessCommand() {
        val authToken = "0123456789abcdef".repeat(4)
        val rebindToken = "fedcba9876543210".repeat(4)
        val cmd = StealthBridgeCoordinator.buildShellLaunchCommand(
            packageName = "com.tapuseai",
            authToken = authToken,
            rebindToken = rebindToken,
            versionCode = 12,
            bootNonce = "a1b2c3d4e5f60708"
        )

        assertTrue(cmd.contains("pkill -f \"^tapuseai_shell_service\""))
        assertFalse(cmd.contains("pkill -f tapuseai_shell_service"))
        assertTrue(cmd.contains("PKG_PATH=$(pm path com.tapuseai | head -n 1 | cut -d: -f2 | tr -d '\\r')"))
        assertTrue(cmd.contains("ERR_NO_PKG_PATH"))
        assertTrue(cmd.contains("BOOT_FILE=\"/data/local/tmp/.tapuseai_boot_a1b2c3d4e5f60708\""))
        assertTrue(cmd.contains("(umask 077 && printf '%s\\n%s\\n%s\\n%d\\n' '$authToken' '$rebindToken' 'com.tapuseai' 12 > \"\$BOOT_FILE\")"))
        assertTrue(cmd.contains("rm -f \"\$BOOT_FILE\"; echo \"ERR_BOOT_WRITE\""))
        assertTrue(
            cmd.contains(
                "CLASSPATH=\"\$PKG_PATH\" nohup app_process /system/bin --nice-name=tapuseai_shell_service " +
                    "com.tapuseai.stealth.ShellServiceMain \"\$BOOT_FILE\" </dev/null >/dev/null 2>&1 &"
            )
        )

        // Reject shell injection attempts
        try {
            StealthBridgeCoordinator.buildShellLaunchCommand(
                packageName = "com.tapuseai;id",
                authToken = authToken,
                rebindToken = rebindToken,
                versionCode = 12,
                bootNonce = "abcd1234"
            )
            fail("Expected IllegalArgumentException for unsafe package name")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
        try {
            StealthBridgeCoordinator.buildShellLaunchCommand(
                packageName = "com.tapuseai",
                authToken = "not_hex!",
                rebindToken = rebindToken,
                versionCode = 12,
                bootNonce = "abcd1234"
            )
            fail("Expected IllegalArgumentException for non-hex authToken")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    // -------------------------------------------------------------------------
    // Helpers & Fakes
    // -------------------------------------------------------------------------

    private fun createCoordinator(
        storage: InMemoryAdbKeyStorage = InMemoryAdbKeyStorage(),
        keyManager: AdbKeyManager = AdbKeyManager(storage),
        transport: StealthAdbTransport = UnusedTransport,
        discovery: StealthDiscoverySource = EmptyDiscovery,
        controlClient: StealthDaemonControlClient = NoopControlClient,
        expectedVersionCode: Int = 12,
        scope: CoroutineScope
    ): StealthBridgeCoordinator {
        return StealthBridgeCoordinator(
            storage = storage,
            keyManager = keyManager,
            transport = transport,
            discovery = discovery,
            controlClient = controlClient,
            packageNameProvider = { "com.tapuseai" },
            expectedVersionCodeProvider = { expectedVersionCode },
            scope = scope
        )
    }

    private fun extractBootSecretsFromCommand(command: String): Triple<String, String, Int> {
        val regex = Regex("printf '%s\\\\n%s\\\\n%s\\\\n%d\\\\n' '([0-9a-fA-F]+)' '([0-9a-fA-F]+)' '[^']+' (\\d+)")
        val match = regex.find(command)
            ?: error("Could not parse boot secrets from command: $command")
        return Triple(match.groupValues[1], match.groupValues[2], match.groupValues[3].toInt())
    }

    private class FakeBinderHandle(
        private val displayId: Int,
        private val alive: Boolean = true
    ) : StealthBinderHandle {
        private var deathCallback: (() -> Unit)? = null
        var unlinked: Boolean = false
        var releaseDisplayCalled: Boolean = false
        var destroyCalled: Boolean = false

        private val proxyService: IVirtualDisplayService = Proxy.newProxyInstance(
            IVirtualDisplayService::class.java.classLoader,
            arrayOf(IVirtualDisplayService::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getDisplayId" -> displayId
                "releaseDisplay" -> {
                    releaseDisplayCalled = true
                    null
                }
                "destroy" -> {
                    destroyCalled = true
                    null
                }
                "asBinder" -> null
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> true
                    Int::class.javaPrimitiveType -> 0
                    String::class.java -> "fake-diagnostics"
                    else -> null
                }
            }
        } as IVirtualDisplayService

        override fun pingBinder(): Boolean = alive

        override fun linkToDeath(onDeath: () -> Unit): Boolean {
            deathCallback = onDeath
            return alive
        }

        override fun unlinkToDeath() {
            unlinked = true
            deathCallback = null
        }

        override fun asService(): IVirtualDisplayService = proxyService

        override fun getDisplayId(): Int = displayId

        override fun releaseDisplay() {
            releaseDisplayCalled = true
        }

        override fun destroy() {
            destroyCalled = true
        }

        fun triggerDeath() {
            deathCallback?.invoke()
        }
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

    private object NoopControlClient : StealthDaemonControlClient {
        override suspend fun sendPing(port: Int, rebindToken: String): Boolean = false
        override suspend fun sendRebind(port: Int, rebindToken: String): Boolean = false
        override suspend fun sendShutdown(port: Int, rebindToken: String): Boolean = false
    }
}
