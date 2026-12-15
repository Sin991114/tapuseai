package com.tapuseai

import android.app.Application
import com.tapuseai.brain.AgentRuntime
import com.tapuseai.stealth.ShellServiceBridge

class TapUseApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AgentRuntime.init(this)
        ShellServiceBridge.init(this)
    }
}
