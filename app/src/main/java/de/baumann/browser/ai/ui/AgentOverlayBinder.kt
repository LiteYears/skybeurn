package de.baumann.browser.ai.ui

import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import de.baumann.browser.R
import de.baumann.browser.ai.model.TaskStatus
import de.baumann.browser.ai.runtime.AgentTaskRunner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Lightweight lifecycle-safe binder keeping the floating SkyBrowser AI live pill
 * inside BrowserActivity synchronized with the AgentTaskRunner state.
 */
class AgentOverlayBinder(
    private val runner: AgentTaskRunner,
    private val pillRoot: View,
    private val onOpenAgent: () -> Unit
) {
    private val label: TextView = pillRoot.findViewById(R.id.sky_pill_text)
    private val pauseBtn: ImageButton = pillRoot.findViewById(R.id.sky_pill_pause)
    private val stopBtn: ImageButton = pillRoot.findViewById(R.id.sky_pill_stop)
    private var scope: CoroutineScope? = null

    fun start() {
        stop()
        pillRoot.setOnClickListener { onOpenAgent() }
        pauseBtn.setOnClickListener {
            val status = runner.uiState.value.status
            if (status == TaskStatus.PAUSED || status == TaskStatus.AWAITING_SHIZUKU) {
                runner.resumeTask()
            } else {
                runner.pauseTask()
            }
        }
        stopBtn.setOnClickListener { runner.stopTask() }

        val s = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = s
        s.launch {
            runner.uiState.collect { state ->
                val status = state.status
                val visible = status.isActive || status == TaskStatus.PAUSED
                pillRoot.visibility = if (visible) View.VISIBLE else View.GONE
                if (!visible) return@collect

                val stepCount = state.task?.steps?.size ?: 0
                val maxSteps = state.task?.maxSteps ?: state.config.maxSteps
                label.text = when (status) {
                    TaskStatus.PLANNING -> "AI planning ($stepCount/$maxSteps)…"
                    TaskStatus.RUNNING -> "AI running step ${stepCount + 1}/$maxSteps…"
                    TaskStatus.AWAITING_APPROVAL -> "AI needs approval"
                    TaskStatus.AWAITING_SHIZUKU -> "AI needs Shizuku"
                    TaskStatus.PAUSED -> "AI paused ($stepCount steps)"
                    else -> "SkyBrowser AI"
                }
                pauseBtn.setImageResource(
                    if (status == TaskStatus.PAUSED || status == TaskStatus.AWAITING_SHIZUKU) {
                        R.drawable.ic_play
                    } else {
                        R.drawable.ic_pause
                    }
                )
            }
        }
    }

    fun stop() {
        scope?.cancel()
        scope = null
    }
}
