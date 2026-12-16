package com.tapuseai

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognizerIntent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import com.tapuseai.brain.AgentRuntime
import com.tapuseai.data.AgentSettings
import com.tapuseai.data.SettingsRepository
import com.tapuseai.data.VoiceLanguage
import com.tapuseai.notification.NotificationTriageService
import com.tapuseai.service.AgentForegroundService
import com.tapuseai.service.TapUseAccessibilityService
import com.tapuseai.stealth.ShellServiceBridge
import com.tapuseai.telegram.TelegramGatewayService
import com.tapuseai.ui.ConsoleScreen
import com.tapuseai.ui.SettingsScreen
import com.tapuseai.ui.TapUseTheme

class MainActivity : ComponentActivity() {

    private val composerState = mutableStateOf("")
    private val notifAccessState = mutableStateOf(false)
    private val settingsState = mutableStateOf(AgentSettings())
    private val inSettingsState = mutableStateOf(false)

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional notification bar status */ }

    private val voiceLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val spoken = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
                ?.trim()
            if (!spoken.isNullOrEmpty()) {
                composerState.value = spoken
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AgentRuntime.init(this)
        ShellServiceBridge.init(this)
        notifAccessState.value = NotificationTriageService.isNotificationAccessGranted(this)
        TelegramGatewayService.syncWithSettings(this)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        val repo = SettingsRepository(this)
        settingsState.value = repo.load()

        setContent {
            TapUseTheme {
                var settings by settingsState
                var inSettings by inSettingsState

                val uiState by AgentRuntime.state.collectAsState()
                val history by AgentRuntime.history.collectAsState()
                val selectedRunId by AgentRuntime.selectedRunId.collectAsState()
                val accessibilityConnected by TapUseAccessibilityService.isConnected.collectAsState()
                val stealthStatus by ShellServiceBridge.status.collectAsState()
                val notificationListenerConnected by NotificationTriageService.isConnected.collectAsState()
                val notificationAccessGranted = notificationListenerConnected || notifAccessState.value
                val telegramStatus by TelegramGatewayService.status.collectAsState()
                val composerText by composerState

                Surface(
                    modifier = Modifier
                        .fillMaxSize()
                        .systemBarsPadding()
                        .imePadding()
                ) {
                    if (inSettings) {
                        SettingsScreen(
                            initialSettings = settings,
                            accessibilityConnected = accessibilityConnected,
                            stealthStatus = stealthStatus,
                            notificationAccessGranted = notificationAccessGranted,
                            telegramStatus = telegramStatus,
                            onSave = { updated ->
                                repo.save(updated)
                                settings = updated
                                TelegramGatewayService.syncWithSettings(this@MainActivity)
                            },
                            onBack = { inSettings = false }
                        )
                    } else {
                        ConsoleScreen(
                            uiState = uiState,
                            history = history,
                            selectedRunId = selectedRunId,
                            settings = settings,
                            accessibilityConnected = accessibilityConnected,
                            stealthStatus = stealthStatus,
                            composerText = composerText,
                            onComposerChange = { composerState.value = it },
                            onCycleVoiceLanguage = {
                                val entries = VoiceLanguage.entries
                                val next = entries[(entries.indexOf(settings.voiceLanguage) + 1) % entries.size]
                                val updated = settings.copy(voiceLanguage = next)
                                repo.save(updated)
                                settings = updated
                            },
                            onVoiceInput = { launchVoiceInput(settings.voiceLanguage) },
                            onRunGoal = { goal, continueRunId ->
                                AgentForegroundService.start(
                                    context = this@MainActivity,
                                    goal = goal,
                                    continueRunId = continueRunId
                                )
                            },
                            onStop = {
                                AgentForegroundService.stop(this@MainActivity, releaseBackgroundScreen = false)
                            },
                            onCloseBackgroundScreen = {
                                AgentRuntime.closeBackgroundScreen()
                            },
                            onSelectRun = { AgentRuntime.selectRun(it) },
                            onDeleteRun = { AgentRuntime.deleteRun(it) },
                            onConfirmReply = { reply -> AgentRuntime.replyToConfirmation(reply) },
                            onOpenSettings = { inSettings = true }
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        ShellServiceBridge.refreshStatus()
        notifAccessState.value = NotificationTriageService.isNotificationAccessGranted(this)
        if (!inSettingsState.value) {
            settingsState.value = SettingsRepository(this).load()
        }
    }

    private fun launchVoiceInput(lang: VoiceLanguage) {
        val voiceIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            if (lang.primaryTag.isNotEmpty()) {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang.primaryTag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, lang.primaryTag)
            }
            putExtra("android.speech.extra.EXTRA_ADDITIONAL_LANGUAGES", lang.extraTags)
            putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
            putExtra(
                RecognizerIntent.EXTRA_PROMPT,
                if (lang == VoiceLanguage.ZH_EN) "请说出后台任务（支持中英混说）..." else "Tell TapUseAI what to run in background..."
            )
        }
        runCatching { voiceLauncher.launch(voiceIntent) }
    }
}
