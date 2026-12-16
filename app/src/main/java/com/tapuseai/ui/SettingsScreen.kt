package com.tapuseai.ui

import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.view.Display
import android.widget.Toast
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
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
import com.tapuseai.stealth.ShellServiceBridge
import com.tapuseai.stealth.StealthConnectionState
import com.tapuseai.stealth.StealthDaemonStatus
import com.tapuseai.telegram.TelegramBotClient
import com.tapuseai.telegram.TelegramGatewayStatus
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
    stealthStatus: StealthDaemonStatus,
    notificationAccessGranted: Boolean = false,
    telegramStatus: TelegramGatewayStatus = TelegramGatewayStatus(),
    onSave: (AgentSettings) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var draft by remember(initialSettings) { mutableStateOf(initialSettings) }
    var showKey by remember { mutableStateOf(false) }
    var showTelegramToken by remember { mutableStateOf(false) }
    var testStatus by remember { mutableStateOf<String?>(null) }
    var isTestingApi by remember { mutableStateOf(false) }
    var telegramTestStatus by remember { mutableStateOf<String?>(null) }
    var isTestingTelegram by remember { mutableStateOf(false) }
    var stealthTestStatus by remember { mutableStateOf<String?>(null) }
    var isTestingStealth by remember { mutableStateOf(false) }
    var lockTestStatus by remember { mutableStateOf<String?>(null) }
    var isTestingLockScreen by remember { mutableStateOf(false) }

    var showPairingPanel by remember(stealthStatus.paired) { mutableStateOf(!stealthStatus.paired) }
    var showAdvancedAdb by remember { mutableStateOf(false) }
    var pairingHostInput by remember { mutableStateOf("127.0.0.1") }
    var pairingPortInput by remember { mutableStateOf("") }
    var pairingPortEditedManually by remember { mutableStateOf(false) }
    var pairingCodeInput by remember { mutableStateOf("") }
    var manualConnectPortInput by remember { mutableStateOf("") }
    var isPairing by remember { mutableStateOf(false) }
    var isReactivating by remember { mutableStateOf(false) }
    var adbActionFeedback by remember { mutableStateOf<String?>(null) }

    DisposableEffect(showPairingPanel) {
        if (showPairingPanel) {
            ShellServiceBridge.startPairingDiscovery(context)
        }
        onDispose {
            ShellServiceBridge.stopPairingDiscovery()
        }
    }

    LaunchedEffect(stealthStatus.discoveredPairingPort, showPairingPanel) {
        val detected = stealthStatus.discoveredPairingPort
        if (showPairingPanel && detected != null && (!pairingPortEditedManually || pairingPortInput.isBlank())) {
            pairingPortInput = detected.toString()
        }
    }

    val pm = remember { context.getSystemService(PowerManager::class.java) }
    var batteryUnrestricted by remember { mutableStateOf(pm.isIgnoringBatteryOptimizations(context.packageName)) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, pm) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                batteryUnrestricted = pm.isIgnoringBatteryOptimizations(context.packageName)
                ShellServiceBridge.refreshStatus()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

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

                // Built-in Wireless Debugging (ADB over TLS) Stealth Engine
                val (statusDotColor, statusTitle, statusSubtitle) = when {
                    stealthStatus.isReady || stealthStatus.connectionState == StealthConnectionState.ACTIVE -> Triple(
                        TapUseColors.Emerald,
                        buildString {
                            append("Stealth uid=2000 Active")
                            if (stealthStatus.activeDisplayId > 0) {
                                append(" · Display #${stealthStatus.activeDisplayId}")
                            }
                        },
                        "Built-in Wireless ADB daemon bound & ready"
                    )
                    stealthStatus.connectionState == StealthConnectionState.CONNECTING -> Triple(
                        TapUseColors.Sky,
                        "Connecting Wireless Debugging...",
                        "Discovering local ADB TLS service & launching uid=2000 daemon"
                    )
                    stealthStatus.connectionState == StealthConnectionState.PAIRED_NEEDS_REACTIVATION -> Triple(
                        TapUseColors.Amber,
                        "Paired · Tap \"Reactivate (重新激活)\" after reboot",
                        "RSA-2048 ADB key saved — enable Wireless Debugging & tap Reactivate"
                    )
                    stealthStatus.connectionState == StealthConnectionState.ERROR -> Triple(
                        TapUseColors.Red,
                        if (stealthStatus.paired) "Wireless ADB Error — Tap Reactivate or Re-pair" else "Wireless ADB Pairing Error",
                        "Review error details below and retry"
                    )
                    else -> Triple(
                        TapUseColors.Amber,
                        "Wireless Debugging Not Paired",
                        "Complete one-time in-app pairing below — zero external helper apps needed"
                    )
                }

                Surface(
                    color = TapUseColors.CardElevated,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, statusDotColor.copy(alpha = 0.35f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(10.dp)
                                    .clip(CircleShape)
                                    .background(statusDotColor)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Built-in Wireless ADB (uid=2000)",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TapUseColors.TextSecondary
                                )
                                Text(
                                    text = statusTitle,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = statusDotColor
                                )
                                Text(
                                    text = statusSubtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        stealthStatus.lastError?.takeIf { it.isNotBlank() }?.let { err ->
                            Text(
                                text = err,
                                style = MaterialTheme.typography.bodySmall,
                                color = TapUseColors.Amber
                            )
                        }

                        adbActionFeedback?.takeIf {
                            it.isNotBlank() && it != stealthStatus.lastError
                        }?.let { msg ->
                            Text(
                                text = msg,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (msg.startsWith("OK!")) TapUseColors.Emerald else TapUseColors.Sky
                            )
                        }

                        if (stealthStatus.paired) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Button(
                                    enabled = !isReactivating && !isPairing &&
                                        stealthStatus.connectionState != StealthConnectionState.CONNECTING,
                                    onClick = {
                                        isReactivating = true
                                        val manualPort = manualConnectPortInput.trim().toIntOrNull()
                                        adbActionFeedback = if (manualPort != null) {
                                            "Connecting to Wireless Debugging on manual port $manualPort..."
                                        } else {
                                            "Connecting to Wireless Debugging (_adb-tls-connect._tcp.)..."
                                        }
                                        scope.launch {
                                            val result = ShellServiceBridge.reactivateOverWifi(
                                                context = context,
                                                manualConnectPort = manualPort
                                            )
                                            adbActionFeedback = result.fold(
                                                onSuccess = { st ->
                                                    manualConnectPortInput = ""
                                                    "OK! uid=2000 active (versionCode=${st.serviceVersionCode})"
                                                },
                                                onFailure = { err ->
                                                    if (!ShellServiceBridge.status.value.lastError.isNullOrBlank()) {
                                                        null
                                                    } else {
                                                        err.message ?: "Reactivation failed"
                                                    }
                                                }
                                            )
                                            isReactivating = false
                                        }
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(
                                        when {
                                            isReactivating -> "Reactivating..."
                                            stealthStatus.isReady -> "Re-verify (重新激活)"
                                            else -> "Reactivate (重新激活)"
                                        }
                                    )
                                }

                                OutlinedButton(
                                    onClick = { openWirelessDebuggingSettings(context) }
                                ) {
                                    Text("Wireless Debug", style = MaterialTheme.typography.labelSmall)
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                TextButton(onClick = { showPairingPanel = !showPairingPanel }) {
                                    Text(if (showPairingPanel) "Hide Pairing Panel" else "Re-pair / Advanced")
                                }
                                TextButton(
                                    enabled = !isPairing && !isReactivating,
                                    onClick = {
                                        ShellServiceBridge.resetPairing(context)
                                        pairingPortEditedManually = false
                                        pairingPortInput = ""
                                        pairingCodeInput = ""
                                        manualConnectPortInput = ""
                                        adbActionFeedback = "Saved Wireless ADB pairing cleared."
                                        showPairingPanel = true
                                    }
                                ) {
                                    Text("Reset Pairing", color = TapUseColors.Amber)
                                }
                            }
                        }

                        if (showPairingPanel) {
                            HorizontalDivider(color = TapUseColors.Border)

                            Text(
                                text = "First-Time Wireless Pairing",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = TapUseColors.TextPrimary
                            )

                            Text(
                                text = "Step 1: Open Developer Options -> Wireless Debugging, then tap 'Pair device with pairing code'.\n" +
                                    "One UI 8 / Galaxy Z Fold 7 tip: Use split-screen or pop-up view so Settings stays open while TapUseAI auto-detects the pairing port.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            OutlinedButton(
                                onClick = { openWirelessDebuggingSettings(context) },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Open Wireless Debugging")
                            }

                            val detectedPort = stealthStatus.discoveredPairingPort
                            Text(
                                text = if (detectedPort != null) {
                                    "Step 2: Detected pairing port: $detectedPort (_adb-tls-pairing._tcp.)"
                                } else {
                                    "Step 2: Listening for _adb-tls-pairing._tcp. — or enter port manually:"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (detectedPort != null) TapUseColors.Emerald else TapUseColors.TextSecondary
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedTextField(
                                    value = pairingPortInput,
                                    onValueChange = { value ->
                                        pairingPortEditedManually = true
                                        pairingPortInput = value.filter { it.isDigit() }.take(5)
                                    },
                                    label = { Text("Pairing Port") },
                                    placeholder = { Text(detectedPort?.toString() ?: "e.g. 37123") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedTextField(
                                    value = pairingCodeInput,
                                    onValueChange = { value ->
                                        pairingCodeInput = value.filter { it.isDigit() }.take(6)
                                    },
                                    label = { Text("6-Digit Code") },
                                    placeholder = { Text("123456") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                            }

                            TextButton(onClick = { showAdvancedAdb = !showAdvancedAdb }) {
                                Text(if (showAdvancedAdb) "Hide Advanced Port/Host Options" else "Advanced: Manual Host / Connect Port")
                            }

                            if (showAdvancedAdb) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedTextField(
                                        value = pairingHostInput,
                                        onValueChange = { pairingHostInput = it },
                                        label = { Text("Pairing Host") },
                                        placeholder = { Text("127.0.0.1") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f)
                                    )
                                    OutlinedTextField(
                                        value = manualConnectPortInput,
                                        onValueChange = { value ->
                                            manualConnectPortInput = value.filter { it.isDigit() }.take(5)
                                        },
                                        label = { Text("Connect Port (Opt.)") },
                                        placeholder = { Text("Auto mDNS") },
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                        singleLine = true,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }

                            val parsedPort = pairingPortInput.trim().toIntOrNull()
                            Button(
                                enabled = !isPairing && !isReactivating &&
                                    parsedPort != null && parsedPort in 1..65535 &&
                                    pairingCodeInput.trim().isNotEmpty(),
                                onClick = {
                                    val port = parsedPort ?: return@Button
                                    isPairing = true
                                    adbActionFeedback = "Pairing over TLS + SPAKE2 and activating uid=2000..."
                                    val manualConnect = manualConnectPortInput.trim().toIntOrNull()
                                    scope.launch {
                                        val result = ShellServiceBridge.pairAndActivate(
                                            context = context,
                                            pairingHost = pairingHostInput.trim().ifEmpty { "127.0.0.1" },
                                            pairingPort = port,
                                            pairingCode = pairingCodeInput.trim(),
                                            connectPortOverride = manualConnect
                                        )
                                        adbActionFeedback = result.fold(
                                            onSuccess = { st ->
                                                pairingCodeInput = ""
                                                manualConnectPortInput = ""
                                                showPairingPanel = false
                                                "OK! Paired & uid=2000 active (versionCode=${st.serviceVersionCode})"
                                            },
                                            onFailure = { err ->
                                                if (!ShellServiceBridge.status.value.lastError.isNullOrBlank()) {
                                                    null
                                                } else {
                                                    err.message ?: "Pairing failed"
                                                }
                                            }
                                        )
                                        isPairing = false
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(if (isPairing) "Pairing & Activating..." else "Step 3: Pair & Activate")
                            }
                        }
                    }
                }

                if (stealthStatus.isReady) {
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
                                    var svc: com.tapuseai.stealth.IVirtualDisplayService? = null
                                    var createdDisplay = false
                                    try {
                                        svc = ShellServiceBridge.ensureConnectedService(context)
                                            ?: error("Could not bind Stealth uid=2000 VirtualDisplayUserService")
                                        svc.setKeepAwake(draft.keepAwakeWhileLocked)
                                        val dispId = svc.ensureDisplay(1080, 2160, 420)
                                        createdDisplay = dispId > 0
                                        delay(300)
                                        val diag = svc.diagnostics
                                        "OK! Display #$dispId ($diag)"
                                    } catch (ce: kotlinx.coroutines.CancellationException) {
                                        throw ce
                                    } catch (e: Throwable) {
                                        "Failed: ${e.message}"
                                    } finally {
                                        if (createdDisplay) {
                                            runCatching { svc?.releaseDisplay() }
                                        }
                                        ShellServiceBridge.refreshStatus()
                                    }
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
                                    var svc: com.tapuseai.stealth.IVirtualDisplayService? = null
                                    var createdDisplay = false
                                    try {
                                        delay(5500L)
                                        val kg = context.getSystemService(KeyguardManager::class.java)
                                        val dm = context.getSystemService(DisplayManager::class.java)
                                        val physDisplay0On = dm?.getDisplay(Display.DEFAULT_DISPLAY)?.state == Display.STATE_ON
                                        val physLocked = kg?.isKeyguardLocked == true

                                        svc = ShellServiceBridge.ensureConnectedService(context)
                                            ?: error("Could not bind Stealth uid=2000 VirtualDisplayUserService")
                                        svc.setKeepAwake(true)
                                        val dispId = svc.ensureDisplay(1080, 1920, 420)
                                        createdDisplay = dispId > 0
                                        delay(350L)
                                        svc.keepDisplayAwake()
                                        svc.launchComponent("com.android.settings/.Settings")
                                        delay(2800L)
                                        svc.keepDisplayAwake()
                                        val jpeg = svc.captureJpeg(720, 75)
                                        val diag = svc.diagnostics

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

                                        val physTag = "phys0On=$physDisplay0On physLocked=$physLocked"
                                        val pass = avgLuma > 5 && diag.contains("state=ON")
                                        val prefix = if (pass) "PASS!" else "DIAG:"
                                        "$prefix $physTag | frame=${(jpeg?.size ?: 0) / 1024}KB avgLuma=$avgLuma | $diag"
                                    } catch (ce: kotlinx.coroutines.CancellationException) {
                                        throw ce
                                    } catch (e: Throwable) {
                                        "Failed: ${e.message}"
                                    } finally {
                                        if (createdDisplay) {
                                            runCatching { svc?.releaseDisplay() }
                                        }
                                        ShellServiceBridge.refreshStatus()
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
                    text = "Tip: Built-in Wireless ADB (uid=2000) + Accessibility give the best Stealth mode — VirtualDisplay keeps your main screen 100% free while Accessibility injects multilingual text cleanly.",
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

        // 4. L0 Zero-UI Message Triage (NotificationListener + RemoteInput)
        Card(
            colors = CardDefaults.cardColors(containerColor = TapUseColors.Card),
            border = BorderStroke(1.dp, TapUseColors.Border),
            shape = RoundedCornerShape(18.dp)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "4. L0 Zero-UI Message Triage (0 Screenshots)",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )

                ReadinessRow(
                    title = "Notification Listener Access (RemoteInput 1-Tap Reply)",
                    ok = notificationAccessGranted,
                    okLabel = "Granted & Listening",
                    actionLabel = "Notification Access",
                    onClick = {
                        context.startActivity(
                            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                )

                Text(
                    text = "Android 13+ sideloaded APK note: if the Notification Access toggle is greyed out, open App Info -> ⋮ menu -> Allow restricted settings, then return here.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Enable Background Triage & 1-Tap Confirm Cards", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Quarantined text-only reader (0 tools, OTPs withheld). Never sends a reply until you tap 1-Tap Send.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = draft.notificationTriageEnabled,
                        onCheckedChange = { draft = draft.copy(notificationTriageEnabled = it) }
                    )
                }

                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = draft.triageWhatsApp,
                        onClick = { draft = draft.copy(triageWhatsApp = !draft.triageWhatsApp) },
                        label = { Text("WhatsApp") }
                    )
                    FilterChip(
                        selected = draft.triageSlack,
                        onClick = { draft = draft.copy(triageSlack = !draft.triageSlack) },
                        label = { Text("Slack") }
                    )
                    FilterChip(
                        selected = draft.triageGmail,
                        onClick = { draft = draft.copy(triageGmail = !draft.triageGmail) },
                        label = { Text("Gmail") }
                    )
                }
            }
        }

        // 5. Zero-Battery Wake Links & Telegram Remote Gateway
        Card(
            colors = CardDefaults.cardColors(containerColor = TapUseColors.Card),
            border = BorderStroke(1.dp, TapUseColors.Border),
            shape = RoundedCornerShape(18.dp)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "5. Zero-Battery Wake & Telegram Remote Dispatch",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )

                Text(
                    text = "Bind these tapuseai:// links in Samsung Modes & Routines, Bixby Quick Commands, or Good Lock RegiStar Back-Tap (no side-key remap needed):",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                val copyDeepLink: (String) -> Unit = { uri ->
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("TapUseAI Deep Link", uri))
                    Toast.makeText(context, "Copied: $uri", Toast.LENGTH_SHORT).show()
                }

                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    AssistChip(
                        onClick = { copyDeepLink("tapuseai://voice") },
                        label = { Text("Copy tapuseai://voice", style = MaterialTheme.typography.labelSmall) }
                    )
                    AssistChip(
                        onClick = { copyDeepLink("tapuseai://run?preset=news") },
                        label = { Text("Copy preset=news", style = MaterialTheme.typography.labelSmall) }
                    )
                    AssistChip(
                        onClick = { copyDeepLink("tapuseai://run?preset=star_rail") },
                        label = { Text("Copy preset=star_rail", style = MaterialTheme.typography.labelSmall) }
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Telegram Remote Gateway (Voice & Text)", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Status: ${telegramStatus.detail}. Runs tasks even while locked and sends results back.",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (telegramStatus.running) Color(0xFF34D399) else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = draft.telegramEnabled,
                        onCheckedChange = { draft = draft.copy(telegramEnabled = it) }
                    )
                }

                OutlinedTextField(
                    value = draft.telegramBotToken,
                    onValueChange = { draft = draft.copy(telegramBotToken = it) },
                    label = { Text("Telegram Bot Token (Keystore Encrypted)") },
                    visualTransformation = if (showTelegramToken) VisualTransformation.None else PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Reveal Telegram token", style = MaterialTheme.typography.bodySmall)
                    Switch(checked = showTelegramToken, onCheckedChange = { showTelegramToken = it })
                }

                OutlinedTextField(
                    value = draft.telegramAllowedChatIds,
                    onValueChange = { draft = draft.copy(telegramAllowedChatIds = it) },
                    label = { Text("Allowed Telegram Chat IDs (Required Allowlist)") },
                    placeholder = { Text("e.g. 123456789 (send /id to your bot to inspect)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedButton(
                    enabled = !isTestingTelegram && draft.telegramBotToken.isNotBlank(),
                    onClick = {
                        isTestingTelegram = true
                        telegramTestStatus = "Testing Telegram bot token..."
                        scope.launch {
                            val res = runCatching {
                                val bot = TelegramBotClient(draft.telegramBotToken.trim())
                                "OK! Connected as ${bot.getMe()}"
                            }.getOrElse { err ->
                                "Failed: ${TelegramBotClient.sanitizeTokenFromError(err.message ?: "error", draft.telegramBotToken)}"
                            }
                            telegramTestStatus = res
                            isTestingTelegram = false
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (isTestingTelegram) "Testing Telegram Bot..." else "Test Telegram Bot Connection")
                }

                telegramTestStatus?.let { msg ->
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (msg.startsWith("OK!")) Color(0xFF34D399) else MaterialTheme.colorScheme.error
                    )
                }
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

private fun openWirelessDebuggingSettings(context: Context) {
    val devIntent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching {
        context.startActivity(devIntent)
    }.onFailure {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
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
