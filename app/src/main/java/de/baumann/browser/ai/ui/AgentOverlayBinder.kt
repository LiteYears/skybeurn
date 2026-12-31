package de.baumann.browser.ai.ui

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.res.ColorStateList
import android.graphics.Color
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
 * Lifecycle-safe binder keeping the floating SkyBrowser AI live pill synchronized
 * with [AgentTaskRunner] state, including a pulsing status dot, monospace step badge,
 * and smooth entrance/exit transitions.
 */
class AgentOverlayBinder(
    private val runner: AgentTaskRunner,
    private val pillRoot: View,
    private val onOpenAgent: () -> Unit
) {
    private val dot: View = pillRoot.findViewById(R.id.sky_pill_dot)
    private val label: TextView = pillRoot.findViewById(R.id.sky_pill_text)
    private val stepBadge: TextView = pillRoot.findViewById(R.id.sky_pill_step)
    private val pauseBtn: ImageButton = pillRoot.findViewById(R.id.sky_pill_pause)
    private val stopBtn: ImageButton = pillRoot.findViewById(R.id.sky_pill_stop)
    private var scope: CoroutineScope? = null
    private var pulseAnim: ObjectAnimator? = null
    private var isShown = false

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
                animateVisibility(visible)
                if (!visible) {
                    stopPulse()
                    return@collect
                }

                val stepCount = state.task?.steps?.size ?: 0
                val maxSteps = state.task?.maxSteps ?: state.config.maxSteps
                val lastAction = state.task?.steps?.lastOrNull()?.actionName
                    ?.lowercase()?.replace('_', ' ')

                stepBadge.text = if (maxSteps > 0) "$stepCount/$maxSteps" else "#$stepCount"
                label.text = when (status) {
                    TaskStatus.PLANNING -> "Planning…"
                    TaskStatus.RUNNING -> lastAction?.replaceFirstChar { it.uppercase() } ?: "Running…"
                    TaskStatus.AWAITING_APPROVAL -> "Needs approval"
                    TaskStatus.AWAITING_SHIZUKU -> "Needs Shizuku"
                    TaskStatus.PAUSED -> "Paused"
                    else -> "SkyBrowser AI"
                }

                val dotColor = when (status) {
                    TaskStatus.PLANNING -> Color.parseColor("#0070F3")
                    TaskStatus.RUNNING -> Color.parseColor("#29BC9B")
                    TaskStatus.AWAITING_APPROVAL,
                    TaskStatus.AWAITING_SHIZUKU,
                    TaskStatus.PAUSED -> Color.parseColor("#F5A623")
                    else -> Color.parseColor("#EDEDED")
                }
                dot.backgroundTintList = ColorStateList.valueOf(dotColor)

                if (status == TaskStatus.PLANNING || status == TaskStatus.RUNNING) {
                    startPulse()
                } else {
                    stopPulse()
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

    private fun animateVisibility(show: Boolean) {
        if (show == isShown) return
        isShown = show
        if (show) {
            pillRoot.alpha = 0f
            pillRoot.translationY = -24f
            pillRoot.visibility = View.VISIBLE
            pillRoot.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(220L)
                .start()
        } else {
            pillRoot.animate()
                .alpha(0f)
                .translationY(-20f)
                .setDuration(180L)
                .withEndAction {
                    if (!isShown) pillRoot.visibility = View.GONE
                }
                .start()
        }
    }

    private fun startPulse() {
        if (pulseAnim?.isRunning == true) return
        pulseAnim = ObjectAnimator.ofFloat(dot, View.ALPHA, 1f, 0.25f).apply {
            duration = 700L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            start()
        }
    }

    private fun stopPulse() {
        pulseAnim?.cancel()
        pulseAnim = null
        dot.alpha = 1f
    }

    fun stop() {
        stopPulse()
        scope?.cancel()
        scope = null
    }
}
