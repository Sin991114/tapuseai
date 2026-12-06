package com.tapuseai.service

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import com.tapuseai.execution.ActionExecutor
import com.tapuseai.perception.ScreenObserver
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Core Android AccessibilityService providing popup-free screenshots,
 * multi-window Android UI tree reading, and gesture/text execution.
 */
class TapUseAccessibilityService : AccessibilityService() {

    lateinit var observer: ScreenObserver
        private set

    lateinit var executor: ActionExecutor
        private set

    override fun onServiceConnected() {
        super.onServiceConnected()
        observer = ScreenObserver(this)
        executor = ActionExecutor(this)
        _instance = this
        _isConnected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Perception is pull-based on demand in Observe -> Think -> Act loop
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        if (_instance === this) {
            _instance = null
            _isConnected.value = false
        }
        super.onDestroy()
    }

    companion object {
        @Volatile
        private var _instance: TapUseAccessibilityService? = null

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        fun current(): TapUseAccessibilityService? = _instance
    }
}
