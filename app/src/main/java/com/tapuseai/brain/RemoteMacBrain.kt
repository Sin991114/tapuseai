package com.tapuseai.brain

import com.tapuseai.llm.GeminiProvider
import com.tapuseai.protocol.RemoteRpcEnvelope
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/**
 * Phase 2 Outbound WebSocket Bridge:
 * Connects the Android driver OUTBOUND over 4G/5G/Wi-Fi to a Mac Central Brain
 * (via Tailscale or Cloudflare Worker relay), allowing the Mac to orchestrate
 * multiple phones simultaneously using the exact same DeviceDriver protocol.
 */
class RemoteMacBrain(
    private val deviceId: String,
    private val wsUrl: String,
    private val driver: DeviceDriver,
    private val preferAdjacentSplit: Boolean = true,
    private val onStatus: (String) -> Unit = {}
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = GeminiProvider.defaultClient().newBuilder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private var webSocket: WebSocket? = null

    fun connect() {
        if (wsUrl.isBlank()) {
            onStatus("Remote Mac Brain URL not configured")
            return
        }
        onStatus("Connecting outbound WSS -> $wsUrl")
        val req = Request.Builder().url(wsUrl).build()
        webSocket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                onStatus("Connected to Mac Central Brain ($deviceId)")
            }

            override fun onMessage(ws: WebSocket, text: String) {
                scope.launch { handleRpc(ws, text) }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                onStatus("Remote brain disconnected: ${t.message}")
            }
        })
    }

    private suspend fun handleRpc(ws: WebSocket, payload: String) {
        val env = runCatching { json.decodeFromString(RemoteRpcEnvelope.serializer(), payload) }.getOrNull()
            ?: return
        when (env.method) {
            "ping" -> {
                ws.send(json.encodeToString(RemoteRpcEnvelope(deviceId, env.requestId, "pong")))
            }
            "observe" -> {
                val obs = driver.observe(includeScreenshot = true)
                ws.send(
                    json.encodeToString(
                        RemoteRpcEnvelope(deviceId, env.requestId, "observe_result", observation = obs)
                    )
                )
            }
            "act" -> {
                val action = env.action ?: return
                val obs = driver.observe(includeScreenshot = false)
                val res = driver.execute(action, obs, preferAdjacentSplit)
                ws.send(
                    json.encodeToString(
                        RemoteRpcEnvelope(deviceId, env.requestId, "act_result", result = res)
                    )
                )
            }
        }
    }

    fun disconnect() {
        webSocket?.close(1000, "Client closing")
        webSocket = null
        scope.cancel()
    }
}
