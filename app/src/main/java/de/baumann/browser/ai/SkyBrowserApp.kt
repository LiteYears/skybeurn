package de.baumann.browser.ai

import android.app.Application
import de.baumann.browser.ai.runtime.AgentForegroundService
import de.baumann.browser.ai.runtime.AgentTaskRunner

/**
 * Application scope holder so the SkyBrowser AI Agent runtime persists cleanly
 * across Activity recreation and background foreground-service execution.
 */
class SkyBrowserApp : Application() {

    lateinit var agentRunner: AgentTaskRunner
        private set

    override fun onCreate() {
        super.onCreate()
        AgentForegroundService.ensureChannel(this)
        agentRunner = AgentTaskRunner(this)
    }

    override fun onTerminate() {
        agentRunner.release()
        super.onTerminate()
    }
}
