package com.tapuseai.stealth

import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.util.Log
import com.tapuseai.BuildConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku

data class ShizukuStatus(
    val binderAlive: Boolean = false,
    val permissionGranted: Boolean = false,
    val userServiceBound: Boolean = false,
    val activeDisplayId: Int = -1
) {
    val isReady: Boolean get() = binderAlive && permissionGranted
}

/**
 * Manages Shizuku permissions and binds to VirtualDisplayUserService
 * for zero-hijack background virtual display execution.
 */
object ShizukuBridge {

    private const val TAG = "TapUseAI"
    private const val REQUEST_CODE = 7701

    private val _status = MutableStateFlow(ShizukuStatus())
    val status: StateFlow<ShizukuStatus> = _status.asStateFlow()

    @Volatile
    private var service: IVirtualDisplayService? = null

    @Volatile
    private var pendingConnect: CompletableDeferred<IVirtualDisplayService?>? = null

    private val userServiceArgs = Shizuku.UserServiceArgs(
        ComponentName(BuildConfig.APPLICATION_ID, VirtualDisplayUserService::class.java.name)
    )
        .daemon(false)
        .processNameSuffix("stealth_display")
        .debuggable(BuildConfig.DEBUG)
        .version(BuildConfig.VERSION_CODE)

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = if (binder != null && binder.pingBinder()) {
                IVirtualDisplayService.Stub.asInterface(binder)
            } else null
            service = svc
            Log.i(TAG, "Shizuku VirtualDisplayUserService connected: ${svc?.getDiagnostics()}")
            refreshStatus()
            pendingConnect?.complete(svc)
            pendingConnect = null
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "Shizuku VirtualDisplayUserService disconnected")
            service = null
            refreshStatus()
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener { refreshStatus() }
    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        service = null
        refreshStatus()
    }
    private val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQUEST_CODE) {
            Log.i(TAG, "Shizuku permission result: granted=${grantResult == PackageManager.PERMISSION_GRANTED}")
            refreshStatus()
        }
    }

    @Volatile
    private var initialized = false

    fun init() {
        if (initialized) {
            refreshStatus()
            return
        }
        initialized = true
        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionListener)
        } catch (t: Throwable) {
            Log.w(TAG, "Shizuku init warning: ${t.message}")
        }
        refreshStatus()
    }

    fun refreshStatus(): ShizukuStatus {
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val granted = alive && runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        val dispId = runCatching { service?.displayId ?: -1 }.getOrDefault(-1)
        val next = ShizukuStatus(
            binderAlive = alive,
            permissionGranted = granted,
            userServiceBound = service != null,
            activeDisplayId = dispId
        )
        _status.value = next
        return next
    }

    fun requestPermission() {
        val st = refreshStatus()
        if (!st.binderAlive) return
        if (!st.permissionGranted) {
            runCatching { Shizuku.requestPermission(REQUEST_CODE) }
        }
    }

    suspend fun ensureConnectedService(): IVirtualDisplayService? {
        val existing = service
        if (existing != null && existing.asBinder().pingBinder()) {
            return existing
        }

        val st = refreshStatus()
        if (!st.isReady) return null

        val deferred = CompletableDeferred<IVirtualDisplayService?>()
        pendingConnect = deferred
        try {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
        } catch (t: Throwable) {
            Log.e(TAG, "bindUserService failed: ${t.message}")
            pendingConnect = null
            return null
        }

        return withTimeoutOrNull(8000L) { deferred.await() }
    }

    fun releaseDisplayAndUnbind() {
        runCatching { service?.releaseDisplay() }
        runCatching { Shizuku.unbindUserService(userServiceArgs, serviceConnection, true) }
        service = null
        refreshStatus()
    }
}
