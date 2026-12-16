package com.tapuseai.stealth

import android.content.Context
import android.os.IBinder
import android.util.Log
import com.tapuseai.BuildConfig
import com.tapuseai.adb.AdbAuthRejectedException
import com.tapuseai.adb.AdbKeyManager
import com.tapuseai.adb.AdbKeyStorage
import com.tapuseai.adb.AdbMdnsDiscovery
import com.tapuseai.adb.AdbPairingClient
import com.tapuseai.adb.AdbTlsClient
import com.tapuseai.adb.DiscoveredAdbService
import com.tapuseai.adb.EncryptedAdbKeyStorage
import com.tapuseai.adb.PairingAuthException
import com.tapuseai.adb.PairingProtocolException
import com.tapuseai.adb.PairingResult
import com.tapuseai.adb.ShellExecResult
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class StealthConnectionState {
    UNPAIRED,
    PAIRED_NEEDS_REACTIVATION,
    CONNECTING,
    ACTIVE,
    ERROR
}

data class StealthDaemonStatus(
    val paired: Boolean = false,
    val adbConnected: Boolean = false,
    val uid2000Alive: Boolean = false,
    val userServiceBound: Boolean = false,
    val activeDisplayId: Int = -1,
    val serviceVersionCode: Int = 0,
    val connectionState: StealthConnectionState = StealthConnectionState.UNPAIRED,
    val discoveredPairingPort: Int? = null,
    val discoveredConnectPort: Int? = null,
    val lastError: String? = null
) {
    val isReady: Boolean get() = uid2000Alive && userServiceBound
}

interface StealthAdbTransport {
    suspend fun pair(host: String, port: Int, pairingCode: String, timeoutMs: Long): PairingResult
    suspend fun exec(host: String, port: Int, command: String, timeoutMs: Long): ShellExecResult
}

interface StealthDiscoverySource {
    suspend fun discoverConnectCandidates(timeoutMs: Long): List<DiscoveredAdbService>
}

interface StealthDaemonControlClient {
    suspend fun sendPing(port: Int, rebindToken: String): Boolean
    suspend fun sendRebind(port: Int, rebindToken: String): Boolean
    suspend fun sendShutdown(port: Int, rebindToken: String): Boolean
}

interface StealthBinderHandle {
    fun pingBinder(): Boolean
    fun linkToDeath(onDeath: () -> Unit): Boolean
    fun unlinkToDeath()
    fun asService(): IVirtualDisplayService?
    fun getDisplayId(): Int
    fun releaseDisplay()
    fun destroy()
}

/**
 * Pure, dependency-injectable lifecycle & state-machine coordinator for the `uid=2000`
 * wireless-ADB daemon and Binder connection. Backed by [ShellServiceBridge] in production
 * and directly unit-testable on the JVM in tests.
 */
class StealthBridgeCoordinator(
    private val storage: AdbKeyStorage,
    private val keyManager: AdbKeyManager,
    private val transport: StealthAdbTransport,
    private val discovery: StealthDiscoverySource,
    private val controlClient: StealthDaemonControlClient,
    private val packageNameProvider: () -> String,
    private val expectedVersionCodeProvider: () -> Int,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val secureRandom: SecureRandom = SecureRandom(),
    private val logger: (String, String) -> Unit = { _, _ -> }
) {
    private val _status = MutableStateFlow(StealthDaemonStatus())
    val status: StateFlow<StealthDaemonStatus> = _status.asStateFlow()

    private val stateLock = Any()
    private val operationMutex = Mutex()
    private val rebindMutex = Mutex()

    @Volatile
    private var initialized = false

    @Volatile
    private var pairedFlag = false

    @Volatile
    private var activeBinder: StealthBinderHandle? = null

    @Volatile
    private var boundVersionCode: Int = 0

    @Volatile
    private var activeAuthToken: String? = null

    @Volatile
    private var pendingAuthToken: String? = null

    @Volatile
    private var activeRebindToken: String? = null

    @Volatile
    private var pendingRebindToken: String? = null

    @Volatile
    private var activeRebindPort: Int = -1

    @Volatile
    private var pendingBinderDeferred: CompletableDeferred<StealthBinderHandle?>? = null

    @Volatile
    private var rebindJob: Job? = null

    @Volatile
    private var sessionGeneration: Long = 0L

    @Volatile
    private var adbConnectedFlag: Boolean = false

    @Volatile
    private var lastConnectPort: Int? = null

    fun ensureInitialized(triggerAutoRebind: Boolean = true) {
        val shouldAttemptRebind: Boolean
        synchronized(stateLock) {
            if (initialized) return
            initialized = true
            val storedPaired = storage.getString(KEY_PAIRED)
            // Only mark paired when an actual pairing (or binder registration) succeeded.
            // A failed first-time pairing already generates and persists an RSA keypair before
            // connecting, so keyManager.hasPersistedIdentity() alone must NOT imply paired=true.
            pairedFlag = storedPaired == "true"
            activeAuthToken = storage.getString(KEY_ACTIVE_AUTH_TOKEN)?.takeIf { it.isNotBlank() }
            activeRebindToken = storage.getString(KEY_REBIND_TOKEN)?.takeIf { it.isNotBlank() }
            activeRebindPort = storage.getString(KEY_REBIND_PORT)?.toIntOrNull() ?: -1
            lastConnectPort = storage.getString(KEY_LAST_CONNECT_PORT)?.toIntOrNull()
            shouldAttemptRebind = triggerAutoRebind && activeBinder == null && canAttemptFastRebindLocked()
        }
        refreshStatus()
        if (shouldAttemptRebind) {
            triggerBackgroundRebind()
        }
    }

    fun canAttemptFastRebind(): Boolean {
        synchronized(stateLock) {
            return canAttemptFastRebindLocked()
        }
    }

    private fun canAttemptFastRebindLocked(): Boolean {
        return pairedFlag &&
            activeRebindPort > 0 &&
            !activeRebindToken.isNullOrBlank() &&
            !activeAuthToken.isNullOrBlank()
    }

    fun refreshStatus(): StealthDaemonStatus {
        val currentHandle: StealthBinderHandle?
        val expectedVer = expectedVersionCodeProvider()
        val version: Int
        val paired: Boolean
        val adbConnected: Boolean
        val connectPort: Int?
        synchronized(stateLock) {
            currentHandle = activeBinder
            version = boundVersionCode
            paired = pairedFlag
            adbConnected = adbConnectedFlag
            connectPort = lastConnectPort
        }

        val alive = currentHandle != null &&
            runCatching { currentHandle.pingBinder() }.getOrDefault(false) &&
            version == expectedVer
        if (currentHandle != null && !alive) {
            clearDeadHandle(currentHandle)
        }

        val dispId = if (alive) {
            runCatching { currentHandle!!.getDisplayId() }.getOrDefault(-1)
        } else {
            -1
        }

        val next = _status.updateAndGet { prev ->
            val nextState = when {
                alive -> StealthConnectionState.ACTIVE
                prev.connectionState == StealthConnectionState.CONNECTING -> StealthConnectionState.CONNECTING
                prev.connectionState == StealthConnectionState.ERROR -> StealthConnectionState.ERROR
                paired -> StealthConnectionState.PAIRED_NEEDS_REACTIVATION
                else -> StealthConnectionState.UNPAIRED
            }
            prev.copy(
                paired = paired,
                adbConnected = adbConnected || alive,
                uid2000Alive = alive,
                userServiceBound = alive,
                activeDisplayId = dispId,
                serviceVersionCode = if (alive) version else 0,
                connectionState = nextState,
                discoveredConnectPort = prev.discoveredConnectPort ?: connectPort
            )
        }
        return next
    }

    fun verifyAuthToken(providedToken: String?): Boolean {
        if (providedToken.isNullOrBlank()) return false
        val pending: String?
        val active: String?
        synchronized(stateLock) {
            pending = pendingAuthToken
            active = activeAuthToken
        }
        // When a fresh daemon launch is awaiting registration, reject tokens belonging to a
        // previous/dying daemon so it cannot hijack the pending registration slot.
        if (!pending.isNullOrBlank()) {
            return constantTimeEquals(providedToken, pending)
        }
        return !active.isNullOrBlank() && constantTimeEquals(providedToken, active)
    }

    fun onBinderRegistered(
        handle: StealthBinderHandle,
        versionCode: Int,
        pid: Int,
        rebindPort: Int,
        authToken: String
    ) {
        val expectedVersion = expectedVersionCodeProvider()
        if (versionCode != expectedVersion) {
            val msg = "Shell service version mismatch (got $versionCode, expected $expectedVersion) — reactivate to update"
            logger("W", msg)
            runCatching { handle.releaseDisplay() }
            runCatching { handle.destroy() }
            val deferredToCancel: CompletableDeferred<StealthBinderHandle?>?
            synchronized(stateLock) {
                if (!pendingAuthToken.isNullOrBlank() && !constantTimeEquals(authToken, pendingAuthToken!!)) {
                    return
                }
                pendingAuthToken = null
                pendingRebindToken = null
                deferredToCancel = pendingBinderDeferred
                pendingBinderDeferred = null
                clearPersistedRebindLocked()
            }
            _status.update {
                it.copy(
                    uid2000Alive = false,
                    userServiceBound = false,
                    activeDisplayId = -1,
                    serviceVersionCode = 0,
                    connectionState = StealthConnectionState.ERROR,
                    lastError = msg
                )
            }
            deferredToCancel?.complete(null)
            return
        }

        val pingOk = runCatching { handle.pingBinder() }.getOrDefault(false)
        if (!pingOk) {
            logger("W", "Registered Binder failed pingBinder()")
            val deferredToCancel = synchronized(stateLock) {
                if (pendingAuthToken.isNullOrBlank() || constantTimeEquals(authToken, pendingAuthToken!!)) {
                    pendingBinderDeferred.also { pendingBinderDeferred = null }
                } else {
                    null
                }
            }
            deferredToCancel?.complete(null)
            return
        }

        val deathLinked = runCatching {
            handle.linkToDeath { handleBinderDeath(handle) }
        }.getOrDefault(false)
        if (!deathLinked) {
            logger("W", "Registered Binder died before linkToDeath completed")
            val deferredToCancel = synchronized(stateLock) {
                if (pendingAuthToken.isNullOrBlank() || constantTimeEquals(authToken, pendingAuthToken!!)) {
                    pendingBinderDeferred.also { pendingBinderDeferred = null }
                } else {
                    null
                }
            }
            deferredToCancel?.complete(null)
            return
        }

        val previousHandle: StealthBinderHandle?
        val deferredToComplete: CompletableDeferred<StealthBinderHandle?>?
        synchronized(stateLock) {
            if (!pendingAuthToken.isNullOrBlank() && !constantTimeEquals(authToken, pendingAuthToken!!)) {
                logger("W", "Ignoring stale Binder registration while awaiting newer daemon token")
                runCatching { handle.unlinkToDeath() }
                return
            }
            previousHandle = activeBinder
            activeBinder = handle
            boundVersionCode = versionCode
            pairedFlag = true
            adbConnectedFlag = true

            if (!pendingAuthToken.isNullOrBlank() && constantTimeEquals(authToken, pendingAuthToken!!)) {
                activeAuthToken = pendingAuthToken
                activeRebindToken = pendingRebindToken
                pendingAuthToken = null
                pendingRebindToken = null
            } else if (activeAuthToken.isNullOrBlank()) {
                activeAuthToken = authToken
            }

            if (rebindPort > 0) {
                activeRebindPort = rebindPort
            }

            storage.putString(KEY_PAIRED, "true")
            storage.putString(KEY_ACTIVE_AUTH_TOKEN, activeAuthToken)
            storage.putString(KEY_REBIND_TOKEN, activeRebindToken)
            if (activeRebindPort > 0) {
                storage.putString(KEY_REBIND_PORT, activeRebindPort.toString())
            }

            deferredToComplete = pendingBinderDeferred
            pendingBinderDeferred = null
        }

        if (previousHandle != null && previousHandle !== handle) {
            runCatching { previousHandle.unlinkToDeath() }
        }

        val dispId = runCatching { handle.getDisplayId() }.getOrDefault(-1)
        _status.update {
            it.copy(
                paired = true,
                adbConnected = true,
                uid2000Alive = true,
                userServiceBound = true,
                activeDisplayId = dispId,
                serviceVersionCode = versionCode,
                connectionState = StealthConnectionState.ACTIVE,
                lastError = null
            )
        }
        logger("I", "Stealth Binder registered (pid=$pid, version=$versionCode, rebindPort=$rebindPort)")
        deferredToComplete?.complete(handle)
    }

    fun handleBinderDeath(deadHandle: StealthBinderHandle) {
        val wasActive: Boolean
        synchronized(stateLock) {
            wasActive = activeBinder === deadHandle
            if (wasActive) {
                sessionGeneration++
                activeBinder = null
                boundVersionCode = 0
                adbConnectedFlag = false
                clearPersistedRebindLocked()
            }
        }
        if (!wasActive) return

        runCatching { deadHandle.unlinkToDeath() }
        logger("W", "uid=2000 ShellServiceMain Binder died; reactivation required")
        _status.update { prev ->
            prev.copy(
                adbConnected = false,
                uid2000Alive = false,
                userServiceBound = false,
                activeDisplayId = -1,
                serviceVersionCode = 0,
                connectionState = if (pairedFlag) {
                    StealthConnectionState.PAIRED_NEEDS_REACTIVATION
                } else {
                    StealthConnectionState.UNPAIRED
                }
            )
        }
    }

    fun updateDiscoveredPairingPort(port: Int?) {
        _status.update { it.copy(discoveredPairingPort = port) }
    }

    suspend fun pairAndActivate(
        pairingHost: String = LOOPBACK_IPV4,
        pairingPort: Int,
        pairingCode: String,
        connectPortOverride: Int? = null
    ): Result<StealthDaemonStatus> = operationMutex.withLock {
        ensureInitialized(triggerAutoRebind = false)
        val trimmedCode = pairingCode.trim()
        if (trimmedCode.isEmpty()) {
            val err = IllegalArgumentException("Enter the 6-digit pairing code")
            setErrorState(err.message!!)
            return@withLock Result.failure(err)
        }
        if (pairingPort !in 1..65535) {
            val err = IllegalArgumentException("Enter a valid pairing port (1-65535)")
            setErrorState(err.message!!)
            return@withLock Result.failure(err)
        }

        cancelAndJoinBackgroundRebind()
        synchronized(stateLock) {
            sessionGeneration++
        }

        _status.update {
            it.copy(
                connectionState = StealthConnectionState.CONNECTING,
                lastError = null
            )
        }

        val targetHost = pairingHost.trim().ifEmpty { LOOPBACK_IPV4 }
        try {
            val pairResult = transport.pair(
                host = targetHost,
                port = pairingPort,
                pairingCode = trimmedCode,
                timeoutMs = PAIRING_TIMEOUT_MS
            )
            logger("I", "ADB pairing succeeded (guid=${pairResult.deviceGuid})")
            synchronized(stateLock) {
                pairedFlag = true
                storage.putString(KEY_PAIRED, "true")
            }
        } catch (t: Throwable) {
            val friendly = friendlyPairingError(t)
            logger("W", "ADB pairing failed: $friendly (${t.message})")
            setErrorState(friendly)
            return@withLock Result.failure(t)
        }

        reactivateLocked(manualConnectPort = connectPortOverride)
    }

    suspend fun reactivateOverWifi(
        manualConnectPort: Int? = null
    ): Result<StealthDaemonStatus> = operationMutex.withLock {
        ensureInitialized(triggerAutoRebind = false)
        reactivateLocked(manualConnectPort)
    }

    suspend fun ensureConnectedHandle(timeoutMs: Long = REBIND_TIMEOUT_MS): StealthBinderHandle? {
        ensureInitialized(triggerAutoRebind = false)
        val existing = getLiveValidHandle()
        if (existing != null) return existing

        if (!canAttemptFastRebind()) {
            return null
        }

        return performFastRebind(timeoutMs)
    }

    suspend fun ensureConnectedService(timeoutMs: Long = REBIND_TIMEOUT_MS): IVirtualDisplayService? {
        return ensureConnectedHandle(timeoutMs)?.asService()
    }

    fun releaseDisplayAndUnbind() {
        val handleToRelease: StealthBinderHandle?
        val rebindPortToStop: Int
        val rebindTokenToStop: String?
        synchronized(stateLock) {
            sessionGeneration++
            handleToRelease = activeBinder
            activeBinder = null
            boundVersionCode = 0
            adbConnectedFlag = false
            rebindPortToStop = activeRebindPort
            rebindTokenToStop = activeRebindToken
            clearPersistedRebindLocked()
        }
        cancelBackgroundRebindSync()

        if (handleToRelease != null) {
            runCatching { handleToRelease.unlinkToDeath() }
            runCatching { handleToRelease.releaseDisplay() }
            runCatching { handleToRelease.destroy() }
        }
        if (rebindPortToStop > 0 && !rebindTokenToStop.isNullOrBlank()) {
            scope.launch {
                runCatching { controlClient.sendShutdown(rebindPortToStop, rebindTokenToStop) }
            }
        }
        _status.update { prev ->
            prev.copy(
                adbConnected = false,
                uid2000Alive = false,
                userServiceBound = false,
                activeDisplayId = -1,
                serviceVersionCode = 0,
                connectionState = if (pairedFlag) {
                    StealthConnectionState.PAIRED_NEEDS_REACTIVATION
                } else {
                    StealthConnectionState.UNPAIRED
                },
                lastError = null
            )
        }
    }

    fun resetPairing() {
        cancelBackgroundRebindSync()
        releaseDisplayAndUnbind()
        synchronized(stateLock) {
            sessionGeneration++
            pairedFlag = false
            pendingAuthToken = null
            pendingRebindToken = null
            activeAuthToken = null
            activeRebindToken = null
            activeRebindPort = -1
            lastConnectPort = null
            keyManager.clearIdentity()
            storage.putString(KEY_PAIRED, null)
            storage.putString(KEY_ACTIVE_AUTH_TOKEN, null)
            storage.putString(KEY_REBIND_TOKEN, null)
            storage.putString(KEY_REBIND_PORT, null)
            storage.putString(KEY_LAST_CONNECT_PORT, null)
        }
        _status.value = StealthDaemonStatus(
            paired = false,
            connectionState = StealthConnectionState.UNPAIRED
        )
    }

    private suspend fun reactivateLocked(manualConnectPort: Int?): Result<StealthDaemonStatus> {
        cancelAndJoinBackgroundRebind()

        val existing = getLiveValidHandle()
        if (existing != null) {
            return Result.success(refreshStatus())
        }

        if (manualConnectPort == null && canAttemptFastRebind()) {
            val rebound = performFastRebind(REBIND_TIMEOUT_MS)
            if (rebound != null) {
                return Result.success(refreshStatus())
            }
        }

        synchronized(stateLock) {
            sessionGeneration++
        }

        _status.update {
            it.copy(
                connectionState = StealthConnectionState.CONNECTING,
                lastError = null
            )
        }

        val endpoints: List<Pair<String, Int>>
        if (manualConnectPort != null) {
            if (manualConnectPort !in 1..65535) {
                val err = IllegalArgumentException("Invalid connect port: $manualConnectPort")
                setErrorState(err.message!!)
                return Result.failure(err)
            }
            endpoints = listOf(LOOPBACK_IPV4 to manualConnectPort)
        } else {
            val candidates = runCatching {
                discovery.discoverConnectCandidates(CONNECT_DISCOVERY_TIMEOUT_MS)
            }.getOrElse { emptyList() }
            if (candidates.isEmpty()) {
                val msg = "No Wireless Debugging service found — enable Developer Options -> Wireless Debugging, then tap Reactivate again"
                _status.update {
                    it.copy(
                        uid2000Alive = false,
                        userServiceBound = false,
                        connectionState = if (pairedFlag) {
                            StealthConnectionState.PAIRED_NEEDS_REACTIVATION
                        } else {
                            StealthConnectionState.UNPAIRED
                        },
                        lastError = msg
                    )
                }
                return Result.failure(IOException(msg))
            }
            _status.update { it.copy(discoveredConnectPort = candidates.first().port) }
            endpoints = candidates
                .flatMap { svc -> svc.allAddresses.map { host -> host to svc.port } }
                .distinct()
        }

        val oldPort: Int
        val oldRebindToken: String?
        val oldHandle: StealthBinderHandle?
        synchronized(stateLock) {
            oldPort = activeRebindPort
            oldRebindToken = activeRebindToken
            oldHandle = activeBinder
            activeBinder = null
            boundVersionCode = 0
            clearPersistedRebindLocked()
            pendingBinderDeferred?.complete(null)
            pendingBinderDeferred = null
        }
        if (oldHandle != null) {
            runCatching { oldHandle.unlinkToDeath() }
            runCatching { oldHandle.releaseDisplay() }
            runCatching { oldHandle.destroy() }
        }
        if (oldPort > 0 && !oldRebindToken.isNullOrBlank()) {
            runCatching { controlClient.sendShutdown(oldPort, oldRebindToken) }
        }

        val expectedVersion = expectedVersionCodeProvider()
        val authToken = generateHexSecret(32)
        val rebindToken = generateHexSecret(32)
        val bootNonce = generateHexSecret(8)
        val launchCmd = buildShellLaunchCommand(
            packageName = packageNameProvider(),
            authToken = authToken,
            rebindToken = rebindToken,
            versionCode = expectedVersion,
            bootNonce = bootNonce
        )

        var lastError: Throwable? = null
        for ((host, port) in endpoints) {
            val deferred = CompletableDeferred<StealthBinderHandle?>()
            synchronized(stateLock) {
                pendingAuthToken = authToken
                pendingRebindToken = rebindToken
                pendingBinderDeferred?.complete(null)
                pendingBinderDeferred = deferred
            }

            try {
                val execResult = transport.exec(host, port, launchCmd, ADB_EXEC_TIMEOUT_MS)
                if (execResult.exitCode != 0 ||
                    execResult.stderr.contains("ERR_NO_PKG_PATH") ||
                    execResult.stderr.contains("ERR_BOOT_WRITE")
                ) {
                    throw IOException(
                        "ADB shell launch failed (exit=${execResult.exitCode}): " +
                            execResult.stderr.ifBlank { execResult.stdout }.take(180)
                    )
                }

                synchronized(stateLock) {
                    adbConnectedFlag = true
                    lastConnectPort = port
                    storage.putString(KEY_LAST_CONNECT_PORT, port.toString())
                }
                _status.update { it.copy(adbConnected = true, discoveredConnectPort = port) }

                val registered = withTimeoutOrNull(BINDER_WAIT_TIMEOUT_MS) {
                    deferred.await()
                }
                if (registered != null && registered.pingBinder() && boundVersionCode == expectedVersion) {
                    return Result.success(refreshStatus())
                }

                val mismatchMsg = _status.value.lastError
                val errMsg = mismatchMsg ?: "Timed out waiting for uid=2000 shell service registration"
                clearPendingRegistrationLocked()
                setErrorState(errMsg)
                return Result.failure(IllegalStateException(errMsg))
            } catch (authErr: AdbAuthRejectedException) {
                clearPendingRegistrationLocked()
                synchronized(stateLock) {
                    pairedFlag = false
                    adbConnectedFlag = false
                    clearPersistedRebindLocked()
                    storage.putString(KEY_PAIRED, "false")
                }
                val msg = authErr.message ?: "Device rejected saved ADB key — please re-pair in Settings"
                _status.update {
                    it.copy(
                        paired = false,
                        adbConnected = false,
                        uid2000Alive = false,
                        userServiceBound = false,
                        activeDisplayId = -1,
                        serviceVersionCode = 0,
                        connectionState = StealthConnectionState.ERROR,
                        lastError = msg
                    )
                }
                return Result.failure(authErr)
            } catch (t: Throwable) {
                clearPendingRegistrationLocked()
                lastError = t
                logger("W", "ADB connect/launch failed on $host:$port: ${t.message}")
            }
        }

        val finalMsg = friendlyConnectError(lastError)
        setErrorState(finalMsg)
        return Result.failure(lastError ?: IOException(finalMsg))
    }

    private fun triggerBackgroundRebind() {
        synchronized(stateLock) {
            rebindJob?.cancel()
            rebindJob = scope.launch {
                performFastRebind(REBIND_TIMEOUT_MS)
            }
        }
    }

    private fun cancelBackgroundRebindSync() {
        val job = synchronized(stateLock) {
            rebindJob.also { rebindJob = null }
        }
        job?.cancel()
    }

    private suspend fun cancelAndJoinBackgroundRebind() {
        val job = synchronized(stateLock) {
            rebindJob.also { rebindJob = null }
        }
        job?.cancelAndJoin()
    }

    private suspend fun performFastRebind(timeoutMs: Long): StealthBinderHandle? = rebindMutex.withLock {
        val existing = getLiveValidHandle()
        if (existing != null) return@withLock existing

        val expectedGeneration: Long
        val port: Int
        val token: String
        val deferred = CompletableDeferred<StealthBinderHandle?>()
        synchronized(stateLock) {
            if (!canAttemptFastRebindLocked()) return@withLock null
            expectedGeneration = sessionGeneration
            port = activeRebindPort
            token = activeRebindToken!!
            pendingBinderDeferred = deferred
        }

        val rebindSent = try {
            controlClient.sendRebind(port, token)
        } catch (ce: CancellationException) {
            synchronized(stateLock) {
                if (pendingBinderDeferred === deferred) {
                    pendingBinderDeferred = null
                }
            }
            throw ce
        } catch (_: Throwable) {
            false
        }

        if (!rebindSent) {
            val shouldRefresh = synchronized(stateLock) {
                if (pendingBinderDeferred === deferred) {
                    pendingBinderDeferred = null
                }
                val isSameAttempt = activeBinder == null &&
                    sessionGeneration == expectedGeneration &&
                    activeRebindToken == token &&
                    activeRebindPort == port
                if (isSameAttempt) {
                    clearPersistedRebindLocked()
                }
                sessionGeneration == expectedGeneration
            }
            if (shouldRefresh) {
                refreshStatus()
            }
            return@withLock null
        }

        val handle = try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } catch (ce: CancellationException) {
            synchronized(stateLock) {
                if (pendingBinderDeferred === deferred) {
                    pendingBinderDeferred = null
                }
            }
            throw ce
        }
        if (handle != null && handle.pingBinder() && boundVersionCode == expectedVersionCodeProvider()) {
            return@withLock handle
        }

        val shouldRefresh = synchronized(stateLock) {
            if (pendingBinderDeferred === deferred) {
                pendingBinderDeferred = null
            }
            val isSameAttempt = activeBinder == null &&
                sessionGeneration == expectedGeneration &&
                activeRebindToken == token &&
                activeRebindPort == port
            if (isSameAttempt) {
                clearPersistedRebindLocked()
            }
            sessionGeneration == expectedGeneration
        }
        if (shouldRefresh) {
            refreshStatus()
        }
        return@withLock null
    }

    private fun getLiveValidHandle(): StealthBinderHandle? {
        val expectedVer = expectedVersionCodeProvider()
        val handle: StealthBinderHandle?
        val ver: Int
        synchronized(stateLock) {
            handle = activeBinder
            ver = boundVersionCode
        }
        if (handle == null) return null
        if (ver != expectedVer) return null
        return if (runCatching { handle.pingBinder() }.getOrDefault(false)) {
            handle
        } else {
            clearDeadHandle(handle)
            null
        }
    }

    private fun clearDeadHandle(deadHandle: StealthBinderHandle) {
        synchronized(stateLock) {
            if (activeBinder === deadHandle) {
                activeBinder = null
                boundVersionCode = 0
                adbConnectedFlag = false
                clearPersistedRebindLocked()
            }
        }
        runCatching { deadHandle.unlinkToDeath() }
    }

    private fun clearPendingRegistrationLocked() {
        synchronized(stateLock) {
            pendingAuthToken = null
            pendingRebindToken = null
            pendingBinderDeferred?.cancel()
            pendingBinderDeferred = null
        }
    }

    private fun clearPersistedRebindLocked() {
        activeRebindPort = -1
        activeRebindToken = null
        activeAuthToken = null
        storage.putString(KEY_ACTIVE_AUTH_TOKEN, null)
        storage.putString(KEY_REBIND_TOKEN, null)
        storage.putString(KEY_REBIND_PORT, null)
    }

    private fun setErrorState(message: String) {
        _status.update {
            it.copy(
                uid2000Alive = false,
                userServiceBound = false,
                activeDisplayId = -1,
                serviceVersionCode = 0,
                connectionState = StealthConnectionState.ERROR,
                lastError = message
            )
        }
    }

    private fun generateHexSecret(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        secureRandom.nextBytes(bytes)
        val sb = StringBuilder(byteCount * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4])
            sb.append(HEX_CHARS[v and 0x0F])
        }
        return sb.toString()
    }

    private fun friendlyPairingError(error: Throwable): String {
        if (error is PairingAuthException || error.cause is AEADBadTagException) {
            return "Pairing code rejected — check the 6-digit code shown in Wireless Debugging"
        }
        if (error is ConnectException || error is SocketTimeoutException) {
            return "Pairing dialog closed or port expired — reopen 'Pair device with pairing code'"
        }
        if (error is PairingProtocolException) {
            return error.message ?: "ADB pairing protocol error"
        }
        return error.message?.takeIf { it.isNotBlank() } ?: "Wireless ADB pairing failed"
    }

    private fun friendlyConnectError(error: Throwable?): String {
        if (error == null) return "Could not connect to Wireless Debugging"
        if (error is AdbAuthRejectedException) {
            return error.message ?: "Device rejected saved ADB key — please re-pair in Settings"
        }
        if (error is ConnectException || error is SocketTimeoutException) {
            return "Wireless Debugging connection failed — verify Wireless Debugging is enabled on Wi-Fi"
        }
        return error.message?.takeIf { it.isNotBlank() } ?: "Wireless Debugging connection failed"
    }

    companion object {
        const val PAIRING_TIMEOUT_MS = 10_000L
        const val CONNECT_DISCOVERY_TIMEOUT_MS = 3_500L
        const val ADB_EXEC_TIMEOUT_MS = 10_000L
        const val BINDER_WAIT_TIMEOUT_MS = 8_000L
        const val REBIND_TIMEOUT_MS = 2_000L

        private const val LOOPBACK_IPV4 = "127.0.0.1"
        private const val KEY_PAIRED = "stealth_paired"
        private const val KEY_ACTIVE_AUTH_TOKEN = "stealth_active_auth_token"
        private const val KEY_REBIND_TOKEN = "stealth_rebind_token"
        private const val KEY_REBIND_PORT = "stealth_rebind_port"
        private const val KEY_LAST_CONNECT_PORT = "stealth_last_connect_port"
        private const val HEX_CHARS = "0123456789abcdef"

        fun constantTimeEquals(a: String, b: String): Boolean {
            if (a.isEmpty() || b.isEmpty()) return false
            return MessageDigest.isEqual(
                a.toByteArray(StandardCharsets.UTF_8),
                b.toByteArray(StandardCharsets.UTF_8)
            )
        }

        fun buildShellLaunchCommand(
            packageName: String,
            authToken: String,
            rebindToken: String,
            versionCode: Int,
            bootNonce: String
        ): String {
            require(packageName.matches(Regex("[A-Za-z0-9_.]+"))) { "Invalid package name: $packageName" }
            require(authToken.matches(Regex("[0-9a-fA-F]+"))) { "Invalid authToken format" }
            require(rebindToken.matches(Regex("[0-9a-fA-F]+"))) { "Invalid rebindToken format" }
            require(bootNonce.matches(Regex("[0-9a-fA-F]+"))) { "Invalid bootNonce format" }
            val bootFile = "/data/local/tmp/.tapuseai_boot_$bootNonce"
            return buildString {
                // Anchor to argv[0] so `pkill -f` never kills this `sh -c` launch command itself!
                append("pkill -f \"^tapuseai_shell_service\" >/dev/null 2>&1 || true; ")
                append("PKG_PATH=$(pm path ").append(packageName).append(" | head -n 1 | cut -d: -f2 | tr -d '\\r'); ")
                append("[ -n \"\$PKG_PATH\" ] || { echo \"ERR_NO_PKG_PATH\" >&2; exit 1; }; ")
                append("BOOT_FILE=\"").append(bootFile).append("\"; ")
                append("(umask 077 && printf '%s\\n%s\\n%s\\n%d\\n' '")
                append(authToken).append("' '")
                append(rebindToken).append("' '")
                append(packageName).append("' ")
                append(versionCode)
                append(" > \"\$BOOT_FILE\") || { rm -f \"\$BOOT_FILE\"; echo \"ERR_BOOT_WRITE\" >&2; exit 1; }; ")
                append("CLASSPATH=\"\$PKG_PATH\" nohup app_process /system/bin --nice-name=tapuseai_shell_service ")
                append("com.tapuseai.stealth.ShellServiceMain \"\$BOOT_FILE\" </dev/null >/dev/null 2>&1 &")
            }
        }
    }
}

/**
 * Production singleton managing built-in Wireless ADB pairing, `uid=2000` [ShellServiceMain]
 * bootstrap, [StealthBinderProvider] IPC binding, and zero-re-pair post-reboot reactivation.
 */
object ShellServiceBridge {

    private const val TAG = "TapUseAI-Stealth"
    private const val CONTROL_CONNECT_TIMEOUT_MS = 1_500
    private const val CONTROL_READ_TIMEOUT_MS = 2_000

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val initLock = Any()

    private val fallbackStatus = MutableStateFlow(StealthDaemonStatus())
    private val _status = MutableStateFlow(StealthDaemonStatus())
    val status: StateFlow<StealthDaemonStatus> = _status.asStateFlow()

    @Volatile
    private var coordinator: StealthBridgeCoordinator? = null

    @Volatile
    private var statusMirrorJob: Job? = null

    @Volatile
    private var pairingDiscoveryJob: Job? = null

    fun init(context: Context) {
        ensureInitialized(context)
        refreshStatus()
    }

    fun ensureInitialized(context: Context, triggerAutoRebind: Boolean = true) {
        val existing = coordinator
        if (existing != null) {
            existing.ensureInitialized(triggerAutoRebind)
            return
        }
        val created = synchronized(initLock) {
            coordinator?.let { return@synchronized it }
            val appCtx = context.applicationContext
            val storage = EncryptedAdbKeyStorage(appCtx)
            val keyManager = AdbKeyManager(storage)
            val pairingClient = AdbPairingClient(keyManager)
            val tlsClient = AdbTlsClient(keyManager)
            val mdnsDiscovery = AdbMdnsDiscovery(appCtx)

            val coord = StealthBridgeCoordinator(
                storage = storage,
                keyManager = keyManager,
                transport = object : StealthAdbTransport {
                    override suspend fun pair(
                        host: String,
                        port: Int,
                        pairingCode: String,
                        timeoutMs: Long
                    ): PairingResult = pairingClient.pair(host, port, pairingCode, timeoutMs)

                    override suspend fun exec(
                        host: String,
                        port: Int,
                        command: String,
                        timeoutMs: Long
                    ): ShellExecResult = tlsClient.connectAndExec(host, port, command, timeoutMs)
                },
                discovery = object : StealthDiscoverySource {
                    override suspend fun discoverConnectCandidates(timeoutMs: Long): List<DiscoveredAdbService> {
                        return mdnsDiscovery.discoverLocalCandidates(
                            serviceType = AdbMdnsDiscovery.SERVICE_TYPE_CONNECT,
                            timeoutMs = timeoutMs
                        )
                    }
                },
                controlClient = LoopbackDaemonControlClient,
                packageNameProvider = { appCtx.packageName },
                expectedVersionCodeProvider = { BuildConfig.VERSION_CODE },
                scope = scope,
                logger = { level, msg ->
                    when (level) {
                        "E" -> Log.e(TAG, msg)
                        "W" -> Log.w(TAG, msg)
                        else -> Log.i(TAG, msg)
                    }
                }
            )
            coordinator = coord
            statusMirrorJob?.cancel()
            statusMirrorJob = scope.launch {
                coord.status.collect { next ->
                    _status.value = next
                }
            }
            coord
        }
        created.ensureInitialized(triggerAutoRebind)
        _status.value = created.status.value
    }

    fun refreshStatus(): StealthDaemonStatus {
        val coord = coordinator ?: return fallbackStatus.value.also { _status.value = it }
        return coord.refreshStatus().also { _status.value = it }
    }

    fun canAttemptFastRebind(): Boolean {
        return coordinator?.canAttemptFastRebind() == true
    }

    suspend fun pairAndActivate(
        context: Context,
        pairingHost: String = "127.0.0.1",
        pairingPort: Int,
        pairingCode: String,
        connectPortOverride: Int? = null
    ): Result<StealthDaemonStatus> {
        ensureInitialized(context, triggerAutoRebind = false)
        val coord = coordinator!!
        return coord.pairAndActivate(
            pairingHost = pairingHost,
            pairingPort = pairingPort,
            pairingCode = pairingCode,
            connectPortOverride = connectPortOverride
        )
    }

    suspend fun reactivateOverWifi(
        context: Context,
        manualConnectPort: Int? = null
    ): Result<StealthDaemonStatus> {
        ensureInitialized(context, triggerAutoRebind = false)
        val coord = coordinator!!
        return coord.reactivateOverWifi(manualConnectPort = manualConnectPort)
    }

    suspend fun ensureConnectedService(context: Context? = null): IVirtualDisplayService? {
        if (context != null) {
            ensureInitialized(context, triggerAutoRebind = false)
        }
        val coord = coordinator ?: return null
        return coord.ensureConnectedService()
    }

    fun startPairingDiscovery(context: Context) {
        ensureInitialized(context)
        val appCtx = context.applicationContext
        val coord = coordinator ?: return
        pairingDiscoveryJob?.cancel()
        pairingDiscoveryJob = scope.launch {
            val mdns = AdbMdnsDiscovery(appCtx)
            mdns.observeServices(AdbMdnsDiscovery.SERVICE_TYPE_PAIRING).collect { services ->
                val localPort = AdbMdnsDiscovery.prioritizeLocalCandidates(services).firstOrNull()?.port
                coord.updateDiscoveredPairingPort(localPort)
            }
        }
    }

    fun stopPairingDiscovery() {
        pairingDiscoveryJob?.cancel()
        pairingDiscoveryJob = null
        coordinator?.updateDiscoveredPairingPort(null)
    }

    fun releaseDisplayAndUnbind() {
        coordinator?.releaseDisplayAndUnbind()
    }

    fun resetPairing(context: Context) {
        ensureInitialized(context)
        stopPairingDiscovery()
        coordinator?.resetPairing()
    }

    internal fun verifyAuthToken(authToken: String?): Boolean {
        return coordinator?.verifyAuthToken(authToken) == true
    }

    internal fun onBinderRegistered(
        context: Context?,
        binder: IBinder,
        versionCode: Int,
        pid: Int,
        rebindPort: Int,
        authToken: String
    ) {
        if (context != null) {
            ensureInitialized(context, triggerAutoRebind = false)
        }
        val coord = coordinator ?: return
        coord.onBinderRegistered(
            handle = AndroidBinderHandle(binder),
            versionCode = versionCode,
            pid = pid,
            rebindPort = rebindPort,
            authToken = authToken
        )
    }

    private class AndroidBinderHandle(private val binder: IBinder) : StealthBinderHandle {
        private val svc: IVirtualDisplayService? by lazy {
            IVirtualDisplayService.Stub.asInterface(binder)
        }

        @Volatile
        private var deathRecipient: IBinder.DeathRecipient? = null

        override fun pingBinder(): Boolean = binder.pingBinder()

        override fun linkToDeath(onDeath: () -> Unit): Boolean {
            val recipient = IBinder.DeathRecipient { onDeath() }
            return try {
                binder.linkToDeath(recipient, 0)
                deathRecipient = recipient
                true
            } catch (_: Throwable) {
                false
            }
        }

        override fun unlinkToDeath() {
            val recipient = deathRecipient ?: return
            deathRecipient = null
            runCatching { binder.unlinkToDeath(recipient, 0) }
        }

        override fun asService(): IVirtualDisplayService? = svc

        override fun getDisplayId(): Int = svc?.displayId ?: -1

        override fun releaseDisplay() {
            runCatching { svc?.releaseDisplay() }
        }

        override fun destroy() {
            runCatching { svc?.destroy() }
        }
    }

    private object LoopbackDaemonControlClient : StealthDaemonControlClient {
        override suspend fun sendPing(port: Int, rebindToken: String): Boolean =
            sendCommand(port, "PING $rebindToken")

        override suspend fun sendRebind(port: Int, rebindToken: String): Boolean =
            sendCommand(port, "REBIND $rebindToken")

        override suspend fun sendShutdown(port: Int, rebindToken: String): Boolean =
            sendCommand(port, "SHUTDOWN $rebindToken")

        private suspend fun sendCommand(port: Int, line: String): Boolean = withContext(Dispatchers.IO) {
            if (port !in 1..65535) return@withContext false
            val socket = Socket()
            val cancelHandle = coroutineContext[Job]?.invokeOnCompletion {
                runCatching { socket.close() }
            }
            try {
                val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
                socket.connect(InetSocketAddress(loopback, port), CONTROL_CONNECT_TIMEOUT_MS)
                socket.soTimeout = CONTROL_READ_TIMEOUT_MS
                val writer = OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8)
                writer.write("$line\n")
                writer.flush()
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
                val reply = reader.readLine()?.trim().orEmpty()
                reply.startsWith("OK")
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                coroutineContext.ensureActive()
                false
            } finally {
                cancelHandle?.dispose()
                runCatching { socket.close() }
            }
        }
    }
}
