package com.aurora.agent

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.aurora.agent.service.AgentService
import com.aurora.agent.ui.AuroraApp
import com.aurora.agent.ui.theme.AuroraTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        setContent {
            AuroraTheme {
                AuroraApp()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        AgentService.appVisible = true
        AgentService.cancelApproval(this)
        com.aurora.agent.service.BridgeStarter.start(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        com.aurora.agent.tools.SearchCache.clear()
    }

    override fun onStop() {
        com.aurora.agent.tools.SearchCache.clear()
        AgentService.appVisible = false
        super.onStop()
    }
}
