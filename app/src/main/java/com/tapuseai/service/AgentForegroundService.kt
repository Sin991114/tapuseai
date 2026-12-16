package com.tapuseai.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.tapuseai.MainActivity
import com.tapuseai.brain.AgentRuntime
import com.tapuseai.data.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Keeps the TapUseAI loop alive across app switches on One UI and provides
 * an instant Emergency Stop button in the notification shade.
 */
class AgentForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observerJob: Job? = null
    private var cpuWakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                val releaseScreen = intent.getBooleanExtra(EXTRA_RELEASE_SCREEN, false)
                Log.i(TAG, "STOP requested (releaseScreen=$releaseScreen)")
                releaseCpuWakeLock()
                AgentRuntime.stop(releaseBackgroundScreen = releaseScreen)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val goal = intent.getStringExtra(EXTRA_GOAL).orEmpty().trim()
                val continueRunId = intent.getStringExtra(EXTRA_CONTINUE_RUN_ID)
                Log.i(TAG, "ForegroundService starting task (continueRunId=$continueRunId): $goal")
                startForegroundCompat("Starting: ${goal.take(60)}")
                if (goal.isEmpty()) {
                    Log.w(TAG, "Ignoring blank goal in AgentForegroundService")
                    releaseCpuWakeLock()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }

                val keepAwake = runCatching {
                    SettingsRepository(applicationContext).load().keepAwakeWhileLocked
                }.getOrDefault(true)
                if (keepAwake) {
                    acquireCpuWakeLock()
                } else {
                    releaseCpuWakeLock()
                }

                // CRITICAL: start the task FIRST so AgentRuntime.state.isRunning flips to true
                // BEFORE the collector inspects state (avoids immediate stopSelf race on Main.immediate).
                AgentRuntime.startTask(applicationContext, goal, continueRunId = continueRunId)

                observerJob?.cancel()
                observerJob = scope.launch {
                    var seenRunning = false
                    AgentRuntime.state.collect { uiState ->
                        if (uiState.isRunning) {
                            seenRunning = true
                            updateNotification(uiState.statusBanner)
                        } else if (seenRunning || uiState.errorMessage != null || uiState.finalSummary != null) {
                            Log.i(TAG, "Task ended (${uiState.statusBanner}), stopping ForegroundService")
                            releaseCpuWakeLock()
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf()
                        }
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        releaseCpuWakeLock()
        observerJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    /**
     * Holds a CPU-only PARTIAL_WAKE_LOCK while a task is actively running so Android Doze
     * never suspends LLM network requests or hidden VirtualDisplay loops when the user locks
     * their physical screen. Never turns on the physical OLED display.
     */
    private fun acquireCpuWakeLock() {
        runCatching {
            val pm = getSystemService(PowerManager::class.java) ?: return
            val wl = cpuWakeLock ?: pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "TapUseAI:BackgroundAgent"
            ).apply {
                setReferenceCounted(false)
                cpuWakeLock = this
            }
            if (!wl.isHeld) {
                wl.acquire(MAX_WAKELOCK_DURATION_MS)
                Log.i(TAG, "Acquired CPU PARTIAL_WAKE_LOCK for lock-screen background execution")
            }
        }.onFailure {
            Log.w(TAG, "Could not acquire PARTIAL_WAKE_LOCK: ${it.message}")
        }
    }

    private fun releaseCpuWakeLock() {
        runCatching {
            cpuWakeLock?.let { wl ->
                if (wl.isHeld) {
                    wl.release()
                    Log.i(TAG, "Released CPU PARTIAL_WAKE_LOCK")
                }
            }
        }
        cpuWakeLock = null
    }

    private fun startForegroundCompat(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AgentForegroundService::class.java)
                .setAction(ACTION_STOP)
                .putExtra(EXTRA_RELEASE_SCREEN, true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("TapUseAI Running")
            .setContentText(statusText)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_media_pause, "STOP", stopIntent)
            .build()
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "TapUseAI Active Tasks",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows active TapUseAI execution status and emergency stop button."
        }
        nm.createNotificationChannel(channel)
    }

    companion object {
        private const val TAG = "TapUseAI"
        private const val CHANNEL_ID = "tapuseai_active"
        private const val NOTIFICATION_ID = 4201
        private const val MAX_WAKELOCK_DURATION_MS = 30 * 60_000L
        const val ACTION_START = "com.tapuseai.action.START"
        const val ACTION_STOP = "com.tapuseai.action.STOP"
        const val EXTRA_GOAL = "extra_goal"
        const val EXTRA_CONTINUE_RUN_ID = "extra_continue_run_id"
        const val EXTRA_RELEASE_SCREEN = "extra_release_screen"

        fun start(context: Context, goal: String, continueRunId: String? = null) {
            val intent = Intent(context, AgentForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_GOAL, goal)
                if (!continueRunId.isNullOrBlank()) {
                    putExtra(EXTRA_CONTINUE_RUN_ID, continueRunId)
                }
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context, releaseBackgroundScreen: Boolean = false) {
            val intent = Intent(context, AgentForegroundService::class.java).apply {
                action = ACTION_STOP
                putExtra(EXTRA_RELEASE_SCREEN, releaseBackgroundScreen)
            }
            context.startService(intent)
        }
    }
}
