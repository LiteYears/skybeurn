package de.baumann.browser.ai.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.tabs.TabLayout
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import de.baumann.browser.R
import de.baumann.browser.ai.model.TaskStatus
import de.baumann.browser.ai.runtime.AgentTaskRunner
import de.baumann.browser.ai.security.VaultAccountSummary
import de.baumann.browser.ai.shizuku.ShizukuConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Full-featured live SkyBrowser AI control sheet offering Chat, Activity Timeline,
 * encrypted Credential Vault (for all websites), Logs, inline User Approval Gate,
 * live status indicator, Shizuku status pill, and runtime controls.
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

        val sheet = BottomSheetDialog(context, R.style.SkyBottomSheetTheme)
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_sky_agent, null)
        sheet.setContentView(view)

        @Suppress("DEPRECATION")
        sheet.window?.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
        )

        val behavior = sheet.behavior
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
        behavior.skipCollapsed = true

        val dp = context.resources.displayMetrics.density
        val initialHeight = (context.resources.displayMetrics.heightPixels * 0.88f).toInt()
        view.layoutParams = view.layoutParams?.apply {
            width = ViewGroup.LayoutParams.MATCH_PARENT
            height = initialHeight
        } ?: ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, initialHeight)

        // Header views
        val statusDot: View = view.findViewById(R.id.agent_status_dot)
        val statusText: TextView = view.findViewById(R.id.agent_status_text)
        val shizukuPill: TextView = view.findViewById(R.id.agent_shizuku_pill)
        val settingsBtn: ImageButton = view.findViewById(R.id.agent_btn_settings)
        val closeBtn: ImageButton = view.findViewById(R.id.agent_btn_close)

        // Approval card
        val approvalCard: LinearLayout = view.findViewById(R.id.agent_approval_card)
        val approvalText: TextView = view.findViewById(R.id.agent_approval_text)
        val approveBtn: MaterialButton = view.findViewById(R.id.agent_btn_approve)
        val denyBtn: MaterialButton = view.findViewById(R.id.agent_btn_deny)

        // Inline Secure Credential Vault prompt card
        val vaultReqCard: LinearLayout = view.findViewById(R.id.agent_vault_request_card)
        val vaultReqHostPill: TextView = view.findViewById(R.id.vault_req_host_pill)
        val vaultReqReason: TextView = view.findViewById(R.id.vault_req_reason)
        val vaultReqDomain: EditText = view.findViewById(R.id.vault_req_domain)
        val vaultReqUsername: EditText = view.findViewById(R.id.vault_req_username)
        val vaultReqPassword: TextInputEditText = view.findViewById(R.id.vault_req_password)
        val vaultReqSaveSwitch: MaterialSwitch = view.findViewById(R.id.vault_req_save_switch)
        val vaultReqError: TextView = view.findViewById(R.id.vault_req_error)
        val vaultReqCancelBtn: MaterialButton = view.findViewById(R.id.vault_req_btn_cancel)
        val vaultReqSubmitBtn: MaterialButton = view.findViewById(R.id.vault_req_btn_submit)

        // Control bar
        val controlBar: LinearLayout = view.findViewById(R.id.agent_control_bar)
        val progressBar: ProgressBar = view.findViewById(R.id.agent_progress)
        val controlLabel: TextView = view.findViewById(R.id.agent_control_label)
        val pauseResumeBtn: MaterialButton = view.findViewById(R.id.agent_btn_pause_resume)
        val retryBtn: MaterialButton = view.findViewById(R.id.agent_btn_retry)
        val stopBtn: MaterialButton = view.findViewById(R.id.agent_btn_stop)

        // Tabs & panels: Chat | Activity | Vault | Logs
        val tabs: TabLayout = view.findViewById(R.id.agent_tabs)
        val panelChat: LinearLayout = view.findViewById(R.id.agent_panel_chat)
        val panelSteps: LinearLayout = view.findViewById(R.id.agent_panel_steps)
        val panelVault: LinearLayout = view.findViewById(R.id.agent_panel_vault)
        val panelLogs: LinearLayout = view.findViewById(R.id.agent_panel_logs)

        tabs.addTab(tabs.newTab().setText(R.string.sky_agent_tab_chat))
        tabs.addTab(tabs.newTab().setText(R.string.sky_agent_tab_steps))
        tabs.addTab(tabs.newTab().setText(R.string.sky_agent_tab_vault))
        tabs.addTab(tabs.newTab().setText(R.string.sky_agent_tab_logs))
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                panelChat.visibility = if (tab.position == 0) View.VISIBLE else View.GONE
                panelSteps.visibility = if (tab.position == 1) View.VISIBLE else View.GONE
                panelVault.visibility = if (tab.position == 2) View.VISIBLE else View.GONE
                panelLogs.visibility = if (tab.position == 3) View.VISIBLE else View.GONE
                if (tab.position == 2) {
                    runner.refreshVaultUi()
                }
            }
            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) {}
        })

        // Chat panel
        val messagesRv: RecyclerView = view.findViewById(R.id.agent_messages_rv)
        val msgAdapter = ChatMessageAdapter()
        val msgLayoutManager = LinearLayoutManager(context).apply { stackFromEnd = true }
        messagesRv.layoutManager = msgLayoutManager
        messagesRv.adapter = msgAdapter
        val streamPreview: TextView = view.findViewById(R.id.agent_stream_preview)
        val quickChipsScroll: HorizontalScrollView = view.findViewById(R.id.agent_quick_chips_scroll)
        val promptInput: EditText = view.findViewById(R.id.agent_prompt_input)
        val sendBtn: ImageButton = view.findViewById(R.id.agent_btn_send)

        // Preserve soft line wrapping while still displaying the keyboard Send action button.
        promptInput.imeOptions = EditorInfo.IME_ACTION_SEND
        promptInput.setRawInputType(
            InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
                InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
        )
        promptInput.isSingleLine = false
        promptInput.maxLines = 4
        promptInput.setHorizontallyScrolling(false)

        // Quick chips
        val chipVault: Chip = view.findViewById(R.id.chip_quick_vault)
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

        // Vault panel
        val vaultCountText: TextView = view.findViewById(R.id.agent_vault_count)
        val vaultAddBtn: MaterialButton = view.findViewById(R.id.agent_vault_btn_add)
        val vaultEmpty: LinearLayout = view.findViewById(R.id.agent_vault_empty)
        val vaultRv: RecyclerView = view.findViewById(R.id.agent_vault_rv)
        val vaultAdapter = VaultEntryAdapter(
            onEdit = { entry -> showVaultEntryDialog(existing = entry, prefillDomain = entry.domain) },
            onDelete = { entry ->
                MaterialAlertDialogBuilder(context)
                    .setTitle("Remove account?")
                    .setMessage("Delete saved credentials for ${entry.label} (${entry.domain}) from this device?")
                    .setNegativeButton(R.string.app_cancel, null)
                    .setPositiveButton("Delete") { _, _ ->
                        runner.deleteVaultEntry(entry.id)
                        Toast.makeText(context, "Removed from Vault", Toast.LENGTH_SHORT).show()
                    }
                    .show()
            }
        )
        vaultRv.layoutManager = LinearLayoutManager(context)
        vaultRv.adapter = vaultAdapter

        // Logs panel
        val logsScroll: ScrollView = view.findViewById(R.id.agent_logs_scroll)
        val logsText: TextView = view.findViewById(R.id.agent_logs_text)
        val copyLogsBtn: MaterialButton = view.findViewById(R.id.agent_btn_copy_logs)
        val clearLogsBtn: MaterialButton = view.findViewById(R.id.agent_btn_clear_logs)

        var lastMessageCount = -1
        var lastLogCount = -1
        var lastImeVisible = false
        var lastVaultReqTimestamp = -1L

        fun clearVaultPromptInputs() {
            vaultReqPassword.setText("")
            vaultReqError.visibility = View.GONE
            vaultReqError.text = ""
        }

        fun scrollMessagesToBottom() {
            val count = msgAdapter.itemCount
            if (count > 0) {
                messagesRv.post {
                    messagesRv.scrollToPosition(count - 1)
                }
            }
        }

        fun applySheetInsets(containerHeight: Int, topInset: Int, navBottom: Int, imeBottom: Int) {
            val effectiveContainerH = if (containerHeight > 0) {
                containerHeight
            } else {
                context.resources.displayMetrics.heightPixels
            }
            val bottomInset = maxOf(imeBottom, navBottom)
            val imeVisible = imeBottom > 0 || (effectiveContainerH < context.resources.displayMetrics.heightPixels * 0.78f)
            val minSheetH = (220f * dp).toInt()
            val topMargin = if (imeVisible) (8f * dp).toInt() else (24f * dp).toInt()
            val availableForContent = (effectiveContainerH - topInset - bottomInset - topMargin)
                .coerceAtLeast(minSheetH)
            val normalCap = (context.resources.displayMetrics.heightPixels * 0.88f).toInt()
            val targetContentH = if (imeVisible) availableForContent else minOf(normalCap, availableForContent)
            val targetTotalH = targetContentH + bottomInset

            val lp = view.layoutParams
            if (lp != null && lp.height != targetTotalH) {
                lp.height = targetTotalH
                view.layoutParams = lp
            }
            if (view.paddingBottom != bottomInset) {
                view.setPadding(0, 0, 0, bottomInset)
            }
            behavior.peekHeight = targetTotalH
            behavior.state = BottomSheetBehavior.STATE_EXPANDED

            // Give chat messages maximum vertical room while typing.
            val nextChipsVisibility = if (imeVisible) View.GONE else View.VISIBLE
            if (quickChipsScroll.visibility != nextChipsVisibility) {
                quickChipsScroll.visibility = nextChipsVisibility
            }

            if (imeVisible && !lastImeVisible) {
                scrollMessagesToBottom()
            }
            lastImeVisible = imeVisible
        }

        fun hideKeyboard() {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
        }

        fun dispatchPrompt(raw: String, autoPeekAllowed: Boolean = true) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return
            val cfg = runner.uiState.value.config
            if (cfg.enableBackgroundService) {
                onRequestNotificationPermission()
            }
            promptInput.setText("")
            hideKeyboard()
            runner.startGoal(trimmed)
            if (autoPeekAllowed && cfg.autoPeekBrowser && cfg.isConfigured) {
                view.postDelayed({
                    if (dialog?.isShowing == true && runner.uiState.value.status.isActive) {
                        sheet.dismiss()
                    }
                }, 320L)
            }
        }

        // Inline Vault request card wiring
        vaultReqSaveSwitch.setOnCheckedChangeListener { _, isChecked ->
            vaultReqSubmitBtn.text = context.getString(
                if (isChecked) R.string.sky_vault_save_continue else R.string.sky_vault_use_once
            )
        }
        vaultReqCancelBtn.setOnClickListener {
            hideKeyboard()
            clearVaultPromptInputs()
            runner.dismissVaultRequest()
        }
        vaultReqSubmitBtn.setOnClickListener {
            val domain = vaultReqDomain.text?.toString().orEmpty()
            val username = vaultReqUsername.text?.toString().orEmpty()
            val password = vaultReqPassword.text?.toString().orEmpty()
            val savePermanently = vaultReqSaveSwitch.isChecked
            val result = runner.submitVaultRequest(
                domain = domain,
                label = "",
                username = username,
                password = password,
                savePermanently = savePermanently
            )
            result.onSuccess { saved ->
                hideKeyboard()
                clearVaultPromptInputs()
                vaultReqUsername.setText("")
                val modeMsg = if (savePermanently) "encrypted in Vault" else "for this session only"
                Toast.makeText(context, "Credentials ready for ${saved.domain} ($modeMsg)", Toast.LENGTH_SHORT).show()
            }.onFailure { err ->
                vaultReqError.text = err.message ?: "Check your credential fields."
                vaultReqError.visibility = View.VISIBLE
            }
        }

        // Vault tab Add button
        vaultAddBtn.setOnClickListener {
            hideKeyboard()
            showVaultEntryDialog(existing = null, prefillDomain = runner.currentActiveHost())
        }

        // Header & runtime actions
        settingsBtn.setOnClickListener {
            hideKeyboard()
            AgentSettingsDialog.show(context, runner)
        }
        closeBtn.setOnClickListener {
            hideKeyboard()
            sheet.dismiss()
        }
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
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                dispatchPrompt(promptInput.text?.toString().orEmpty())
                true
            } else false
        }
        promptInput.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                scrollMessagesToBottom()
            }
        }

        chipVault.setOnClickListener {
            hideKeyboard()
            tabs.getTabAt(2)?.select()
            runner.openManualVaultPrompt()
        }
        chipInspect.setOnClickListener { runner.inspectCurrentPage() }
        chipSummarize.setOnClickListener {
            dispatchPrompt("Read this page and summarize its key points clearly.", autoPeekAllowed = false)
        }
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

        // Ensure fresh host context when opening sheet
        runner.refreshVaultUi()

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
                    TaskStatus.IDLE -> "Ready · $modelLabel"
                    TaskStatus.PLANNING -> {
                        val nextNum = (task?.steps?.size ?: 0) + 1
                        val max = task?.maxSteps ?: state.config.maxSteps
                        if (max > 0) "Step $nextNum/$max · Planning…" else "Step $nextNum · Planning…"
                    }
                    TaskStatus.RUNNING -> "Executing action…"
                    TaskStatus.AWAITING_APPROVAL -> "Waiting for approval"
                    TaskStatus.AWAITING_SHIZUKU -> "Waiting for Shizuku"
                    TaskStatus.PAUSED -> if (state.pendingVaultRequest != null) {
                        "Waiting for Vault credentials"
                    } else {
                        "Paused · ${task?.steps?.size ?: 0} actions"
                    }
                    TaskStatus.COMPLETED -> "Completed · ${task?.steps?.size ?: 0} actions"
                    TaskStatus.FAILED -> "Failed · tap Retry"
                    TaskStatus.CANCELLED -> "Stopped"
                }

                // Live status indicator dot color
                val dotColorRes = when {
                    state.pendingVaultRequest != null -> R.color.skyAccentBlue
                    status == TaskStatus.PLANNING || status == TaskStatus.RUNNING -> R.color.skyAccentBlue
                    status == TaskStatus.AWAITING_APPROVAL || status == TaskStatus.AWAITING_SHIZUKU || status == TaskStatus.PAUSED -> R.color.skyWarning
                    status == TaskStatus.COMPLETED -> R.color.skySuccess
                    status == TaskStatus.FAILED -> R.color.skyError
                    else -> R.color.skyTextMuted
                }
                statusDot.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(ContextCompat.getColor(context, dotColorRes))
                }

                // Shizuku status pill styling
                shizukuPill.text = when (state.shizukuState) {
                    ShizukuConnection.State.READY -> "Shizuku ✓"
                    ShizukuConnection.State.BINDER_CONNECTED,
                    ShizukuConnection.State.PERMISSION_REQUIRED -> "Shizuku !"
                    else -> "Shizuku"
                }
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

                // Inline Credential Vault input card
                val vaultReq = state.pendingVaultRequest
                if (vaultReq != null) {
                    vaultReqCard.visibility = View.VISIBLE
                    if (vaultReq.timestamp != lastVaultReqTimestamp) {
                        lastVaultReqTimestamp = vaultReq.timestamp
                        vaultReqHostPill.text = vaultReq.host.ifBlank { "Any site" }
                        vaultReqHostPill.visibility = if (vaultReq.host.isNotBlank()) View.VISIBLE else View.GONE
                        vaultReqReason.text = vaultReq.reason.ifBlank {
                            "Enter credentials securely for ${vaultReq.host.ifBlank { "this website" }}. Passwords stay encrypted on device and are never sent to the AI."
                        }
                        vaultReqDomain.setText(vaultReq.host)
                        vaultReqPassword.setText("")
                        vaultReqError.visibility = View.GONE
                        vaultReqSaveSwitch.isChecked = true
                        vaultReqSubmitBtn.text = context.getString(R.string.sky_vault_save_continue)
                        if (vaultReq.host.isNotBlank()) {
                            vaultReqUsername.requestFocus()
                        } else {
                            vaultReqDomain.requestFocus()
                        }
                    }
                } else {
                    if (vaultReqCard.visibility == View.VISIBLE) {
                        clearVaultPromptInputs()
                        vaultReqCard.visibility = View.GONE
                    }
                    lastVaultReqTimestamp = -1L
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

                // Chat list — only auto-scroll when new messages arrive
                msgAdapter.submit(state.messages)
                if (state.messages.size != lastMessageCount) {
                    val shouldScroll = lastMessageCount == -1 || state.messages.size > lastMessageCount
                    lastMessageCount = state.messages.size
                    if (shouldScroll) scrollMessagesToBottom()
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

                // Vault tab
                val entries = state.vaultEntries
                val host = state.activeUrlHost
                vaultCountText.text = when {
                    entries.isEmpty() -> "0 saved accounts"
                    entries.size == 1 -> "1 saved account"
                    else -> "${entries.size} saved accounts"
                }
                vaultAddBtn.text = if (host.isNotBlank() && entries.none { it.domain == host }) {
                    context.getString(R.string.sky_vault_add_current_site, host.take(18))
                } else {
                    context.getString(R.string.sky_vault_add_account)
                }
                vaultEmpty.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
                vaultRv.visibility = if (entries.isEmpty()) View.GONE else View.VISIBLE
                vaultAdapter.submit(entries)

                // Logs — update only when log count changed so text selection stays usable
                if (state.logs.size != lastLogCount) {
                    lastLogCount = state.logs.size
                    logsText.text = state.logs.joinToString("\n") { "[${it.level}] ${it.tag}: ${it.message}" }
                        .ifBlank { "No diagnostic events yet." }
                    logsScroll.post { logsScroll.fullScroll(View.FOCUS_DOWN) }
                }
            }
        }

        // Attach inset listener in setOnShowListener so Material BottomSheetDialog cannot overwrite it.
        sheet.setOnShowListener {
            sheet.window?.let { win ->
                WindowCompat.setDecorFitsSystemWindows(win, false)
                win.setNavigationBarColor(ContextCompat.getColor(context, R.color.skySurface))
            }
            val bottomSheet = sheet.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            bottomSheet?.background = ColorDrawable(Color.TRANSPARENT)
            bottomSheet?.setPadding(0, 0, 0, 0)

            val container = sheet.findViewById<View>(com.google.android.material.R.id.container)
            val coordinator = sheet.findViewById<View>(com.google.android.material.R.id.coordinator)
            val insetTarget = coordinator ?: container ?: view

            var lastTopInset = 0
            var lastNavBottom = 0
            var lastImeBottom = 0

            ViewCompat.setOnApplyWindowInsetsListener(insetTarget) { _, insets ->
                val sysTop = insets.getInsets(
                    WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout()
                ).top
                val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
                val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                lastTopInset = sysTop
                lastNavBottom = navBottom
                lastImeBottom = imeBottom
                applySheetInsets(insetTarget.height, sysTop, navBottom, imeBottom)
                WindowInsetsCompat.CONSUMED
            }

            // Fallback listener for older Android builds where adjustResize shrinks container height directly.
            insetTarget.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
                if ((bottom - top) != (oldBottom - oldTop)) {
                    applySheetInsets(bottom - top, lastTopInset, lastNavBottom, lastImeBottom)
                }
            }

            ViewCompat.requestApplyInsets(insetTarget)
        }

        sheet.setOnDismissListener {
            clearVaultPromptInputs()
            hideKeyboard()
            uiScope?.cancel()
            uiScope = null
            dialog = null
        }

        dialog = sheet
        sheet.show()
    }

    private fun showVaultEntryDialog(existing: VaultAccountSummary?, prefillDomain: String) {
        val dlgView = LayoutInflater.from(context).inflate(R.layout.dialog_sky_vault_entry, null)
        val domainInput: TextInputEditText = dlgView.findViewById(R.id.vault_dialog_domain)
        val labelInput: TextInputEditText = dlgView.findViewById(R.id.vault_dialog_label)
        val usernameInput: TextInputEditText = dlgView.findViewById(R.id.vault_dialog_username)
        val passwordLayout: TextInputLayout = dlgView.findViewById(R.id.vault_dialog_password_layout)
        val passwordInput: TextInputEditText = dlgView.findViewById(R.id.vault_dialog_password)
        val errorText: TextView = dlgView.findViewById(R.id.vault_dialog_error)

        if (existing != null) {
            domainInput.setText(existing.domain)
            labelInput.setText(existing.label)
            usernameInput.setText(existing.username)
            passwordLayout.hint = context.getString(R.string.sky_vault_password_keep_hint)
        } else {
            domainInput.setText(prefillDomain)
            passwordLayout.hint = context.getString(R.string.sky_vault_password_hint)
        }

        val alert = MaterialAlertDialogBuilder(context)
            .setTitle(if (existing == null) "Add Vault Account" else "Edit Vault Account")
            .setView(dlgView)
            .setNegativeButton(R.string.app_cancel, null)
            .setPositiveButton("Save", null)
            .create()

        alert.setOnShowListener {
            val saveBtn = alert.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
            saveBtn.setOnClickListener {
                val res = runner.saveVaultEntry(
                    domain = domainInput.text?.toString().orEmpty(),
                    label = labelInput.text?.toString().orEmpty(),
                    username = usernameInput.text?.toString().orEmpty(),
                    password = passwordInput.text?.toString().orEmpty(),
                    existingId = existing?.id
                )
                res.onSuccess { saved ->
                    passwordInput.setText("")
                    Toast.makeText(context, "Saved encrypted login for ${saved.domain}", Toast.LENGTH_SHORT).show()
                    alert.dismiss()
                }.onFailure { err ->
                    errorText.text = err.message ?: "Invalid credential details."
                    errorText.visibility = View.VISIBLE
                }
            }
        }
        alert.setOnDismissListener { passwordInput.setText("") }
        alert.show()
    }
}
