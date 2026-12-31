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
    private var lastStatus: TaskStatus? = null
    private var lastLabel: String? = null
    private var lastStepBadge: String? = null
    private var lastDotColor: Int = 0
    private var lastPauseRes: Int = 0
    private var lastPauseVisible: Boolean = true
    private var dismissedTerminalTaskId: String? = null

    fun start() {
        stop()
        // Re-sync actual view visibility so pause/resume never leaves isShown stale.
        isShown = pillRoot.visibility == View.VISIBLE && pillRoot.alpha > 0.5f
        lastStatus = null
        lastLabel = null
        lastStepBadge = null
        lastDotColor = 0
        lastPauseRes = 0
        lastPauseVisible = true

        pillRoot.setOnClickListener { onOpenAgent() }
        pauseBtn.setOnClickListener {
            val status = runner.uiState.value.status
            when (status) {
                TaskStatus.PAUSED, TaskStatus.AWAITING_SHIZUKU -> runner.resumeTask()
                TaskStatus.FAILED -> runner.retryLastStep()
                else -> runner.pauseTask()
            }
        }
        stopBtn.setOnClickListener {
            val task = runner.uiState.value.task
            val status = runner.uiState.value.status
            if (status == TaskStatus.COMPLETED || status == TaskStatus.FAILED || status == TaskStatus.CANCELLED) {
                dismissedTerminalTaskId = task?.id
                animateVisibility(false)
                stopPulse()
            } else {
                runner.stopTask()
            }
        }

        val s = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = s
        s.launch {
            runner.uiState.collect { state ->
                val task = state.task
                val status = state.status
                val isTerminalDismissed = task != null &&
                    (status == TaskStatus.COMPLETED || status == TaskStatus.FAILED) &&
                    task.id == dismissedTerminalTaskId
                if (status.isActive || status == TaskStatus.PAUSED) {
                    dismissedTerminalTaskId = null
                }

                val visible = !isTerminalDismissed && (
                    status.isActive ||
                    status == TaskStatus.PAUSED ||
                    status == TaskStatus.FAILED ||
                    status == TaskStatus.COMPLETED
                )
                animateVisibility(visible)
                if (!visible) {
                    stopPulse()
                    lastStatus = status
                    return@collect
                }

                val stepCount = task?.steps?.size ?: 0
                val maxSteps = task?.maxSteps ?: state.config.maxSteps
                val lastAction = task?.steps?.lastOrNull()?.actionName
                    ?.lowercase()?.replace('_', ' ')

                val nextBadge = if (maxSteps > 0) "$stepCount/$maxSteps" else "#$stepCount"
                val nextLabel = state.transientStatus?.takeIf { it.isNotBlank() } ?: when (status) {
                    TaskStatus.PLANNING -> "Planning…"
                    TaskStatus.RUNNING -> lastAction?.replaceFirstChar { it.uppercase() } ?: "Running…"
                    TaskStatus.AWAITING_APPROVAL -> "Needs approval"
                    TaskStatus.AWAITING_SHIZUKU -> "Needs Shizuku"
                    TaskStatus.PAUSED -> "Paused"
                    TaskStatus.FAILED -> "Failed — retry?"
                    TaskStatus.COMPLETED -> "Done"
                    else -> "SkyBrowser AI"
                }

                val nextDotColor = when (status) {
                    TaskStatus.PLANNING -> Color.parseColor("#0070F3")
                    TaskStatus.RUNNING, TaskStatus.COMPLETED -> Color.parseColor("#29BC9B")
                    TaskStatus.AWAITING_APPROVAL,
                    TaskStatus.AWAITING_SHIZUKU,
                    TaskStatus.PAUSED -> Color.parseColor("#F5A623")
                    TaskStatus.FAILED -> Color.parseColor("#FF4D4D")
                    else -> Color.parseColor("#EDEDED")
                }

                if (nextBadge != lastStepBadge) {
                    stepBadge.text = nextBadge
                    lastStepBadge = nextBadge
                }
                if (nextLabel != lastLabel) {
                    label.text = nextLabel
                    lastLabel = nextLabel
                }
                if (nextDotColor != lastDotColor) {
                    dot.backgroundTintList = ColorStateList.valueOf(nextDotColor)
                    lastDotColor = nextDotColor
                }

                if (status == TaskStatus.PLANNING || status == TaskStatus.RUNNING) {
                    startPulse()
                } else {
                    stopPulse()
                }

                val nextPauseVisible = status != TaskStatus.COMPLETED
                if (nextPauseVisible != lastPauseVisible) {
                    pauseBtn.visibility = if (nextPauseVisible) View.VISIBLE else View.GONE
                    lastPauseVisible = nextPauseVisible
                }
                val nextPauseRes = if (
                    status == TaskStatus.PAUSED ||
                    status == TaskStatus.AWAITING_SHIZUKU ||
                    status == TaskStatus.FAILED
                ) {
                    R.drawable.ic_play
                } else {
                    R.drawable.ic_pause
                }
                if (nextPauseRes != lastPauseRes) {
                    pauseBtn.setImageResource(nextPauseRes)
                    lastPauseRes = nextPauseRes
                }
                lastStatus = status
            }
        }
    }

    private fun animateVisibility(show: Boolean) {
        if (show == isShown) {
            // Defend against a cancelled/interrupted prior animation leaving alpha/visibility wrong.
            if (show && (pillRoot.visibility != View.VISIBLE || pillRoot.alpha < 0.99f)) {
                pillRoot.animate().cancel()
                pillRoot.visibility = View.VISIBLE
                pillRoot.alpha = 1f
                pillRoot.translationY = 0f
            } else if (!show && pillRoot.visibility != View.GONE) {
                pillRoot.animate().cancel()
                pillRoot.visibility = View.GONE
                pillRoot.alpha = 0f
            }
            return
        }
        isShown = show
        pillRoot.animate().cancel()
        if (show) {
            if (pillRoot.visibility != View.VISIBLE) {
                pillRoot.alpha = 0f
                pillRoot.translationY = -24f
                pillRoot.visibility = View.VISIBLE
            }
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
        pillRoot.animate().cancel()
        stopPulse()
        scope?.cancel()
        scope = null
    }
}
