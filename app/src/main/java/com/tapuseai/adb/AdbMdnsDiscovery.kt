package com.tapuseai.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import androidx.annotation.RequiresApi
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

data class DiscoveredAdbService(
    val serviceName: String,
    val serviceType: String,
    val host: String,
    val port: Int,
    val allAddresses: List<String>,
    val isLocalDevice: Boolean,
    val resolvedAtMs: Long
)

class AdbMdnsDiscovery(context: Context) {

    private val appContext = context.applicationContext
    private val nsdManager: NsdManager? =
        appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager

    fun observeServices(serviceType: String): Flow<List<DiscoveredAdbService>> = callbackFlow {
        val manager = nsdManager
        if (manager == null) {
            trySend(emptyList())
            close()
            return@callbackFlow
        }

        val normalizedType = normalizeServiceType(serviceType)
        val lock = Any()
        val resolvedByKey = LinkedHashMap<String, DiscoveredAdbService>()
        val api34Callbacks = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            LinkedHashMap<String, NsdManager.ServiceInfoCallback>()
        } else {
            null
        }
        val resolveMutex = Mutex()
        val isClosed = AtomicBoolean(false)

        fun emitSnapshot() {
            if (isClosed.get()) return
            val snapshot = synchronized(lock) {
                resolvedByKey.values.sortedWith(
                    compareByDescending<DiscoveredAdbService> { it.isLocalDevice }
                        .thenByDescending { it.resolvedAtMs }
                )
            }
            trySend(snapshot)
        }

        fun serviceKey(info: NsdServiceInfo): String =
            "${info.serviceName}|${normalizeServiceType(info.serviceType ?: normalizedType)}"

        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                isClosed.set(true)
                close()
            }

            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {
                // No-op on stop failure
            }

            override fun onDiscoveryStarted(serviceType: String?) {
                // Discovery active
            }

            override fun onDiscoveryStopped(serviceType: String?) {
                // Discovery stopped
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (isClosed.get()) return
                val key = serviceKey(serviceInfo)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val callbackMap = api34Callbacks ?: return
                    registerServiceInfoCallbackApi34(
                        manager = manager,
                        serviceInfo = serviceInfo,
                        serviceKey = key,
                        normalizedType = normalizedType,
                        executor = nsdCallbackExecutor,
                        isClosed = isClosed,
                        lock = lock,
                        callbackMap = callbackMap,
                        resolvedByKey = resolvedByKey,
                        onUpdated = ::emitSnapshot
                    )
                } else {
                    launch {
                        resolveServiceLegacy(
                            manager = manager,
                            serviceInfo = serviceInfo,
                            serviceKey = key,
                            normalizedType = normalizedType,
                            resolveMutex = resolveMutex,
                            lock = lock,
                            resolvedByKey = resolvedByKey,
                            onUpdated = ::emitSnapshot
                        )
                    }
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val key = serviceKey(serviceInfo)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val existingCb = synchronized(lock) {
                        resolvedByKey.remove(key)
                        api34Callbacks?.remove(key)
                    }
                    if (existingCb != null) {
                        unregisterServiceInfoCallbackApi34(manager, existingCb)
                    }
                } else {
                    synchronized(lock) {
                        resolvedByKey.remove(key)
                    }
                }
                emitSnapshot()
            }
        }

        val started = runCatching {
            manager.discoverServices(normalizedType, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        }.isSuccess
        if (!started) {
            isClosed.set(true)
            close()
            return@callbackFlow
        }

        awaitClose {
            isClosed.set(true)
            runCatching { manager.stopServiceDiscovery(discoveryListener) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val toUnregister = synchronized(lock) {
                    val list = api34Callbacks?.values?.toList().orEmpty()
                    api34Callbacks?.clear()
                    resolvedByKey.clear()
                    list
                }
                for (cb in toUnregister) {
                    unregisterServiceInfoCallbackApi34(manager, cb)
                }
            } else {
                synchronized(lock) {
                    resolvedByKey.clear()
                }
            }
        }
    }

    suspend fun discoverLocalCandidates(
        serviceType: String,
        timeoutMs: Long = DEFAULT_DISCOVERY_TIMEOUT_MS
    ): List<DiscoveredAdbService> {
        require(timeoutMs > 0L) { "Discovery timeout must be positive" }
        val latestLocal = AtomicReference<List<DiscoveredAdbService>>(emptyList())
        withTimeoutOrNull(timeoutMs) {
            val firstFound = CompletableDeferred<Unit>()
            coroutineScope {
                val collectJob = launch {
                    observeServices(serviceType).collect { services ->
                        val local = prioritizeLocalCandidates(services)
                        if (local.isNotEmpty()) {
                            latestLocal.set(local)
                            firstFound.complete(Unit)
                        }
                    }
                }
                firstFound.await()
                delay(LOCAL_CANDIDATE_SETTLE_MS)
                collectJob.cancel()
            }
        }
        return latestLocal.get()
    }

    suspend fun discoverFirstLocal(
        serviceType: String,
        timeoutMs: Long = DEFAULT_DISCOVERY_TIMEOUT_MS
    ): DiscoveredAdbService? {
        require(timeoutMs > 0L) { "Discovery timeout must be positive" }
        return withTimeoutOrNull(timeoutMs) {
            observeServices(serviceType)
                .map { prioritizeLocalCandidates(it).firstOrNull() }
                .filterNotNull()
                .firstOrNull()
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun registerServiceInfoCallbackApi34(
        manager: NsdManager,
        serviceInfo: NsdServiceInfo,
        serviceKey: String,
        normalizedType: String,
        executor: java.util.concurrent.Executor,
        isClosed: AtomicBoolean,
        lock: Any,
        callbackMap: MutableMap<String, NsdManager.ServiceInfoCallback>,
        resolvedByKey: MutableMap<String, DiscoveredAdbService>,
        onUpdated: () -> Unit
    ) {
        val previous = synchronized(lock) { callbackMap.remove(serviceKey) }
        if (previous != null) {
            unregisterServiceInfoCallbackApi34(manager, previous)
        }

        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                if (isClosed.get()) return
                synchronized(lock) {
                    callbackMap.remove(serviceKey)
                }
            }

            override fun onServiceUpdated(updatedInfo: NsdServiceInfo) {
                if (isClosed.get()) return
                val addresses = updatedInfo.hostAddresses
                val discovered = buildDiscoveredService(
                    serviceName = updatedInfo.serviceName ?: serviceInfo.serviceName.orEmpty(),
                    serviceType = normalizeServiceType(updatedInfo.serviceType ?: normalizedType),
                    port = updatedInfo.port,
                    serviceAddresses = addresses,
                    localInterfaceAddresses = collectLocalInterfaceAddresses(),
                    resolvedAtMs = System.currentTimeMillis()
                ) ?: return
                if (isClosed.get()) return
                synchronized(lock) {
                    resolvedByKey[serviceKey] = discovered
                }
                onUpdated()
            }

            override fun onServiceLost() {
                if (isClosed.get()) return
                synchronized(lock) {
                    resolvedByKey.remove(serviceKey)
                    callbackMap.remove(serviceKey)
                }
                onUpdated()
            }

            override fun onServiceInfoCallbackUnregistered() {
                // Async unregister confirmation from ConnectivityThread; safe to ignore after close
            }
        }

        val shouldRegister = synchronized(lock) {
            if (isClosed.get()) {
                false
            } else {
                callbackMap[serviceKey] = callback
                true
            }
        }
        if (!shouldRegister) return

        val registered = runCatching {
            manager.registerServiceInfoCallback(serviceInfo, executor, callback)
        }.isSuccess
        if (!registered) {
            synchronized(lock) {
                callbackMap.remove(serviceKey, callback)
            }
        } else if (isClosed.get()) {
            // awaitClose ran concurrently while registerServiceInfoCallback was in flight;
            // unregister immediately so the NsdManager callback never leaks.
            synchronized(lock) {
                callbackMap.remove(serviceKey, callback)
            }
            unregisterServiceInfoCallbackApi34(manager, callback)
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun unregisterServiceInfoCallbackApi34(
        manager: NsdManager,
        callback: NsdManager.ServiceInfoCallback
    ) {
        runCatching { manager.unregisterServiceInfoCallback(callback) }
    }

    @Suppress("DEPRECATION")
    private suspend fun resolveServiceLegacy(
        manager: NsdManager,
        serviceInfo: NsdServiceInfo,
        serviceKey: String,
        normalizedType: String,
        resolveMutex: Mutex,
        lock: Any,
        resolvedByKey: MutableMap<String, DiscoveredAdbService>,
        onUpdated: () -> Unit
    ) {
        val resolvedInfo = resolveMutex.withLock {
            withTimeoutOrNull(LEGACY_RESOLVE_TIMEOUT_MS) {
                suspendCancellableCoroutine<NsdServiceInfo?> { cont ->
                    val listener = object : NsdManager.ResolveListener {
                        override fun onResolveFailed(failedInfo: NsdServiceInfo?, errorCode: Int) {
                            if (cont.isActive) cont.resume(null)
                        }

                        override fun onServiceResolved(resolved: NsdServiceInfo?) {
                            if (cont.isActive) cont.resume(resolved)
                        }
                    }
                    try {
                        manager.resolveService(serviceInfo, listener)
                    } catch (_: Exception) {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            }
        } ?: return

        val hostAddr = resolvedInfo.host ?: return
        val discovered = buildDiscoveredService(
            serviceName = resolvedInfo.serviceName ?: serviceInfo.serviceName.orEmpty(),
            serviceType = normalizeServiceType(resolvedInfo.serviceType ?: normalizedType),
            port = resolvedInfo.port,
            serviceAddresses = listOf(hostAddr),
            localInterfaceAddresses = collectLocalInterfaceAddresses(),
            resolvedAtMs = System.currentTimeMillis()
        ) ?: return

        synchronized(lock) {
            resolvedByKey[serviceKey] = discovered
        }
        onUpdated()
    }

    companion object {
        const val SERVICE_TYPE_PAIRING = "_adb-tls-pairing._tcp."
        const val SERVICE_TYPE_CONNECT = "_adb-tls-connect._tcp."
        const val DEFAULT_DISCOVERY_TIMEOUT_MS = 3_500L
        private const val LOCAL_CANDIDATE_SETTLE_MS = 350L
        private const val LEGACY_RESOLVE_TIMEOUT_MS = 2_500L
        private const val LOOPBACK_IPV4 = "127.0.0.1"

        // Shared never-shutdown daemon executor for Android 14+ NsdManager.ServiceInfoCallback.
        // Android's ConnectivityThread delivers onServiceInfoCallbackUnregistered() asynchronously
        // after unregisterServiceInfoCallback(); shutting down a per-flow executor causes
        // RejectedExecutionException on ConnectivityThread and crashes the app process.
        private val nsdCallbackExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "tapuseai-nsd-callback").apply { isDaemon = true }
        }

        fun normalizeServiceType(serviceType: String): String {
            val trimmed = serviceType.trim()
            return if (trimmed.endsWith(".")) trimmed else "$trimmed."
        }

        fun collectLocalInterfaceAddresses(): Set<InetAddress> {
            val result = LinkedHashSet<InetAddress>()
            val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull()
                ?: return result
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                val isUp = runCatching { iface.isUp }.getOrDefault(true)
                if (!isUp) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    result.add(addrs.nextElement())
                }
            }
            return result
        }

        fun isLocalServiceAddresses(
            serviceAddresses: List<InetAddress>,
            localInterfaceAddresses: Set<InetAddress>
        ): Boolean {
            if (serviceAddresses.isEmpty()) return false
            return serviceAddresses.any { candidate ->
                candidate.isLoopbackAddress || localInterfaceAddresses.any { local ->
                    addressesEqual(candidate, local)
                }
            }
        }

        fun buildDiscoveredService(
            serviceName: String,
            serviceType: String,
            port: Int,
            serviceAddresses: List<InetAddress>,
            localInterfaceAddresses: Set<InetAddress>,
            resolvedAtMs: Long = System.currentTimeMillis()
        ): DiscoveredAdbService? {
            if (port !in 1..65535 || serviceAddresses.isEmpty()) return null

            val isLocal = isLocalServiceAddresses(serviceAddresses, localInterfaceAddresses)
            val orderedAddresses = orderAddressesForConnection(
                serviceAddresses = serviceAddresses,
                isLocalDevice = isLocal
            )
            if (orderedAddresses.isEmpty()) return null

            return DiscoveredAdbService(
                serviceName = serviceName,
                serviceType = normalizeServiceType(serviceType),
                host = orderedAddresses.first(),
                port = port,
                allAddresses = orderedAddresses,
                isLocalDevice = isLocal,
                resolvedAtMs = resolvedAtMs
            )
        }

        fun orderAddressesForConnection(
            serviceAddresses: List<InetAddress>,
            isLocalDevice: Boolean
        ): List<String> {
            val ordered = LinkedHashSet<String>()
            if (isLocalDevice) {
                ordered.add(LOOPBACK_IPV4)
            }
            val ipv4 = serviceAddresses.filterIsInstance<Inet4Address>()
            val ipv6NonLinkLocal = serviceAddresses.filterIsInstance<Inet6Address>().filter { !it.isLinkLocalAddress }
            val ipv6LinkLocal = serviceAddresses.filterIsInstance<Inet6Address>().filter { it.isLinkLocalAddress }

            for (addr in ipv4 + ipv6NonLinkLocal + ipv6LinkLocal) {
                val hostString = addr.hostAddress ?: continue
                if (isLocalDevice && addr.isLoopbackAddress) {
                    ordered.add(LOOPBACK_IPV4)
                } else {
                    ordered.add(hostString)
                }
            }
            return ordered.toList()
        }

        fun prioritizeLocalCandidates(services: List<DiscoveredAdbService>): List<DiscoveredAdbService> {
            val deduplicated = LinkedHashMap<Pair<String, Int>, DiscoveredAdbService>()
            for (service in services) {
                if (!service.isLocalDevice || service.port !in 1..65535) continue
                val key = service.host to service.port
                val existing = deduplicated[key]
                if (existing == null || service.resolvedAtMs >= existing.resolvedAtMs) {
                    deduplicated[key] = service
                }
            }
            return deduplicated.values.sortedByDescending { it.resolvedAtMs }
        }

        private fun addressesEqual(a: InetAddress, b: InetAddress): Boolean {
            if (a.address.contentEquals(b.address)) return true
            val aHost = a.hostAddress?.substringBefore('%')
            val bHost = b.hostAddress?.substringBefore('%')
            return aHost != null && aHost == bHost
        }
    }
}
