package com.tapuseai

import android.app.Application
import com.tapuseai.brain.AgentRuntime

class TapUseApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AgentRuntime.init(this)
    }
}
