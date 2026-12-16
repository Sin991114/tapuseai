package com.tapuseai.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.BitmapFactory
import android.util.Base64
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Newspaper
import androidx.compose.material.icons.filled.PauseCircleOutline
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.Web
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tapuseai.brain.AgentUiState
import com.tapuseai.brain.StepRecord
import com.tapuseai.data.AgentSettings
import com.tapuseai.data.ExecutionMode
import com.tapuseai.data.SessionTurn
import com.tapuseai.data.TaskRunRecord
import com.tapuseai.data.TaskRunStatus
import com.tapuseai.data.VoiceLanguage
import com.tapuseai.stealth.ShellServiceBridge
import com.tapuseai.stealth.StealthConnectionState
import com.tapuseai.stealth.StealthDaemonStatus
import com.tapuseai.util.TextFormatter
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private data class QuickStarter(
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
    val prompt: String
)

private val QUICK_STARTERS = listOf(
    QuickStarter(
        title = "Daily News Digest",
        subtitle = "Browse Google News, skip ads, save 5–8 Chinese points to Keep",
        icon = Icons.Default.Newspaper,
        prompt = "打开 Google News，浏览今天的重点新闻（跳过广告和推广内容），整理 5 到 8 条核心中文要点摘要，然后打开 Google Keep 新建一条笔记，以今天的日期和「今日新闻摘要」为标题，把完整摘要写入正文并保存。"
    ),
    QuickStarter(
        title = "Top Tech & World News",
        subtitle = "Read top headlines in Google News (skip ads) and save 5 key points to Keep",
        icon = Icons.Default.Public,
        prompt = "Open Google News, check today's top technology and world headlines (skip ads), summarize the top 5 stories clearly, and save them into a new Google Keep note."
    ),
    QuickStarter(
        title = "Web News -> Notes",
        subtitle = "Read news.google.com in Chrome and save to Samsung Notes",
        icon = Icons.Default.Web,
        prompt = "打开 Chrome 浏览器，访问 news.google.com 浏览今天的重点新闻（跳过广告），整理 5 条核心中文要点摘要存入工作记忆，然后打开 Samsung Notes 新建一条笔记把摘要写进去保存。"
    ),
    QuickStarter(
        title = "Star Rail Daily",
        subtitle = "Fast OCR + 0-token Auto-Battle wait: Assignments, Calyx & 500/500 Rewards",
        icon = Icons.Default.SportsEsports,
        prompt = "打开崩坏：星穹铁道（Honkai: Star Rail），在后台横屏 OCR 极速模式下完成每日实训 500/500 活跃度任务：\n1. 启动并进入列车（加载时用 wait_until(wait_change=true) 0-Token 本地等待，点「点击进入」/ Start，领取月卡并关闭登录弹窗或公告）。如遇登录密码/验证码或大版本更新下载，用 ask_user 暂停询问。\n2. 点左上角手机菜单 -> 委托（Assignments）-> 一键领取（Claim All）-> 再次派遣（Dispatch Again），可用 actions 批量连点并关闭奖励弹窗返回主界面。\n3. 点右上角星际和平指南 -> 生存索引 -> 拟造花萼（金）-> 传送，选择 6 波（6 Waves）-> 开始挑战。\n4. 进入战斗后确认右上角自动战斗和二倍速已开启，立刻使用 wait_until(any_text=[\"再来一次\",\"退出关卡\",\"挑战成功\",\"Challenge Again\",\"Exit\"], ms=180000, poll_ms=3000) 0-Token 本地等待战斗结束；体力充足且活跃度未满 500 时点再来一次，直到消耗至少 120 点开拓力。\n5. 打开星际和平指南 -> 每日实训，领取所有活跃度点数和顶部 5 个星琼宝箱奖励。\n6. 严禁抽卡/跃迁、严禁消耗星琼/燃料/充值、严禁分解遗器。完成后返回简明中文总结（今日完成项、剩余开拓力、已领取奖励）。"
    )
)

@Composable
fun ConsoleScreen(
    uiState: AgentUiState,
    history: List<TaskRunRecord>,
    selectedRunId: String?,
    settings: AgentSettings,
    accessibilityConnected: Boolean,
    stealthStatus: StealthDaemonStatus,
    composerText: String,
    onComposerChange: (String) -> Unit,
    onCycleVoiceLanguage: () -> Unit,
    onVoiceInput: () -> Unit,
    onRunGoal: (goal: String, continueRunId: String?) -> Unit,
    onStop: () -> Unit,
    onCloseBackgroundScreen: () -> Unit,
    onSelectRun: (String?) -> Unit,
    onDeleteRun: (String) -> Unit,
    onConfirmReply: (String?) -> Unit,
    onOpenSettings: () -> Unit
) {
    val isStealthConfigured = settings.executionMode == ExecutionMode.STEALTH_VIRTUAL_DISPLAY
    val driverReady = if (isStealthConfigured) {
        stealthStatus.isReady || ShellServiceBridge.canAttemptFastRebind()
    } else {
        accessibilityConnected
    }
    var showVisionPreview by remember { mutableStateOf(true) }
    var showCompactHistory by remember { mutableStateOf(false) }

    val selectedRun = remember(history, selectedRunId) {
        history.firstOrNull { it.id == selectedRunId }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(TapUseColors.Canvas)
    ) {
        val isWide = maxWidth >= 660.dp

        if (isWide) {
            Row(modifier = Modifier.fillMaxSize()) {
                // Left History Rail (Obsidian Sidebar)
                HistorySidebar(
                    history = history,
                    selectedRunId = selectedRunId,
                    parkedStealthSessionId = uiState.parkedStealthSessionId,
                    isRunning = uiState.isRunning,
                    onNewTask = { onSelectRun(null) },
                    onSelectRun = { onSelectRun(it) },
                    onDeleteRun = onDeleteRun,
                    modifier = Modifier
                        .width(268.dp)
                        .fillMaxHeight()
                        .background(TapUseColors.Sidebar)
                )

                VerticalDivider(color = TapUseColors.Border, thickness = 1.dp)

                // Right Main Workspace
                MainStage(
                    uiState = uiState,
                    selectedRun = selectedRun,
                    settings = settings,
                    stealthStatus = stealthStatus,
                    driverReady = driverReady,
                    showVisionPreview = showVisionPreview,
                    isWide = true,
                    historyCount = history.size,
                    composerText = composerText,
                    onComposerChange = onComposerChange,
                    onToggleVision = { showVisionPreview = !showVisionPreview },
                    onToggleCompactHistory = {},
                    onNewSession = { onSelectRun(null) },
                    onCycleVoiceLanguage = onCycleVoiceLanguage,
                    onVoiceInput = onVoiceInput,
                    onRunGoal = onRunGoal,
                    onStop = onStop,
                    onCloseBackgroundScreen = onCloseBackgroundScreen,
                    onConfirmReply = onConfirmReply,
                    onOpenSettings = onOpenSettings,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                )
            }
        } else {
            // Compact Phone / Split-Screen Layout
            if (showCompactHistory) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(TapUseColors.Sidebar)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Task History (${history.size})",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = TapUseColors.TextPrimary
                        )
                        OutlinedButton(
                            onClick = { showCompactHistory = false },
                            border = BorderStroke(1.dp, TapUseColors.BorderStrong),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Text("Back", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    HorizontalDivider(color = TapUseColors.Border)
                    HistorySidebar(
                        history = history,
                        selectedRunId = selectedRunId,
                        parkedStealthSessionId = uiState.parkedStealthSessionId,
                        isRunning = uiState.isRunning,
                        showHeader = false,
                        onNewTask = {
                            onSelectRun(null)
                            showCompactHistory = false
                        },
                        onSelectRun = {
                            onSelectRun(it)
                            showCompactHistory = false
                        },
                        onDeleteRun = onDeleteRun,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            } else {
                MainStage(
                    uiState = uiState,
                    selectedRun = selectedRun,
                    settings = settings,
                    stealthStatus = stealthStatus,
                    driverReady = driverReady,
                    showVisionPreview = showVisionPreview,
                    isWide = false,
                    historyCount = history.size,
                    composerText = composerText,
                    onComposerChange = onComposerChange,
                    onToggleVision = { showVisionPreview = !showVisionPreview },
                    onToggleCompactHistory = { showCompactHistory = true },
                    onNewSession = { onSelectRun(null) },
                    onCycleVoiceLanguage = onCycleVoiceLanguage,
                    onVoiceInput = onVoiceInput,
                    onRunGoal = onRunGoal,
                    onStop = onStop,
                    onCloseBackgroundScreen = onCloseBackgroundScreen,
                    onConfirmReply = onConfirmReply,
                    onOpenSettings = onOpenSettings,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }
}

@Composable
private fun HistorySidebar(
    history: List<TaskRunRecord>,
    selectedRunId: String?,
    parkedStealthSessionId: String?,
    isRunning: Boolean,
    onNewTask: () -> Unit,
    onSelectRun: (String) -> Unit,
    onDeleteRun: (String) -> Unit,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true
) {
    Column(modifier = modifier.padding(14.dp)) {
        if (showHeader) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(TapUseColors.EmeraldSoft)
                            .border(1.dp, TapUseColors.Emerald.copy(alpha = 0.4f), RoundedCornerShape(8.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.AutoAwesome,
                            contentDescription = null,
                            tint = TapUseColors.Emerald,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = "TapUseAI",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = TapUseColors.TextPrimary
                    )
                }
                Surface(
                    onClick = onNewTask,
                    color = TapUseColors.CardElevated,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, TapUseColors.BorderStrong)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.Add, contentDescription = "New Task", tint = TapUseColors.TextPrimary, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("New", style = MaterialTheme.typography.labelSmall, color = TapUseColors.TextPrimary)
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            Text(
                text = "RECENT TASKS",
                style = MaterialTheme.typography.labelSmall,
                color = TapUseColors.TextMuted,
                letterSpacing = 1.sp,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)
            )
        } else {
            Surface(
                onClick = onNewTask,
                color = TapUseColors.EmeraldSoft,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, TapUseColors.Emerald.copy(alpha = 0.35f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, tint = TapUseColors.Emerald, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("New Background Task", style = MaterialTheme.typography.labelLarge, color = TapUseColors.Emerald)
                }
            }
            Spacer(Modifier.height(12.dp))
        }

        if (history.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "Your questions & background runs will appear here.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TapUseColors.TextMuted,
                    modifier = Modifier.padding(16.dp)
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(history, key = { it.id }) { run ->
                    val selected = run.id == selectedRunId
                    HistoryRowItem(
                        run = run,
                        selected = selected,
                        hasLiveScreen = run.id == parkedStealthSessionId,
                        canDelete = !(isRunning && run.status == TaskRunStatus.RUNNING),
                        onClick = { onSelectRun(run.id) },
                        onDelete = { onDeleteRun(run.id) }
                    )
                }
            }
        }
    }
}

@Composable
private fun HistoryRowItem(
    run: TaskRunRecord,
    selected: Boolean,
    hasLiveScreen: Boolean,
    canDelete: Boolean,
    onClick: () -> Unit,
    onDelete: () -> Unit
) {
    val bg = if (selected) TapUseColors.CardElevated else Color.Transparent
    val borderColor = if (selected) TapUseColors.BorderStrong else Color.Transparent
    val turnCount = run.effectiveTurns().size

    Surface(
        onClick = onClick,
        color = bg,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.Top
        ) {
            StatusDot(run.status, modifier = Modifier.padding(top = 4.dp))
            Spacer(Modifier.width(9.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = run.goal,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    color = TapUseColors.TextPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = buildString {
                        append(formatShortTime(maxOf(run.updatedAtMs, run.startedAtMs)))
                        if (turnCount > 1) append(" • ${turnCount} turns")
                        append(" • ${run.steps.size} steps")
                        if (hasLiveScreen) append(" • Live")
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (hasLiveScreen) TapUseColors.Emerald else TapUseColors.TextMuted
                )
            }
            if (selected && canDelete) {
                IconButton(onClick = onDelete, modifier = Modifier.size(26.dp)) {
                    Icon(
                        imageVector = Icons.Default.DeleteOutline,
                        contentDescription = "Delete",
                        tint = TapUseColors.TextMuted,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun MainStage(
    uiState: AgentUiState,
    selectedRun: TaskRunRecord?,
    settings: AgentSettings,
    stealthStatus: StealthDaemonStatus,
    driverReady: Boolean,
    showVisionPreview: Boolean,
    isWide: Boolean,
    historyCount: Int,
    composerText: String,
    onComposerChange: (String) -> Unit,
    onToggleVision: () -> Unit,
    onToggleCompactHistory: () -> Unit,
    onNewSession: () -> Unit,
    onCycleVoiceLanguage: () -> Unit,
    onVoiceInput: () -> Unit,
    onRunGoal: (goal: String, continueRunId: String?) -> Unit,
    onStop: () -> Unit,
    onCloseBackgroundScreen: () -> Unit,
    onConfirmReply: (String?) -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isStealth = settings.executionMode == ExecutionMode.STEALTH_VIRTUAL_DISPLAY
    val isParkedOnSelected = selectedRun != null &&
        uiState.parkedStealthSessionId == selectedRun.id &&
        uiState.virtualDisplayId > 0

    Column(modifier = modifier) {
        // Top minimal header bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!isWide) {
                    Surface(
                        onClick = onToggleCompactHistory,
                        color = TapUseColors.Card,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, TapUseColors.Border)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Default.History, contentDescription = "History", tint = TapUseColors.TextPrimary, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(5.dp))
                            Text("$historyCount", style = MaterialTheme.typography.labelSmall, color = TapUseColors.TextPrimary)
                        }
                    }
                    if (selectedRun != null) {
                        Surface(
                            onClick = onNewSession,
                            color = TapUseColors.CardElevated,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, TapUseColors.BorderStrong)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Default.Add, contentDescription = "New Session", tint = TapUseColors.TextPrimary, modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(3.dp))
                                Text("New", style = MaterialTheme.typography.labelSmall, color = TapUseColors.TextPrimary)
                            }
                        }
                    }
                }

                // Mode & Status Pill
                val (pillBg, pillFg, pillLabel) = if (isStealth) {
                    when {
                        stealthStatus.isReady && uiState.isRunning && uiState.virtualDisplayId > 0 ->
                            Triple(TapUseColors.EmeraldSoft, TapUseColors.Emerald, "Stealth #${uiState.virtualDisplayId}")
                        stealthStatus.isReady && uiState.parkedStealthSessionId != null && uiState.virtualDisplayId > 0 ->
                            Triple(TapUseColors.EmeraldSoft, TapUseColors.Emerald, "Stealth #${uiState.virtualDisplayId} Live")
                        stealthStatus.isReady || stealthStatus.connectionState == StealthConnectionState.ACTIVE ->
                            Triple(TapUseColors.EmeraldSoft, TapUseColors.Emerald, "Stealth uid=2000")
                        stealthStatus.connectionState == StealthConnectionState.CONNECTING ->
                            Triple(TapUseColors.SkySoft, TapUseColors.Sky, "Connecting...")
                        stealthStatus.connectionState == StealthConnectionState.PAIRED_NEEDS_REACTIVATION ->
                            Triple(TapUseColors.AmberSoft, TapUseColors.Amber, "Tap Reactivate (重新激活)")
                        stealthStatus.connectionState == StealthConnectionState.ERROR && stealthStatus.paired ->
                            Triple(TapUseColors.RedSoft, TapUseColors.Red, "ADB Error · Reactivate")
                        stealthStatus.connectionState == StealthConnectionState.ERROR ->
                            Triple(TapUseColors.RedSoft, TapUseColors.Red, "ADB Pair Error")
                        else ->
                            Triple(TapUseColors.AmberSoft, TapUseColors.Amber, "Pair Wireless ADB")
                    }
                } else {
                    if (driverReady) {
                        Triple(TapUseColors.SkySoft, TapUseColors.Sky, "Standard")
                    } else {
                        Triple(TapUseColors.AmberSoft, TapUseColors.Amber, "A11y Off")
                    }
                }

                val context = LocalContext.current
                val pillScope = rememberCoroutineScope()
                Surface(
                    onClick = {
                        if (isStealth && stealthStatus.connectionState == StealthConnectionState.PAIRED_NEEDS_REACTIVATION) {
                            pillScope.launch {
                                val res = ShellServiceBridge.reactivateOverWifi(context)
                                if (res.isFailure) {
                                    onOpenSettings()
                                }
                            }
                        } else {
                            onOpenSettings()
                        }
                    },
                    color = pillBg,
                    shape = RoundedCornerShape(999.dp),
                    border = BorderStroke(1.dp, pillFg.copy(alpha = 0.3f))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(pillFg))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = pillLabel,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = pillFg
                        )
                    }
                }

                Text(
                    text = settings.activeModel(),
                    style = MaterialTheme.typography.labelMedium,
                    color = TapUseColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onToggleVision) {
                    Icon(
                        imageVector = Icons.Default.Visibility,
                        contentDescription = "Toggle Live Screen Preview",
                        tint = if (showVisionPreview) TapUseColors.Emerald else TapUseColors.TextMuted,
                        modifier = Modifier.size(20.dp)
                    )
                }
                IconButton(onClick = onOpenSettings) {
                    Icon(
                        imageVector = Icons.Default.Settings,
                        contentDescription = "Settings",
                        tint = TapUseColors.TextPrimary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }

        HorizontalDivider(color = TapUseColors.Border, thickness = 1.dp)

        // Center Content Area (Hero OR Selected Task Detail)
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            if (selectedRun == null) {
                EmptyHomeHero(
                    isStealth = isStealth,
                    stealthStatus = stealthStatus,
                    driverReady = driverReady,
                    onPickStarter = { prompt -> onRunGoal(prompt, null) },
                    onOpenSettings = onOpenSettings
                )
            } else {
                val isLiveViewing = uiState.isRunning && uiState.activeRunId == selectedRun.id
                TaskDetailView(
                    run = selectedRun,
                    isLive = isLiveViewing,
                    isScreenParkedHere = !isLiveViewing && isParkedOnSelected,
                    parkedDisplayId = uiState.virtualDisplayId,
                    liveStatusBanner = uiState.statusBanner,
                    liveVisionBase64 = if (isLiveViewing || uiState.activeRunId == selectedRun.id) uiState.lastSomImageBase64 else null,
                    pendingQuestion = if (isLiveViewing) uiState.pendingQuestion else null,
                    showVisionPreview = showVisionPreview,
                    driverReady = driverReady,
                    anyTaskRunning = uiState.isRunning,
                    onContinueNow = {
                        onRunGoal(
                            "任务还没完全做完，请检查当前画面和工作记忆，不要重复已完成的步骤，继续把剩下的目标全部完成。",
                            selectedRun.id
                        )
                    },
                    onRerunFresh = { onRunGoal(selectedRun.goal, null) },
                    onStop = onStop,
                    onCloseBackgroundScreen = onCloseBackgroundScreen,
                    onConfirmReply = onConfirmReply
                )
            }
        }

        // Docked Bottom Composer Bar (continues current session if one is selected; starts new session on Home)
        DockedComposerBar(
            text = composerText,
            onTextChange = onComposerChange,
            voiceLanguage = settings.voiceLanguage,
            isStealth = isStealth,
            driverReady = driverReady,
            isRunning = uiState.isRunning,
            continuingSession = selectedRun != null,
            nextTurnNumber = (selectedRun?.effectiveTurns()?.size ?: 0) + 1,
            hasLiveScreenForSession = isParkedOnSelected,
            onNewSession = onNewSession,
            onCycleVoice = onCycleVoiceLanguage,
            onMicClick = onVoiceInput,
            onSend = {
                if (composerText.isNotBlank()) {
                    onRunGoal(composerText, selectedRun?.id)
                    onComposerChange("")
                }
            },
            onStop = onStop
        )
    }
}

@Composable
private fun EmptyHomeHero(
    isStealth: Boolean,
    stealthStatus: StealthDaemonStatus,
    driverReady: Boolean,
    onPickStarter: (String) -> Unit,
    onOpenSettings: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 24.dp, vertical = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.widthIn(max = 560.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(54.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(TapUseColors.EmeraldSoft)
                        .border(1.dp, TapUseColors.Emerald.copy(alpha = 0.4f), RoundedCornerShape(16.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.AutoAwesome,
                        contentDescription = null,
                        tint = TapUseColors.Emerald,
                        modifier = Modifier.size(28.dp)
                    )
                }
                Spacer(Modifier.height(14.dp))
                Text(
                    text = "What should TapUseAI handle?",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = TapUseColors.TextPrimary
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = if (isStealth) {
                        "Runs silently on a hidden background screen — your main screen stays 100% yours."
                    } else {
                        "Autonomous Android agent powered by your own Gemini, Claude, or OpenRouter key."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = TapUseColors.TextSecondary
                )
            }
        }

        if (!driverReady) {
            item {
                val isConnecting = isStealth && stealthStatus.connectionState == StealthConnectionState.CONNECTING
                val needsReactivation = isStealth && stealthStatus.connectionState == StealthConnectionState.PAIRED_NEEDS_REACTIVATION
                val isError = isStealth && stealthStatus.connectionState == StealthConnectionState.ERROR
                val bannerBg = when {
                    isConnecting -> TapUseColors.SkySoft
                    isError -> TapUseColors.RedSoft
                    else -> TapUseColors.AmberSoft
                }
                val bannerFg = when {
                    isConnecting -> TapUseColors.Sky
                    isError -> TapUseColors.Red
                    else -> TapUseColors.Amber
                }
                Surface(
                    onClick = {
                        if (needsReactivation) {
                            scope.launch {
                                val res = ShellServiceBridge.reactivateOverWifi(context)
                                if (res.isFailure) {
                                    onOpenSettings()
                                }
                            }
                        } else {
                            onOpenSettings()
                        }
                    },
                    color = bannerBg,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, bannerFg.copy(alpha = 0.4f)),
                    modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = when {
                                    !isStealth -> "Accessibility driver OFF — tap to enable in Settings"
                                    isConnecting -> "Connecting Wireless Debugging (uid=2000)..."
                                    needsReactivation -> "Tap Reactivate (重新激活) to restore uid=2000 over Wi-Fi"
                                    isError && stealthStatus.paired -> "Wireless ADB error — open Settings to Reactivate (重新激活) or Re-pair"
                                    isError -> "Wireless ADB pairing error — tap to review in Settings"
                                    else -> "Pair Wireless ADB in Settings to enable Stealth uid=2000 mode"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = bannerFg
                            )
                            val err = stealthStatus.lastError
                            if (isStealth && !err.isNullOrBlank()) {
                                Text(
                                    text = err,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TapUseColors.TextSecondary
                                )
                            }
                        }
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = if (needsReactivation) "Reactivate →" else "Settings →",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = bannerFg
                        )
                    }
                }
            }
        }

        item {
            Column(
                modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "QUICK LAUNCH",
                    style = MaterialTheme.typography.labelSmall,
                    color = TapUseColors.TextMuted,
                    letterSpacing = 1.sp
                )
                QUICK_STARTERS.forEach { starter ->
                    Surface(
                        onClick = { if (driverReady) onPickStarter(starter.prompt) },
                        color = TapUseColors.Card,
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, TapUseColors.Border),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(TapUseColors.CardElevated),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = starter.icon,
                                    contentDescription = null,
                                    tint = TapUseColors.Sky,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = starter.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = TapUseColors.TextPrimary
                                )
                                Text(
                                    text = starter.subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TapUseColors.TextSecondary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TaskDetailView(
    run: TaskRunRecord,
    isLive: Boolean,
    isScreenParkedHere: Boolean,
    parkedDisplayId: Int,
    liveStatusBanner: String,
    liveVisionBase64: String?,
    pendingQuestion: String?,
    showVisionPreview: Boolean,
    driverReady: Boolean,
    anyTaskRunning: Boolean,
    onContinueNow: () -> Unit,
    onRerunFresh: () -> Unit,
    onStop: () -> Unit,
    onCloseBackgroundScreen: () -> Unit,
    onConfirmReply: (String?) -> Unit
) {
    val context = LocalContext.current
    val turns = remember(run.turns, run.goal, run.finalSummary, run.errorMessage) { run.effectiveTurns() }
    val showTurnTags = turns.size > 1

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. User Prompt & Metadata Header Card
        item {
            Surface(
                color = TapUseColors.Card,
                shape = RoundedCornerShape(18.dp),
                border = BorderStroke(1.dp, TapUseColors.Border),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        StatusBadge(run.status, liveStatusBanner.takeIf { isLive })
                        if (isLive) {
                            Button(
                                onClick = onStop,
                                colors = ButtonDefaults.buttonColors(containerColor = TapUseColors.Red),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Pause", style = MaterialTheme.typography.labelMedium)
                            }
                        } else if (!anyTaskRunning && driverReady) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Surface(
                                    onClick = onContinueNow,
                                    color = TapUseColors.EmeraldSoft,
                                    shape = RoundedCornerShape(10.dp),
                                    border = BorderStroke(1.dp, TapUseColors.Emerald.copy(alpha = 0.4f))
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(Icons.Default.PlayArrow, contentDescription = null, tint = TapUseColors.Emerald, modifier = Modifier.size(15.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Continue", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = TapUseColors.Emerald)
                                    }
                                }
                                Surface(
                                    onClick = onRerunFresh,
                                    color = TapUseColors.CardElevated,
                                    shape = RoundedCornerShape(10.dp),
                                    border = BorderStroke(1.dp, TapUseColors.BorderStrong)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(Icons.Default.Replay, contentDescription = null, tint = TapUseColors.TextPrimary, modifier = Modifier.size(15.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Fresh", style = MaterialTheme.typography.labelSmall, color = TapUseColors.TextPrimary)
                                    }
                                }
                            }
                        }
                    }

                    Text(
                        text = run.goal,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = TapUseColors.TextPrimary
                    )

                    Text(
                        text = buildString {
                            append(formatFullTime(run.startedAtMs))
                            if (turns.size > 1) append(" • ${turns.size} turns")
                            append(" • ${run.steps.size} steps")
                            if (run.durationSec > 0) append(" • ${run.durationSec}s")
                            if (run.totalTokens > 0) append(" • ${formatTokens(run.totalTokens)} tok")
                            if (run.providerLabel.isNotBlank()) append(" • ${run.providerLabel}")
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = TapUseColors.TextMuted
                    )
                }
            }
        }

        // 1b. Parked Background Display Banner (lets user follow up immediately without rebooting the game/app)
        if (isScreenParkedHere) {
            item {
                Surface(
                    color = TapUseColors.EmeraldSoft,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, TapUseColors.Emerald.copy(alpha = 0.35f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(TapUseColors.Emerald)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "Background Screen #$parkedDisplayId is still alive — type below or tap Continue to keep going right where it left off.",
                                style = MaterialTheme.typography.labelSmall,
                                color = TapUseColors.TextPrimary
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Surface(
                            onClick = onCloseBackgroundScreen,
                            color = TapUseColors.Card,
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(1.dp, TapUseColors.BorderStrong)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Default.Close, contentDescription = "Close screen", tint = TapUseColors.TextSecondary, modifier = Modifier.size(13.dp))
                                Spacer(Modifier.width(3.dp))
                                Text("Close", style = MaterialTheme.typography.labelSmall, color = TapUseColors.TextSecondary)
                            }
                        }
                    }
                }
            }
        }

        // 1c. Follow-up Turns History (shown when session has > 1 turn)
        if (turns.size > 1) {
            item {
                Text(
                    text = "SESSION TURNS (${turns.size})",
                    style = MaterialTheme.typography.labelSmall,
                    color = TapUseColors.TextMuted,
                    letterSpacing = 1.sp
                )
            }
            items(turns, key = { "${run.id}_turn_${it.turnIndex}" }) { turn ->
                SessionTurnCard(turn = turn, isCurrentLiveTurn = isLive && turn.turnIndex == turns.last().turnIndex)
            }
        }

        // 2. Human-in-the-loop confirmation prompt
        if (pendingQuestion != null) {
            item {
                Surface(
                    color = TapUseColors.AmberSoft,
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, TapUseColors.Amber.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Action Confirmation Required", fontWeight = FontWeight.Bold, color = TapUseColors.Amber)
                        Text(pendingQuestion, style = MaterialTheme.typography.bodyMedium, color = TapUseColors.TextPrimary)
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(onClick = { onConfirmReply("Approved, proceed.") }) {
                                Text("Approve & Continue")
                            }
                            OutlinedButton(onClick = { onConfirmReply(null) }) {
                                Text("Cancel")
                            }
                        }
                    }
                }
            }
        }

        // 3. Error Banner (if failed)
        run.errorMessage?.let { err ->
            item {
                Surface(
                    color = TapUseColors.RedSoft,
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, TapUseColors.Red.copy(alpha = 0.4f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(modifier = Modifier.padding(14.dp), verticalAlignment = Alignment.Top) {
                        Icon(Icons.Default.ErrorOutline, contentDescription = null, tint = TapUseColors.Red, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(10.dp))
                        Text(err, style = MaterialTheme.typography.bodySmall, color = TapUseColors.TextPrimary)
                    }
                }
            }
        }

        // 4. Final Summary / Working Memory Deliverable Card
        if (!run.finalSummary.isNullOrBlank() || run.scratchpad.isNotEmpty()) {
            item {
                val combinedCopy = buildString {
                    if (!run.finalSummary.isNullOrBlank()) appendLine(run.finalSummary)
                    if (run.scratchpad.isNotEmpty()) {
                        if (isNotEmpty()) appendLine()
                        run.scratchpad.forEachIndexed { i, note -> appendLine("${i + 1}. $note") }
                    }
                }.trim()

                Surface(
                    color = TapUseColors.Card,
                    shape = RoundedCornerShape(18.dp),
                    border = BorderStroke(1.dp, TapUseColors.Emerald.copy(alpha = 0.35f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (!run.finalSummary.isNullOrBlank()) "Result & Collected Notes" else "Working Memory (${run.scratchpad.size})",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = TapUseColors.Emerald
                            )
                            IconButton(
                                onClick = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(
                                        ClipData.newPlainText(
                                            "TapUseAI Result",
                                            TextFormatter.markdownToCleanPlainText(combinedCopy)
                                        )
                                    )
                                    Toast.makeText(context, "Copied to clipboard", Toast.LENGTH_SHORT).show()
                                },
                                modifier = Modifier.size(30.dp)
                            ) {
                                Icon(Icons.Default.ContentCopy, contentDescription = "Copy", tint = TapUseColors.TextSecondary, modifier = Modifier.size(16.dp))
                            }
                        }

                        run.finalSummary?.takeIf { it.isNotBlank() }?.let { summary ->
                            RichTextBlock(
                                text = summary,
                                baseColor = TapUseColors.TextPrimary
                            )
                        }

                        if (run.scratchpad.isNotEmpty()) {
                            HorizontalDivider(color = TapUseColors.Border)
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                run.scratchpad.forEachIndexed { idx, entry ->
                                    val normalized = entry.trim().let {
                                        if (Regex("^\\d+[.)]\\s+").containsMatchIn(it) || Regex("^[*\\-•]\\s+").containsMatchIn(it)) it
                                        else "${idx + 1}. $it"
                                    }
                                    RichTextBlock(
                                        text = normalized,
                                        baseColor = TapUseColors.TextSecondary
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // 5. Live Hidden Virtual Screen Peek
        if (showVisionPreview && !liveVisionBase64.isNullOrBlank()) {
            item {
                LiveScreenPeekCard(base64Jpeg = liveVisionBase64, isLive = isLive)
            }
        }

        // 6. Clean Step-by-Step Timeline
        if (run.steps.isNotEmpty()) {
            item {
                Text(
                    text = "ACTIVITY TIMELINE (${run.steps.size})",
                    style = MaterialTheme.typography.labelSmall,
                    color = TapUseColors.TextMuted,
                    letterSpacing = 1.sp
                )
            }
            itemsIndexed(
                run.steps.reversed(),
                key = { idx, step -> "${run.id}_${step.stepIndex}_$idx" }
            ) { _, step ->
                TimelineStepRow(step = step, showTurnTag = showTurnTags)
            }
        }
    }
}

@Composable
private fun SessionTurnCard(turn: SessionTurn, isCurrentLiveTurn: Boolean) {
    Surface(
        color = TapUseColors.Card,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(
            1.dp,
            if (isCurrentLiveTurn) TapUseColors.Sky.copy(alpha = 0.45f) else TapUseColors.Border
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Surface(
                    color = if (isCurrentLiveTurn) TapUseColors.SkySoft else TapUseColors.CardElevated,
                    shape = RoundedCornerShape(6.dp)
                ) {
                    Text(
                        text = "Turn ${turn.turnIndex}",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (isCurrentLiveTurn) TapUseColors.Sky else TapUseColors.TextSecondary,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
                Text(
                    text = formatFullTime(turn.startedAtMs),
                    style = MaterialTheme.typography.labelSmall,
                    color = TapUseColors.TextMuted
                )
            }
            Text(
                text = turn.prompt,
                style = MaterialTheme.typography.bodyMedium,
                color = TapUseColors.TextPrimary
            )
            if (!turn.summary.isNullOrBlank()) {
                HorizontalDivider(color = TapUseColors.Border)
                RichTextBlock(
                    text = turn.summary,
                    baseColor = TapUseColors.TextSecondary
                )
            } else if (!turn.errorMessage.isNullOrBlank()) {
                HorizontalDivider(color = TapUseColors.Border)
                Text(
                    text = turn.errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = TapUseColors.Red
                )
            }
        }
    }
}

@Composable
private fun LiveScreenPeekCard(base64Jpeg: String, isLive: Boolean) {
    val bmp = remember(base64Jpeg) {
        runCatching {
            val bytes = Base64.decode(base64Jpeg, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
        }.getOrNull()
    }
    if (bmp != null) {
        Surface(
            color = TapUseColors.Card,
            shape = RoundedCornerShape(18.dp),
            border = BorderStroke(1.dp, TapUseColors.Border),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(if (isLive) TapUseColors.Emerald else TapUseColors.TextMuted)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (isLive) "Live Background Screen" else "Last Captured Frame",
                        style = MaterialTheme.typography.labelMedium,
                        color = TapUseColors.TextSecondary
                    )
                }
                Image(
                    bitmap = bmp,
                    contentDescription = "Hidden screen preview",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 260.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.Black)
                )
            }
        }
    }
}

@Composable
private fun TimelineStepRow(step: StepRecord, showTurnTag: Boolean = false) {
    Surface(
        color = TapUseColors.Card,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, TapUseColors.Border),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.Top) {
            Box(
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(if (step.success) TapUseColors.EmeraldSoft else TapUseColors.RedSoft),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "${step.stepIndex}",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = if (step.success) TapUseColors.Emerald else TapUseColors.Red
                )
            }
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (showTurnTag) {
                        Surface(
                            color = TapUseColors.CardElevated,
                            shape = RoundedCornerShape(5.dp)
                        ) {
                            Text(
                                text = "T${step.turnIndex}",
                                style = MaterialTheme.typography.labelSmall,
                                color = TapUseColors.Sky,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                            )
                        }
                    }
                    Text(
                        text = step.actionSummary,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = TapUseColors.TextPrimary
                    )
                }
                if (step.thought.isNotBlank()) {
                    RichTextBlock(
                        text = step.thought,
                        baseColor = TapUseColors.TextSecondary
                    )
                }
                if (!step.scratchpadDelta.isNullOrBlank()) {
                    RichTextBlock(
                        text = step.scratchpadDelta,
                        baseColor = TapUseColors.Emerald
                    )
                }
                Text(
                    text = step.resultSummary,
                    style = MaterialTheme.typography.labelSmall,
                    color = TapUseColors.TextMuted
                )
            }
        }
    }
}

@Composable
private fun DockedComposerBar(
    text: String,
    onTextChange: (String) -> Unit,
    voiceLanguage: VoiceLanguage,
    isStealth: Boolean,
    driverReady: Boolean,
    isRunning: Boolean,
    continuingSession: Boolean,
    nextTurnNumber: Int,
    hasLiveScreenForSession: Boolean,
    onNewSession: () -> Unit,
    onCycleVoice: () -> Unit,
    onMicClick: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit
) {
    val focusManager = LocalFocusManager.current

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(TapUseColors.Canvas)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (continuingSession && !isRunning) {
            Row(
                modifier = Modifier
                    .widthIn(max = 720.dp)
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(if (hasLiveScreenForSession) TapUseColors.Emerald else TapUseColors.Sky)
                    )
                    Text(
                        text = if (hasLiveScreenForSession) {
                            "Continuing session (Turn $nextTurnNumber) · Live screen active"
                        } else {
                            "Continuing session (Turn $nextTurnNumber)"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (hasLiveScreenForSession) TapUseColors.Emerald else TapUseColors.TextSecondary
                    )
                }
                Text(
                    text = "+ New Session",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = TapUseColors.Sky,
                    modifier = Modifier.clickable(onClick = onNewSession)
                )
            }
        }

        Surface(
            color = TapUseColors.Card,
            shape = RoundedCornerShape(24.dp),
            border = BorderStroke(
                1.dp,
                if (continuingSession && hasLiveScreenForSession) TapUseColors.Emerald.copy(alpha = 0.45f) else TapUseColors.BorderStrong
            ),
            modifier = Modifier
                .widthIn(max = 720.dp)
                .fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Box(modifier = Modifier.weight(1f).padding(vertical = 6.dp)) {
                    if (text.isEmpty()) {
                        Text(
                            text = when {
                                continuingSession -> "Continue this session (add follow-up)..."
                                isStealth -> "Ask TapUseAI to run in background..."
                                else -> "Tell TapUseAI what to do..."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = TapUseColors.TextMuted
                        )
                    }
                    BasicTextField(
                        value = text,
                        onValueChange = onTextChange,
                        enabled = !isRunning,
                        textStyle = TextStyle(
                            color = TapUseColors.TextPrimary,
                            fontSize = 15.sp,
                            lineHeight = 20.sp
                        ),
                        cursorBrush = SolidColor(TapUseColors.Emerald),
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                // Bilingual Voice Selector Pill
                Surface(
                    onClick = onCycleVoice,
                    color = TapUseColors.CardElevated,
                    shape = RoundedCornerShape(999.dp),
                    border = BorderStroke(1.dp, TapUseColors.Border)
                ) {
                    Text(
                        text = voiceLanguage.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = TapUseColors.TextSecondary,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                    )
                }

                IconButton(onClick = onMicClick, enabled = !isRunning, modifier = Modifier.size(38.dp)) {
                    Icon(
                        imageVector = Icons.Default.Mic,
                        contentDescription = "Voice Input",
                        tint = TapUseColors.Sky,
                        modifier = Modifier.size(20.dp)
                    )
                }

                if (isRunning) {
                    Surface(
                        onClick = onStop,
                        color = TapUseColors.Red,
                        shape = CircleShape,
                        modifier = Modifier.size(40.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.Stop, contentDescription = "Stop", tint = Color.White, modifier = Modifier.size(20.dp))
                        }
                    }
                } else {
                    val canSend = text.isNotBlank() && driverReady
                    Surface(
                        onClick = {
                            if (canSend) {
                                focusManager.clearFocus()
                                onSend()
                            }
                        },
                        color = if (canSend) TapUseColors.Emerald else TapUseColors.CardElevated,
                        shape = CircleShape,
                        modifier = Modifier.size(40.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.Send,
                                contentDescription = "Run",
                                tint = if (canSend) Color(0xFF042F2E) else TapUseColors.TextMuted,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusDot(status: TaskRunStatus, modifier: Modifier = Modifier) {
    val (icon, tint) = when (status) {
        TaskRunStatus.RUNNING -> Icons.Default.AutoAwesome to TapUseColors.Sky
        TaskRunStatus.COMPLETED -> Icons.Default.CheckCircle to TapUseColors.Emerald
        TaskRunStatus.STOPPED -> Icons.Default.PauseCircleOutline to TapUseColors.Amber
        TaskRunStatus.ERROR -> Icons.Default.ErrorOutline to TapUseColors.Red
    }
    Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = modifier.size(15.dp))
}

@Composable
private fun StatusBadge(status: TaskRunStatus, liveText: String?) {
    val (bg, fg, label) = when (status) {
        TaskRunStatus.RUNNING -> Triple(TapUseColors.SkySoft, TapUseColors.Sky, liveText ?: "Running...")
        TaskRunStatus.COMPLETED -> Triple(TapUseColors.EmeraldSoft, TapUseColors.Emerald, "Completed")
        TaskRunStatus.STOPPED -> Triple(TapUseColors.AmberSoft, TapUseColors.Amber, "Stopped")
        TaskRunStatus.ERROR -> Triple(TapUseColors.RedSoft, TapUseColors.Red, "Failed")
    }
    Surface(
        color = bg,
        shape = RoundedCornerShape(999.dp),
        border = BorderStroke(1.dp, fg.copy(alpha = 0.35f))
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }
}

private fun formatShortTime(tsMs: Long): String {
    val diffSec = ((System.currentTimeMillis() - tsMs) / 1000L).coerceAtLeast(0L)
    return when {
        diffSec < 60 -> "Just now"
        diffSec < 3600 -> "${diffSec / 60}m ago"
        else -> SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(tsMs))
    }
}

private fun formatFullTime(tsMs: Long): String {
    return SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(tsMs))
}

private fun formatTokens(tokens: Int): String {
    return if (tokens >= 1000) String.format(Locale.US, "%.1fk", tokens / 1000f) else "$tokens"
}
