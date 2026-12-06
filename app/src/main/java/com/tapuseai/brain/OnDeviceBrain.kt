package com.tapuseai.brain

import com.tapuseai.data.AgentSettings
import com.tapuseai.data.SessionTurn
import com.tapuseai.llm.LlmProvider
import com.tapuseai.llm.LlmTurnRequest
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
                            sessionContext = sessionContext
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

                val action = decision.action
                val actionDesc = formatActionShort(action)

                if (action.type.equals("finish", ignoreCase = true)) {
                    val summary = action.message?.takeIf { it.isNotBlank() }
                        ?: scratchpad.joinToString("\n")
                        .ifBlank { "Task completed." }
                    callbacks.onStep(
                        record = StepRecord(
                            stepIndex = globalStep,
                            thought = decision.thought,
                            actionSummary = "finish",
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

                if (action.type.equals("ask_user", ignoreCase = true)) {
                    val question = action.message ?: "Confirm whether to proceed?"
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

                callbacks.onStatus("$stepLabel: $actionDesc")
                val execResult = driver.execute(
                    action = action,
                    observation = observation,
                    preferAdjacentSplit = settings.preferSplitScreen
                )
                history.add(
                    "Step $globalStep: $actionDesc -> ${if (execResult.success) "OK" else "FAIL"} (${execResult.message.take(70)}) | thought: ${decision.thought.take(90)}"
                )

                callbacks.onStep(
                    record = StepRecord(
                        stepIndex = globalStep,
                        thought = decision.thought,
                        actionSummary = actionDesc,
                        resultSummary = execResult.message,
                        success = execResult.success,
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

    private fun formatActionShort(a: com.tapuseai.protocol.AgentAction): String = when (a.type.lowercase()) {
        "open_app" -> "open_app(${a.app})"
        "tap_element" -> "tap([${a.elementId}])"
        "tap_xy" -> "tap_xy(${a.x}, ${a.y})"
        "type_text" -> "type([${a.elementId ?: "focused"}], ${a.text?.length ?: 0} chars)"
        "scroll" -> "scroll(${a.direction ?: "down"})"
        "wait" -> "wait(${a.ms ?: 1200}ms)"
        else -> a.type
    }
}
