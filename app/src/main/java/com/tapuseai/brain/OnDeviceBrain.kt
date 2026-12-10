package com.tapuseai.brain

import com.tapuseai.data.AgentSettings
import com.tapuseai.data.SessionTurn
import com.tapuseai.llm.LlmProvider
import com.tapuseai.llm.LlmTurnRequest
import com.tapuseai.perception.GameModeUtils
import com.tapuseai.protocol.ActionResult
import com.tapuseai.protocol.AgentAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable

@Serializable
data class StepRecord(
    val stepIndex: Int,
    val thought: String,
    val actionSummary: String,
    val resultSummary: String,
    val success: Boolean,
    val scratchpadDelta: String? = null,
    val promptTokens: Int = 0,
    val outputTokens: Int = 0,
    val turnIndex: Int = 1
)

/**
 * Carries prior turns, working memory, recent action trace, and live-display status
 * when the user sends a follow-up instruction inside an existing session.
 */
data class SessionContinuation(
    val originalGoal: String,
    val previousTurns: List<SessionTurn>,
    val initialScratchpad: List<String>,
    val initialHistory: List<String>,
    val startingStepOffset: Int,
    val turnIndex: Int,
    val initialPromptTokens: Int,
    val initialOutputTokens: Int,
    val liveScreenReused: Boolean,
    val lastActivePackage: String? = null
)

interface BrainCallbacks {
    fun onStatus(banner: String)
    fun onObservation(somBase64: String?, isWideScreen: Boolean, isSplitScreen: Boolean, activeApp: String)
    fun onStep(record: StepRecord, scratchpadSnapshot: List<String>, totalPromptTokens: Int, totalOutputTokens: Int)
    fun onFinished(summary: String)
    fun onError(errorMessage: String)
    suspend fun awaitUserConfirmation(question: String): String?
}

/**
 * Phase 1 On-Device Brain: runs the Observe -> Think -> Scratchpad -> Act loop
 * directly on the Android over 5G/Wi-Fi without needing a PC.
 * Supports multi-turn session continuation on the same live screen.
 */
class OnDeviceBrain(
    private val driver: DeviceDriver,
    private val provider: LlmProvider,
    private val settings: AgentSettings,
    private val callbacks: BrainCallbacks
) : AgentBrain {

    override val label: String = "On-Device (${provider.name})"

    override suspend fun run(goal: String) {
        run(goal, continuation = null)
    }

    suspend fun run(goal: String, continuation: SessionContinuation? = null) {
        val scratchpad = (continuation?.initialScratchpad ?: emptyList()).toMutableList()
        val history = (continuation?.initialHistory ?: emptyList()).toMutableList()
        var totalPromptTokens = continuation?.initialPromptTokens ?: 0
        var totalOutputTokens = continuation?.initialOutputTokens ?: 0
        val stepOffset = continuation?.startingStepOffset ?: 0
        val turnIndex = continuation?.turnIndex ?: 1
        val sessionContext = continuation?.let { buildSessionContext(it) }
        var pendingUserReply: String? = null
        var consecutiveErrors = 0

        try {
            for (turnStep in 1..settings.maxSteps) {
                currentCoroutineContext().ensureActive()
                val globalStep = stepOffset + turnStep
                val stepLabel = if (turnIndex > 1) {
                    "Turn $turnIndex · Step $turnStep/${settings.maxSteps}"
                } else {
                    "Step $turnStep/${settings.maxSteps}"
                }

                callbacks.onStatus("$stepLabel: Observing screen...")
                val observation = driver.observe(includeScreenshot = settings.sendScreenshot)
                val primaryPkg = observation.targetWindows.firstOrNull()?.packageName ?: "TapUseAI"
                callbacks.onObservation(
                    somBase64 = observation.somImageBase64,
                    isWideScreen = observation.isWideScreen,
                    isSplitScreen = observation.isSplitScreen,
                    activeApp = primaryPkg
                )

                currentCoroutineContext().ensureActive()
                val isGameMode = GameModeUtils.isLandscapeGoal(goal) ||
                    (continuation != null && GameModeUtils.isLandscapeGoal(continuation.originalGoal)) ||
                    observation.targetWindows.any { GameModeUtils.isLandscapePackage(it.packageName) } ||
                    observation.compactUiPrompt.contains("GAME_MODE")

                callbacks.onStatus("$stepLabel: Thinking (${provider.name})...")

                val turnResult = try {
                    provider.nextDecision(
                        LlmTurnRequest(
                            goal = goal,
                            stepIndex = turnStep,
                            maxSteps = settings.maxSteps,
                            observation = observation,
                            scratchpad = scratchpad.toList(),
                            history = history.toList(),
                            userReply = pendingUserReply,
                            sessionContext = sessionContext,
                            isGameMode = isGameMode
                        )
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    consecutiveErrors++
                    val errMsg = e.message ?: e::class.java.simpleName
                    callbacks.onStep(
                        record = StepRecord(
                            stepIndex = globalStep,
                            thought = "LLM call failed",
                            actionSummary = "retry ($consecutiveErrors/2)",
                            resultSummary = errMsg,
                            success = false,
                            turnIndex = turnIndex
                        ),
                        scratchpadSnapshot = scratchpad.toList(),
                        totalPromptTokens = totalPromptTokens,
                        totalOutputTokens = totalOutputTokens
                    )
                    if (consecutiveErrors >= 2) {
                        callbacks.onError("Model call failed: $errMsg")
                        return
                    }
                    continue
                }

                consecutiveErrors = 0
                pendingUserReply = null
                totalPromptTokens += turnResult.promptTokens
                totalOutputTokens += turnResult.outputTokens

                val decision = turnResult.decision
                val delta = decision.scratchpadAppend?.trim()?.takeIf { it.isNotEmpty() }
                if (delta != null) {
                    scratchpad.add(delta)
                }

                val actionsToRun = decision.resolvedActions()
                val executedDescs = mutableListOf<String>()
                val executedResults = mutableListOf<ActionResult>()
                var terminalFinishAction: AgentAction? = null
                var terminalAskAction: AgentAction? = null

                for ((idx, subAction) in actionsToRun.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val subType = subAction.type.lowercase()
                    if (subType == "finish") {
                        terminalFinishAction = subAction
                        break
                    }
                    if (subType == "ask_user") {
                        terminalAskAction = subAction
                        break
                    }

                    val subDesc = formatActionShort(subAction)
                    val prefix = if (actionsToRun.size > 1) {
                        "$stepLabel [${idx + 1}/${actionsToRun.size}]"
                    } else {
                        stepLabel
                    }
                    callbacks.onStatus("$prefix: $subDesc")

                    val execResult = driver.execute(
                        action = subAction,
                        observation = observation,
                        preferAdjacentSplit = settings.preferSplitScreen,
                        onProgress = { progressMsg ->
                            callbacks.onStatus("$prefix: $progressMsg")
                        }
                    )
                    executedDescs.add(subDesc)
                    executedResults.add(execResult)
                    if (!execResult.success) {
                        break
                    }
                }

                if (terminalFinishAction != null) {
                    val summary = terminalFinishAction.message?.takeIf { it.isNotBlank() }
                        ?: scratchpad.joinToString("\n")
                            .ifBlank { "Task completed." }
                    val summaryAction = if (executedDescs.isNotEmpty()) {
                        "batch(${executedDescs.size + 1}): ${executedDescs.joinToString(" -> ")} -> finish"
                    } else {
                        "finish"
                    }
                    callbacks.onStep(
                        record = StepRecord(
                            stepIndex = globalStep,
                            thought = decision.thought,
                            actionSummary = summaryAction,
                            resultSummary = summary,
                            success = true,
                            scratchpadDelta = delta,
                            promptTokens = turnResult.promptTokens,
                            outputTokens = turnResult.outputTokens,
                            turnIndex = turnIndex
                        ),
                        scratchpadSnapshot = scratchpad.toList(),
                        totalPromptTokens = totalPromptTokens,
                        totalOutputTokens = totalOutputTokens
                    )
                    callbacks.onFinished(summary)
                    return
                }

                if (terminalAskAction != null) {
                    val question = terminalAskAction.message ?: "Confirm whether to proceed?"
                    callbacks.onStep(
                        record = StepRecord(
                            stepIndex = globalStep,
                            thought = decision.thought,
                            actionSummary = "ask_user",
                            resultSummary = question,
                            success = true,
                            scratchpadDelta = delta,
                            promptTokens = turnResult.promptTokens,
                            outputTokens = turnResult.outputTokens,
                            turnIndex = turnIndex
                        ),
                        scratchpadSnapshot = scratchpad.toList(),
                        totalPromptTokens = totalPromptTokens,
                        totalOutputTokens = totalOutputTokens
                    )
                    val reply = callbacks.awaitUserConfirmation(question)
                    if (reply == null) {
                        callbacks.onFinished("Cancelled by user.")
                        return
                    }
                    pendingUserReply = reply
                    history.add("Step $globalStep: asked user '$question' -> user replied '$reply'")
                    continue
                }

                val actionDesc = if (executedDescs.size <= 1) {
                    executedDescs.firstOrNull() ?: formatActionShort(decision.action)
                } else {
                    "batch(${executedDescs.size}): ${executedDescs.joinToString(" -> ")}"
                }
                val allOk = executedResults.isNotEmpty() && executedResults.all { it.success }
                val combinedResultMsg = if (executedResults.size <= 1) {
                    executedResults.firstOrNull()?.message ?: "No action executed"
                } else {
                    executedResults.joinToString(" | ") { r ->
                        "${if (r.success) "OK" else "FAIL"}: ${r.message.take(45)}"
                    }
                }

                history.add(
                    "Step $globalStep: $actionDesc -> ${if (allOk) "OK" else "FAIL"} (${combinedResultMsg.take(80)}) | thought: ${decision.thought.take(70)}"
                )

                callbacks.onStep(
                    record = StepRecord(
                        stepIndex = globalStep,
                        thought = decision.thought,
                        actionSummary = actionDesc,
                        resultSummary = combinedResultMsg,
                        success = allOk,
                        scratchpadDelta = delta,
                        promptTokens = turnResult.promptTokens,
                        outputTokens = turnResult.outputTokens,
                        turnIndex = turnIndex
                    ),
                    scratchpadSnapshot = scratchpad.toList(),
                    totalPromptTokens = totalPromptTokens,
                    totalOutputTokens = totalOutputTokens
                )
            }

            callbacks.onFinished("Reached max steps (${settings.maxSteps}) for Turn $turnIndex. Collected ${scratchpad.size} scratchpad notes. Send a follow-up to continue on this session.")
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            callbacks.onError(e.message ?: e::class.java.simpleName)
        }
    }

    private fun buildSessionContext(c: SessionContinuation): String = buildString {
        appendLine("SESSION_CONTINUATION_CONTEXT (Turn ${c.turnIndex} of the SAME ongoing session):")
        appendLine("ORIGINAL_SESSION_GOAL: ${c.originalGoal}")
        if (c.previousTurns.isNotEmpty()) {
            appendLine("PREVIOUS_TURNS:")
            c.previousTurns.takeLast(5).forEach { t ->
                appendLine("  - Turn ${t.turnIndex} User: ${t.prompt.take(260)}")
                if (!t.summary.isNullOrBlank()) {
                    appendLine("    Turn ${t.turnIndex} Assistant Result: ${t.summary.take(300)}")
                } else if (!t.errorMessage.isNullOrBlank()) {
                    appendLine("    Turn ${t.turnIndex} Ended with Error: ${t.errorMessage.take(200)}")
                }
            }
        }
        if (c.liveScreenReused) {
            appendLine(
                "LIVE_SCREEN_STATE: SAME hidden VirtualDisplay is STILL ACTIVE where the previous turn left off " +
                    "(last app: ${c.lastActivePackage ?: "current screen"}). Inspect the current screenshot first and continue directly from this state — do NOT restart or re-open the app unless it crashed or you need a different app."
            )
        } else if (!c.lastActivePackage.isNullOrBlank()) {
            appendLine(
                "LIVE_SCREEN_STATE: Fresh virtual display created for this follow-up (previous app was ${c.lastActivePackage}). Open it if needed to finish the remaining work."
            )
        }
    }.trim()

    private fun formatActionShort(a: AgentAction): String = when (a.type.lowercase()) {
        "open_app" -> "open_app(${a.app})"
        "tap_element" -> "tap([${a.elementId}])"
        "tap_xy" -> "tap_xy(${a.x}, ${a.y})"
        "type_text" -> "type([${a.elementId ?: "focused"}], ${a.text?.length ?: 0} chars)"
        "scroll" -> "scroll(${a.direction ?: "down"})"
        "wait" -> "wait(${a.ms ?: 1200}ms)"
        "wait_until" -> {
            val targets = a.anyText?.take(2)?.joinToString("/").orEmpty()
            val sec = (a.ms ?: 60_000L) / 1000L
            if (targets.isNotEmpty()) "wait_until([$targets], ${sec}s)" else "wait_until(change, ${sec}s)"
        }
        else -> a.type
    }
}
