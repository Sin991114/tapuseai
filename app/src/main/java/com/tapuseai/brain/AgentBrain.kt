package com.tapuseai.brain

import com.tapuseai.protocol.ActionResult
import com.tapuseai.protocol.AgentAction
import com.tapuseai.protocol.ScreenObservation

/**
 * Abstracts the physical Android driver so it can be driven interchangeably by:
 * - Phase 1: OnDeviceBrain (local loop calling Gemini / Claude / OpenRouter)
 * - Phase 2: RemoteMacBrain (outbound WebSocket connected to Mac central brain)
 */
interface DeviceDriver {
    suspend fun observe(includeScreenshot: Boolean): ScreenObservation
    suspend fun execute(
        action: AgentAction,
        observation: ScreenObservation,
        preferAdjacentSplit: Boolean
    ): ActionResult

    suspend fun execute(
        action: AgentAction,
        observation: ScreenObservation,
        preferAdjacentSplit: Boolean,
        onProgress: (String) -> Unit
    ): ActionResult = execute(action, observation, preferAdjacentSplit)
}

interface AgentBrain {
    val label: String
    suspend fun run(goal: String)
}
