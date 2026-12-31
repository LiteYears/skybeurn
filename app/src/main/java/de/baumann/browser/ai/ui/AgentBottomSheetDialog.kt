package de.baumann.browser.ai.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.tabs.TabLayout
import de.baumann.browser.R
import de.baumann.browser.ai.model.TaskStatus
import de.baumann.browser.ai.runtime.AgentTaskRunner
import de.baumann.browser.ai.shizuku.ShizukuConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Full-featured live SkyBrowser AI control sheet offering Chat, Activity Timeline,
 * Logs, inline User Approval Gate, Shizuku status pill, and runtime controls.
 */
class AgentBottomSheetDialog(
    private val context: Context,
    private val runner: AgentTaskRunner,
    private val onRequestNotificationPermission: () -> Unit = {}
) {
    private var dialog: BottomSheetDialog? = null
    private var uiScope: CoroutineScope? = null

    fun show() {
        if (dialog?.isShowing == true) return

        val sheet = BottomSheetDialog(context)
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_sky_agent, null)
        sheet.setContentView(view)

        val behavior = sheet.behavior
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
        behavior.skipCollapsed = true
        val maxHeight = (context.resources.displayMetrics.heightPixels * 0.88f).toInt()
        view.layoutParams = view.layoutParams?.apply { height = maxHeight }
            ?: android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, maxHeight)

        // Header views
        val statusText: TextView = view.findViewById(R.id.agent_status_text)
        val shizukuPill: TextView = view.findViewById(R.id.agent_shizuku_pill)
        val settingsBtn: ImageButton = view.findViewById(R.id.agent_btn_settings)
        val closeBtn: ImageButton = view.findViewById(R.id.agent_btn_close)

        // Approval card
        val approvalCard: LinearLayout = view.findViewById(R.id.agent_approval_card)
        val approvalText: TextView = view.findViewById(R.id.agent_approval_text)
        val approveBtn: MaterialButton = view.findViewById(R.id.agent_btn_approve)
        val denyBtn: MaterialButton = view.findViewById(R.id.agent_btn_deny)

        // Control bar
        val controlBar: LinearLayout = view.findViewById(R.id.agent_control_bar)
        val progressBar: ProgressBar = view.findViewById(R.id.agent_progress)
        val controlLabel: TextView = view.findViewById(R.id.agent_control_label)
        val pauseResumeBtn: MaterialButton = view.findViewById(R.id.agent_btn_pause_resume)
        val retryBtn: MaterialButton = view.findViewById(R.id.agent_btn_retry)
        val stopBtn: MaterialButton = view.findViewById(R.id.agent_btn_stop)

        // Tabs & panels
        val tabs: TabLayout = view.findViewById(R.id.agent_tabs)
        val panelChat: LinearLayout = view.findViewById(R.id.agent_panel_chat)
        val panelSteps: LinearLayout = view.findViewById(R.id.agent_panel_steps)
        val panelLogs: LinearLayout = view.findViewById(R.id.agent_panel_logs)

        tabs.addTab(tabs.newTab().setText(R.string.sky_agent_tab_chat))
        tabs.addTab(tabs.newTab().setText(R.string.sky_agent_tab_steps))
        tabs.addTab(tabs.newTab().setText(R.string.sky_agent_tab_logs))
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                panelChat.visibility = if (tab.position == 0) View.VISIBLE else View.GONE
                panelSteps.visibility = if (tab.position == 1) View.VISIBLE else View.GONE
                panelLogs.visibility = if (tab.position == 2) View.VISIBLE else View.GONE
            }
            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) {}
        })

        // Chat panel
        val messagesRv: RecyclerView = view.findViewById(R.id.agent_messages_rv)
        val msgAdapter = ChatMessageAdapter()
        messagesRv.layoutManager = LinearLayoutManager(context).apply { stackFromEnd = true }
        messagesRv.adapter = msgAdapter
        val streamPreview: TextView = view.findViewById(R.id.agent_stream_preview)
        val promptInput: EditText = view.findViewById(R.id.agent_prompt_input)
        val sendBtn: ImageButton = view.findViewById(R.id.agent_btn_send)

        // Quick chips
        val chipInspect: Chip = view.findViewById(R.id.chip_quick_inspect)
        val chipSummarize: Chip = view.findViewById(R.id.chip_quick_summarize)
        val chipApps: Chip = view.findViewById(R.id.chip_quick_apps)
        val chipDevice: Chip = view.findViewById(R.id.chip_quick_device)

        // Steps panel
        val stepsEmpty: TextView = view.findViewById(R.id.agent_steps_empty)
        val stepsRv: RecyclerView = view.findViewById(R.id.agent_steps_rv)
        val stepAdapter = AgentStepAdapter()
        stepsRv.layoutManager = LinearLayoutManager(context)
        stepsRv.adapter = stepAdapter

        // Logs panel
        val logsScroll: ScrollView = view.findViewById(R.id.agent_logs_scroll)
        val logsText: TextView = view.findViewById(R.id.agent_logs_text)
        val copyLogsBtn: MaterialButton = view.findViewById(R.id.agent_btn_copy_logs)
        val clearLogsBtn: MaterialButton = view.findViewById(R.id.agent_btn_clear_logs)

        fun dispatchPrompt(raw: String, autoPeekAllowed: Boolean = true) {
            if (raw.isBlank()) return
            val cfg = runner.uiState.value.config
            if (cfg.enableBackgroundService) {
                onRequestNotificationPermission()
            }
            promptInput.setText("")
            runner.startGoal(raw)
            if (autoPeekAllowed && cfg.autoPeekBrowser && cfg.isConfigured) {
                view.postDelayed({
                    if (dialog?.isShowing == true && runner.uiState.value.status.isActive) {
                        sheet.dismiss()
                    }
                }, 320L)
            }
        }

        // Actions
        settingsBtn.setOnClickListener { AgentSettingsDialog.show(context, runner) }
        closeBtn.setOnClickListener { sheet.dismiss() }
        shizukuPill.setOnClickListener {
            runner.requestShizukuPermission()
            Toast.makeText(context, "Checking Shizuku Binder status…", Toast.LENGTH_SHORT).show()
        }
        approveBtn.setOnClickListener { runner.approvePendingAction() }
        denyBtn.setOnClickListener { runner.denyPendingAction() }
        stopBtn.setOnClickListener { runner.stopTask() }
        retryBtn.setOnClickListener { runner.retryLastStep() }
        pauseResumeBtn.setOnClickListener {
            val status = runner.uiState.value.status
            if (status == TaskStatus.PAUSED || status == TaskStatus.AWAITING_SHIZUKU) {
                runner.resumeTask()
            } else {
                runner.pauseTask()
            }
        }
        sendBtn.setOnClickListener { dispatchPrompt(promptInput.text?.toString().orEmpty()) }
        promptInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                dispatchPrompt(promptInput.text?.toString().orEmpty())
                true
            } else false
        }

        chipInspect.setOnClickListener { runner.inspectCurrentPage() }
        chipSummarize.setOnClickListener { dispatchPrompt("Read this page and summarize its key points clearly.", autoPeekAllowed = false) }
        chipApps.setOnClickListener {
            runner.runDeviceCapabilityDirectly(de.baumann.browser.ai.DeviceCapability.LIST_LAUNCHABLE_APPS)
        }
        chipDevice.setOnClickListener {
            runner.runDeviceCapabilityDirectly(de.baumann.browser.ai.DeviceCapability.GET_DEVICE_INFO)
        }

        copyLogsBtn.setOnClickListener {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("SkyBrowser AI Logs", runner.exportLogsText()))
            Toast.makeText(context, "Logs copied", Toast.LENGTH_SHORT).show()
        }
        clearLogsBtn.setOnClickListener { runner.clearLogs() }

        // Bind live StateFlow
        uiScope?.cancel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        uiScope = scope

        scope.launch {
            runner.uiState.collect { state ->
                val task = state.task
                val status = state.status
                val modelLabel = state.config.model.substringAfterLast('/')
                statusText.text = when (status) {
                    TaskStatus.IDLE -> "Idle · $modelLabel"
                    TaskStatus.PLANNING -> {
                        val nextNum = (task?.steps?.size ?: 0) + 1
                        val max = task?.maxSteps ?: state.config.maxSteps
                        if (max > 0) "Working on #$nextNum/$max…" else "Working on goal (#$nextNum)…"
                    }
                    TaskStatus.RUNNING -> "Executing action…"
                    TaskStatus.AWAITING_APPROVAL -> "Waiting for your approval"
                    TaskStatus.AWAITING_SHIZUKU -> "Waiting for Shizuku permission"
                    TaskStatus.PAUSED -> "Paused · ${task?.steps?.size ?: 0} actions done"
                    TaskStatus.COMPLETED -> "Completed · ${task?.steps?.size ?: 0} actions"
                    TaskStatus.FAILED -> "Failed · tap Retry or edit goal"
                    TaskStatus.CANCELLED -> "Stopped"
                }

                // Shizuku status pill styling
                shizukuPill.text = "Shizuku: ${state.shizukuLabel}"
                val shizukuColor = when (state.shizukuState) {
                    ShizukuConnection.State.READY -> R.color.skySuccess
                    ShizukuConnection.State.BINDER_CONNECTED,
                    ShizukuConnection.State.PERMISSION_REQUIRED -> R.color.skyWarning
                    else -> R.color.skyTextSecondary
                }
                shizukuPill.setTextColor(ContextCompat.getColor(context, shizukuColor))

                // Approval card
                val pending = state.pendingApproval
                if (pending != null) {
                    approvalCard.visibility = View.VISIBLE
                    approvalText.text = "${pending.riskSummary}\nCapability: ${pending.action.capability.name}\n${pending.reason}"
                } else {
                    approvalCard.visibility = View.GONE
                }

                // Control bar
                val showControls = status.isActive || status == TaskStatus.PAUSED || status == TaskStatus.FAILED
                controlBar.visibility = if (showControls) View.VISIBLE else View.GONE
                progressBar.visibility = if (state.isBusy) View.VISIBLE else View.GONE
                controlLabel.text = task?.goal.orEmpty()
                pauseResumeBtn.text = if (status == TaskStatus.PAUSED || status == TaskStatus.AWAITING_SHIZUKU) {
                    context.getString(R.string.sky_agent_resume)
                } else {
                    context.getString(R.string.sky_agent_pause)
                }
                pauseResumeBtn.visibility = if (status == TaskStatus.FAILED) View.GONE else View.VISIBLE
                retryBtn.visibility = if (status == TaskStatus.FAILED) View.VISIBLE else View.GONE

                // Chat list
                msgAdapter.submit(state.messages)
                if (state.messages.isNotEmpty()) {
                    messagesRv.scrollToPosition(state.messages.size - 1)
                }

                // Streaming live thought
                if (state.streamingThought.isNotBlank()) {
                    streamPreview.visibility = View.VISIBLE
                    streamPreview.text = "Thinking: ${state.streamingThought.takeLast(240)}"
                } else {
                    streamPreview.visibility = View.GONE
                }

                // Steps timeline
                val steps = task?.steps.orEmpty()
                stepsEmpty.visibility = if (steps.isEmpty()) View.VISIBLE else View.GONE
                stepAdapter.submit(steps)

                // Logs
                logsText.text = state.logs.joinToString("\n") { "[${it.level}] ${it.tag}: ${it.message}" }
                    .ifBlank { "No diagnostic events yet." }
                logsScroll.post { logsScroll.fullScroll(View.FOCUS_DOWN) }
            }
        }

        sheet.setOnDismissListener {
            uiScope?.cancel()
            uiScope = null
            dialog = null
        }

        dialog = sheet
        sheet.show()
    }
}
