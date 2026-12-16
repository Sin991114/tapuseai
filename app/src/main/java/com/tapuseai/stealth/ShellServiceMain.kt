package com.tapuseai.stealth

import android.content.AttributionSource
import android.content.Context
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.Log
import androidx.annotation.Keep
import androidx.annotation.RequiresApi
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.lang.reflect.InvocationTargetException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlin.system.exitProcess

/**
 * Entry point launched via `app_process` under `uid=2000` (shell).
 * Hosts [VirtualDisplayUserService], exposes a token-authenticated loopback control socket
 * for PING/REBIND/SHUTDOWN, and pushes the live Binder directly into [StealthBinderProvider]
 * using IActivityManager.getContentProviderExternal + IContentProvider.call.
 */
@Keep
object ShellServiceMain {

    private const val TAG = "TapUseAI-ShellMain"
    private const val SHELL_PACKAGE = "com.android.shell"
    private const val PROVIDER_AUTHORITY_SUFFIX = ".stealth.binder"
    private const val METHOD_REGISTER_BINDER = "registerBinder"
    private const val EXTERNAL_PROVIDER_TAG = "*tapuseai*"
    private const val SOCKET_TIMEOUT_MS = 2_000
    private const val INITIAL_PUSH_MAX_ATTEMPTS = 3
    private const val INITIAL_PUSH_RETRY_DELAY_MS = 250L

    private data class BootConfig(
        val authToken: String,
        val rebindToken: String,
        val targetPackage: String,
        val expectedVersionCode: Int
    )

    @Volatile
    private var controlServerSocket: ServerSocket? = null

    private val pushLock = Any()
    private val rebindExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "tapuseai-rebind-push").apply { isDaemon = true }
    }
    private val controlExecutor = createControlExecutor(
        maxWorkers = 4,
        queueCapacity = 16,
        keepAliveSeconds = 30L
    )

    @JvmStatic
    @Keep
    fun main(args: Array<String>) {
        val bootPath = args.firstOrNull()?.trim().orEmpty()
        if (bootPath.isEmpty()) {
            Log.e(TAG, "Missing boot config path argument")
            exitProcess(2)
        }

        val config = try {
            readAndDeleteBootConfig(bootPath)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to read boot config: ${t.message}")
            exitProcess(3)
        }

        if (Looper.getMainLooper() == null) {
            @Suppress("DEPRECATION")
            runCatching { Looper.prepareMainLooper() }
        }

        val shellContext = try {
            resolveShellContext()
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to resolve shell context: ${t.message}")
            exitProcess(4)
        }

        val service = VirtualDisplayUserService(shellContext)

        val serverSocket = try {
            ServerSocket(0, 4, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to bind loopback control socket: ${t.message}")
            runCatching { service.shutdownForExit() }
            exitProcess(5)
        }
        controlServerSocket = serverSocket
        val rebindPort = serverSocket.localPort
        val authority = "${config.targetPackage}$PROVIDER_AUTHORITY_SUFFIX"

        startControlThread(
            serverSocket = serverSocket,
            service = service,
            config = config,
            authority = authority,
            rebindPort = rebindPort
        )

        val pushed = pushBinderWithRetries(
            authority = authority,
            service = service,
            authToken = config.authToken,
            versionCode = config.expectedVersionCode,
            rebindPort = rebindPort
        )
        if (!pushed) {
            Log.e(TAG, "Initial Binder registration to $authority failed; exiting")
            runCatching { serverSocket.close() }
            runCatching { service.shutdownForExit() }
            exitProcess(6)
        }

        Log.i(
            TAG,
            "ShellServiceMain ready (uid=${Process.myUid()}, pid=${Process.myPid()}, " +
                "version=${config.expectedVersionCode}, rebindPort=$rebindPort)"
        )
        Looper.loop()
    }

    private fun readAndDeleteBootConfig(bootPath: String): BootConfig {
        val file = File(bootPath)
        val raw = try {
            file.readText(StandardCharsets.UTF_8)
        } finally {
            runCatching { file.delete() }
        }
        val lines = raw.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        require(lines.size >= 4) { "Invalid boot config line count: ${lines.size}" }
        val authToken = lines[0]
        val rebindToken = lines[1]
        val targetPackage = lines[2]
        val expectedVersionCode = lines[3].toIntOrNull()
            ?: throw IllegalArgumentException("Invalid versionCode: ${lines[3]}")
        require(authToken.length >= 32) { "authToken too short" }
        require(rebindToken.length >= 32) { "rebindToken too short" }
        require(targetPackage.isNotBlank()) { "targetPackage blank" }
        require(expectedVersionCode > 0) { "expectedVersionCode must be positive" }
        return BootConfig(
            authToken = authToken,
            rebindToken = rebindToken,
            targetPackage = targetPackage,
            expectedVersionCode = expectedVersionCode
        )
    }

    private fun resolveShellContext(): Context {
        val atClass = Class.forName("android.app.ActivityThread")
        val activityThread = atClass.getMethod("currentActivityThread").invoke(null)
            ?: atClass.getMethod("systemMain").invoke(null)
            ?: throw IllegalStateException("ActivityThread unavailable")
        val systemContext = atClass.getMethod("getSystemContext").invoke(activityThread) as? Context
            ?: throw IllegalStateException("SystemContext unavailable")
        return systemContext.createPackageContext(SHELL_PACKAGE, Context.CONTEXT_IGNORE_SECURITY)
    }

    private fun startControlThread(
        serverSocket: ServerSocket,
        service: VirtualDisplayUserService,
        config: BootConfig,
        authority: String,
        rebindPort: Int
    ) {
        val thread = Thread({
            while (!serverSocket.isClosed) {
                val client = try {
                    serverSocket.accept()
                } catch (_: Throwable) {
                    if (serverSocket.isClosed) break
                    continue
                }
                val submitted = runCatching {
                    controlExecutor.execute {
                        handleControlConnection(
                            client = client,
                            serverSocket = serverSocket,
                            service = service,
                            config = config,
                            authority = authority,
                            rebindPort = rebindPort
                        )
                    }
                }.isSuccess
                if (!submitted) {
                    runCatching { client.close() }
                }
            }
        }, "tapuseai-rebind-server")
        thread.isDaemon = true
        thread.start()
    }

    private fun handleControlConnection(
        client: Socket,
        serverSocket: ServerSocket,
        service: VirtualDisplayUserService,
        config: BootConfig,
        authority: String,
        rebindPort: Int
    ) {
        var shouldShutdown = false
        var shouldRebind = false
        try {
            if (client.inetAddress?.isLoopbackAddress != true) {
                return
            }
            client.soTimeout = SOCKET_TIMEOUT_MS
            val reader = BufferedReader(InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8))
            val line = reader.readLine()?.trim() ?: return
            val spaceIdx = line.indexOf(' ')
            if (spaceIdx <= 0 || spaceIdx >= line.length - 1) return

            val command = line.substring(0, spaceIdx)
            val providedToken = line.substring(spaceIdx + 1).trim()
            if (!constantTimeEquals(providedToken, config.rebindToken)) {
                return
            }

            val writer = OutputStreamWriter(client.getOutputStream(), StandardCharsets.UTF_8)
            when (command) {
                "PING" -> {
                    writer.write("OK ${config.expectedVersionCode} ${Process.myPid()}\n")
                    writer.flush()
                }
                "REBIND" -> {
                    writer.write("OK\n")
                    writer.flush()
                    shouldRebind = true
                }
                "SHUTDOWN" -> {
                    writer.write("OK\n")
                    writer.flush()
                    shouldShutdown = true
                }
            }
        } catch (_: Throwable) {
            // Silent close on malformed or timed-out requests
        } finally {
            runCatching { client.close() }
        }

        if (shouldShutdown) {
            runCatching { serverSocket.close() }
            // Use shutdown() (not shutdownNow()) before service.shutdownForExit(): this runs on a
            // controlExecutor worker thread, so shutdownNow() would interrupt the current thread
            // and cause Process.waitFor() inside companiondevice disassociate to abort immediately
            // with InterruptedException.
            runCatching { controlExecutor.shutdown() }
            runCatching { rebindExecutor.shutdownNow() }
            runCatching { service.shutdownForExit() }
            runCatching { controlExecutor.shutdownNow() }
            exitProcess(0)
        } else if (shouldRebind) {
            runCatching {
                rebindExecutor.execute {
                    val ok = pushBinderWithRetries(
                        authority = authority,
                        service = service,
                        authToken = config.authToken,
                        versionCode = config.expectedVersionCode,
                        rebindPort = rebindPort,
                        maxAttempts = 2
                    )
                    if (!ok) {
                        Log.w(TAG, "REBIND push to $authority failed")
                    }
                }
            }
        }
    }

    private fun pushBinderWithRetries(
        authority: String,
        service: VirtualDisplayUserService,
        authToken: String,
        versionCode: Int,
        rebindPort: Int,
        maxAttempts: Int = INITIAL_PUSH_MAX_ATTEMPTS
    ): Boolean {
        for (attempt in 1..maxAttempts) {
            try {
                pushBinderToProvider(
                    authority = authority,
                    service = service,
                    authToken = authToken,
                    versionCode = versionCode,
                    rebindPort = rebindPort
                )
                return true
            } catch (t: Throwable) {
                val rootCause = (t as? InvocationTargetException)?.targetException ?: t
                Log.w(
                    TAG,
                    "Binder push attempt $attempt/$maxAttempts failed: " +
                        "${rootCause.javaClass.simpleName}: ${rootCause.message}"
                )
                if (attempt < maxAttempts) {
                    runCatching { Thread.sleep(INITIAL_PUSH_RETRY_DELAY_MS) }
                }
            }
        }
        return false
    }

    private fun pushBinderToProvider(
        authority: String,
        service: VirtualDisplayUserService,
        authToken: String,
        versionCode: Int,
        rebindPort: Int
    ) {
        synchronized(pushLock) {
            val bundle = Bundle().apply {
                putBinder("binder", service)
                putString("authToken", authToken)
                putInt("versionCode", versionCode)
                putInt("pid", Process.myPid())
                putInt("rebindPort", rebindPort)
            }

            val amClass = Class.forName("android.app.ActivityManager")
            val activityManager = amClass.getMethod("getService").invoke(null)
                ?: throw IllegalStateException("IActivityManager unavailable")
            val amInterfaceClass = activityManager.javaClass
            val token: IBinder = Binder()

            val getExternalMethod = amInterfaceClass.getMethod(
                "getContentProviderExternal",
                String::class.java,
                Int::class.javaPrimitiveType,
                IBinder::class.java,
                String::class.java
            )
            val holder = getExternalMethod.invoke(
                activityManager,
                authority,
                0,
                token,
                EXTERNAL_PROVIDER_TAG
            ) ?: throw IllegalStateException("getContentProviderExternal returned null for $authority")

            try {
                val provider = holder.javaClass.getField("provider").get(holder)
                    ?: throw IllegalStateException("ContentProviderHolder.provider is null for $authority")
                invokeProviderCall(provider, authority, bundle)
            } finally {
                releaseExternalProvider(activityManager, authority, token)
            }
        }
    }

    private fun invokeProviderCall(provider: Any, authority: String, bundle: Bundle) {
        val providerClass = provider.javaClass
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val attributionSource = buildShellAttributionSource()
            val method = providerClass.methods.firstOrNull { m ->
                m.name == "call" &&
                    m.parameterTypes.size == 5 &&
                    m.parameterTypes[0].name == "android.content.AttributionSource" &&
                    m.parameterTypes[1] == String::class.java &&
                    m.parameterTypes[2] == String::class.java &&
                    m.parameterTypes[3] == String::class.java &&
                    m.parameterTypes[4] == Bundle::class.java
            } ?: throw NoSuchMethodException("IContentProvider.call(AttributionSource, ...) not found")
            method.invoke(provider, attributionSource, authority, METHOD_REGISTER_BINDER, null, bundle)
        } else {
            val method = providerClass.methods.firstOrNull { m ->
                m.name == "call" &&
                    m.parameterTypes.size == 6 &&
                    m.parameterTypes[0] == String::class.java &&
                    m.parameterTypes[1] == String::class.java &&
                    m.parameterTypes[2] == String::class.java &&
                    m.parameterTypes[3] == String::class.java &&
                    m.parameterTypes[4] == String::class.java &&
                    m.parameterTypes[5] == Bundle::class.java
            } ?: throw NoSuchMethodException("IContentProvider.call(String, String, ...) not found")
            method.invoke(provider, SHELL_PACKAGE, null, authority, METHOD_REGISTER_BINDER, null, bundle)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun buildShellAttributionSource(): AttributionSource {
        return AttributionSource.Builder(Process.myUid())
            .setPackageName(SHELL_PACKAGE)
            .build()
    }

    private fun releaseExternalProvider(activityManager: Any, authority: String, token: IBinder) {
        val removed = runCatching {
            val m = activityManager.javaClass.getMethod(
                "removeContentProviderExternalAsUser",
                String::class.java,
                IBinder::class.java,
                Int::class.javaPrimitiveType
            )
            m.invoke(activityManager, authority, token, 0)
        }.isSuccess
        if (!removed) {
            runCatching {
                val m = activityManager.javaClass.getMethod(
                    "removeContentProviderExternal",
                    String::class.java,
                    IBinder::class.java
                )
                m.invoke(activityManager, authority, token)
            }
        }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.isEmpty() || b.isEmpty()) return false
        return MessageDigest.isEqual(
            a.toByteArray(StandardCharsets.UTF_8),
            b.toByteArray(StandardCharsets.UTF_8)
        )
    }
}
