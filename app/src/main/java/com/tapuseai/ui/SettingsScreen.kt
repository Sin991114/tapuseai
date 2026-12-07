package com.tapuseai.ui

import android.app.KeyguardManager
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.tapuseai.data.AgentSettings
import com.tapuseai.data.ExecutionMode
import com.tapuseai.data.ProviderType
import com.tapuseai.llm.ClaudeProvider
import com.tapuseai.llm.GeminiProvider
import com.tapuseai.llm.GrokProvider
import com.tapuseai.llm.LlmTurnRequest
import com.tapuseai.llm.OpenRouterProvider
import com.tapuseai.protocol.ScreenObservation
import com.tapuseai.stealth.ShizukuBridge
import com.tapuseai.stealth.ShizukuStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    initialSettings: AgentSettings,
    accessibilityConnected: Boolean,
    shizukuStatus: ShizukuStatus,
    onSave: (AgentSettings) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var draft by remember(initialSettings) { mutableStateOf(initialSettings) }
    var showKey by remember { mutableStateOf(false) }
    var testStatus by remember { mutableStateOf<String?>(null) }
    var isTestingApi by remember { mutableStateOf(false) }
    var stealthTestStatus by remember { mutableStateOf<String?>(null) }
    var isTestingStealth by remember { mutableStateOf(false) }
    var lockTestStatus by remember { mutableStateOf<String?>(null) }
    var isTestingLockScreen by remember { mutableStateOf(false) }

    val pm = remember { context.getSystemService(PowerManager::class.java) }
    val batteryUnrestricted = pm.isIgnoringBatteryOptimizations(context.packageName)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(TapUseColors.Canvas),
        contentAlignment = Alignment.TopCenter
    ) {
    Column(
        modifier = Modifier
            .widthIn(max = 680.dp)
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
            }
            Text(
                text = "TapUseAI Settings",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
        }

        // 1. Device Readiness Checklist & Execution Mode
        Card(
            colors = CardDefaults.cardColors(containerColor = TapUseColors.Card),
            border = BorderStroke(1.dp, TapUseColors.Border),
            shape = RoundedCornerShape(18.dp)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("1. Execution Mode & Readiness", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ExecutionMode.entries.forEach { mode ->
                        FilterChip(
                            selected = draft.executionMode == mode,
                            onClick = { draft = draft.copy(executionMode = mode) },
                            label = { Text(mode.displayName) }
                        )
                    }
                }
                Text(
                    text = draft.executionMode.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                ReadinessRow(
                    title = "Accessibility Driver (UI Tree & Chinese Input)",
                    ok = accessibilityConnected,
                    okLabel = "Connected",
                    actionLabel = "Open Accessibility",
                    onClick = {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                )

                ReadinessRow(
                    title = "Shizuku (Stealth Background Virtual Screen)",
                    ok = shizukuStatus.isReady,
                    okLabel = "Active & Authorized",
                    actionLabel = when {
                        shizukuStatus.isReady -> "Refresh"
                        shizukuStatus.binderAlive -> "Grant Shizuku"
                        else -> "Open Shizuku"
                    },
                    onClick = {
                        if (shizukuStatus.binderAlive && !shizukuStatus.permissionGranted) {
                            ShizukuBridge.requestPermission()
                        } else if (!shizukuStatus.binderAlive) {
                            val shizukuLaunch = context.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                            if (shizukuLaunch != null) {
                                context.startActivity(shizukuLaunch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            } else {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/"))
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        } else {
                            ShizukuBridge.refreshStatus()
                        }
                    }
                )

                if (shizukuStatus.isReady) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Keep Running While Screen Locked", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "Keeps CPU + hidden VirtualDisplay's independent DisplayGroup awake while your physical screen stays off",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = draft.keepAwakeWhileLocked,
                            onCheckedChange = { draft = draft.copy(keepAwakeWhileLocked = it) }
                        )
                    }

                    OutlinedButton(
                        enabled = !isTestingStealth && !isTestingLockScreen,
                        onClick = {
                            isTestingStealth = true
                            stealthTestStatus = "Testing hidden VirtualDisplay..."
                            scope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    runCatching {
                                        val svc = ShizukuBridge.ensureConnectedService()
                                            ?: error("Could not bind Shizuku UserService")
                                        svc.setKeepAwake(draft.keepAwakeWhileLocked)
                                        val dispId = svc.ensureDisplay(1080, 2160, 420)
                                        delay(300)
                                        val diag = svc.diagnostics
                                        svc.releaseDisplay()
                                        "OK! Display #$dispId ($diag)"
                                    }.getOrElse { e -> "Failed: ${e.message}" }
                                }
                                stealthTestStatus = res
                                isTestingStealth = false
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (isTestingStealth) "Testing Virtual Display..." else "Test Stealth Virtual Display")
                    }
                    stealthTestStatus?.let { msg ->
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (msg.startsWith("OK!")) Color(0xFF34D399) else MaterialTheme.colorScheme.error
                        )
                    }

                    OutlinedButton(
                        enabled = !isTestingStealth && !isTestingLockScreen,
                        onClick = {
                            isTestingLockScreen = true
                            lockTestStatus = "Lock your phone screen NOW! Waiting 5s before rendering in background..."
                            scope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    val wl = runCatching {
                                        pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TapUseAI:LockTest").apply {
                                            setReferenceCounted(false)
                                            acquire(25_000L)
                                        }
                                    }.getOrNull()
                                    try {
                                        delay(5500L)
                                        val kg = context.getSystemService(KeyguardManager::class.java)
                                        val physInteractive = pm.isInteractive
                                        val physLocked = kg?.isKeyguardLocked == true

                                        val svc = ShizukuBridge.ensureConnectedService()
                                            ?: error("Could not bind Shizuku UserService")
                                        svc.setKeepAwake(true)
                                        val dispId = svc.ensureDisplay(1080, 1920, 420)
                                        delay(350L)
                                        svc.keepDisplayAwake()
                                        svc.launchComponent("com.android.settings/.Settings")
                                        delay(2800L)
                                        svc.keepDisplayAwake()
                                        val jpeg = svc.captureJpeg(720, 75)
                                        val diag = svc.diagnostics
                                        svc.releaseDisplay()

                                        val avgLuma = if (jpeg != null && jpeg.isNotEmpty()) {
                                            val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                                            if (bmp != null) {
                                                var sum = 0L
                                                var count = 0
                                                val stepX = (bmp.width / 24).coerceAtLeast(1)
                                                val stepY = (bmp.height / 24).coerceAtLeast(1)
                                                var y = 0
                                                while (y < bmp.height) {
                                                    var x = 0
                                                    while (x < bmp.width) {
                                                        val c = bmp.getPixel(x, y)
                                                        val r = (c shr 16) and 0xFF
                                                        val g = (c shr 8) and 0xFF
                                                        val b = c and 0xFF
                                                        sum += (r * 299 + g * 587 + b * 114) / 1000
                                                        count++
                                                        x += stepX
                                                    }
                                                    y += stepY
                                                }
                                                bmp.recycle()
                                                if (count > 0) (sum / count).toInt() else 0
                                            } else -1
                                        } else -1

                                        val physTag = "physInteractive=$physInteractive physLocked=$physLocked"
                                        val pass = avgLuma > 5 && diag.contains("state=ON")
                                        val prefix = if (pass) "PASS!" else "DIAG:"
                                        "$prefix $physTag | frame=${(jpeg?.size ?: 0) / 1024}KB avgLuma=$avgLuma | $diag"
                                    } catch (e: Throwable) {
                                        "Failed: ${e.message}"
                                    } finally {
                                        runCatching { if (wl?.isHeld == true) wl.release() }
                                    }
                                }
                                lockTestStatus = res
                                isTestingLockScreen = false
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (isTestingLockScreen) "Testing While Locked (10s)..." else "Test 10s Lock-Screen Background Render")
                    }
                    lockTestStatus?.let { msg ->
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = when {
                                msg.startsWith("PASS!") -> Color(0xFF34D399)
                                msg.startsWith("Lock your phone") -> Color(0xFF38BDF8)
                                else -> Color(0xFFFBBF24)
                            }
                        )
                    }
                }

                ReadinessRow(
                    title = "Battery Unrestricted (OEM Keep-Alive)",
                    ok = batteryUnrestricted,
                    okLabel = "Unrestricted",
                    actionLabel = "App Battery Settings",
                    onClick = {
                        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.parse("package:${context.packageName}")
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(intent)
                    }
                )

                Text(
                    text = "Tip: Enable both Shizuku + Accessibility for best Stealth mode (VirtualDisplay keeps your main screen 100% free while Accessibility injects multilingual text cleanly).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // 2. Model Provider Config
        Card(
            colors = CardDefaults.cardColors(containerColor = TapUseColors.Card),
            border = BorderStroke(1.dp, TapUseColors.Border),
            shape = RoundedCornerShape(18.dp)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("2. LLM Provider (Phase 1 Direct API)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ProviderType.entries.forEach { p ->
                        FilterChip(
                            selected = draft.provider == p,
                            onClick = { draft = draft.copy(provider = p) },
                            label = { Text(p.displayName) }
                        )
                    }
                }

                val presets = when (draft.provider) {
                    ProviderType.GEMINI -> AgentSettings.GEMINI_PRESETS
                    ProviderType.GROK -> AgentSettings.GROK_PRESETS
                    ProviderType.CLAUDE -> AgentSettings.CLAUDE_PRESETS
                    ProviderType.OPENROUTER -> AgentSettings.OPENROUTER_PRESETS
                }

                Text("Quick Model Presets", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    presets.forEach { presetModel ->
                        AssistChip(
                            onClick = {
                                draft = when (draft.provider) {
                                    ProviderType.GEMINI -> draft.copy(geminiModel = presetModel)
                                    ProviderType.GROK -> draft.copy(grokModel = presetModel)
                                    ProviderType.CLAUDE -> draft.copy(claudeModel = presetModel)
                                    ProviderType.OPENROUTER -> draft.copy(openRouterModel = presetModel)
                                }
                            },
                            label = { Text(presetModel, style = MaterialTheme.typography.labelSmall) }
                        )
                    }
                }

                OutlinedTextField(
                    value = when (draft.provider) {
                        ProviderType.GEMINI -> draft.geminiModel
                        ProviderType.GROK -> draft.grokModel
                        ProviderType.CLAUDE -> draft.claudeModel
                        ProviderType.OPENROUTER -> draft.openRouterModel
                    },
                    onValueChange = { v ->
                        draft = when (draft.provider) {
                            ProviderType.GEMINI -> draft.copy(geminiModel = v)
                            ProviderType.GROK -> draft.copy(grokModel = v)
                            ProviderType.CLAUDE -> draft.copy(claudeModel = v)
                            ProviderType.OPENROUTER -> draft.copy(openRouterModel = v)
                        }
                    },
                    label = { Text("Model ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = when (draft.provider) {
                        ProviderType.GEMINI -> draft.geminiApiKey
                        ProviderType.GROK -> draft.grokApiKey
                        ProviderType.CLAUDE -> draft.claudeApiKey
                        ProviderType.OPENROUTER -> draft.openRouterApiKey
                    },
                    onValueChange = { v ->
                        draft = when (draft.provider) {
                            ProviderType.GEMINI -> draft.copy(geminiApiKey = v)
                            ProviderType.GROK -> draft.copy(grokApiKey = v)
                            ProviderType.CLAUDE -> draft.copy(claudeApiKey = v)
                            ProviderType.OPENROUTER -> draft.copy(openRouterApiKey = v)
                        }
                    },
                    label = { Text("${draft.provider.displayName} API Key (Keystore Encrypted)") },
                    visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                    Text("Reveal API key", style = MaterialTheme.typography.bodySmall)
                    Switch(checked = showKey, onCheckedChange = { showKey = it })
                }

                OutlinedButton(
                    enabled = !isTestingApi && draft.activeApiKey().isNotBlank(),
                    onClick = {
                        isTestingApi = true
                        testStatus = "Testing ${draft.provider.displayName} (${draft.activeModel()})..."
                        scope.launch {
                            val resultText = runCatching {
                                val provider = when (draft.provider) {
                                    ProviderType.GEMINI -> GeminiProvider(draft.activeApiKey(), draft.activeModel())
                                    ProviderType.GROK -> GrokProvider(draft.activeApiKey(), draft.activeModel())
                                    ProviderType.CLAUDE -> ClaudeProvider(draft.activeApiKey(), draft.activeModel())
                                    ProviderType.OPENROUTER -> OpenRouterProvider(draft.activeApiKey(), draft.activeModel())
                                }
                                val obs = ScreenObservation(
                                    timestampMs = System.currentTimeMillis(),
                                    screenWidthPx = 1968,
                                    screenHeightPx = 2184,
                                    isWideScreen = true,
                                    isSplitScreen = false,
                                    targetWindows = emptyList(),
                                    elements = emptyList(),
                                    textSnippets = emptyList(),
                                    compactUiPrompt = "SCREEN: test ping. Reply with action finish and message 'pong'.",
                                    somImageBase64 = null
                                )
                                val resp = provider.nextDecision(
                                    LlmTurnRequest(
                                        goal = "Connection test only: immediately return action finish with message pong.",
                                        stepIndex = 1,
                                        maxSteps = 1,
                                        observation = obs,
                                        scratchpad = emptyList(),
                                        history = emptyList()
                                    )
                                )
                                "OK! Connected to ${provider.name} (${resp.promptTokens + resp.outputTokens} tok)"
                            }.getOrElse { err ->
                                "Failed: ${err.message ?: err::class.java.simpleName}"
                            }
                            testStatus = resultText
                            isTestingApi = false
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (isTestingApi) "Testing API..." else "Test API Connection")
                }

                testStatus?.let { msg ->
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (msg.startsWith("OK!")) Color(0xFF34D399) else MaterialTheme.colorScheme.error
                    )
                }
            }
        }

        // 3. Android Execution & Phase 2 Options
        Card(
            colors = CardDefaults.cardColors(containerColor = TapUseColors.Card),
            border = BorderStroke(1.dp, TapUseColors.Border),
            shape = RoundedCornerShape(18.dp)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("3. Screen & Remote Brain", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Auto Split-Screen (LAUNCH_ADJACENT)", style = MaterialTheme.typography.bodyMedium)
                        Text("Launch target apps side-by-side on foldables & tablets", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(
                        checked = draft.preferSplitScreen,
                        onCheckedChange = { draft = draft.copy(preferSplitScreen = it) }
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Attach Set-of-Mark Screenshot", style = MaterialTheme.typography.bodyMedium)
                        Text("Best accuracy for news feeds & visual icons", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(
                        checked = draft.sendScreenshot,
                        onCheckedChange = { draft = draft.copy(sendScreenshot = it) }
                    )
                }

                Text("Max Steps per Task: ${draft.maxSteps}", style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = "Game daily tasks automatically boost to at least 60 steps",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Slider(
                    value = draft.maxSteps.toFloat(),
                    onValueChange = { draft = draft.copy(maxSteps = it.roundToInt()) },
                    valueRange = 10f..100f
                )

                OutlinedTextField(
                    value = draft.remoteMacBrainUrl,
                    onValueChange = { draft = draft.copy(remoteMacBrainUrl = it) },
                    label = { Text("Phase 2: Remote Mac Brain WSS URL (Optional)") },
                    placeholder = { Text("wss://your-mac-or-relay.example/ws") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        Button(
            onClick = {
                onSave(draft)
                onBack()
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
        ) {
            Text("Save Settings")
        }

        Spacer(Modifier.height(16.dp))
    }
    }
}

@Composable
private fun ReadinessRow(
    title: String,
    ok: Boolean,
    okLabel: String,
    actionLabel: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = if (ok) okLabel else "Action required",
                style = MaterialTheme.typography.labelSmall,
                color = if (ok) Color(0xFF34D399) else Color(0xFFFBBF24)
            )
        }
        OutlinedButton(onClick = onClick) {
            Text(actionLabel, style = MaterialTheme.typography.labelSmall)
        }
    }
}
