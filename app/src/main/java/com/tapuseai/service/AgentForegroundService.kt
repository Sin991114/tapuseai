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
import android.util.Log
import androidx.core.app.NotificationCompat
import com.tapuseai.MainActivity
import com.tapuseai.brain.AgentRuntime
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

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                val releaseScreen = intent.getBooleanExtra(EXTRA_RELEASE_SCREEN, false)
                Log.i(TAG, "STOP requested (releaseScreen=$releaseScreen)")
                AgentRuntime.stop(releaseBackgroundScreen = releaseScreen)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val goal = intent.getStringExtra(EXTRA_GOAL).orEmpty()
                val continueRunId = intent.getStringExtra(EXTRA_CONTINUE_RUN_ID)
                Log.i(TAG, "ForegroundService starting task (continueRunId=$continueRunId): $goal")
                startForegroundCompat("Starting: ${goal.take(60)}")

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
        observerJob?.cancel()
        scope.cancel()
        super.onDestroy()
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
