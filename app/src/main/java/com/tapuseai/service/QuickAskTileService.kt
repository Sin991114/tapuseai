package com.tapuseai.service

import android.app.PendingIntent
import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.service.quicksettings.PendingIntentActivityWrapper
import androidx.core.service.quicksettings.TileServiceCompat
import com.tapuseai.QuickAskActivity
import com.tapuseai.brain.AgentRuntime

/**
 * Android Quick Settings Tile so users can pull down the notification shade
 * from ANY app and launch TapUseAI's translucent Stealth Quick Ask bar in one tap.
 */
class QuickAskTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        val uiState = AgentRuntime.state.value
        tile.label = "TapUseAI"
        tile.subtitle = if (uiState.isRunning) "Running..." else "Stealth Ask"
        tile.state = if (uiState.isRunning) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(this, QuickAskActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val wrapper = PendingIntentActivityWrapper(
            this,
            301,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT,
            false
        )
        TileServiceCompat.startActivityAndCollapse(this, wrapper)
    }
}
