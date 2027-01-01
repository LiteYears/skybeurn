package de.baumann.browser.ai.runtime

import android.content.Context
import de.baumann.browser.ai.ActionArgumentValidator
import de.baumann.browser.ai.ActionResult
import de.baumann.browser.ai.AgentAction
import de.baumann.browser.ai.DeviceCapabilityPolicy
import de.baumann.browser.ai.HybridActionRouter
import de.baumann.browser.ai.agent.AgentConfigStore
import de.baumann.browser.ai.agent.AiProviderClient
import de.baumann.browser.ai.browser.BrowserAutomationEngine
import de.baumann.browser.ai.browser.BrowserTabBridge
import de.baumann.browser.ai.browser.DomObserver
import de.baumann.browser.ai.model.ActionSurface
import de.baumann.browser.ai.model.AgentConfig
import de.baumann.browser.ai.model.AgentStep
import de.baumann.browser.ai.model.AgentTask
import de.baumann.browser.ai.model.ChatMessage
import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.model.LogEntry
import de.baumann.browser.ai.model.MessageRole
import de.baumann.browser.ai.model.PendingApproval
import de.baumann.browser.ai.model.TaskStatus
import de.baumann.browser.ai.model.VerificationStatus
import de.baumann.browser.ai.shizuku.ShizukuConnection
import de.baumann.browser.ai.shizuku.ShizukuDeviceAgent
import de.baumann.browser.ai.verification.ResultVerifier
import de.baumann.browser.ai.vision.VisionEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

/**
 * Coordinates the full SkyBrowser AI Agent lifecycle:
 * Observe -> Plan one action -> Policy check -> Execute -> Verify -> Checkpoint -> Repeat
 */
class AgentTaskRunner(private val appContext: Context) {

    data class UiState(
        val config: AgentConfig = AgentConfig(),
        val task: AgentTask? = null,
        val messages: List<ChatMessage> = emptyList(),
        val logs: List<LogEntry> = emptyList(),
        val streamingThought: String = "",
        val shizukuState: ShizukuConnection.State = ShizukuConnection.State.UNAVAILABLE,
        val shizukuLabel: String = "Unavailable",
        val shizukuUid: Int = -1,
        val pendingApproval: PendingApproval? = null,
        val pendingVaultRequest: de.baumann.browser.ai.security.PendingVaultRequest? = null,
        val vaultEntries: List<de.baumann.browser.ai.security.VaultAccountSummary> = emptyList(),
        val activeUrlHost: String = "",
        val isTestingConnection: Boolean = false,
        val transientStatus: String? = null
    ) {
        val status: TaskStatus get() = task?.status ?: TaskStatus.IDLE
        val isBusy: Boolean get() = status == TaskStatus.PLANNING || status == TaskStatus.RUNNING
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val configStore = AgentConfigStore(appContext)
    private val checkpointStore = TaskCheckpointStore(File(appContext.filesDir, "skybrowser_agent_state.json"))
    private val domObserver = DomObserver()
    private val stateSynchronizer = de.baumann.browser.ai.browser.BrowserStateSynchronizer()
    private val overlayController = de.baumann.browser.ai.browser.OverlayController()
    private val navigationTracker = de.baumann.browser.ai.browser.TabNavigationTracker()
    private val researchOrchestrator = de.baumann.browser.ai.research.ResearchOrchestrator()
    private val budgetTracker = ExecutionBudgetTracker()
    private val recoveryEngine = RecoveryEngine(overlayController)
    private val pageCache = PageActionCache()
    private val taskPlanner = TaskActionPlanner()
    private val taskMemory = TaskMemoryGuard()
    private val loginAuthTracker = LoginAuthTracker()
    val credentialVault = de.baumann.browser.ai.security.CredentialVault(appContext)
    private val visionEngine = VisionEngine()
    private val ocrEngine = de.baumann.browser.ai.vision.VisionOcrEngine()
    private val verifier = ResultVerifier()
    private val aiClient = AiProviderClient()

    private var tabBridge: BrowserTabBridge? = null
    private var cursorController: de.baumann.browser.ai.ui.CursorController? = null
    private var router: HybridActionRouter? = null
    private var activeJob: Job? = null
    private var pausedFlag = false
    private var approvedActionOnce: AgentAction.Device? = null
    private var activeSessionSecrets: Set<String> = emptySet()
    @Volatile private var lastExtractedContext: String = ""

    val shizukuConnection = ShizukuConnection { nextState ->
        _uiState.update {
            it.copy(
                shizukuState = nextState,
                shizukuLabel = getShizukuStatusLabel(),
                shizukuUid = shizukuConnectionUid()
            )
        }
        log("INFO", "Shizuku", "State -> $nextState (${getShizukuStatusLabel()})")
    }

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    init {
        val config = configStore.load()
        val persisted = checkpointStore.load()
        budgetTracker.config = config.budgetConfig
        researchOrchestrator.restore(persisted.ledger)
        budgetTracker.restore(persisted.ledger?.budgetCounters)
        val introMessages = if (persisted.messages.isEmpty()) {
            listOf(
                ChatMessage(
                    role = MessageRole.SYSTEM,
                    text = "SkyBrowser AI ready. Configure an NVIDIA NIM or OpenAI-compatible API key in Settings, then give me a web or device task."
                )
            )
        } else {
            persisted.messages
        }
        val sanitizedPersistedTask = persisted.task?.let { t ->
            t.copy(goal = de.baumann.browser.ai.security.CredentialRedactor.redactInlineSecrets(t.goal))
        }
        val sanitizedMessages = introMessages.map { m ->
            m.copy(text = de.baumann.browser.ai.security.CredentialRedactor.redactInlineSecrets(m.text))
        }
        if (sanitizedPersistedTask != null && sanitizedPersistedTask.status.isActive) {
            loginAuthTracker.startTask(sanitizedPersistedTask.goal)
            taskPlanner.startTask(sanitizedPersistedTask.goal)
        }
        _uiState.value = UiState(
            config = config,
            task = sanitizedPersistedTask,
            messages = sanitizedMessages,
            shizukuState = shizukuConnection.state,
            shizukuLabel = shizukuConnection.statusLabel(),
            shizukuUid = shizukuConnection.uid(),
            vaultEntries = credentialVault.listSummaries()
        )
        runCatching { shizukuConnection.register() }
        log("INFO", "Runtime", "Initialized SkyBrowser AI Agent runtime")
    }

    private val remotePlaywrightClient = de.baumann.browser.ai.browser.RemotePlaywrightClient(
        endpointProvider = { _uiState.value.config.remotePlaywrightEndpoint },
        apiKeyProvider = { _uiState.value.config.remotePlaywrightApiKey },
        currentUrlProvider = { _uiState.value.task?.activeUrl.orEmpty() }
    )
    @Volatile
    private var lastObservedSnapshotForRouting: DomSnapshot = DomSnapshot()
    @Volatile
    private var nativeScrollExhaustedForRouting: Boolean = false

    fun attachBrowserBridge(bridge: BrowserTabBridge) {
        tabBridge = bridge
        val browserExecutor = BrowserAutomationEngine(
            tabBridge = bridge,
            domObserver = domObserver,
            visionEngine = visionEngine,
            ocrEngine = ocrEngine,
            cursorProvider = { cursorController },
            isCursorEnabled = { _uiState.value.config.showLiveCursor },
            typingSpeedProvider = { _uiState.value.config.typingSpeed },
            onStateInvalidated = { reason -> stateSynchronizer.invalidate(reason) },
            navigationTracker = navigationTracker,
            researchOrchestrator = researchOrchestrator,
            credentialVault = credentialVault
        )
        val deviceExecutor = ShizukuDeviceAgent(appContext, shizukuConnection)
        router = HybridActionRouter(
            shizuku = shizukuConnection,
            browserExecutor = browserExecutor,
            deviceExecutor = deviceExecutor,
            remotePlaywrightExecutor = remotePlaywrightClient,
            surfaceSelector = { action ->
                de.baumann.browser.ai.browser.ExecutionSurfaceSelector.selectSurface(
                    action = action,
                    snapshot = lastObservedSnapshotForRouting,
                    config = _uiState.value.config,
                    crossOriginFailureCount = recoveryEngine.crossOriginFailureCount(),
                    nativeScrollExhausted = nativeScrollExhaustedForRouting
                )
            },
            onSurfaceRouted = { action, selection ->
                log("INFO", "Surface", "Escalated ${action.operation.name} to secondary REMOTE_PLAYWRIGHT (${selection.reason})")
            },
            preExecuteGuard = { action ->
                taskMemory.rejectIfForbidden(action, lastObservedSnapshotForRouting.url)
            }
        )
        log("INFO", "Bridge", "Attached active BrowserTabBridge")
    }

    fun detachBrowserBridge(bridge: BrowserTabBridge) {
        if (tabBridge === bridge) {
            tabBridge = null
        }
    }

    fun attachCursorController(controller: de.baumann.browser.ai.ui.CursorController) {
        cursorController = controller
        val state = _uiState.value
        val status = state.status
        if (state.config.showLiveCursor && (status.isActive || status == TaskStatus.PAUSED)) {
            val label = state.transientStatus ?: when (status) {
                TaskStatus.PLANNING -> "Thinking…"
                TaskStatus.RUNNING -> "Working…"
                TaskStatus.AWAITING_APPROVAL -> "Approval needed"
                TaskStatus.AWAITING_SHIZUKU -> "Needs Shizuku"
                TaskStatus.PAUSED -> "Paused"
                else -> "Ready"
            }
            controller.setStatusLabel(label)
        }
    }

    fun detachCursorController(controller: de.baumann.browser.ai.ui.CursorController) {
        if (cursorController === controller) {
            controller.hide(immediately = true)
            cursorController = null
        }
    }

    fun saveConfig(next: AgentConfig) {
        configStore.save(next)
        budgetTracker.config = next.budgetConfig
        _uiState.update { it.copy(config = next) }
        log("INFO", "Config", "Saved provider=${next.preset.displayName}, model=${next.model}")
    }

    fun testProviderConnection(config: AgentConfig, onResult: (Result<String>) -> Unit) {
        scope.launch {
            _uiState.update { it.copy(isTestingConnection = true) }
            val result = aiClient.testConnection(config)
            _uiState.update { it.copy(isTestingConnection = false) }
            result.onSuccess { msg -> log("INFO", "AI", "Connection check OK: $msg") }
                .onFailure { err -> log("ERROR", "AI", "Connection check failed: ${err.message}") }
            onResult(result)
        }
    }

    fun requestShizukuPermission() {
        log("INFO", "Shizuku", "Requesting Shizuku permission")
        runCatching { shizukuConnection.requestAccess() }
            .onFailure { err -> log("ERROR", "Shizuku", "Request failed: ${err.message}") }
    }

    fun startGoal(rawGoal: String) {
        val trimmed = rawGoal.trim()
        if (trimmed.isEmpty()) return

        // Redact any plaintext passwords/secrets before saving to chat, task state, logs, or checkpoints.
        val redaction = de.baumann.browser.ai.security.CredentialRedactor.redactInlineSecretsWithMatches(trimmed)
        val goal = redaction.sanitizedText
        activeSessionSecrets = redaction.secretsFound

        val config = _uiState.value.config
        addMessage(ChatMessage(role = MessageRole.USER, text = goal))
        if (redaction.hadSecrets) {
            val securityNotice = "Security notice: a password or secret in your task text was redacted from chat history, logs, and saved state. " +
                "Please change any exposed password immediately, sign out other sessions, and enter passwords directly in the browser rather than inside task prompts."
            addMessage(ChatMessage(role = MessageRole.SYSTEM, text = securityNotice))
            log("WARN", "Security", "Redacted inline credential from goal prompt before persistence/logging")
        }

        if (!config.isConfigured) {
            val hint = "Please set your API key and model in SkyBrowser AI Settings (tap the gear icon) before running autonomous tasks."
            addMessage(ChatMessage(role = MessageRole.SYSTEM, text = hint))
            log("WARN", "AI", "Blocked task start: API provider not configured")
            return
        }

        if (tabBridge == null || router == null) {
            addMessage(ChatMessage(role = MessageRole.SYSTEM, text = "Browser engine is still initializing. Try again in a moment."))
            return
        }

        stopCurrentJobOnly()
        pausedFlag = false
        approvedActionOnce = null
        recoveryEngine.reset()
        pageCache.clear()
        taskPlanner.startTask(goal)
        val capSteps = if (config.maxSteps > 0) {
            minOf(config.maxSteps, config.budgetConfig.maxTotalBrowserOperations.takeIf { it > 0 } ?: 24)
        } else {
            24
        }
        val initialUrl = runCatching { tabBridge?.activeWebView()?.url.orEmpty() }.getOrDefault("")
        lastObservedSnapshotForRouting = DomSnapshot()
        taskMemory.startTask(goal, maxSteps = capSteps, initialUrl = initialUrl)
        remotePlaywrightClient.resetSession()
        nativeScrollExhaustedForRouting = false
        lastExtractedContext = ""
        recoveryEngine.navigationProhibited = taskPlanner.constraints.noNavigationAfterLoad
        loginAuthTracker.startTask(goal)
        navigationTracker.reset()
        budgetTracker.config = config.budgetConfig
        budgetTracker.reset()
        researchOrchestrator.startTask(goal)
        stateSynchronizer.invalidate(de.baumann.browser.ai.model.InvalidationReason.INITIAL)
        _uiState.update { it.copy(transientStatus = null, pendingApproval = null, streamingThought = "") }

        val task = AgentTask(
            goal = goal,
            status = TaskStatus.PLANNING,
            maxSteps = config.maxSteps,
            maxRetriesPerStep = config.maxRetriesPerStep
        )
        updateTask(task)
        if (config.showLiveCursor) {
            cursorController?.setStatusLabel("Working…")
        }
        log("INFO", "Task", "Started goal: $goal")
        if (loginAuthTracker.isActive) {
            log("INFO", "LoginAuth", "Login/account-verification workflow active (financial controls guarded; identity check required)")
        }
        launchLoop(task)
    }

    fun pauseTask() {
        pausedFlag = true
        _uiState.update { it.copy(transientStatus = null) }
        if (_uiState.value.config.showLiveCursor) {
            cursorController?.setStatusLabel("Paused")
        }
        val current = _uiState.value.task ?: return
        if (current.status.isActive) {
            val paused = current.copy(status = TaskStatus.PAUSED, updatedAt = System.currentTimeMillis())
            updateTask(paused)
            updateNotification(paused)
            log("INFO", "Task", "Paused by user")
        }
    }

    fun resumeTask() {
        val current = _uiState.value.task ?: return
        if (current.status != TaskStatus.PAUSED && current.status != TaskStatus.AWAITING_SHIZUKU) return
        pausedFlag = false
        _uiState.update { it.copy(transientStatus = null) }
        val resumed = current.copy(status = TaskStatus.PLANNING, updatedAt = System.currentTimeMillis())
        updateTask(resumed)
        if (_uiState.value.config.showLiveCursor) {
            cursorController?.setStatusLabel("Working…")
        }
        log("INFO", "Task", "Resumed by user")
        launchLoop(resumed)
    }

    fun stopTask(reason: String = "Stopped by user.") {
        pausedFlag = false
        approvedActionOnce = null
        activeSessionSecrets = emptySet()
        credentialVault.clearSessionEntries()
        cursorController?.hide(immediately = true)
        stopCurrentJobOnly()
        _uiState.update {
            it.copy(
                pendingApproval = null,
                pendingVaultRequest = null,
                vaultEntries = credentialVault.listSummaries(),
                streamingThought = "",
                transientStatus = null
            )
        }
        val current = _uiState.value.task
        if (current != null && (current.status.isActive || current.status == TaskStatus.PAUSED)) {
            val cancelled = current.copy(
                status = TaskStatus.CANCELLED,
                lastError = reason,
                updatedAt = System.currentTimeMillis()
            )
            updateTask(cancelled)
            addMessage(ChatMessage(role = MessageRole.SYSTEM, text = reason))
        }
        AgentForegroundService.hide(appContext)
        log("INFO", "Task", reason)
    }

    fun approvePendingAction() {
        val pending = _uiState.value.pendingApproval ?: return
        val current = _uiState.value.task ?: return
        approvedActionOnce = pending.action
        _uiState.update { it.copy(pendingApproval = null, transientStatus = null) }
        log("INFO", "Policy", "User approved once: ${pending.action.capability}")
        launchLoop(current.copy(status = TaskStatus.RUNNING, updatedAt = System.currentTimeMillis()), forcedAction = pending.action)
    }

    fun denyPendingAction() {
        val pending = _uiState.value.pendingApproval ?: return
        val current = _uiState.value.task ?: return
        approvedActionOnce = null
        _uiState.update { it.copy(pendingApproval = null, transientStatus = null) }
        val step = AgentStep(
            index = pending.stepIndex,
            surface = ActionSurface.DEVICE,
            actionName = pending.action.capability.name,
            arguments = ActionArgumentValidator.redactSensitiveArgs(pending.action.arguments),
            resultSummary = "Denied by user",
            verificationStatus = VerificationStatus.SKIPPED,
            verificationDetail = "Local confirmation declined"
        )
        val updated = current.copy(
            status = TaskStatus.PAUSED,
            steps = current.steps + step,
            updatedAt = System.currentTimeMillis()
        )
        updateTask(updated)
        if (_uiState.value.config.showLiveCursor) {
            cursorController?.setStatusLabel("Paused")
        }
        addMessage(ChatMessage(role = MessageRole.SYSTEM, text = "Denied ${pending.action.capability.name}. Task paused."))
        log("WARN", "Policy", "User denied ${pending.action.capability}")
        updateNotification(updated)
    }

    fun retryLastStep() {
        val current = _uiState.value.task ?: return
        if (current.status == TaskStatus.FAILED || current.status == TaskStatus.PAUSED) {
            pausedFlag = false
            _uiState.update { it.copy(transientStatus = null) }
            val next = current.copy(status = TaskStatus.PLANNING, lastError = null, updatedAt = System.currentTimeMillis())
            updateTask(next)
            if (_uiState.value.config.showLiveCursor) {
                cursorController?.setStatusLabel("Working…")
            }
            log("INFO", "Task", "Retrying task from step #${current.steps.size + 1}")
            launchLoop(next)
        }
    }

    fun clearHistory() {
        stopCurrentJobOnly()
        cursorController?.hide(immediately = true)
        AgentForegroundService.hide(appContext)
        checkpointStore.clear()
        recoveryEngine.reset()
        pageCache.clear()
        taskPlanner.reset()
        taskMemory.reset()
        lastObservedSnapshotForRouting = DomSnapshot()
        remotePlaywrightClient.resetSession()
        nativeScrollExhaustedForRouting = false
        lastExtractedContext = ""
        navigationTracker.reset()
        budgetTracker.reset()
        researchOrchestrator.clear()
        credentialVault.clearSessionEntries()
        _uiState.update {
            it.copy(
                task = null,
                pendingApproval = null,
                pendingVaultRequest = null,
                vaultEntries = credentialVault.listSummaries(),
                streamingThought = "",
                transientStatus = null,
                messages = listOf(
                    ChatMessage(role = MessageRole.SYSTEM, text = "History cleared. Ready for a new task.")
                )
            )
        }
        log("INFO", "Runtime", "Cleared task history & checkpoints")
    }

    fun currentActiveHost(): String {
        val url = runCatching { tabBridge?.activeWebView()?.url.orEmpty() }.getOrDefault("")
            .ifBlank { _uiState.value.task?.activeUrl.orEmpty() }
        return de.baumann.browser.ai.security.VaultDomainMatcher.extractHost(url)
    }

    fun refreshVaultUi() {
        _uiState.update {
            it.copy(
                vaultEntries = credentialVault.listSummaries(),
                activeUrlHost = currentActiveHost()
            )
        }
    }

    fun saveVaultEntry(
        domain: String,
        label: String,
        username: String,
        password: String,
        existingId: String? = null
    ): Result<de.baumann.browser.ai.security.VaultAccountSummary> {
        val res = credentialVault.saveEntry(domain, label, username, password, existingId)
        res.onSuccess { saved ->
            _uiState.update { it.copy(vaultEntries = credentialVault.listSummaries()) }
            log("INFO", "Vault", "Saved encrypted credentials for ${saved.domain} (${saved.maskedUsername})")
        }
        return res
    }

    fun deleteVaultEntry(id: String) {
        if (credentialVault.deleteEntry(id)) {
            _uiState.update { it.copy(vaultEntries = credentialVault.listSummaries()) }
            log("INFO", "Vault", "Deleted vault entry")
        }
    }

    fun openManualVaultPrompt(hostOverride: String = "") {
        val host = hostOverride.ifBlank { currentActiveHost() }
        _uiState.update {
            it.copy(
                activeUrlHost = host,
                pendingVaultRequest = de.baumann.browser.ai.security.PendingVaultRequest(
                    host = host,
                    field = "password",
                    reason = "Add encrypted credentials for any website. Passwords are stored locally with Android Keystore encryption and never sent to the AI."
                )
            )
        }
    }

    fun submitVaultRequest(
        domain: String,
        label: String,
        username: String,
        password: String,
        savePermanently: Boolean
    ): Result<de.baumann.browser.ai.security.VaultAccountSummary> {
        val result = if (savePermanently) {
            credentialVault.saveEntry(domain, label, username, password)
        } else {
            credentialVault.setOneTimeSessionEntry(domain, label, username, password)
        }
        result.onSuccess { saved ->
            val modeLabel = if (savePermanently) "saved encrypted" else "one-time session"
            _uiState.update {
                it.copy(
                    pendingVaultRequest = null,
                    vaultEntries = credentialVault.listSummaries(),
                    activeUrlHost = saved.domain
                )
            }
            log("INFO", "Vault", "Provided $modeLabel credentials for ${saved.domain} (${saved.maskedUsername})")
            val current = _uiState.value.task
            if (current != null && current.status == TaskStatus.PAUSED) {
                resumeTask()
            }
        }
        return result
    }

    fun dismissVaultRequest() {
        _uiState.update { it.copy(pendingVaultRequest = null) }
    }

    fun clearLogs() {
        _uiState.update { it.copy(logs = emptyList()) }
    }

    fun exportLogsText(): String =
        _uiState.value.logs.joinToString("\n") { "[${it.level}] ${it.tag}: ${it.message}" }

    fun inspectCurrentPage() {
        val bridge = tabBridge ?: return
        scope.launch {
            val snap = domObserver.observe(bridge.activeWebView())
            val summary = "Page snapshot: '${snap.title.ifBlank { snap.url }}'\n" +
                "URL: ${snap.url}\n" +
                "Interactive elements: ${snap.elements.size}\n" +
                "Scroll: ${snap.scrollY}/${snap.maxScrollY}"
            addMessage(ChatMessage(role = MessageRole.SYSTEM, text = summary))
            log("INFO", "DOM", "Manual snapshot: ${snap.elements.size} elements on ${snap.url}")
        }
    }

    fun runDeviceCapabilityDirectly(
        capability: de.baumann.browser.ai.DeviceCapability,
        arguments: Map<String, String> = emptyMap()
    ) {
        val activeRouter = router ?: run {
            addMessage(ChatMessage(role = MessageRole.SYSTEM, text = "Browser engine is still initializing."))
            return
        }
        scope.launch {
            val label = capability.name.lowercase().replace('_', ' ')
            addMessage(ChatMessage(role = MessageRole.USER, text = "Run local Shizuku action: $label"))
            val action = AgentAction.Device(capability = capability, arguments = arguments)
            val started = System.currentTimeMillis()
            val result = activeRouter.execute(action, userConfirmed = false)
            val duration = System.currentTimeMillis() - started
            val summary = when (result) {
                is ActionResult.Success -> result.summary
                is ActionResult.Failed -> "Failed: ${result.reason}"
                is ActionResult.Rejected -> "Rejected: ${result.reason}"
                ActionResult.NeedsShizukuPermission -> "Shizuku permission is required. Tap the Shizuku badge above to grant access."
                ActionResult.NeedsUserConfirmation -> "This action requires explicit approval in the approval banner."
                is ActionResult.NeedsVaultCredentials -> "Enter credentials for '${result.host}' in the Vault prompt."
            }
            val verification = verifier.verify(action, result, DomSnapshot(), DomSnapshot())
            val currentTask = _uiState.value.task ?: AgentTask(
                goal = "Direct device inspection",
                status = TaskStatus.COMPLETED
            )
            val step = AgentStep(
                index = currentTask.steps.size + 1,
                surface = ActionSurface.DEVICE,
                actionName = capability.name,
                arguments = ActionArgumentValidator.redactSensitiveArgs(arguments),
                resultSummary = summary,
                verificationStatus = verification.status,
                verificationDetail = verification.actual,
                durationMs = duration
            )
            updateTask(currentTask.copy(steps = currentTask.steps + step, updatedAt = System.currentTimeMillis()))
            addMessage(ChatMessage(role = MessageRole.AGENT, text = summary, stepId = step.id))
            log(if (result is ActionResult.Success) "INFO" else "WARN", "DEVICE", "Direct ${capability.name}: $summary")
        }
    }

    private fun launchLoop(initialTask: AgentTask, forcedAction: AgentAction.Device? = null) {
        stopCurrentJobOnly()
        activeJob = scope.launch {
            var task = initialTask
            var pendingForced: AgentAction.Device? = forcedAction
            var pendingAutoRecovery: AgentAction.Browser? = null
            var lastAutoRecoverySig: String = ""
            var consecutiveAutoRecoveryCount = 0
            var consecutivePlanErrorCount = 0
            var nudgeWarning: String? = null
            var nextForceToolChoice = false
            var compactRetryMode = false
            var consecutiveTruncations = 0
            var prematureCompleteAttempts = 0
            var lastFailedScrollTarget = ""
            var lastFailureCauseForOcr = de.baumann.browser.ai.model.FailureCause.NONE
            var lastBaseUrlForReset = ""
            val visitedUrls = mutableListOf<String>()
            val retryBackoffsMs = longArrayOf(900L, 1800L, 3000L)

            try {
                while (!pausedFlag && (task.maxSteps <= 0 || task.steps.size < task.maxSteps)) {
                    val activeBridge = tabBridge ?: throw IllegalStateException("Browser tab bridge detached")
                    val activeRouter = router ?: throw IllegalStateException("Action router not initialized")
                    val config = _uiState.value.config

                    task = task.copy(status = TaskStatus.PLANNING, updatedAt = System.currentTimeMillis())
                    updateTask(task)
                    updateNotification(task)

                    val stepIndex = task.steps.size + 1
                    val prevStep = task.steps.lastOrNull()
                    // Always synchronize fresh state when invalidated or stale; keep OCR strictly fallback-only.
                    val syncedState = stateSynchronizer.refresh(
                        webView = activeBridge.activeWebView(),
                        tabBridge = activeBridge,
                        domObserver = domObserver,
                        force = false,
                        ocrEngine = ocrEngine,
                        allowOcr = config.enableOcrGrounding,
                        ocrNeeded = { snap ->
                            de.baumann.browser.ai.browser.OcrFallbackPolicy.shouldAutoRunOcr(
                                snapshot = snap,
                                lastFailureCause = lastFailureCauseForOcr,
                                loginActive = loginAuthTracker.isActive
                            ).shouldRunOcr
                        }
                    )
                    val beforeSnap = syncedState.snapshot
                    lastObservedSnapshotForRouting = beforeSnap
                    val currBaseUrl = PageActionCache.stripFragment(beforeSnap.url)
                    if (currBaseUrl.isNotBlank() && currBaseUrl != lastBaseUrlForReset) {
                        lastBaseUrlForReset = currBaseUrl
                        nativeScrollExhaustedForRouting = false
                        lastExtractedContext = ""
                        lastFailureCauseForOcr = de.baumann.browser.ai.model.FailureCause.NONE
                    }
                    recoveryEngine.onStateObserved(beforeSnap)
                    pageCache.onSnapshotObserved(beforeSnap)
                    taskPlanner.onSnapshotObserved(beforeSnap, pageCache)
                    val harvested = taskMemory.harvestVisiblePageFacts(beforeSnap)
                    if (harvested.addedCount > 0) {
                        log("INFO", "TaskMemory", "Saved ${harvested.addedCount} fact(s) once on load (total=${harvested.totalFacts})")
                    }
                    // Hard completion check BEFORE taking another step: stop immediately if all requested facts are saved.
                    val preStepCompletion = taskMemory.evaluateCompletion()
                    if (preStepCompletion.isComplete && !pausedFlag) {
                        _uiState.update { it.copy(transientStatus = null) }
                        val done = task.copy(
                            status = TaskStatus.COMPLETED,
                            activeUrl = beforeSnap.url,
                            activeTitle = beforeSnap.title,
                            finalSummary = preStepCompletion.reportText,
                            updatedAt = System.currentTimeMillis()
                        )
                        updateTask(done)
                        addMessage(ChatMessage(role = MessageRole.AGENT, text = preStepCompletion.reportText))
                        log("INFO", "TaskMemory", "Completion gate fired before next action — all requested facts already collected.")
                        if (config.showLiveCursor) cursorController?.setStatusLabel("Done")
                        updateNotification(done, actionLabel = "Completed")
                        return@launch
                    }
                    recoveryEngine.navigationProhibited = taskPlanner.constraints.noNavigationAfterLoad
                    loginAuthTracker.onSnapshotObserved(beforeSnap)
                    researchOrchestrator.recordSourceVisited(beforeSnap.url, beforeSnap.title, beforeSnap.activeTabIndex)
                    // Automatically harvest distinct candidate domains from search results and articles.
                    if (researchOrchestrator.ledger.isMultiSiteResearch && beforeSnap.url.isNotBlank()) {
                        val candidateLinks = buildList {
                            beforeSnap.elements.forEach { if (it.href.isNotBlank()) add(it.href) }
                            beforeSnap.offscreenLinks.forEach { if (it.href.isNotBlank()) add(it.href) }
                        }
                        if (candidateLinks.isNotEmpty() && researchOrchestrator.isSearchEngineUrl(beforeSnap.url)) {
                            researchOrchestrator.harvestCandidateUrls(candidateLinks)
                        }
                    }

                    if (beforeSnap.url.isNotBlank() && visitedUrls.lastOrNull() != beforeSnap.url) {
                        visitedUrls.add(beforeSnap.url)
                        while (visitedUrls.size > 10) visitedUrls.removeAt(0)
                    }
                    task = task.copy(activeUrl = beforeSnap.url, activeTitle = beforeSnap.title)

                    val plannedAction: AgentAction
                    var stepThought = ""

                    if (pendingForced != null) {
                        plannedAction = pendingForced
                        pendingForced = null
                        stepThought = "Executing user-approved device action."
                        consecutivePlanErrorCount = 0
                        consecutiveAutoRecoveryCount = 0
                        nextForceToolChoice = false
                        nudgeWarning = null
                    } else if (pendingAutoRecovery != null && consecutiveAutoRecoveryCount < 1 && consecutivePlanErrorCount == 0) {
                        val candidate = pendingAutoRecovery
                        val candidateSig = RecoveryEngine.signatureOf(candidate).key
                        pendingAutoRecovery = null
                        if (candidateSig == lastAutoRecoverySig || recoveryEngine.isDuplicateFailedAction(candidate, beforeSnap)) {
                            log("WARN", "Recovery", "Circuit breaker suppressed duplicate auto-recovery: ${describeActionName(candidate)}")
                            continue
                        }
                        lastAutoRecoverySig = candidateSig
                        consecutiveAutoRecoveryCount++
                        plannedAction = candidate
                        recoveryEngine.onBrowserOperationActive()
                        stepThought = "Executing deterministic recovery action (${describeActionName(plannedAction)})."
                        nextForceToolChoice = false
                        nudgeWarning = null
                        log("INFO", "Recovery", "[ACTION] Auto-recovery: ${describeActionName(plannedAction)}(${plannedAction.arguments})")
                    } else {
                        pendingAutoRecovery = null
                        val screenshotUrl = if (config.enableVisionGrounding) {
                            visionEngine.captureAnnotatedScreenshot(
                                webView = activeBridge.activeWebView(),
                                elements = beforeSnap.elements,
                                viewportWidth = beforeSnap.viewportWidth,
                                viewportHeight = beforeSnap.viewportHeight
                            )?.dataUrl
                        } else null

                        val loopWarning = listOfNotNull(
                            detectLoopWarning(task.steps),
                            nudgeWarning
                        ).joinToString("\n").ifBlank { null }

                        if (isSevereScrollLoop(task.steps)) {
                            _uiState.update { it.copy(transientStatus = null) }
                            val paused = task.copy(
                                status = TaskStatus.PAUSED,
                                lastError = "Paused to prevent repeating the same scroll loop.",
                                updatedAt = System.currentTimeMillis()
                            )
                            updateTask(paused)
                            addMessage(
                                ChatMessage(
                                    role = MessageRole.SYSTEM,
                                    text = "Paused automatically: repeated scroll loop detected without page movement. " +
                                        "Try specifying the exact URL or tapping Resume after navigating."
                                )
                            )
                            if (config.showLiveCursor) {
                                cursorController?.setStatusLabel("Paused")
                            }
                            log("WARN", "LoopGuard", "Paused task after 8 consecutive no-progress/oscillating scrolls")
                            updateNotification(paused, actionLabel = "Paused: stuck scrolling")
                            return@launch
                        }

                        val structuredState = recoveryEngine.buildStructuredTaskState(task.goal, beforeSnap)
                        val compactTaskState = taskPlanner.buildCompactState(
                            snapshot = beforeSnap,
                            cache = pageCache,
                            budgetUsed = budgetTracker.snapshot().totalBrowserOperations,
                            budgetLimit = config.budgetConfig.maxTotalBrowserOperations,
                            reservedVerificationOps = config.budgetConfig.reservedVerificationOperations
                        ).toPromptBlock()
                        val taskMemoryBlock = taskMemory.toPromptBlock(
                            outstandingObjectives = taskPlanner.outstandingObjectiveLabels(),
                            allObjectivesCompleted = taskPlanner.allObjectivesCompleted()
                        )
                        _uiState.update { it.copy(streamingThought = "") }
                        if (config.showLiveCursor) {
                            cursorController?.setStatusLabel("Thinking…")
                        }
                        val turnResult = aiClient.planNextTurn(
                            config = config,
                            goal = task.goal,
                            snapshot = beforeSnap,
                            recentSteps = task.steps,
                            stepNumber = stepIndex,
                            shizukuStatus = getShizukuStatusLabel(),
                            screenshotDataUrl = screenshotUrl,
                            loopWarning = loopWarning,
                            planNotes = task.planNotes,
                            visitedUrls = visitedUrls,
                            structuredState = structuredState,
                            ledger = researchOrchestrator.ledger,
                            budgetSummary = budgetTracker.formatSummary(),
                            forceToolChoice = nextForceToolChoice,
                            compactMode = compactRetryMode,
                            loginStateSummary = loginAuthTracker.toPromptSummary(),
                            vaultSummary = credentialVault.buildPromptSummary(beforeSnap.url),
                            compactTaskState = compactTaskState,
                            lastExtractedContent = lastExtractedContext,
                            taskMemoryBlock = taskMemoryBlock,
                            onStreamDelta = { delta ->
                                _uiState.update { it.copy(streamingThought = it.streamingThought + delta) }
                            }
                        )
                        _uiState.update { it.copy(streamingThought = "") }
                        nextForceToolChoice = false
                        compactRetryMode = false

                        if (turnResult.isFailure) {
                            // Strict planner/executor ownership: cancel any pending recovery action on planner failure.
                            pendingAutoRecovery = null
                            nextForceToolChoice = false
                            val err = turnResult.exceptionOrNull()
                            val apiErr = err as? AiProviderClient.ApiErrorException
                            val reason = err?.message ?: "AI request failed"
                            val isAuthError = apiErr?.kind == AiProviderClient.ApiErrorKind.AUTH_ERROR ||
                                apiErr?.code in setOf(401, 403) ||
                                reason.contains("HTTP 401", ignoreCase = true) ||
                                reason.contains("HTTP 403", ignoreCase = true)
                            val isNonRetryable = apiErr?.isNonRetryable == true ||
                                isAuthError ||
                                reason.contains("HTTP 400", ignoreCase = true)
                            recoveryEngine.onApiError(apiErr?.code, reason)

                            if (!isNonRetryable && consecutivePlanErrorCount < retryBackoffsMs.size && !pausedFlag) {
                                val waitMs = retryBackoffsMs[consecutivePlanErrorCount]
                                consecutivePlanErrorCount++
                                val retryLabel = "Retrying ($consecutivePlanErrorCount/${retryBackoffsMs.size})…"
                                _uiState.update { it.copy(transientStatus = retryLabel) }
                                if (config.showLiveCursor) {
                                    cursorController?.setStatusLabel(retryLabel)
                                }
                                updateNotification(task, actionLabel = retryLabel)
                                log("WARN", "AI", "Planning error ($consecutivePlanErrorCount/${retryBackoffsMs.size}), retrying in ${waitMs}ms: $reason")
                                delay(waitMs)
                                continue
                            }
                            _uiState.update { it.copy(transientStatus = null) }
                            val failed = task.copy(
                                status = TaskStatus.FAILED,
                                lastError = reason,
                                updatedAt = System.currentTimeMillis()
                            )
                            updateTask(failed)
                            addMessage(ChatMessage(role = MessageRole.SYSTEM, text = "Error: ${failed.lastError}"))
                            val logTag = if (isAuthError) "ProviderAuth" else "AI"
                            val logMsg = when {
                                isAuthError -> "Provider auth/model-access failure (NOT a browser failure; browser state preserved): ${failed.lastError}"
                                isNonRetryable -> "Planning halted on non-retryable API error (browser state preserved): ${failed.lastError}"
                                else -> "Planning failed after retries: ${failed.lastError}"
                            }
                            log("ERROR", logTag, logMsg)
                            if (config.showLiveCursor) {
                                cursorController?.setStatusLabel(if (isAuthError) "Provider auth error" else "Error — retry?")
                            }
                            updateNotification(failed.copy(status = TaskStatus.PAUSED), actionLabel = "Error: ${failed.lastError?.take(60)}")
                            return@launch
                        }
                        val turn = turnResult.getOrThrow()

                        consecutivePlanErrorCount = 0
                        consecutiveAutoRecoveryCount = 0
                        _uiState.update { it.copy(transientStatus = null) }
                        stepThought = turn.thought

                        if (turn.isComplete) {
                            recoveryEngine.onToolInvoked()
                            nudgeWarning = null
                            if (loginAuthTracker.isActive) {
                                val loginAudit = loginAuthTracker.auditCompletion()
                                if (!loginAudit.passed) {
                                    prematureCompleteAttempts++
                                    if (prematureCompleteAttempts < 3) {
                                        nudgeWarning = "ACCOUNT VERIFICATION INCOMPLETE (not marked complete): ${loginAudit.missingSummary}. " +
                                            "Open the Profile/Account menu and verify account identity (email or ID) without touching any trading controls."
                                        nextForceToolChoice = true
                                        log("WARN", "LoginAuth", "Rejected premature completion (#$prematureCompleteAttempts/3): ${loginAudit.missingSummary}")
                                        delay(200L)
                                        continue
                                    }
                                    val incompleteMsg = "INCOMPLETE ACCOUNT VERIFICATION (${loginAudit.missingSummary}).\n\n" +
                                        "Dashboard detected: ${loginAudit.dashboardDetected} | Account identity verified: ${loginAudit.accountIdentityVerified}\n" +
                                        "Stopped safely without touching trading/financial controls."
                                    val paused = task.copy(
                                        status = TaskStatus.PAUSED,
                                        finalSummary = incompleteMsg,
                                        lastError = "Account identity not verified: ${loginAudit.missingSummary}",
                                        updatedAt = System.currentTimeMillis()
                                    )
                                    updateTask(paused)
                                    addMessage(ChatMessage(role = MessageRole.AGENT, text = incompleteMsg))
                                    log("WARN", "Task", "Paused incomplete login verification (not marked Completed): ${loginAudit.missingSummary}")
                                    if (config.showLiveCursor) cursorController?.setStatusLabel("Verify account")
                                    updateNotification(paused, actionLabel = "Account verification incomplete")
                                    return@launch
                                }
                            }
                            if (researchOrchestrator.ledger.isMultiSiteResearch) {
                                val audit = researchOrchestrator.auditCompletionReadiness()
                                if (!audit.passed) {
                                    prematureCompleteAttempts++
                                    if (prematureCompleteAttempts < 3) {
                                        val nextAction = researchOrchestrator.nextRequiredSourceAction()
                                        nudgeWarning = "COMPLETION GATE FAILED (not marked complete): ${audit.missingSummary}. NEXT: $nextAction"
                                        nextForceToolChoice = true
                                        log("WARN", "CompletionGate", "Rejected premature completion (#$prematureCompleteAttempts/3): ${audit.missingSummary}")
                                        delay(200L)
                                        continue
                                    }
                                    val incompleteReport = "INCOMPLETE RESEARCH REPORT (completion gate not satisfied: ${audit.missingSummary})\n\n" +
                                        turn.completionSummary.ifBlank { researchOrchestrator.generateComparisonReport() }
                                    val paused = task.copy(
                                        status = TaskStatus.PAUSED,
                                        finalSummary = incompleteReport,
                                        lastError = "Research incomplete: ${audit.missingSummary}",
                                        updatedAt = System.currentTimeMillis()
                                    )
                                    updateTask(paused)
                                    addMessage(ChatMessage(role = MessageRole.AGENT, text = incompleteReport))
                                    log("WARN", "Task", "Paused incomplete research (not marked Completed): ${audit.missingSummary}")
                                    if (config.showLiveCursor) {
                                        cursorController?.setStatusLabel("Incomplete — paused")
                                    }
                                    updateNotification(paused, actionLabel = "Incomplete: ${audit.missingSummary.take(60)}")
                                    return@launch
                                }
                                researchOrchestrator.markReportCompleted()
                            }
                            activeSessionSecrets = emptySet()
                            credentialVault.clearSessionEntries()
                            _uiState.update { it.copy(vaultEntries = credentialVault.listSummaries(), pendingVaultRequest = null) }
                            val summary = de.baumann.browser.ai.security.CredentialRedactor.maskSecrets(
                                turn.completionSummary.ifBlank { "Task completed." }
                            )
                            val done = task.copy(
                                status = TaskStatus.COMPLETED,
                                finalSummary = summary,
                                updatedAt = System.currentTimeMillis()
                            )
                            updateTask(done)
                            addMessage(ChatMessage(role = MessageRole.AGENT, text = summary))
                            log("INFO", "Task", "Completed: $summary")
                            cursorController?.hide()
                            AgentForegroundService.hide(appContext)
                            return@launch
                        }
                        if (turn.needsUserInput) {
                            recoveryEngine.onToolInvoked()
                            nudgeWarning = null
                            val paused = task.copy(status = TaskStatus.PAUSED, updatedAt = System.currentTimeMillis())
                            updateTask(paused)
                            addMessage(ChatMessage(role = MessageRole.AGENT, text = turn.questionToUser))
                            if (config.showLiveCursor) {
                                cursorController?.setStatusLabel("Waiting for you")
                            }
                            log("INFO", "Task", "Paused awaiting user input")
                            updateNotification(paused, actionLabel = turn.questionToUser.take(80))
                            return@launch
                        }
                        if (turn.needsToolNudge || turn.action == null) {
                            val isMalformedTool = turn.assistantMessage.startsWith("Unsupported tool requested:")
                            if (isMalformedTool) {
                                recoveryEngine.onMalformedToolCall(turn.assistantMessage)
                                log("WARN", "StallGuard", "Malformed/unsupported tool call (not counted as tool-free turn): ${turn.assistantMessage}")
                                nudgeWarning = "Unsupported tool requested: ${turn.assistantMessage}. Choose a valid browser tool from the schema."
                                nextForceToolChoice = true
                                delay(250L)
                                continue
                            }
                            if (turn.wasTruncated) {
                                consecutiveTruncations++
                                val phaseLabel = researchOrchestrator.ledger.researchPhase.name
                                if (consecutiveTruncations >= 3) {
                                    val paused = task.copy(
                                        status = TaskStatus.PAUSED,
                                        lastError = "Paused after 3 consecutive token-limit truncations (phase $phaseLabel preserved).",
                                        updatedAt = System.currentTimeMillis()
                                    )
                                    updateTask(paused)
                                    addMessage(
                                        ChatMessage(
                                            role = MessageRole.SYSTEM,
                                            text = "Paused to preserve research progress ($phaseLabel, ${researchOrchestrator.ledger.inspectedHosts.size} inspected source(s)). Model hit its token limit 3 times in a row — tap Resume or pick a larger-output/non-thinking model."
                                        )
                                    )
                                    if (config.showLiveCursor) cursorController?.setStatusLabel("Token limit")
                                    updateNotification(paused, actionLabel = "Paused: token limit ($phaseLabel)")
                                    return@launch
                                }
                                log("WARN", "StallGuard", "Planner response hit token limit (#$consecutiveTruncations, phase=$phaseLabel preserved); retrying in compact non-thinking mode")
                                nudgeWarning = "Previous turn hit token limit (phase=$phaseLabel preserved). Respond with ZERO extra prose and call ONE tool immediately."
                                compactRetryMode = true
                                nextForceToolChoice = true
                                delay(250L)
                                continue
                            }
                            val stall = recoveryEngine.onNoToolResponse(turn.thought, beforeSnap, task.goal)
                            if (stall.traceLine.isNotBlank()) log("WARN", "StallGuard", stall.traceLine)
                            if (stall.autoAction != null && !pausedFlag) {
                                recoveryEngine.onBrowserOperationActive()
                                nudgeWarning = stall.guidance
                                plannedAction = stall.autoAction
                                stepThought = "Auto-recovery from tool-free stall: ${stall.guidance}"
                            } else if (!stall.shouldPauseAsBlocked && !pausedFlag) {
                                nudgeWarning = stall.guidance
                                nextForceToolChoice = stall.forceToolChoice
                                val nudgeLabel = "Recovering stalled turn…"
                                _uiState.update { it.copy(transientStatus = nudgeLabel) }
                                if (config.showLiveCursor) {
                                    cursorController?.setStatusLabel(nudgeLabel)
                                }
                                delay(350L)
                                continue
                            } else {
                                _uiState.update { it.copy(transientStatus = null) }
                                val paused = task.copy(
                                    status = TaskStatus.PAUSED,
                                    lastError = stall.blockerMessage,
                                    updatedAt = System.currentTimeMillis()
                                )
                                updateTask(paused)
                                val fallbackMsg = turn.thought.takeIf { it.isNotBlank() }?.let { "Model reply: $it\n\n" }.orEmpty()
                                addMessage(
                                    ChatMessage(
                                        role = MessageRole.SYSTEM,
                                        text = "${fallbackMsg}${stall.blockerMessage} Tap Resume to retry."
                                    )
                                )
                                if (config.showLiveCursor) {
                                    cursorController?.setStatusLabel("Blocked")
                                }
                                updateNotification(paused, actionLabel = "Paused: execution stalled")
                                return@launch
                            }
                        } else {
                            recoveryEngine.onToolInvoked()
                            consecutiveTruncations = 0
                            nudgeWarning = null
                            // Deduplicate ANY action (failed OR zero-change) on an unchanged browser state.
                            val dupBlock = recoveryEngine.checkDuplicateActionOnUnchangedState(turn.action, beforeSnap)
                            if (dupBlock != null || recoveryEngine.isBlockedScrollTarget(turn.action, beforeSnap)) {
                                val primary = overlayController.primaryBlockingOverlay(beforeSnap)
                                if (primary != null) {
                                    val plan = overlayController.planResolution(
                                        snapshot = beforeSnap,
                                        testedStrategies = recoveryEngine.testedStrategiesFor(beforeSnap),
                                        targetOverlayId = primary.id,
                                        requestedGoal = task.goal
                                    )
                                    plan.traceLines.forEach { recoveryEngine.addTrace(it) }
                                    if (plan.action != null) {
                                        plannedAction = plan.action
                                        stepThought = "Deduplicated unchanged-state action; escalating to ${plan.strategy.label}."
                                        log("WARN", "Recovery", "Dedup blocked repeated ${describeActionName(turn.action)}; escalating to ${plan.strategy.name}")
                                    } else {
                                        nudgeWarning = plan.explanation
                                        nextForceToolChoice = true
                                        continue
                                    }
                                } else {
                                    val reasonText = dupBlock?.reason
                                        ?: "`${describeActionName(turn.action)}` is blocked on this exact unchanged state."
                                    val navHint = if (recoveryEngine.navigationProhibited) {
                                        "Choose a genuinely different strategy on this page without navigating."
                                    } else {
                                        "Choose a genuinely different strategy or target."
                                    }
                                    nudgeWarning = "BLOCKED REPEAT: $reasonText $navHint"
                                    nextForceToolChoice = true
                                    log("WARN", "Recovery", "Dedup blocked unchanged-state repeat: ${describeActionName(turn.action)}")
                                    delay(150L)
                                    continue
                                }
                            } else {
                                plannedAction = turn.action
                            }
                        }
                    }

                    if (pausedFlag) break

                    // Hard-block retrying known dead/404 URLs from the ledger.
                    if (plannedAction is AgentAction.Browser &&
                        (plannedAction.operation == de.baumann.browser.ai.BrowserOperation.NAVIGATE ||
                            plannedAction.operation == de.baumann.browser.ai.BrowserOperation.NEW_TAB)
                    ) {
                        val rawTarget = plannedAction.arguments["url"].orEmpty()
                        if (rawTarget.isNotBlank() && researchOrchestrator.isDeadUrl(rawTarget)) {
                            val nextHint = researchOrchestrator.nextRequiredSourceAction()
                            nudgeWarning = "BLOCKED DEAD URL: '$rawTarget' already failed with a 404/error page in this task. Do NOT retry it. $nextHint"
                            log("WARN", "DeadUrlGuard", "Blocked retry of dead URL: $rawTarget")
                            nextForceToolChoice = true
                            delay(150L)
                            continue
                        }
                    }

                    // Rewrite mistaken task-instruction extraction queries into safe article/spec extraction.
                    val effectiveAction: AgentAction = if (plannedAction is AgentAction.Browser &&
                        plannedAction.operation in setOf(
                            de.baumann.browser.ai.BrowserOperation.EXTRACT_CONTENT,
                            de.baumann.browser.ai.BrowserOperation.EXTRACT_SECTION,
                            de.baumann.browser.ai.BrowserOperation.FIND_IN_DOCUMENT,
                            de.baumann.browser.ai.BrowserOperation.FIND_HEADING
                        )
                    ) {
                        val rawQ = plannedAction.arguments["query"]
                            ?: plannedAction.arguments["heading"]
                            ?: plannedAction.arguments["section"]
                            ?: ""
                        if (de.baumann.browser.ai.research.DocumentExtractionRouter.isTaskInstructionQuery(rawQ, task.goal)) {
                            val safeQuery = de.baumann.browser.ai.research.DocumentExtractionRouter.deriveSafeFallbackQuery(task.goal)
                            log("WARN", "QueryGuard", "Rewrote task-instruction extraction query to ${if (safeQuery.isBlank()) "extract_page_content" else "find_in_document('$safeQuery')"}")
                            if (safeQuery.isBlank()) {
                                AgentAction.Browser(de.baumann.browser.ai.BrowserOperation.EXTRACT_PAGE_CONTENT, emptyMap())
                            } else {
                                AgentAction.Browser(de.baumann.browser.ai.BrowserOperation.FIND_IN_DOCUMENT, mapOf("query" to safeQuery))
                            }
                        } else plannedAction
                    } else plannedAction

                    // Hard-block repeated/near-duplicate extractions on already-inspected non-official sources
                    // or blocked sources while distinct multi-site source coverage is still incomplete.
                    if (effectiveAction is AgentAction.Browser &&
                        effectiveAction.operation in setOf(
                            de.baumann.browser.ai.BrowserOperation.EXTRACT_CONTENT,
                            de.baumann.browser.ai.BrowserOperation.EXTRACT_PAGE_CONTENT,
                            de.baumann.browser.ai.BrowserOperation.EXTRACT_SECTION,
                            de.baumann.browser.ai.BrowserOperation.FIND_IN_DOCUMENT
                        )
                    ) {
                        val queryArg = effectiveAction.arguments["query"]
                            ?: effectiveAction.arguments["heading"]
                            ?: effectiveAction.arguments["section"]
                            ?: "page:${effectiveAction.arguments["offset"] ?: "0"}"
                        val gate = researchOrchestrator.checkExtractionAllowed(beforeSnap.url, queryArg)
                        if (!gate.allowed) {
                            nudgeWarning = if (researchOrchestrator.ledger.isMultiSiteResearch) {
                                "SOURCE DIVERSITY GATE: ${gate.reason} NEXT: ${gate.recommendedAction}"
                            } else {
                                val hint = if (lastExtractedContext.isNotBlank()) {
                                    "Use LATEST EXTRACTED CONTENT already attached below and call `complete_task` if it answers the goal."
                                } else gate.recommendedAction
                                "EXTRACTION SKIPPED: ${gate.reason} NEXT: $hint"
                            }
                            log("WARN", "SourceGate", gate.reason)
                            nextForceToolChoice = true
                            delay(150L)
                            continue
                        }
                    }

                    val actionToRun = effectiveAction

                    // 0. Permanent TaskMemory hard-stop guard (2 no-progress attempts or repeated-action budget stop).
                    if (actionToRun is AgentAction.Browser) {
                        val memoryGuard = taskMemory.checkBeforeAction(actionToRun, beforeSnap.url)
                        if (!memoryGuard.allowed) {
                            val stuck = taskMemory.evaluateStuckStop(memoryGuard.reason)
                            if (stuck.shouldStop) {
                                _uiState.update { it.copy(transientStatus = null) }
                                val paused = task.copy(
                                    status = TaskStatus.PAUSED,
                                    lastError = stuck.reason,
                                    updatedAt = System.currentTimeMillis()
                                )
                                updateTask(paused)
                                addMessage(ChatMessage(role = MessageRole.SYSTEM, text = stuck.reportText))
                                log("WARN", "TaskMemory", stuck.reportText)
                                if (config.showLiveCursor) cursorController?.setStatusLabel("Stopped cleanly")
                                updateNotification(paused, actionLabel = "Stopped: ${stuck.reason.take(50)}")
                                return@launch
                            }
                            nudgeWarning = "${memoryGuard.reason} NEXT: ${memoryGuard.suggestedStrategy}"
                            log("WARN", "TaskMemory", memoryGuard.reason)
                            nextForceToolChoice = true
                            delay(100L)
                            continue
                        }

                        // 1. Preserve original task constraints (block same-page #fragment URLs and prohibited nav).
                        val constraintDecision = taskPlanner.checkConstraints(actionToRun, beforeSnap.url)
                        if (!constraintDecision.allowed) {
                            nudgeWarning = "CONSTRAINT BLOCKED: ${constraintDecision.reason} ${constraintDecision.suggestedAction}"
                            log("WARN", "ConstraintGuard", constraintDecision.reason)
                            nextForceToolChoice = true
                            delay(100L)
                            continue
                        }

                        // 2. Skip redundant scrolls when DOM geometry already confirms target visibility or boundary.
                        val scrollDecision = taskPlanner.checkRedundantScroll(actionToRun, beforeSnap, pageCache)
                        if (!scrollDecision.allowed) {
                            nudgeWarning = "SKIPPED REDUNDANT SCROLL: ${scrollDecision.reason} NEXT: ${scrollDecision.suggestedAction}"
                            log("INFO", "ScrollGuard", scrollDecision.reason)
                            nextForceToolChoice = true
                            delay(100L)
                            continue
                        }

                        // 3. Deduplicate repeated read/OCR/heading/extraction actions on unchanged page state.
                        val cacheHit = pageCache.checkDuplicateReadAction(actionToRun.operation, actionToRun.arguments, beforeSnap)
                        if (cacheHit != null) {
                            nudgeWarning = "${cacheHit.guidance} NEXT: ${taskPlanner.nextActionGuidance(beforeSnap, pageCache)}"
                            log("INFO", "ActionCache", "${cacheHit.reason}: skipped duplicate ${actionToRun.operation.name} (hits=${pageCache.cacheHitsCount})")
                            nextForceToolChoice = true
                            delay(100L)
                            continue
                        }

                        // 4. DOM/a11y-first gate: satisfy explicit ocr_screen from semantic structure when possible.
                        if (actionToRun.operation == de.baumann.browser.ai.BrowserOperation.OCR_SCREEN) {
                            val domHit = de.baumann.browser.ai.browser.OcrFallbackPolicy.tryResolveQueryWithoutOcr(
                                query = actionToRun.arguments["query"],
                                snapshot = beforeSnap,
                                cache = pageCache
                            )
                            if (domHit != null) {
                                nudgeWarning = "OCR SKIPPED (DOM-FIRST ${domHit.source}): ${domHit.summary}"
                                log("INFO", "OcrFallback", "Skipped ocr_screen — resolved via ${domHit.source}")
                                nextForceToolChoice = true
                                delay(100L)
                                continue
                            }
                        }

                        // 5. Final universal guard against repeating any unchanged-state action (even auto-recovery).
                        val universalDup = recoveryEngine.checkDuplicateActionOnUnchangedState(actionToRun, beforeSnap)
                        if (universalDup != null) {
                            nudgeWarning = "BLOCKED REPEAT: ${universalDup.reason} Choose a genuinely different action or strategy."
                            log("WARN", "Recovery", "Universal dedup blocked ${actionToRun.operation.name}: ${universalDup.reason}")
                            nextForceToolChoice = true
                            delay(100L)
                            continue
                        }
                    }

                    // Safety guard: never touch trading/financial controls during login/account verification tasks,
                    // and stop repeating overlay dismissal loops once the dashboard has loaded without blockers.
                    if (actionToRun is AgentAction.Browser && loginAuthTracker.isActive) {
                        val safety = loginAuthTracker.checkFinancialSafety(
                            operationName = actionToRun.operation.name,
                            args = actionToRun.arguments,
                            snapshot = beforeSnap
                        )
                        if (!safety.allowed) {
                            nudgeWarning = "SAFETY GUARD: ${safety.reason}"
                            log("WARN", "SafetyGuard", safety.reason)
                            nextForceToolChoice = true
                            delay(150L)
                            continue
                        }
                        if (actionToRun.operation == de.baumann.browser.ai.BrowserOperation.DISMISS_OVERLAY &&
                            loginAuthTracker.dashboardDetected &&
                            beforeSnap.blockingOverlays.isEmpty()
                        ) {
                            loginAuthTracker.onOverlayDismissAttempted()
                            nudgeWarning = "No blocking overlay detected on the dashboard. Stop dismissing overlays — open the Account/Profile menu via `ocr_screen` + `click_at` to verify account identity."
                            log("WARN", "LoginAuth", "Skipped redundant dismiss_overlay after dashboard load")
                            nextForceToolChoice = true
                            delay(150L)
                            continue
                        }
                    }

                    // Enforce execution budgets before dispatching any browser action.
                    val budgetCheck = budgetTracker.checkBeforeAction(actionToRun)
                    if (!budgetCheck.allowed) {
                        researchOrchestrator.updateBudgetCounters(budgetTracker.snapshot())
                        log("WARN", "Budget", budgetCheck.message)
                        // Treat repeated-action / repeated-extraction / wait budget warnings as HARD STOPS for that action.
                        if (budgetCheck.violatedLimit in setOf(
                                ExecutionBudgetTracker.BudgetLimitType.REPEATED_IDENTICAL_ACTION,
                                ExecutionBudgetTracker.BudgetLimitType.REPEATED_EXTRACTION,
                                ExecutionBudgetTracker.BudgetLimitType.UNPRODUCTIVE_WAITING
                            )
                        ) {
                            taskMemory.hardStopAction(actionToRun, budgetCheck.message)
                            log("WARN", "TaskMemory", "Hard-stopped action permanently after budget warning: ${describeActionName(actionToRun)}")
                        }
                        val stuck = taskMemory.evaluateStuckStop(budgetCheck.message)
                        if (budgetCheck.shouldPauseTask || stuck.shouldStop) {
                            val report = if (stuck.shouldStop) stuck.reportText else taskMemory.buildCollectedFactsReport("Paused: ${budgetCheck.message}")
                            val paused = task.copy(
                                status = TaskStatus.PAUSED,
                                lastError = if (stuck.shouldStop) stuck.reason else budgetCheck.message,
                                updatedAt = System.currentTimeMillis()
                            )
                            updateTask(paused)
                            addMessage(ChatMessage(role = MessageRole.SYSTEM, text = report))
                            if (config.showLiveCursor) cursorController?.setStatusLabel("Budget limit")
                            updateNotification(paused, actionLabel = "Paused: budget limit reached")
                            return@launch
                        }
                        nudgeWarning = "HARD STOP (BUDGET): ${budgetCheck.message} This action is forbidden for the rest of the task — switch strategy or call `complete_task` with collected facts."
                        nextForceToolChoice = true
                        delay(180L)
                        continue
                    }

                    if (actionToRun is AgentAction.Browser) {
                        recoveryEngine.onBrowserOperationActive()
                    }

                    task = task.copy(status = TaskStatus.RUNNING, updatedAt = System.currentTimeMillis())
                    updateTask(task)
                    updateNotification(task, actionLabel = describeAction(actionToRun))

                    val isConfirmed = actionToRun is AgentAction.Device && approvedActionOnce == actionToRun
                    if (isConfirmed) approvedActionOnce = null

                    val startedMs = System.currentTimeMillis()
                    var attempt = 0
                    var finalResult: ActionResult
                    var afterSnap: DomSnapshot = beforeSnap
                    var verification = verifier.verify(actionToRun, ActionResult.Failed("Not run"), beforeSnap, beforeSnap)

                    while (true) {
                        finalResult = activeRouter.execute(actionToRun, userConfirmed = isConfirmed)
                        if (finalResult is ActionResult.NeedsUserConfirmation && actionToRun is AgentAction.Device) {
                            val pending = PendingApproval(
                                stepIndex = stepIndex,
                                action = actionToRun,
                                reason = "Local safety policy requires explicit approval.",
                                riskSummary = DeviceCapabilityPolicy.riskDescription(actionToRun)
                            )
                            val waiting = task.copy(status = TaskStatus.AWAITING_APPROVAL, updatedAt = System.currentTimeMillis())
                            updateTask(waiting)
                            _uiState.update { it.copy(pendingApproval = pending) }
                            log("WARN", "Policy", "Awaiting confirmation for ${actionToRun.capability}")
                            updateNotification(waiting, actionLabel = "Approval needed: ${actionToRun.capability}")
                            return@launch
                        }
                        if (finalResult is ActionResult.NeedsShizukuPermission) {
                            val waiting = task.copy(status = TaskStatus.AWAITING_SHIZUKU, updatedAt = System.currentTimeMillis())
                            updateTask(waiting)
                            addMessage(
                                ChatMessage(
                                    role = MessageRole.SYSTEM,
                                    text = "Shizuku permission is required for device operations. Tap the Shizuku badge above to connect/grant access, then Resume."
                                )
                            )
                            log("WARN", "Shizuku", "Waiting for Shizuku permission")
                            updateNotification(waiting, actionLabel = "Shizuku permission needed")
                            return@launch
                        }
                        if (finalResult is ActionResult.NeedsVaultCredentials) {
                            val req = de.baumann.browser.ai.security.PendingVaultRequest(
                                host = finalResult.host,
                                field = finalResult.field,
                                reason = finalResult.reason
                            )
                            val waiting = task.copy(
                                status = TaskStatus.PAUSED,
                                activeUrl = beforeSnap.url,
                                updatedAt = System.currentTimeMillis()
                            )
                            updateTask(waiting)
                            _uiState.update {
                                it.copy(
                                    pendingVaultRequest = req,
                                    activeUrlHost = finalResult.host
                                )
                            }
                            addMessage(
                                ChatMessage(
                                    role = MessageRole.SYSTEM,
                                    text = "Credentials needed for ${finalResult.host}. Enter them securely in the Vault card above (saved encrypted on device or used once in memory) to continue."
                                )
                            )
                            if (config.showLiveCursor) {
                                cursorController?.setStatusLabel("Vault input needed")
                            }
                            log("INFO", "Vault", "Paused waiting for vault credentials for ${finalResult.host}")
                            updateNotification(waiting, actionLabel = "Vault credentials needed for ${finalResult.host}")
                            return@launch
                        }

                        // Skip redundant full DOM/OCR refreshes after read-only operations.
                        val isReadOnlyOp = actionToRun is AgentAction.Browser && actionToRun.operation in setOf(
                            de.baumann.browser.ai.BrowserOperation.OCR_SCREEN,
                            de.baumann.browser.ai.BrowserOperation.FIND_HEADING,
                            de.baumann.browser.ai.BrowserOperation.FIND_IN_DOCUMENT,
                            de.baumann.browser.ai.BrowserOperation.EXTRACT_CONTENT,
                            de.baumann.browser.ai.BrowserOperation.EXTRACT_SECTION,
                            de.baumann.browser.ai.BrowserOperation.EXTRACT_PAGE_CONTENT,
                            de.baumann.browser.ai.BrowserOperation.EXTRACT_ELEMENT,
                            de.baumann.browser.ai.BrowserOperation.READ_PAGE,
                            de.baumann.browser.ai.BrowserOperation.LIST_TABS,
                            de.baumann.browser.ai.BrowserOperation.CAPTURE_SCREENSHOT,
                            de.baumann.browser.ai.BrowserOperation.RECORD_PRODUCT_SPEC,
                            de.baumann.browser.ai.BrowserOperation.GET_RESEARCH_STATUS
                        )
                        afterSnap = if (isReadOnlyOp) {
                            beforeSnap
                        } else {
                            val postState = stateSynchronizer.refresh(
                                webView = activeBridge.activeWebView(),
                                tabBridge = activeBridge,
                                domObserver = domObserver,
                                force = true,
                                ocrEngine = ocrEngine,
                                allowOcr = config.enableOcrGrounding,
                                ocrNeeded = { snap ->
                                    de.baumann.browser.ai.browser.OcrFallbackPolicy.shouldAutoRunOcr(
                                        snapshot = snap,
                                        lastFailureCause = lastFailureCauseForOcr,
                                        loginActive = loginAuthTracker.isActive
                                    ).shouldRunOcr
                                }
                            )
                            postState.snapshot
                        }
                        lastObservedSnapshotForRouting = afterSnap
                        pageCache.onSnapshotObserved(afterSnap)
                        recordActionIntoPageCache(actionToRun, finalResult, afterSnap)
                        taskPlanner.onSnapshotObserved(afterSnap, pageCache)
                        loginAuthTracker.onSnapshotObserved(afterSnap)
                        verification = verifier.verify(actionToRun, finalResult, beforeSnap, afterSnap)

                        val canRetrySame = !verification.passed &&
                            verification.retryable &&
                            verification.failureCause !in setOf(
                                de.baumann.browser.ai.model.FailureCause.OVERLAY_BLOCKING,
                                de.baumann.browser.ai.model.FailureCause.OVERLAY_NOT_DISMISSED,
                                de.baumann.browser.ai.model.FailureCause.NO_DOM_CHANGE,
                                de.baumann.browser.ai.model.FailureCause.VALIDATION_ERROR,
                                de.baumann.browser.ai.model.FailureCause.POLICY_REJECTED,
                                de.baumann.browser.ai.model.FailureCause.WRONG_TARGET_OR_COORDS,
                                de.baumann.browser.ai.model.FailureCause.CROSS_ORIGIN_IFRAME,
                                de.baumann.browser.ai.model.FailureCause.TARGET_IS_CONTAINER
                            ) &&
                            attempt < task.maxRetriesPerStep &&
                            !pausedFlag
                        if (!canRetrySame) break

                        attempt++
                        log("WARN", "Verify", "Step #$stepIndex retry $attempt/${task.maxRetriesPerStep}: ${verification.actual}")
                        delay(420L)
                    }

                    // Record execution budget counters and persistent task ledger outcomes.
                    val waitProductive = when (finalResult) {
                        is ActionResult.Success -> finalResult.data["productive"]?.toBooleanStrictOrNull() ?: true
                        else -> false
                    }
                    budgetTracker.recordAfterAction(actionToRun, verification, afterSnap.url, waitProductive)
                    researchOrchestrator.updateBudgetCounters(budgetTracker.snapshot())
                    val actionSig = RecoveryEngine.signatureOf(actionToRun).key
                    if (verification.passed) {
                        researchOrchestrator.markOperationResolved(actionSig)
                    } else {
                        researchOrchestrator.recordFailedOperation(
                            actionSignature = actionSig,
                            actionName = describeActionName(actionToRun),
                            reason = verification.actual.ifBlank { "Verification failed" }
                        )
                    }

                    // Track scroll -> find_in_document -> section heading handoff
                    if (actionToRun is AgentAction.Browser && actionToRun.operation == de.baumann.browser.ai.BrowserOperation.SCROLL && !verification.passed) {
                        lastFailedScrollTarget = (actionToRun.arguments["heading"] ?: actionToRun.arguments["targetText"]).orEmpty()
                    } else if (actionToRun is AgentAction.Browser &&
                        actionToRun.operation == de.baumann.browser.ai.BrowserOperation.FIND_IN_DOCUMENT &&
                        verification.passed &&
                        finalResult is ActionResult.Success
                    ) {
                        val anchorHeading = finalResult.data["sectionHeading"].orEmpty()
                        if (anchorHeading.isNotBlank() && lastFailedScrollTarget.isNotBlank()) {
                            nudgeWarning = "MATCHED SECTION ANCHOR: '$anchorHeading' found for '$lastFailedScrollTarget'. Jump directly via `scroll(heading='$anchorHeading')` or `extract_section(heading='$anchorHeading')`."
                            lastFailedScrollTarget = ""
                        }
                    }

                    // Run intelligent recovery engine over the verified observe -> act -> verify record
                    val postExcerpt = (finalResult as? ActionResult.Success)?.data?.get("excerpt").orEmpty()
                    val memProgress = taskMemory.recordAfterAction(
                        action = actionToRun,
                        result = finalResult,
                        before = beforeSnap,
                        after = afterSnap,
                        verification = verification,
                        extractedText = postExcerpt,
                        isMultiSiteResearch = researchOrchestrator.ledger.isMultiSiteResearch
                    )
                    if (memProgress.newlyBannedItem != null) {
                        log("WARN", "TaskMemory", "Banned for rest of task: ${memProgress.newlyBannedItem}")
                    }
                    val postStepCompletion = taskMemory.evaluateCompletion()
                    val stuckAfterAction = taskMemory.evaluateStuckStop(memProgress.reason)
                    val recovery = recoveryEngine.evaluateAndRecord(
                        action = actionToRun,
                        objective = task.goal,
                        result = finalResult,
                        before = beforeSnap,
                        after = afterSnap,
                        verification = verification
                    )
                    recovery.traceLines.forEach { line ->
                        recoveryEngine.addTrace(line)
                        log(if (verification.passed) "INFO" else "WARN", "Recovery", line)
                    }
                    lastFailureCauseForOcr = if (verification.passed) {
                        de.baumann.browser.ai.model.FailureCause.NONE
                    } else {
                        recovery.failureCause
                    }
                    if (!verification.passed) {
                        nudgeWarning = recovery.guidance.ifBlank { null }
                        if (recovery.autoRecoveryAction != null && pendingAutoRecovery == null) {
                            pendingAutoRecovery = recovery.autoRecoveryAction
                        }
                    }

                    // Immediate scroll-strategy ladder: never retry an identical zero-delta scroll.
                    var scrollExhaustedPauseMessage: String? = null
                    if (actionToRun is AgentAction.Browser && actionToRun.operation == de.baumann.browser.ai.BrowserOperation.SCROLL) {
                        val sTarget = (actionToRun.arguments["heading"] ?: actionToRun.arguments["targetText"]).orEmpty()
                        val sDir = actionToRun.arguments["direction"]?.lowercase().orEmpty().ifBlank { "down" }
                        val sStatus = (finalResult as? ActionResult.Success)?.data?.get("scrollStatus").orEmpty()
                        if (verification.passed) {
                            taskPlanner.clearScrollStrategiesFor(sTarget, sDir)
                            nativeScrollExhaustedForRouting = false
                            if (taskPlanner.allObjectivesCompleted() && nudgeWarning == null) {
                                nudgeWarning = taskPlanner.nextActionGuidance(afterSnap, pageCache)
                            }
                        } else if (sStatus != de.baumann.browser.ai.model.ScrollVerificationStatus.TARGET_NOT_FOUND.name &&
                            sStatus != de.baumann.browser.ai.model.ScrollVerificationStatus.TARGET_OCCLUDED.name
                        ) {
                            taskPlanner.recordFailedScrollStrategy(sTarget, actionToRun.arguments["strategy"], sDir)
                            val switchAction = taskPlanner.buildScrollRecoveryAction(actionToRun, pageCache, afterSnap)
                            if (switchAction != null) {
                                val nextStrat = switchAction.arguments["strategy"].orEmpty()
                                pendingAutoRecovery = switchAction
                                nudgeWarning = "Scroll made no progress; switching immediately to strategy='$nextStrat'."
                                log("INFO", "ScrollPlanner", "Switching scroll strategy immediately to '$nextStrat' for target='${sTarget.ifBlank { sDir }}'")
                            } else if (config.isRemotePlaywrightConfigured && config.remotePlaywrightAutoEscalate && !nativeScrollExhaustedForRouting) {
                                nativeScrollExhaustedForRouting = true
                                val remoteScrollArgs = actionToRun.arguments.toMutableMap().apply { put("surface", "remote_playwright") }
                                pendingAutoRecovery = AgentAction.Browser(de.baumann.browser.ai.BrowserOperation.SCROLL, remoteScrollArgs)
                                nudgeWarning = "Native scroll strategies exhausted; escalating scroll to secondary remote Playwright."
                                log("INFO", "Surface", "Native scroll exhausted; escalating to optional remote Playwright")
                            } else {
                                nativeScrollExhaustedForRouting = true
                                scrollExhaustedPauseMessage = "Stopped recovery cleanly: all distinct scroll strategies exhausted for '${sTarget.ifBlank { sDir }}' with no viewport change."
                                log("WARN", "ScrollPlanner", scrollExhaustedPauseMessage)
                            }
                        }
                    } else if (verification.passed && taskPlanner.allObjectivesCompleted() && nudgeWarning == null) {
                        nudgeWarning = taskPlanner.nextActionGuidance(afterSnap, pageCache)
                    }

                    // Detect undismissible full-screen blocking iframe/overlay during multi-site research
                    // and pivot cleanly to the next working domain instead of halting the whole task.
                    val hasBlockingIframe = afterSnap.overlayInfos.any { ov ->
                        ov.viewportCoverage >= 0.70f && ov.blocksCenter &&
                            (ov.containerSelector.contains("iframe", ignoreCase = true) ||
                                ov.kind == de.baumann.browser.ai.model.OverlayKind.PAYWALL ||
                                ov.bestControl == null)
                    }
                    val shouldAutoSkipBlockedSource = researchOrchestrator.ledger.isMultiSiteResearch &&
                        afterSnap.url.isNotBlank() &&
                        !researchOrchestrator.isSearchEngineUrl(afterSnap.url) &&
                        ((recovery.shouldPauseAsBlocked && recovery.recommendedStrategy == de.baumann.browser.ai.model.EscalationStrategy.ALTERNATIVE_SOURCE) ||
                            (hasBlockingIframe && recovery.recommendedStrategy == de.baumann.browser.ai.model.EscalationStrategy.ALTERNATIVE_SOURCE))
                    if (shouldAutoSkipBlockedSource) {
                        researchOrchestrator.recordSourceBlocked(afterSnap.url, "BLOCKED_OVERLAY_IFRAME")
                        val nextHint = researchOrchestrator.nextRequiredSourceAction()
                        nudgeWarning = "BLOCKED SOURCE SKIPPED: '${afterSnap.url}' is blocked by an undismissible overlay/iframe. $nextHint"
                        log("WARN", "SourceGuard", "Marked blocked overlay/iframe source and pivoted: ${afterSnap.url}")
                    }

                    val durationMs = System.currentTimeMillis() - startedMs
                    val resultSummary = when (finalResult) {
                        is ActionResult.Success -> finalResult.summary
                        is ActionResult.Failed -> "Failed: ${finalResult.reason}"
                        is ActionResult.Rejected -> "Rejected: ${finalResult.reason}"
                        ActionResult.NeedsShizukuPermission -> "Needs Shizuku permission"
                        ActionResult.NeedsUserConfirmation -> "Needs user confirmation"
                        is ActionResult.NeedsVaultCredentials -> "Needs vault credentials for ${finalResult.host}"
                    }

                    val resultIsSensitive = finalResult is ActionResult.Success &&
                        finalResult.data["sensitive"] == "true"
                    if (actionToRun is AgentAction.Browser && verification.passed) {
                        when (actionToRun.operation) {
                            de.baumann.browser.ai.BrowserOperation.FILL_FIELD -> {
                                val lbl = (finalResult as? ActionResult.Success)?.data?.get("label")
                                    ?: actionToRun.arguments["label"].orEmpty()
                                val submitted = (finalResult as? ActionResult.Success)?.data?.get("submitted") == "true"
                                loginAuthTracker.onFieldFilled(lbl, resultIsSensitive, submitted)
                            }
                            de.baumann.browser.ai.BrowserOperation.FILL_VAULT_CREDENTIAL -> {
                                val vField = (finalResult as? ActionResult.Success)?.data?.get("vaultField")
                                    ?: actionToRun.arguments["field"].orEmpty()
                                val submitted = (finalResult as? ActionResult.Success)?.data?.get("submitted") == "true"
                                loginAuthTracker.onFieldFilled(
                                    fieldLabel = if (vField == "password") "password" else "email",
                                    isSensitive = vField == "password",
                                    submitted = submitted
                                )
                            }
                            de.baumann.browser.ai.BrowserOperation.DISMISS_OVERLAY ->
                                loginAuthTracker.onOverlayDismissAttempted()
                            de.baumann.browser.ai.BrowserOperation.CLICK_ELEMENT,
                            de.baumann.browser.ai.BrowserOperation.CLICK_AT -> {
                                val lbl = (actionToRun.arguments["text"] ?: actionToRun.arguments["label"]).orEmpty()
                                if (Regex("""\b(log\s*in|sign\s*in|continue|submit)\b""", RegexOption.IGNORE_CASE).containsMatchIn(lbl) &&
                                    loginAuthTracker.interfaceState == InterfaceState.LOGIN_FORM
                                ) {
                                    loginAuthTracker.onLoginSubmitClicked()
                                }
                            }
                            else -> Unit
                        }
                    }

                    val step = AgentStep(
                        index = stepIndex,
                        surface = when (actionToRun) {
                            is AgentAction.Browser -> ActionSurface.BROWSER
                            is AgentAction.Device -> ActionSurface.DEVICE
                        },
                        actionName = describeActionName(actionToRun),
                        arguments = ActionArgumentValidator.redactSensitiveArgs(
                            when (actionToRun) {
                                is AgentAction.Browser -> actionToRun.arguments
                                is AgentAction.Device -> actionToRun.arguments
                            },
                            sensitiveFromResult = resultIsSensitive
                        ),
                        thought = de.baumann.browser.ai.security.CredentialRedactor.maskSecrets(stepThought, activeSessionSecrets),
                        resultSummary = de.baumann.browser.ai.security.CredentialRedactor.maskSecrets(resultSummary, activeSessionSecrets),
                        verificationStatus = verification.status,
                        verificationDetail = de.baumann.browser.ai.security.CredentialRedactor.maskSecrets(verification.actual, activeSessionSecrets),
                        durationMs = durationMs,
                        retryAttempt = attempt
                    )

                    val updatedPlan = stepThought
                        .replace(Regex("\\s+"), " ")
                        .trim()
                        .takeIf { it.length >= 12 }
                        ?.take(320)
                        ?: task.planNotes

                    task = task.copy(
                        steps = task.steps + step,
                        activeUrl = afterSnap.url,
                        activeTitle = afterSnap.title,
                        planNotes = updatedPlan,
                        updatedAt = System.currentTimeMillis()
                    )
                    updateTask(task)
                    addMessage(
                        ChatMessage(
                            role = MessageRole.AGENT,
                            text = "${step.actionName}: $resultSummary",
                            stepId = step.id
                        )
                    )
                    log(
                        if (verification.passed) "INFO" else "WARN",
                        step.surface.name,
                        "#${step.index} ${step.actionName} -> $resultSummary [${verification.status}]"
                    )

                    if (postStepCompletion.isComplete && !pausedFlag) {
                        _uiState.update { it.copy(transientStatus = null) }
                        val done = task.copy(
                            status = TaskStatus.COMPLETED,
                            activeUrl = afterSnap.url,
                            activeTitle = afterSnap.title,
                            finalSummary = postStepCompletion.reportText,
                            updatedAt = System.currentTimeMillis()
                        )
                        updateTask(done)
                        addMessage(ChatMessage(role = MessageRole.AGENT, text = postStepCompletion.reportText))
                        log("INFO", "TaskMemory", "Completion gate fired after step #${step.index} — stopped without extra navigation.")
                        if (config.showLiveCursor) cursorController?.setStatusLabel("Done")
                        updateNotification(done, actionLabel = "Completed")
                        return@launch
                    }

                    if ((stuckAfterAction.shouldStop || (recovery.shouldPauseAsBlocked && !shouldAutoSkipBlockedSource) || scrollExhaustedPauseMessage != null) && !pausedFlag) {
                        val pauseErr = when {
                            stuckAfterAction.shouldStop -> stuckAfterAction.reason
                            scrollExhaustedPauseMessage != null -> scrollExhaustedPauseMessage
                            else -> recovery.guidance.ifBlank { "Blocked after exhausting recovery strategies." }
                        }
                        val reportMsg = if (stuckAfterAction.shouldStop) {
                            stuckAfterAction.reportText
                        } else {
                            taskMemory.buildCollectedFactsReport("Paused: $pauseErr")
                        }
                        val blocked = task.copy(
                            status = TaskStatus.PAUSED,
                            lastError = pauseErr,
                            updatedAt = System.currentTimeMillis()
                        )
                        updateTask(blocked)
                        addMessage(
                            ChatMessage(
                                role = MessageRole.SYSTEM,
                                text = reportMsg
                            )
                        )
                        if (config.showLiveCursor) cursorController?.setStatusLabel("Blocked")
                        updateNotification(blocked, actionLabel = "Stopped — needs help")
                        return@launch
                    }

                    if (pausedFlag) break
                    delay(60L)
                }

                if (pausedFlag) {
                    _uiState.update { it.copy(transientStatus = null) }
                    val paused = task.copy(status = TaskStatus.PAUSED, updatedAt = System.currentTimeMillis())
                    updateTask(paused)
                    if (_uiState.value.config.showLiveCursor) {
                        cursorController?.setStatusLabel("Paused")
                    }
                    updateNotification(paused)
                } else if (task.maxSteps > 0 && task.steps.size >= task.maxSteps && task.status.isActive) {
                    _uiState.update { it.copy(transientStatus = null) }
                    val stopped = task.copy(
                        status = TaskStatus.PAUSED,
                        lastError = "Reached optional step limit (${task.maxSteps}).",
                        updatedAt = System.currentTimeMillis()
                    )
                    updateTask(stopped)
                    addMessage(ChatMessage(role = MessageRole.SYSTEM, text = stopped.lastError!!))
                    if (_uiState.value.config.showLiveCursor) {
                        cursorController?.setStatusLabel("Paused")
                    }
                    updateNotification(stopped, actionLabel = stopped.lastError!!)
                }
            } catch (_: CancellationException) {
                // Cancellation handled explicitly by stopTask / new goal.
            } catch (err: Throwable) {
                _uiState.update { it.copy(transientStatus = null) }
                val failed = task.copy(
                    status = TaskStatus.FAILED,
                    lastError = err.message ?: "Unexpected runtime error",
                    updatedAt = System.currentTimeMillis()
                )
                updateTask(failed)
                addMessage(ChatMessage(role = MessageRole.SYSTEM, text = "Runtime error: ${failed.lastError}"))
                log("ERROR", "Runtime", "Unhandled exception: ${failed.lastError}")
                if (_uiState.value.config.showLiveCursor) {
                    cursorController?.setStatusLabel("Error — retry?")
                }
                updateNotification(failed.copy(status = TaskStatus.PAUSED), actionLabel = "Error: ${failed.lastError?.take(60)}")
            }
        }
    }

    private fun stopCurrentJobOnly() {
        activeJob?.cancel()
        activeJob = null
    }

    private fun updateTask(task: AgentTask) {
        _uiState.update { it.copy(task = task) }
        checkpointStore.save(task, _uiState.value.messages, researchOrchestrator.ledger)
    }

    private fun addMessage(message: ChatMessage) {
        _uiState.update { it.copy(messages = (it.messages + message).takeLast(120)) }
        checkpointStore.save(_uiState.value.task, _uiState.value.messages, researchOrchestrator.ledger)
    }

    private fun updateNotification(task: AgentTask, actionLabel: String = "") {
        if (!_uiState.value.config.enableBackgroundService) {
            AgentForegroundService.hide(appContext)
            return
        }
        val title = when (task.status) {
            TaskStatus.PAUSED -> "SkyBrowser AI — Paused"
            TaskStatus.AWAITING_APPROVAL -> "SkyBrowser AI — Approval Needed"
            TaskStatus.AWAITING_SHIZUKU -> "SkyBrowser AI — Shizuku Needed"
            else -> if (task.maxSteps > 0) {
                "SkyBrowser AI — Action #${task.steps.size + 1}/${task.maxSteps}"
            } else {
                "SkyBrowser AI — Working (#${task.steps.size + 1})"
            }
        }
        val text = actionLabel.ifBlank { task.goal }
        AgentForegroundService.showOrUpdate(
            context = appContext,
            title = title,
            text = text,
            isPaused = task.status == TaskStatus.PAUSED
        )
    }

    private fun describeAction(action: AgentAction): String = when (action) {
        is AgentAction.Browser -> action.operation.name.lowercase().replace('_', ' ')
        is AgentAction.Device -> action.capability.name.lowercase().replace('_', ' ')
    }

    private fun describeActionName(action: AgentAction): String = when (action) {
        is AgentAction.Browser -> action.operation.name
        is AgentAction.Device -> action.capability.name
    }

    private fun getShizukuStatusLabel(): String = runCatching { shizukuConnection.statusLabel() }.getOrDefault("Unavailable")
    private fun shizukuConnectionUid(): Int = runCatching { shizukuConnection.uid() }.getOrDefault(-1)

    private fun recordActionIntoPageCache(
        action: AgentAction,
        result: ActionResult,
        snapshot: DomSnapshot
    ) {
        if (action !is AgentAction.Browser || result !is ActionResult.Success) return
        val data = result.data
        when (action.operation) {
            de.baumann.browser.ai.BrowserOperation.FIND_HEADING -> {
                val heading = data["heading"] ?: action.arguments["heading"].orEmpty()
                if (heading.isNotBlank()) {
                    pageCache.recordTarget(
                        text = heading,
                        tag = data["level"]?.let { "h$it" } ?: "h2",
                        level = data["level"]?.toIntOrNull() ?: 0,
                        selector = data["selector"].orEmpty(),
                        docTop = data["docTop"]?.toFloatOrNull() ?: 0f,
                        left = data["left"]?.toFloatOrNull() ?: 0f,
                        top = data["top"]?.toFloatOrNull() ?: 0f,
                        right = data["right"]?.toFloatOrNull() ?: 0f,
                        bottom = data["bottom"]?.toFloatOrNull() ?: 0f,
                        inViewport = data["inViewport"] == "true",
                        occluded = false,
                        scrollY = data["scrollY"]?.toIntOrNull() ?: snapshot.scrollY,
                        verifiedBy = "DOM"
                    )
                }
            }
            de.baumann.browser.ai.BrowserOperation.SCROLL -> {
                val targetText = data["targetText"] ?: action.arguments["heading"] ?: action.arguments["targetText"].orEmpty()
                val sStatus = data["scrollStatus"].orEmpty()
                if (targetText.isNotBlank() && sStatus != de.baumann.browser.ai.model.ScrollVerificationStatus.TARGET_NOT_FOUND.name) {
                    val isVis = sStatus == de.baumann.browser.ai.model.ScrollVerificationStatus.TARGET_VISIBLE.name ||
                        data["alreadyVisible"] == "true"
                    val isOcc = sStatus == de.baumann.browser.ai.model.ScrollVerificationStatus.TARGET_OCCLUDED.name
                    pageCache.recordTarget(
                        text = targetText,
                        tag = data["tag"]?.ifBlank { "h2" } ?: "h2",
                        docTop = data["docTop"]?.toFloatOrNull() ?: 0f,
                        left = data["left"]?.toFloatOrNull() ?: 0f,
                        top = data["top"]?.toFloatOrNull() ?: 0f,
                        right = data["right"]?.toFloatOrNull() ?: 0f,
                        bottom = data["bottom"]?.toFloatOrNull() ?: 0f,
                        inViewport = isVis,
                        occluded = isOcc,
                        scrollY = data["afterScrollY"]?.toIntOrNull() ?: snapshot.scrollY,
                        verifiedBy = "DOM"
                    )
                }
            }
            de.baumann.browser.ai.BrowserOperation.OCR_SCREEN -> {
                pageCache.recordOcr(snapshot, snapshot.ocrRegions, result.summary)
            }
            de.baumann.browser.ai.BrowserOperation.READ_PAGE -> {
                pageCache.recordReadPage(snapshot, result.summary)
            }
            de.baumann.browser.ai.BrowserOperation.CAPTURE_SCREENSHOT -> {
                pageCache.recordScreenshot(snapshot, result.summary)
            }
            de.baumann.browser.ai.BrowserOperation.EXTRACT_CONTENT,
            de.baumann.browser.ai.BrowserOperation.EXTRACT_SECTION,
            de.baumann.browser.ai.BrowserOperation.EXTRACT_PAGE_CONTENT,
            de.baumann.browser.ai.BrowserOperation.EXTRACT_ELEMENT,
            de.baumann.browser.ai.BrowserOperation.FIND_IN_DOCUMENT -> {
                val cleanExcerpt = de.baumann.browser.ai.browser.BrowserActionHelpers.sanitizeExtractedText(
                    data["excerpt"].orEmpty()
                )
                if (cleanExcerpt.isNotBlank()) {
                    val sectionLabel = data["targetHeading"]?.takeIf { it.isNotBlank() }
                        ?: data["sectionHeading"]?.takeIf { it.isNotBlank() }
                        ?: action.arguments["heading"]?.takeIf { it.isNotBlank() }
                        ?: action.arguments["query"]?.takeIf { it.isNotBlank() }
                        ?: "page"
                    val rangeLabel = if (data["startOffset"] != null && data["endOffset"] != null) {
                        " (${data["startOffset"]}..${data["endOffset"]}/${data["totalChars"] ?: cleanExcerpt.length})"
                    } else ""
                    lastExtractedContext = "[${action.operation.name} '$sectionLabel'$rangeLabel]\n${cleanExcerpt.take(1500)}"
                }
                pageCache.recordExtraction(
                    url = snapshot.url,
                    operation = action.operation,
                    arguments = action.arguments,
                    excerpt = cleanExcerpt,
                    summary = result.summary,
                    sectionHeading = data["sectionHeading"].orEmpty(),
                    selector = data["selector"].orEmpty(),
                    docHeight = snapshot.docHeight
                )
            }
            else -> Unit
        }
    }

    private fun log(level: String, tag: String, message: String) {
        val safeMsg = de.baumann.browser.ai.security.CredentialRedactor.maskSecrets(message, activeSessionSecrets)
        val entry = LogEntry(level = level, tag = tag, message = safeMsg)
        _uiState.update { it.copy(logs = (it.logs + entry).takeLast(250)) }
    }

    internal fun detectLoopWarning(steps: List<AgentStep>): String? {
        if (steps.size < 2) return null
        val tail = steps.takeLast(4)
        val allScrolls = tail.size >= 2 && tail.all { it.actionName == "SCROLL" }
        if (allScrolls) {
            return "You called SCROLL ${tail.size} times in a row without clicking or navigating! " +
                "STOP scrolling blindly. Check `Scrollable containers` ([SCROLL-ID]) to see if you scrolled the wrong region, " +
                "use `scroll(targetText=...)`, jump directly to an `[OFFSCREEN]` href, open a mobile menu, or call `ask_user`."
        }
        val lastTwo = steps.takeLast(2)
        if (lastTwo.size == 2 &&
            lastTwo[0].actionName == lastTwo[1].actionName &&
            lastTwo[0].arguments == lastTwo[1].arguments
        ) {
            val hint = when (lastTwo[1].actionName) {
                "CLICK_ELEMENT" -> "STOP repeating that click. Use `dismiss_overlay` if a modal blocks it, `scroll(heading=...)` to reveal it, or `extract_content` to read underlying DOM text."
                "CLICK_AT" -> "STOP guessing coordinates. Use `dismiss_overlay`, `ocr_screen`, or `extract_content`."
                "PRESS_KEY" -> "Key press did not resolve the blocker. Switch to `dismiss_overlay` or `extract_content`."
                "FILL_FIELD" -> "Check `FORM VALIDATION MESSAGES` or try a different field/selector."
                else -> "Try a different element, URL, strategy, or call `ask_user`."
            }
            return "You just repeated `${lastTwo[1].actionName}` with identical arguments. $hint"
        }
        val lastThree = steps.takeLast(3)
        if (lastThree.size == 3 && lastThree.all { it.verificationStatus == VerificationStatus.FAILED }) {
            return "The last 3 actions failed verification. Step back, re-check overlays/scrollable containers/validation messages, and switch approach."
        }
        return null
    }

    internal fun isSevereScrollLoop(steps: List<AgentStep>): Boolean = isSevereScrollLoopCheck(steps)

    fun release() {
        activeSessionSecrets = emptySet()
        credentialVault.clearSessionEntries()
        cursorController?.hide(immediately = true)
        runCatching { shizukuConnection.unregister() }
        stopCurrentJobOnly()
    }

    companion object {
        private val SCROLL_RANGE_REGEX = Regex("""(?:y:|scrollY)\s*(-?\d+)\s*->\s*(-?\d+)""")

        internal fun parseScrollRange(step: AgentStep): Pair<Int, Int>? {
            val match = SCROLL_RANGE_REGEX.find(step.resultSummary)
                ?: SCROLL_RANGE_REGEX.find(step.verificationDetail)
                ?: return null
            val from = match.groupValues[1].toIntOrNull() ?: return null
            val to = match.groupValues[2].toIntOrNull() ?: return null
            return from to to
        }

        internal fun isSevereScrollLoopCheck(steps: List<AgentStep>): Boolean {
            if (steps.size < 8) return false
            val tail = steps.takeLast(8)
            if (!tail.all { it.actionName == "SCROLL" }) return false

            val ranges = tail.mapNotNull { parseScrollRange(it) }
            if (ranges.size < 6) {
                return tail.all { it.verificationStatus != VerificationStatus.VERIFIED }
            }
            val stuckCount = ranges.count { (from, to) -> kotlin.math.abs(to - from) < 40 }
            val uniqueEndBuckets = ranges.map { (_, to) -> to / 80 }.toSet()
            return stuckCount >= 5 || uniqueEndBuckets.size <= 2
        }
    }
}
