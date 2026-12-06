package com.tapuseai

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.tapuseai.brain.AgentRuntime
import com.tapuseai.data.ExecutionMode
import com.tapuseai.data.SettingsRepository
import com.tapuseai.data.VoiceLanguage
import com.tapuseai.service.AgentForegroundService
import com.tapuseai.service.TapUseAccessibilityService
import com.tapuseai.stealth.ShizukuBridge
import com.tapuseai.ui.TapUseTheme

/**
 * Translucent bottom command bar that floats cleanly over any foreground app.
 * Triggered from:
 * - Quick Settings Tile (notification shade)
 * - Dedicated "TapUse Ask" taskbar / home shortcut icon
 * - Android Share menu (ACTION_SEND text/plain)
 * - Samsung Good Lock / Edge Panel / Back-Tap shortcuts
 */
class QuickAskActivity : ComponentActivity() {

    private val inputTextState = mutableStateOf("")

    private val voiceLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val spoken = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
                ?.trim()
            if (!spoken.isNullOrEmpty()) {
                inputTextState.value = spoken
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ShizukuBridge.init()
        handleIncomingIntent(intent)

        val repo = SettingsRepository(this)
        val settingsState = mutableStateOf(repo.load())

        setContent {
            TapUseTheme {
                val settings by settingsState
                val uiState by AgentRuntime.state.collectAsState()
                val history by AgentRuntime.history.collectAsState()
                val shizukuStatus by ShizukuBridge.status.collectAsState()
                val a11yConnected by TapUseAccessibilityService.isConnected.collectAsState()
                val prompt by inputTextState

                val parkedRun = remember(history, uiState.parkedStealthSessionId) {
                    uiState.parkedStealthSessionId?.let { id -> history.firstOrNull { it.id == id } }
                }
                var continueParked by remember(parkedRun?.id) { mutableStateOf(parkedRun != null) }

                val isStealth = settings.executionMode == ExecutionMode.STEALTH_VIRTUAL_DISPLAY
                val driverReady = if (isStealth) shizukuStatus.isReady else a11yConnected

                QuickAskOverlay(
                    prompt = prompt,
                    onPromptChange = { inputTextState.value = it },
                    isStealth = isStealth,
                    driverReady = driverReady,
                    isRunning = uiState.isRunning,
                    statusBanner = uiState.statusBanner,
                    modelLabel = settings.activeModel(),
                    voiceLanguage = settings.voiceLanguage,
                    parkedSessionTitle = parkedRun?.goal,
                    continueParked = continueParked && parkedRun != null,
                    onToggleContinueParked = { continueParked = !continueParked },
                    onCycleVoiceLanguage = {
                        val entries = VoiceLanguage.entries
                        val next = entries[(entries.indexOf(settings.voiceLanguage) + 1) % entries.size]
                        val updated = settings.copy(voiceLanguage = next)
                        repo.save(updated)
                        settingsState.value = updated
                    },
                    onVoiceClick = { launchVoiceInput(settings.voiceLanguage) },
                    onSubmit = { goal ->
                        val clean = goal.trim()
                        if (clean.isNotEmpty()) {
                            AgentForegroundService.start(
                                context = this@QuickAskActivity,
                                goal = clean,
                                continueRunId = if (continueParked) parkedRun?.id else null
                            )
                            finish()
                        }
                    },
                    onStop = {
                        AgentForegroundService.stop(this@QuickAskActivity, releaseBackgroundScreen = false)
                        finish()
                    },
                    onOpenFullApp = {
                        startActivity(
                            Intent(this@QuickAskActivity, MainActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                        )
                        finish()
                    },
                    onDismiss = { finish() }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
            if (shared.isNotEmpty()) {
                inputTextState.value = shared
            }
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuickAskOverlay(
    prompt: String,
    onPromptChange: (String) -> Unit,
    isStealth: Boolean,
    driverReady: Boolean,
    isRunning: Boolean,
    statusBanner: String,
    modelLabel: String,
    voiceLanguage: VoiceLanguage,
    parkedSessionTitle: String?,
    continueParked: Boolean,
    onToggleContinueParked: () -> Unit,
    onCycleVoiceLanguage: () -> Unit,
    onVoiceClick: () -> Unit,
    onSubmit: (String) -> Unit,
    onStop: () -> Unit,
    onOpenFullApp: () -> Unit,
    onDismiss: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss
            )
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 14.dp, vertical = 16.dp),
        contentAlignment = Alignment.BottomCenter
    ) {
        Card(
            colors = CardDefaults.cardColors(
                containerColor = Color(0xF513151C),
                contentColor = MaterialTheme.colorScheme.onSurface
            ),
            border = BorderStroke(1.dp, Color(0x28FFFFFF)),
            shape = RoundedCornerShape(24.dp),
            elevation = CardDefaults.cardElevation(defaultElevation = 12.dp),
            modifier = Modifier
                .widthIn(max = 620.dp)
                .fillMaxWidth()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = { /* consume clicks inside sheet */ }
                )
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(if (driverReady) Color(0xFF34D399) else Color(0xFFFBBF24))
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "TapUseAI",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (isStealth) "STEALTH • $modelLabel" else "STANDARD • $modelLabel",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isStealth) Color(0xFF34D399) else MaterialTheme.colorScheme.primary
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        AssistChip(
                            onClick = onCycleVoiceLanguage,
                            label = { Text(voiceLanguage.label, style = MaterialTheme.typography.labelSmall) }
                        )
                        IconButton(onClick = onOpenFullApp, modifier = Modifier.size(34.dp)) {
                            Icon(Icons.Default.OpenInFull, contentDescription = "Open Console", modifier = Modifier.size(18.dp))
                        }
                        IconButton(onClick = onDismiss, modifier = Modifier.size(34.dp)) {
                            Icon(Icons.Default.Close, contentDescription = "Close", modifier = Modifier.size(18.dp))
                        }
                    }
                }

                if (isRunning) {
                    Text(
                        text = statusBanner,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        Button(
                            onClick = onStop,
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626)),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.Stop, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Stop Background Task")
                        }
                        OutlinedButton(onClick = onOpenFullApp) {
                            Text("Watch Live")
                        }
                    }
                } else {
                    if (parkedSessionTitle != null) {
                        AssistChip(
                            onClick = onToggleContinueParked,
                            label = {
                                Text(
                                    text = if (continueParked) {
                                        "Continuing live session: ${parkedSessionTitle.take(26)}… (tap for New)"
                                    } else {
                                        "Starting New session (tap to continue live session)"
                                    },
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        )
                    }

                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AssistChip(
                            onClick = {
                                onSubmit("打开 Google News，浏览今天的重点新闻（跳过广告和推广内容），整理 5 到 8 条核心中文要点摘要，然后打开 Google Keep 新建一条笔记，以今天的日期和「今日新闻摘要」为标题，把完整摘要写入正文并保存。")
                            },
                            enabled = driverReady,
                            label = { Text("News -> Keep", style = MaterialTheme.typography.labelSmall) }
                        )
                        AssistChip(
                            onClick = {
                                onSubmit("Open Google News, check today's top technology and world headlines (skip ads), summarize the top 5 stories clearly, and save them into a new Google Keep note.")
                            },
                            enabled = driverReady,
                            label = { Text("Top Headlines", style = MaterialTheme.typography.labelSmall) }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = prompt,
                            onValueChange = onPromptChange,
                            placeholder = { Text("Tell TapUseAI to run in background...") },
                            minLines = 1,
                            maxLines = 3,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = onVoiceClick) {
                            Icon(Icons.Default.Mic, contentDescription = "Voice input", tint = MaterialTheme.colorScheme.primary)
                        }
                        FilledIconButton(
                            onClick = { onSubmit(prompt) },
                            enabled = prompt.isNotBlank() && driverReady,
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = if (isStealth) Color(0xFF10B981) else MaterialTheme.colorScheme.primary,
                                contentColor = Color(0xFF042F2E)
                            )
                        ) {
                            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Run in background")
                        }
                    }

                    if (!driverReady) {
                        Text(
                            text = "Open full TapUseAI settings to authorize Shizuku / Accessibility first.",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFFFBBF24)
                        )
                    }
                }
            }
        }
    }
}
