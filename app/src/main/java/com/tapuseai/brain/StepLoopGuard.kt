package com.tapuseai.brain

import com.tapuseai.perception.FrameDiffUtils
import com.tapuseai.protocol.AgentAction
import com.tapuseai.protocol.ScreenObservation
import java.util.Locale

/**
 * Deterministic Kotlin-layer anti-loop circuit breaker and anti-premature-finish verifier
 * integrated into [OnDeviceBrain].
 *
 * Uses [FrameDiffUtils.computeChangedCellRatio] over a rolling window of the last 3 steps
 * plus UI/OCR text hashing to:
 * 1. Detect consecutive stagnant steps (< 3% visual screen change) and automatically trip
 *    a strategy-switch circuit breaker (hard-blocking repeated dead actions).
 * 2. Block unverified / zero-evidence verbal `finish` calls (e.g., finishing in the same
 *    batch as a write without observing, finishing on Step 1 with an empty screen and 0 actions,
 *    or finishing right after a failed/no-change write action).
 */
class StepLoopGuard(
    private val stagnantChangeThreshold: Float = STAGNANT_CHANGE_THRESHOLD,
    private val stagnantStepsToTrip: Int = STAGNANT_STEPS_TO_TRIP,
    private val maxRollingWindow: Int = MAX_ROLLING_WINDOW
) {

    data class StepSnapshot(
        val stepIndex: Int,
        val lumaFingerprint: IntArray?,
        val uiTextHash: String,
        val hasStructuredUi: Boolean,
        val actionSignatures: List<String>,
        val hadWriteOrMutatingAction: Boolean,
        val hadStrictWriteAction: Boolean,
        val allSucceeded: Boolean
    )

    data class ObservationAssessment(
        val visualChangeRatio: Float?,
        val uiTextChanged: Boolean,
        val isStagnant: Boolean,
        val consecutiveStagnantSteps: Int,
        val circuitBreakerTripped: Boolean,
        val promptAlert: String?
    )

    sealed class ActionGateDecision {
        data object Allowed : ActionGateDecision()
        data class HardBlocked(val reason: String, val shouldEscalateToUser: Boolean) : ActionGateDecision()
    }

    sealed class FinishGateDecision {
        data object Allowed : FinishGateDecision()
        data class Rejected(val reason: String) : FinishGateDecision()
    }

    private val recentSnapshots = ArrayDeque<StepSnapshot>()
    private var pendingPrevObs: ScreenObservation? = null
    private var pendingPrevUiHash: String = ""
    private var pendingPrevHasStructuredUi: Boolean = false

    private var lastActionsExecuted: List<AgentAction> = emptyList()
    private var lastActionsSucceeded: Boolean = true
    private var totalExecutedActionsInTurn: Int = 0
    private var lastStepExecutedDeviceAction: Boolean = false

    var consecutiveStagnantSteps: Int = 0
        private set

    var consecutiveHardBlocks: Int = 0
        private set

    private var consecutiveFinishRejections: Int = 0
    private var lastObservationWasStagnant: Boolean = false
    private var lastVisualChangeRatio: Float? = null
    private var lastStepHadMutatingAction: Boolean = false
    private var lastStepHadStrictWriteAction: Boolean = false
    private var lastStepWasAskUser: Boolean = false

    /**
     * Evaluates a newly captured [observation] against the previous step's frame fingerprint
     * and UI/OCR text hash before invoking the LLM.
     */
    fun onNewObservation(stepIndex: Int, observation: ScreenObservation): ObservationAssessment {
        val currUiHash = computeUiTextHash(observation)
        val currHasStructured = observation.elements.isNotEmpty() || observation.textSnippets.isNotEmpty()

        val prevObs = pendingPrevObs
        var visualRatio: Float? = null
        var uiChanged = true
        var stagnant = lastObservationWasStagnant

        if (lastStepWasAskUser) {
            consecutiveStagnantSteps = 0
            consecutiveHardBlocks = 0
            consecutiveFinishRejections = 0
            lastObservationWasStagnant = false
            lastVisualChangeRatio = null
            lastStepExecutedDeviceAction = false
            lastStepWasAskUser = false
            stagnant = false
        } else if (prevObs != null) {
            val prevFp = prevObs.frameLumaFingerprint?.cells
            val currFp = observation.frameLumaFingerprint?.cells
            uiChanged = currUiHash != pendingPrevUiHash

            val observedUnchanged: Boolean = if (prevFp != null && currFp != null && prevFp.isNotEmpty() && currFp.isNotEmpty()) {
                visualRatio = FrameDiffUtils.computeChangedCellRatio(prevFp, currFp)
                // If structured text changed (e.g. typing a short word in an EditText), treat as real progress
                val textProgress = (currHasStructured || pendingPrevHasStructuredUi) && uiChanged
                visualRatio < stagnantChangeThreshold && !textProgress
            } else if (currHasStructured && pendingPrevHasStructuredUi) {
                // Screenshot disabled: fall back to structured UI/OCR text comparison when non-empty
                !uiChanged && prevObs.targetWindows.map { it.packageName } ==
                    observation.targetWindows.map { it.packageName }
            } else {
                false
            }

            if (lastStepExecutedDeviceAction && lastActionsExecuted.isNotEmpty()) {
                stagnant = observedUnchanged
                if (stagnant) {
                    consecutiveStagnantSteps++
                } else {
                    consecutiveStagnantSteps = 0
                    consecutiveHardBlocks = 0
                }
                lastObservationWasStagnant = stagnant
                lastVisualChangeRatio = visualRatio
            } else {
                // Previous turn executed NO device action (e.g., LLM error retry, circuit-breaker hard-block,
                // or standalone rejected finish). Never falsely increment stagnant count when no action ran,
                // while still clearing stagnation if the screen genuinely transitioned on its own.
                val hasMeasurableDiff = visualRatio != null || (currHasStructured && pendingPrevHasStructuredUi)
                if (hasMeasurableDiff && !observedUnchanged) {
                    consecutiveStagnantSteps = 0
                    consecutiveHardBlocks = 0
                    lastObservationWasStagnant = false
                    lastVisualChangeRatio = visualRatio
                    stagnant = false
                }
            }
        }

        val tripped = consecutiveStagnantSteps >= stagnantStepsToTrip
        val alert = if (tripped) {
            val pctText = lastVisualChangeRatio?.let { String.format(Locale.US, "%.1f%%", it * 100f) } ?: "<3%"
            val lastSig = lastActionsExecuted.joinToString(" -> ") { canonicalActionSignature(it) }
            buildString {
                append("CIRCUIT_BREAKER_TRIPPED: Screen changed only $pctText (< 3%) for $consecutiveStagnantSteps consecutive steps")
                if (lastSig.isNotBlank()) {
                    append(" after [$lastSig]")
                }
                append(". Repeating the same action is HARD-BLOCKED by TapUseAI. ")
                append("You MUST switch strategy now: try a different element, switch between tap_element and tap_xy, scroll in a different direction, press_back, or pause with ask_user if blocked.")
            }
        } else {
            null
        }

        // Keep current observation ready to be paired with whatever action runs on this step
        pendingPrevObs = observation
        pendingPrevUiHash = currUiHash
        pendingPrevHasStructuredUi = currHasStructured

        return ObservationAssessment(
            visualChangeRatio = visualRatio ?: lastVisualChangeRatio,
            uiTextChanged = uiChanged,
            isStagnant = stagnant,
            consecutiveStagnantSteps = consecutiveStagnantSteps,
            circuitBreakerTripped = tripped,
            promptAlert = alert
        )
    }

    /**
     * Marks a step that executed ZERO device actions (LLM retry, hard-blocked repeat, or standalone
     * rejected finish) so the next [onNewObservation] does not falsely count it as another stagnant action.
     */
    fun recordNoActionStep() {
        lastStepExecutedDeviceAction = false
    }

    /**
     * Checks whether the LLM's planned [actions] are allowed under the circuit breaker.
     * When tripped (>= 2 consecutive <3% stagnant steps), repeating an already-attempted
     * action signature from the stagnant window is deterministically hard-blocked.
     */
    fun checkActionAllowed(actions: List<AgentAction>): ActionGateDecision {
        if (consecutiveStagnantSteps < stagnantStepsToTrip) {
            return ActionGateDecision.Allowed
        }
        val nonTerminal = actions.filter {
            val t = it.type.lowercase()
            t != "finish" && t != "ask_user"
        }
        if (nonTerminal.isEmpty()) return ActionGateDecision.Allowed

        val candidateSigs = nonTerminal.map { canonicalActionSignature(it) }
        val stagnantWindowSize = consecutiveStagnantSteps.coerceAtMost(maxRollingWindow)
        val recentActionSigs = recentSnapshots.takeLast(stagnantWindowSize).flatMap { it.actionSignatures }.toSet()
        val repeated = candidateSigs.firstOrNull { it in recentActionSigs }

        if (repeated != null) {
            consecutiveHardBlocks++
            val pctText = lastVisualChangeRatio?.let { String.format(Locale.US, "%.1f%%", it * 100f) } ?: "<3%"
            val escalate = consecutiveHardBlocks >= MAX_HARD_BLOCKS_BEFORE_ESCALATE
            return ActionGateDecision.HardBlocked(
                reason = "Circuit breaker blocked repeated stagnant action '$repeated' " +
                    "(screen changed $pctText < 3% for $consecutiveStagnantSteps consecutive steps). Switch strategy!",
                shouldEscalateToUser = escalate
            )
        }
        return ActionGateDecision.Allowed
    }

    /**
     * Enforces evidence-based `finish` verification (prevents verbal premature stopping).
     */
    fun checkFinishAllowed(
        observation: ScreenObservation,
        sameTurnExecutedActions: List<AgentAction>,
        scratchpadEmpty: Boolean,
        isContinuation: Boolean,
        stepIndex: Int,
        maxSteps: Int,
        goal: String = ""
    ): FinishGateDecision {
        // Rule 1: Never allow finishing in the exact same turn right after a write/mutating action
        // or wait_until without observing the resulting screen first.
        val unobservedAction = sameTurnExecutedActions.firstOrNull {
            isMutatingAction(it.type) || it.type.equals("wait_until", ignoreCase = true)
        }
        if (unobservedAction != null && stepIndex < maxSteps) {
            consecutiveFinishRejections++
            return FinishGateDecision.Rejected(
                "FINISH_REJECTED: Cannot call finish in the same turn as '${unobservedAction.type}' without observing the screen afterward. Re-observe to verify the action actually took effect."
            )
        }

        // Rule 2: Never allow zero-evidence verbal finish on Step 1 of a fresh session
        // when zero actions have been executed and either no app/UI is visible or the goal requires taking action.
        if (!isContinuation &&
            totalExecutedActionsInTurn == 0 &&
            sameTurnExecutedActions.isEmpty() &&
            scratchpadEmpty &&
            stepIndex < maxSteps
        ) {
            val emptyScreen = observation.targetWindows.isEmpty() &&
                observation.elements.isEmpty() &&
                observation.textSnippets.isEmpty()
            if (emptyScreen) {
                consecutiveFinishRejections++
                return FinishGateDecision.Rejected(
                    "FINISH_REJECTED: Zero-evidence premature finish blocked. No target app is visible and zero actions have been executed yet. Open the required app and complete the task before finishing."
                )
            }
            if (goalRequiresDeviceAction(goal) && consecutiveFinishRejections < 1) {
                consecutiveFinishRejections++
                return FinishGateDecision.Rejected(
                    "FINISH_REJECTED: Zero-action Step-1 verbal finish blocked for an action task. Execute the requested app/UI steps and visually verify completion before calling finish."
                )
            }
        }

        // Rule 3: Never allow claiming finish while stuck in an active <3% stagnant loop
        // without first achieving a real screen transition or asking the user.
        if (consecutiveStagnantSteps >= stagnantStepsToTrip && stepIndex < maxSteps) {
            consecutiveFinishRejections++
            return FinishGateDecision.Rejected(
                "FINISH_REJECTED: Cannot finish while circuit breaker is active ($consecutiveStagnantSteps consecutive steps with <3% screen change). Verify completion with a real UI transition or call ask_user."
            )
        }

        // Rule 4: Reject immediate finish right after a failed or no-change write/mutating action
        // (including attempts to bypass via `[wait, finish]`) to force explicit visual verification.
        if (sameTurnExecutedActions.none { isMutatingAction(it.type) } && stepIndex < maxSteps && lastStepHadMutatingAction) {
            if (lastObservationWasStagnant && consecutiveFinishRejections < 1) {
                consecutiveFinishRejections++
                val pct = lastVisualChangeRatio?.let { String.format(Locale.US, "%.1f%%", it * 100f) } ?: "0.0%"
                val writeHint = if (lastStepHadStrictWriteAction) "write/launch" else "mutating"
                return FinishGateDecision.Rejected(
                    "FINISH_REJECTED: Screen showed no change ($pct < 3%) after your previous $writeHint action. Verify on the screenshot that your change actually landed before calling finish."
                )
            }
            if (!lastActionsSucceeded && consecutiveFinishRejections < 1) {
                consecutiveFinishRejections++
                return FinishGateDecision.Rejected(
                    "FINISH_REJECTED: Your previous action failed. Visually verify the screen and recover/complete the step before calling finish, or pause with ask_user if blocked."
                )
            }
        }

        return FinishGateDecision.Allowed
    }

    /**
     * Records the actions executed during [stepIndex] into the rolling 3-step history.
     */
    fun recordStepExecution(
        stepIndex: Int,
        observation: ScreenObservation,
        executedActions: List<AgentAction>,
        allSucceeded: Boolean,
        wasAskUser: Boolean = false
    ) {
        lastStepWasAskUser = wasAskUser
        if (wasAskUser) {
            lastActionsExecuted = emptyList()
            lastActionsSucceeded = true
            lastStepHadMutatingAction = false
            lastStepHadStrictWriteAction = false
            lastStepExecutedDeviceAction = false
            consecutiveFinishRejections = 0
            return
        }

        val sigs = executedActions.map { canonicalActionSignature(it) }
        val hadMutating = executedActions.any { isMutatingAction(it.type) }
        val hadStrictWrite = executedActions.any { isStrictWriteAction(it.type) }

        lastActionsExecuted = executedActions
        lastActionsSucceeded = allSucceeded
        lastStepHadMutatingAction = hadMutating
        lastStepHadStrictWriteAction = hadStrictWrite
        lastStepExecutedDeviceAction = executedActions.isNotEmpty()
        totalExecutedActionsInTurn += executedActions.size
        if (executedActions.isNotEmpty()) {
            consecutiveFinishRejections = 0
        }

        if (recentSnapshots.size >= maxRollingWindow) {
            recentSnapshots.removeFirst()
        }
        recentSnapshots.addLast(
            StepSnapshot(
                stepIndex = stepIndex,
                lumaFingerprint = observation.frameLumaFingerprint?.cells,
                uiTextHash = computeUiTextHash(observation),
                hasStructuredUi = observation.elements.isNotEmpty() || observation.textSnippets.isNotEmpty(),
                actionSignatures = sigs,
                hadWriteOrMutatingAction = hadMutating,
                hadStrictWriteAction = hadStrictWrite,
                allSucceeded = allSucceeded
            )
        )
    }

    fun recentSnapshotCount(): Int = recentSnapshots.size

    companion object {
        const val STAGNANT_CHANGE_THRESHOLD = 0.03f
        const val STAGNANT_STEPS_TO_TRIP = 2
        const val MAX_ROLLING_WINDOW = 3
        const val MAX_HARD_BLOCKS_BEFORE_ESCALATE = 2

        fun isStrictWriteAction(type: String): Boolean = when (type.lowercase()) {
            "type_text", "open_app" -> true
            else -> false
        }

        fun isMutatingAction(type: String): Boolean = when (type.lowercase()) {
            "type_text", "open_app", "tap_element", "tap_xy", "scroll", "press_back", "press_home" -> true
            else -> false
        }

        private val ACTION_GOAL_REGEX = Regex(
            "(?:\\b(?:open|launch|save|write|create|send|reply|tap|click|scroll|claim|complete|play|search|navigate|book|post|delete|toggle|enable|disable)\\b|" +
                "打开|启动|保存|写入|新建|创建|发送|回复|点击|领取|完成|刷|搜索|开启|关闭)",
            RegexOption.IGNORE_CASE
        )

        fun goalRequiresDeviceAction(goal: String): Boolean {
            val trimmed = goal.trim()
            if (trimmed.isEmpty()) return false
            if (trimmed.contains("connection test", ignoreCase = true)) return false
            return ACTION_GOAL_REGEX.containsMatchIn(trimmed)
        }

        /**
         * Canonicalizes an action so near-identical retries (e.g. tapping (502,803) vs (500,800))
         * produce the same signature for loop detection.
         */
        fun canonicalActionSignature(a: AgentAction): String = when (val t = a.type.lowercase()) {
            "tap_element" -> "tap_element:${a.elementId}"
            "tap_xy" -> {
                val qx = ((a.x ?: 0) / 25) * 25
                val qy = ((a.y ?: 0) / 25) * 25
                "tap_xy:$qx,$qy"
            }
            "open_app" -> "open_app:${a.app.orEmpty().trim().lowercase()}"
            "scroll" -> "scroll:${a.direction.orEmpty().trim().lowercase().ifEmpty { "down" }}"
            "type_text" -> "type_text:${a.elementId ?: "focused"}:${a.text.orEmpty().trim().hashCode()}"
            "wait" -> "wait"
            "wait_until" -> "wait_until:${a.anyText.orEmpty().joinToString(",").lowercase()}"
            else -> t
        }

        fun computeUiTextHash(obs: ScreenObservation): String {
            val sb = StringBuilder()
            for (w in obs.targetWindows) {
                sb.append(w.packageName).append('|')
            }
            for (e in obs.elements) {
                sb.append(e.id).append(':').append(e.text).append(':').append(e.contentDesc)
                    .append(':').append(e.boundsNorm.centerX / 20).append(',').append(e.boundsNorm.centerY / 20)
                    .append(';')
            }
            for (s in obs.textSnippets) {
                sb.append(s.text).append(';')
            }
            return sb.toString().hashCode().toString(16)
        }
    }
}
