package com.tapuseai.stealth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class StealthLifecycleHelpersTest {

    @Test
    fun parseCompanionAssociationIdHandlesValidCaseInsensitiveAndErrorOutputs() {
        val listOut = """
            12 com.other.app 02:54:41:50:55:53
            42 com.android.shell 02:54:41:50:55:53
        """.trimIndent()
        assertEquals(42, VdmCompanionAssociationLifecycle.parseCompanionAssociationId(listOut))

        val lowerCaseMac = "  77 com.android.shell 02:54:41:50:55:53  "
        assertEquals(77, VdmCompanionAssociationLifecycle.parseCompanionAssociationId(lowerCaseMac.lowercase()))

        assertEquals(-1, VdmCompanionAssociationLifecycle.parseCompanionAssociationId("ERROR(1): denied"))
        assertEquals(-1, VdmCompanionAssociationLifecycle.parseCompanionAssociationId("notanid com.android.shell 02:54:41:50:55:53"))
        assertEquals(-1, VdmCompanionAssociationLifecycle.parseCompanionAssociationId(""))
    }

    @Test
    fun forceRecreatePreservesActiveFlagWhenDisassociateFailsAndMarksActiveImmediatelyAfterAssociate() {
        val commands = mutableListOf<String>()
        var failDisassociate = true
        var failSecondList = false

        val lock = Any()
        val lifecycle = VdmCompanionAssociationLifecycle(lock = lock) { args ->
            val joined = args.joinToString(" ")
            commands.add(joined)
            when (args.getOrNull(2)) {
                "disassociate" -> if (failDisassociate) "ERROR: disassociate timed out" else "OK"
                "associate" -> "OK"
                "list" -> if (failSecondList) "ERROR: list timed out" else "99 com.android.shell 02:54:41:50:55:53"
                else -> "OK"
            }
        }

        // 1. Existing association found -> active=true
        synchronized(lock) {
            assertEquals(99, lifecycle.findOrCreateAssociationLocked(forceRecreate = false))
            assertTrue(lifecycle.isAssociationActive)
        }

        // 2. forceRecreate where disassociate fails AND subsequent list fails after associate succeeds:
        //    association must STILL be tracked active so destroyLocked cleans it up.
        failDisassociate = true
        failSecondList = true
        synchronized(lock) {
            val id = lifecycle.findOrCreateAssociationLocked(forceRecreate = true)
            assertEquals(-1, id)
            assertTrue("Association must remain active after associate succeeded even if list failed", lifecycle.isAssociationActive)
        }

        // 3. destroyLocked must disassociate and clear the flag; a second destroyLocked must NOT disassociate again.
        failDisassociate = false
        val disassocBeforeDestroy = commands.count { it.contains("disassociate") }
        lifecycle.destroyLocked {}
        assertTrue(lifecycle.isDestroyed)
        assertFalse(lifecycle.isAssociationActive)
        assertEquals(disassocBeforeDestroy + 1, commands.count { it.contains("disassociate") })

        lifecycle.destroyLocked {}
        assertEquals(
            "Second destroyLocked must be idempotent and not double-disassociate",
            disassocBeforeDestroy + 1,
            commands.count { it.contains("disassociate") }
        )
    }

    @Test
    fun forceRecreateFailedDisassociateFollowedByFailedAssociateStillTriggersDestroyCleanup() {
        val lock = Any()
        var disassocCalls = 0
        var failAssociate = false
        var failDisassociate = true

        val lifecycle = VdmCompanionAssociationLifecycle(lock = lock) { args ->
            when (args.getOrNull(2)) {
                "list" -> "15 com.android.shell 02:54:41:50:55:53"
                "disassociate" -> {
                    disassocCalls++
                    if (failDisassociate) "ERROR: busy" else "OK"
                }
                "associate" -> if (failAssociate) "ERROR: already exists" else "OK"
                else -> "OK"
            }
        }

        synchronized(lock) {
            assertEquals(15, lifecycle.findOrCreateAssociationLocked(forceRecreate = false))
            assertTrue(lifecycle.isAssociationActive)
        }

        failDisassociate = true
        failAssociate = true
        synchronized(lock) {
            assertEquals(-1, lifecycle.findOrCreateAssociationLocked(forceRecreate = true))
            assertTrue(
                "Failed disassociate must NOT clear isAssociationActive",
                lifecycle.isAssociationActive
            )
        }

        failDisassociate = false
        lifecycle.destroyLocked {}
        assertEquals("destroyLocked must still attempt disassociate", 2, disassocCalls)
        assertFalse(lifecycle.isAssociationActive)
    }

    @Test
    fun concurrentEnsureDisplayAndDestroyNeverLeakCompanionAssociationOrDoubleDisassociate() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            repeat(50) { iteration ->
                val lock = Any()
                val osHasAssociation = AtomicBoolean(false)
                val disassociateCount = AtomicInteger(0)
                val associateAfterDestroy = AtomicBoolean(false)
                val releaseCount = AtomicInteger(0)
                val errors = Collections.synchronizedList(mutableListOf<Throwable>())

                lateinit var lifecycle: VdmCompanionAssociationLifecycle
                lifecycle = VdmCompanionAssociationLifecycle(lock = lock) { args ->
                    when (args.getOrNull(2)) {
                        "list" -> if (osHasAssociation.get()) "7 com.android.shell 02:54:41:50:55:53" else ""
                        "associate" -> {
                            if (lifecycle.isDestroyed) {
                                associateAfterDestroy.set(true)
                            }
                            osHasAssociation.set(true)
                            "OK"
                        }
                        "disassociate" -> {
                            disassociateCount.incrementAndGet()
                            osHasAssociation.set(false)
                            "OK"
                        }
                        else -> "OK"
                    }
                }

                val startGate = CountDownLatch(1)
                val doneGate = CountDownLatch(4)

                // 2 concurrent ensureDisplay-style callers
                repeat(2) {
                    pool.execute {
                        try {
                            startGate.await(2, TimeUnit.SECONDS)
                            synchronized(lock) {
                                lifecycle.checkNotDestroyedLocked()
                                val assocId = lifecycle.findOrCreateAssociationLocked(forceRecreate = false)
                                if (assocId >= 0) {
                                    lifecycle.markAssociationActiveLocked()
                                }
                            }
                        } catch (_: IllegalStateException) {
                            // Expected once destroyLocked() wins the lock
                        } catch (t: Throwable) {
                            errors.add(t)
                        } finally {
                            doneGate.countDown()
                        }
                    }
                }

                // 2 concurrent destroy callers (e.g. Binder destroy() + SHUTDOWN control socket)
                repeat(2) {
                    pool.execute {
                        try {
                            startGate.await(2, TimeUnit.SECONDS)
                            lifecycle.destroyLocked {
                                releaseCount.incrementAndGet()
                            }
                        } catch (t: Throwable) {
                            errors.add(t)
                        } finally {
                            doneGate.countDown()
                        }
                    }
                }

                startGate.countDown()
                assertTrue("Iteration $iteration timed out", doneGate.await(5, TimeUnit.SECONDS))
                assertTrue("Unexpected errors in iteration $iteration: $errors", errors.isEmpty())
                assertTrue("Lifecycle must be destroyed after iteration $iteration", lifecycle.isDestroyed)
                assertFalse("No OS association may remain leaked after destroy (iter=$iteration)", osHasAssociation.get())
                assertFalse("No association flag may remain active after destroy (iter=$iteration)", lifecycle.isAssociationActive)
                assertFalse("associate must never run after destroy (iter=$iteration)", associateAfterDestroy.get())
                assertTrue(
                    "destroyLocked must disassociate at most once (iter=$iteration, count=${disassociateCount.get()})",
                    disassociateCount.get() <= 1
                )

                // Subsequent ensureDisplay call MUST throw IllegalStateException
                val rejectedAfterDestroy = runCatching {
                    synchronized(lock) {
                        lifecycle.checkNotDestroyedLocked()
                    }
                }.exceptionOrNull()
                assertTrue(rejectedAfterDestroy is IllegalStateException)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun controlExecutorRunsSecondConnectionConcurrentlyWhileFirstStalls() {
        val executor = createControlExecutor(maxWorkers = 4, queueCapacity = 16, keepAliveSeconds = 5L)
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondFinished = CountDownLatch(1)
        try {
            // Task 1 stalls (simulating a silent loopback client held until SOCKET_TIMEOUT_MS)
            executor.execute {
                firstStarted.countDown()
                releaseFirst.await(5, TimeUnit.SECONDS)
            }
            assertTrue("First worker should start", firstStarted.await(2, TimeUnit.SECONDS))

            // Task 2 (e.g. PING/REBIND/SHUTDOWN) must NOT queue behind Task 1
            executor.execute {
                secondFinished.countDown()
            }
            assertTrue(
                "Second control connection must run in parallel without blocking behind a stalled first connection",
                secondFinished.await(1, TimeUnit.SECONDS)
            )
        } finally {
            releaseFirst.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun shutdownOrderOnControlWorkerDoesNotInterruptDisassociateSubprocess() {
        val executor = createControlExecutor(maxWorkers = 4, queueCapacity = 16, keepAliveSeconds = 5L)
        val resultRef = AtomicReference<String?>(null)
        val done = CountDownLatch(1)
        try {
            executor.execute {
                try {
                    // Mirrors ShellServiceMain SHUTDOWN ordering: shutdown() before subprocess,
                    // then shutdownNow() afterward.
                    executor.shutdown()
                    resultRef.set(ShellCommandRunner.exec(arrayOf("/bin/sh", "-c", "echo disassociated"), timeoutSec = 5L))
                    executor.shutdownNow()
                } finally {
                    done.countDown()
                }
            }
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertEquals("disassociated", resultRef.get())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun shellCommandRunnerHandlesSuccessErrorTimeoutAndInterruptionWithoutHanging() {
        assertEquals("hello", ShellCommandRunner.exec(arrayOf("/bin/sh", "-c", "echo hello"), timeoutSec = 5L))

        val errRes = ShellCommandRunner.exec(arrayOf("/bin/sh", "-c", "echo boom >&2; exit 7"), timeoutSec = 5L)
        assertTrue("Expected ERROR(7): ..., got $errRes", errRes.startsWith("ERROR(7):") && errRes.contains("boom"))

        val timeoutStart = System.nanoTime()
        val timeoutRes = ShellCommandRunner.exec(arrayOf("/bin/sh", "-c", "sleep 15"), timeoutSec = 1L)
        val timeoutElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - timeoutStart)
        assertTrue("Expected timeout error, got $timeoutRes", timeoutRes.startsWith("ERROR: Command timed out"))
        assertTrue("Timeout took too long: ${timeoutElapsedMs}ms", timeoutElapsedMs < 4_500L)

        // Interruption test: interrupting caller while exec waits must destroy subprocess promptly
        // and restore Thread.isInterrupted()
        val interruptResult = AtomicReference<String?>(null)
        val wasInterruptedAfterReturn = AtomicBoolean(false)
        val workerStarted = CountDownLatch(1)
        val worker = Thread {
            workerStarted.countDown()
            val out = ShellCommandRunner.exec(arrayOf("/bin/sh", "-c", "sleep 15"), timeoutSec = 10L)
            interruptResult.set(out)
            wasInterruptedAfterReturn.set(Thread.currentThread().isInterrupted)
        }
        worker.start()
        assertTrue(workerStarted.await(2, TimeUnit.SECONDS))
        Thread.sleep(150L)
        val intrStart = System.nanoTime()
        worker.interrupt()
        worker.join(3_000L)
        val intrElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - intrStart)
        assertFalse("Worker thread should exit promptly after interruption", worker.isAlive)
        assertTrue("Expected interrupted error, got ${interruptResult.get()}", interruptResult.get()?.startsWith("ERROR: Command interrupted") == true)
        assertTrue("Interrupt flag must be restored", wasInterruptedAfterReturn.get())
        assertTrue("Interrupt cleanup took too long: ${intrElapsedMs}ms", intrElapsedMs < 2_500L)
    }
}
