package com.tapuseai.stealth

import java.io.InputStreamReader
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Pure-Kotlin, JVM-testable lifecycle guard for the uid=2000 CompanionDevice association
 * owned by [VirtualDisplayUserService].
 *
 * All state mutations are synchronized on [lock] (shared with [VirtualDisplayUserService]) so
 * [destroyLocked] can never race with concurrent [findOrCreateAssociationLocked] / display
 * creation calls, and so companion associations are never leaked when `disassociate` fails or
 * when `associate` succeeds but the follow-up `list 0` fails.
 */
internal class VdmCompanionAssociationLifecycle(
    private val lock: Any = Any(),
    private val companionMac: String = DEFAULT_VDM_COMPANION_MAC,
    private val execCommand: (Array<String>) -> String
) {
    @Volatile
    var isAssociationActive: Boolean = false
        private set

    @Volatile
    var isDestroyed: Boolean = false
        private set

    fun checkNotDestroyedLocked() {
        if (isDestroyed) {
            throw IllegalStateException("VirtualDisplayUserService is shutting down")
        }
    }

    fun markAssociationActiveLocked() {
        isAssociationActive = true
    }

    fun findOrCreateAssociationLocked(forceRecreate: Boolean): Int {
        checkNotDestroyedLocked()
        if (forceRecreate) {
            val disassocOut = execCommand(
                arrayOf("cmd", "companiondevice", "disassociate", "0", SHELL_PACKAGE, companionMac)
            )
            // Only clear the active flag when disassociate actually succeeded; if it failed/timed out,
            // keep the flag intact so destroyLocked() still attempts cleanup on shutdown.
            if (!disassocOut.startsWith("ERROR")) {
                isAssociationActive = false
            }
        } else {
            val existing = parseCompanionAssociationId(
                execCommand(arrayOf("cmd", "companiondevice", "list", "0")),
                companionMac
            )
            if (existing >= 0) {
                isAssociationActive = true
                return existing
            }
        }

        val assocOut = execCommand(
            arrayOf(
                "cmd", "companiondevice", "associate", "0",
                SHELL_PACKAGE, companionMac,
                COMPANION_ROLE_APP_STREAMING
            )
        )
        if (assocOut.startsWith("ERROR")) {
            return -1
        }
        // Mark active immediately once `associate` succeeds so a subsequent `list 0` failure
        // cannot orphan the newly created OS companion association.
        isAssociationActive = true
        return parseCompanionAssociationId(
            execCommand(arrayOf("cmd", "companiondevice", "list", "0")),
            companionMac
        )
    }

    fun destroyLocked(onReleaseDisplayLocked: () -> Unit) {
        synchronized(lock) {
            isDestroyed = true
            onReleaseDisplayLocked()
            if (isAssociationActive) {
                runCatching {
                    execCommand(
                        arrayOf("cmd", "companiondevice", "disassociate", "0", SHELL_PACKAGE, companionMac)
                    )
                }
                isAssociationActive = false
            }
        }
    }

    companion object {
        const val SHELL_PACKAGE = "com.android.shell"
        const val DEFAULT_VDM_COMPANION_MAC = "02:54:41:50:55:53"
        const val COMPANION_ROLE_APP_STREAMING = "android.app.role.COMPANION_DEVICE_APP_STREAMING"

        fun parseCompanionAssociationId(
            listOutput: String,
            companionMac: String = DEFAULT_VDM_COMPANION_MAC
        ): Int {
            if (listOutput.startsWith("ERROR")) return -1
            for (line in listOutput.lineSequence()) {
                if (line.contains(SHELL_PACKAGE) &&
                    line.contains(companionMac, ignoreCase = true)
                ) {
                    val id = line.trim().split(Regex("\\s+")).firstOrNull()?.toIntOrNull()
                    if (id != null && id >= 0) return id
                }
            }
            return -1
        }
    }
}

/**
 * Bounded subprocess runner that always drains stdout/stderr on a daemon reader thread and
 * forcibly destroys the child process + closes its stream on timeout, interruption, or error.
 */
internal object ShellCommandRunner {

    fun exec(args: Array<String>, timeoutSec: Long = 10L): String {
        val cmdName = args.firstOrNull().orEmpty()
        var proc: Process? = null
        var readerThread: Thread? = null
        return try {
            val started = ProcessBuilder(*args).redirectErrorStream(true).start()
            proc = started
            val outputRef = AtomicReference("")
            val readerError = AtomicReference<Throwable?>(null)
            val reader = Thread({
                try {
                    val out = InputStreamReader(started.inputStream).use { it.readText() }.trim()
                    outputRef.set(out)
                } catch (t: Throwable) {
                    readerError.set(t)
                }
            }, "TapUse-ExecReader").apply {
                isDaemon = true
                start()
            }
            readerThread = reader

            val finished = started.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                started.destroyForcibly()
                runCatching { started.inputStream.close() }
                runCatching { reader.join(500) }
                return "ERROR: Command timed out ($cmdName)"
            }
            runCatching { reader.join(1_500) }
            if (reader.isAlive) {
                // Close stream if a grandchild inherited stdout so the daemon reader exits cleanly.
                runCatching { started.inputStream.close() }
                runCatching { reader.join(300) }
            }
            val code = started.exitValue()
            val output = outputRef.get()
            if (code == 0) {
                output.ifEmpty { "OK" }
            } else {
                val detail = output.ifEmpty { readerError.get()?.message.orEmpty() }
                "ERROR($code): $detail"
            }
        } catch (_: InterruptedException) {
            proc?.destroyForcibly()
            runCatching { proc?.inputStream?.close() }
            readerThread?.let { runCatching { it.join(300) } }
            Thread.currentThread().interrupt()
            "ERROR: Command interrupted ($cmdName)"
        } catch (t: Throwable) {
            proc?.destroyForcibly()
            runCatching { proc?.inputStream?.close() }
            readerThread?.let { runCatching { it.join(300) } }
            "ERROR: ${t.message}"
        }
    }
}

/**
 * Creates a bounded worker pool that scales immediately up to [maxWorkers] concurrent tasks
 * (instead of queuing behind 1 worker as `corePoolSize = 0` with a bounded queue does) while
 * still reaping idle threads after [keepAliveSeconds].
 */
internal fun createControlExecutor(
    maxWorkers: Int = 4,
    queueCapacity: Int = 16,
    keepAliveSeconds: Long = 30L
): ThreadPoolExecutor {
    return ThreadPoolExecutor(
        maxWorkers,
        maxWorkers,
        keepAliveSeconds,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(queueCapacity)
    ) { runnable ->
        Thread(runnable, "tapuseai-control-worker").apply { isDaemon = true }
    }.apply {
        allowCoreThreadTimeOut(true)
    }
}
