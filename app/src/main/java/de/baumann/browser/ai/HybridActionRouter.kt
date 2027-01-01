package de.baumann.browser.ai

import de.baumann.browser.ai.browser.ExecutionSurface
import de.baumann.browser.ai.browser.SurfaceSelection
import de.baumann.browser.ai.shizuku.ShizukuConnection
import java.net.URI

/**
 * Routes each planned action to the narrowest execution surface.
 * Native Android WebView is always primary; an optional remote Playwright
 * executor is used strictly as a secondary fallback for external frames and
 * difficult sites. Device actions require a live, user-authorized Shizuku Binder.
 */
class HybridActionRouter(
    private val shizuku: ShizukuConnection,
    private val browserExecutor: BrowserActionExecutor,
    private val deviceExecutor: DeviceActionExecutor,
    private val remotePlaywrightExecutor: BrowserActionExecutor? = null,
    private val surfaceSelector: (AgentAction.Browser) -> SurfaceSelection = {
        SurfaceSelection(ExecutionSurface.NATIVE_WEBVIEW, "native_primary")
    },
    private val onSurfaceRouted: (AgentAction.Browser, SurfaceSelection) -> Unit = { _, _ -> },
    var preExecuteGuard: ((AgentAction) -> ActionResult.Rejected?)? = null
) {
    suspend fun execute(
        action: AgentAction,
        userConfirmed: Boolean = false
    ): ActionResult {
        preExecuteGuard?.invoke(action)?.let { rejected ->
            return rejected
        }
        return when (action) {
            is AgentAction.Browser -> {
                val validationError = ActionArgumentValidator.validateBrowser(action)
                if (validationError != null) {
                    ActionResult.Rejected(validationError)
                } else {
                    val selection = surfaceSelector(action)
                    val useRemote = selection.surface == ExecutionSurface.REMOTE_PLAYWRIGHT &&
                        remotePlaywrightExecutor != null &&
                        action.operation != BrowserOperation.FILL_VAULT_CREDENTIAL
                    if (useRemote) {
                        onSurfaceRouted(action, selection)
                        val remoteRes = remotePlaywrightExecutor!!.execute(action)
                        // If the secondary endpoint is unreachable and this wasn't explicitly forced, report cleanly.
                        remoteRes
                    } else {
                        browserExecutor.execute(action)
                    }
                }
            }
            is AgentAction.Device -> {
                val validationError = ActionArgumentValidator.validateDevice(action)
                if (!action.requiresShizuku) {
                    ActionResult.Rejected("Device action is not marked for Shizuku routing")
                } else if (!DeviceCapabilityPolicy.isAllowed(action.capability)) {
                    ActionResult.Rejected("Device capability is not allow-listed")
                } else if (validationError != null) {
                    ActionResult.Rejected(validationError)
                } else if ((action.requiresUserConfirmation || DeviceCapabilityPolicy.requiresConfirmation(action.capability)) && !userConfirmed) {
                    ActionResult.NeedsUserConfirmation
                } else if (DeviceCapabilityPolicy.requiresShizukuBinder(action.capability) && !shizuku.hasGrantedAccess()) {
                    ActionResult.NeedsShizukuPermission
                } else {
                    deviceExecutor.execute(action)
                }
            }
        }
    }
}

sealed interface AgentAction {
    data class Browser(
        val operation: BrowserOperation,
        val arguments: Map<String, String> = emptyMap()
    ) : AgentAction

    data class Device(
        val capability: DeviceCapability,
        val arguments: Map<String, String> = emptyMap(),
        val requiresShizuku: Boolean = true,
        val requiresUserConfirmation: Boolean = false
    ) : AgentAction
}

enum class BrowserOperation {
    NAVIGATE,
    READ_PAGE,
    CLICK_ELEMENT,
    CLICK_AT,
    FILL_FIELD,
    FILL_VAULT_CREDENTIAL,
    SELECT_OPTION,
    PRESS_ENTER,
    PRESS_KEY,
    SCROLL,
    GO_BACK,
    GO_FORWARD,
    RELOAD,
    NEW_TAB,
    SWITCH_TAB,
    CLOSE_TAB,
    LIST_TABS,
    CAPTURE_SCREENSHOT,
    OCR_SCREEN,
    DISMISS_OVERLAY,
    EXTRACT_CONTENT,
    FIND_IN_DOCUMENT,
    FIND_HEADING,
    EXTRACT_SECTION,
    EXTRACT_ELEMENT,
    EXTRACT_PAGE_CONTENT,
    RESTORE_SCROLL,
    RECORD_PRODUCT_SPEC,
    GET_RESEARCH_STATUS,
    WAIT_FOR_IDLE
}

enum class DeviceCapability {
    LIST_LAUNCHABLE_APPS,
    GET_PACKAGE_DETAILS,
    OPEN_INSTALLED_APP,
    READ_DEVICE_SETTINGS,
    GET_DEVICE_INFO,
    CHANGE_APPROVED_SETTING
}

sealed interface ActionResult {
    data class Success(
        val summary: String,
        val data: Map<String, String> = emptyMap()
    ) : ActionResult
    data class Failed(val reason: String) : ActionResult
    data class Rejected(val reason: String) : ActionResult
    data object NeedsShizukuPermission : ActionResult
    data object NeedsUserConfirmation : ActionResult
    data class NeedsVaultCredentials(
        val host: String,
        val field: String,
        val reason: String
    ) : ActionResult
}

fun interface BrowserActionExecutor {
    suspend fun execute(action: AgentAction.Browser): ActionResult
}

fun interface DeviceActionExecutor {
    suspend fun execute(action: AgentAction.Device): ActionResult
}

object DeviceCapabilityPolicy {
    private val allowed = setOf(
        DeviceCapability.LIST_LAUNCHABLE_APPS,
        DeviceCapability.GET_PACKAGE_DETAILS,
        DeviceCapability.OPEN_INSTALLED_APP,
        DeviceCapability.READ_DEVICE_SETTINGS,
        DeviceCapability.GET_DEVICE_INFO,
        DeviceCapability.CHANGE_APPROVED_SETTING
    )

    val readableSettingsAllowList = setOf(
        "screen_brightness",
        "screen_off_timeout",
        "font_scale",
        "accelerometer_rotation",
        "stay_on_while_plugged_in",
        "animator_duration_scale",
        "airplane_mode_on",
        "wifi_on"
    )

    val writableSettingsAllowList = setOf(
        "screen_brightness",
        "screen_off_timeout",
        "font_scale",
        "accelerometer_rotation"
    )

    fun isAllowed(capability: DeviceCapability): Boolean = capability in allowed

    // Confirmation is enforced locally; the model cannot disable this policy.
    fun requiresConfirmation(capability: DeviceCapability): Boolean = when (capability) {
        DeviceCapability.CHANGE_APPROVED_SETTING -> true
        else -> false
    }

    fun requiresShizukuBinder(capability: DeviceCapability): Boolean = when (capability) {
        DeviceCapability.LIST_LAUNCHABLE_APPS,
        DeviceCapability.GET_PACKAGE_DETAILS,
        DeviceCapability.OPEN_INSTALLED_APP,
        DeviceCapability.READ_DEVICE_SETTINGS,
        DeviceCapability.GET_DEVICE_INFO,
        DeviceCapability.CHANGE_APPROVED_SETTING -> true
    }

    fun riskDescription(action: AgentAction.Device): String = when (action.capability) {
        DeviceCapability.CHANGE_APPROVED_SETTING -> {
            val key = action.arguments["key"].orEmpty()
            val value = action.arguments["value"].orEmpty()
            "Modify Android system setting '$key' to '$value'."
        }
        DeviceCapability.OPEN_INSTALLED_APP -> "Launch installed app '${action.arguments["package"].orEmpty()}'."
        DeviceCapability.GET_PACKAGE_DETAILS -> "Inspect metadata for '${action.arguments["package"].orEmpty()}'."
        DeviceCapability.LIST_LAUNCHABLE_APPS -> "List launchable apps installed on this device."
        DeviceCapability.READ_DEVICE_SETTINGS -> "Read allow-listed Android setting '${action.arguments["key"].orEmpty()}'."
        DeviceCapability.GET_DEVICE_INFO -> "Read safe Android device & Shizuku status."
    }
}

object ActionArgumentValidator {
    private val packageNameRegex = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")
    private val allowedWebSchemes = setOf("http", "https")

    fun validateBrowser(action: AgentAction.Browser): String? {
        return when (action.operation) {
            BrowserOperation.NAVIGATE, BrowserOperation.NEW_TAB -> {
                val url = action.arguments["url"]?.trim().orEmpty()
                if (action.operation == BrowserOperation.NEW_TAB && url.isEmpty()) {
                    null
                } else {
                    validateHttpUrl(url)
                }
            }
            BrowserOperation.CLICK_ELEMENT -> {
                val hasId = action.arguments["elementId"]?.toIntOrNull() != null
                val hasSelector = !action.arguments["selector"].isNullOrBlank()
                val hasText = !action.arguments["text"].isNullOrBlank()
                if (!hasId && !hasSelector && !hasText) {
                    "click_element requires an elementId, selector, or text"
                } else null
            }
            BrowserOperation.CLICK_AT -> {
                val x = action.arguments["x"]?.toFloatOrNull()
                val y = action.arguments["y"]?.toFloatOrNull()
                if (x == null || y == null || x !in 0f..1f || y !in 0f..1f) {
                    "click_at requires normalized x and y floats in 0.0..1.0"
                } else null
            }
            BrowserOperation.FILL_FIELD -> {
                val hasId = action.arguments["elementId"]?.toIntOrNull() != null
                val hasSelector = !action.arguments["selector"].isNullOrBlank()
                val hasTextTarget = !action.arguments["label"].isNullOrBlank()
                if (!hasId && !hasSelector && !hasTextTarget) {
                    "fill_field requires a valid elementId, CSS selector, or label"
                } else if (!action.arguments.containsKey("text")) {
                    "fill_field requires a text argument"
                } else null
            }
            BrowserOperation.FILL_VAULT_CREDENTIAL -> {
                val rawField = action.arguments["field"]?.trim().orEmpty()
                val normalized = de.baumann.browser.ai.security.CredentialVault.normalizeField(rawField)
                if (normalized == null) {
                    "fill_vault_credential requires field='username' or 'password'"
                } else null
            }
            BrowserOperation.SELECT_OPTION -> {
                val hasId = action.arguments["elementId"]?.toIntOrNull() != null
                val hasSelector = !action.arguments["selector"].isNullOrBlank()
                val hasLabel = !action.arguments["label"].isNullOrBlank()
                val value = action.arguments["value"]?.trim().orEmpty()
                if (!hasId && !hasSelector && !hasLabel) {
                    "select_option requires an elementId, selector, or label"
                } else if (value.isEmpty()) {
                    "select_option requires a non-empty value"
                } else null
            }
            BrowserOperation.PRESS_KEY -> {
                val key = action.arguments["key"]?.trim().orEmpty()
                val allowedKeys = setOf(
                    "Enter", "Escape", "Tab", "Backspace", "ArrowDown", "ArrowUp",
                    "ArrowLeft", "ArrowRight", "Space"
                )
                if (key.isEmpty() || allowedKeys.none { it.equals(key, ignoreCase = true) }) {
                    "press_key must be one of: ${allowedKeys.joinToString(", ")}"
                } else null
            }
            BrowserOperation.SCROLL -> {
                val dir = action.arguments["direction"]?.lowercase() ?: "down"
                if (dir !in setOf("up", "down", "top", "bottom", "left", "right")) {
                    "scroll direction must be one of: up, down, top, bottom, left, right"
                } else {
                    val containerStr = action.arguments["containerId"]
                    if (containerStr != null && (containerStr.toIntOrNull() == null || containerStr.toInt() < 0)) {
                        "containerId must be a non-negative integer"
                    } else null
                }
            }
            BrowserOperation.SWITCH_TAB, BrowserOperation.CLOSE_TAB -> {
                val indexStr = action.arguments["index"]
                if (indexStr != null && (indexStr.toIntOrNull() == null || indexStr.toInt() < 0)) {
                    "tab index must be a non-negative integer"
                } else null
            }
            BrowserOperation.DISMISS_OVERLAY -> {
                val idStr = action.arguments["overlayId"]
                val stratStr = action.arguments["strategy"]
                val allowedStrategies = setOf("auto", "semantic", "dom", "svg", "visual", "escape", "outside")
                when {
                    idStr != null && (idStr.toIntOrNull() == null || idStr.toInt() < 0) ->
                        "overlayId must be a non-negative integer"
                    stratStr != null && stratStr.lowercase() !in allowedStrategies ->
                        "strategy must be one of: ${allowedStrategies.joinToString(", ")}"
                    else -> null
                }
            }
            BrowserOperation.EXTRACT_CONTENT,
            BrowserOperation.EXTRACT_PAGE_CONTENT -> null
            BrowserOperation.FIND_IN_DOCUMENT -> {
                val q = (action.arguments["query"] ?: action.arguments["keywords"]).orEmpty().trim()
                if (q.isEmpty()) "find_in_document requires a non-empty query" else null
            }
            BrowserOperation.FIND_HEADING -> {
                val h = (action.arguments["heading"] ?: action.arguments["query"]).orEmpty().trim()
                if (h.isEmpty()) "find_heading requires a non-empty heading query" else null
            }
            BrowserOperation.EXTRACT_SECTION -> {
                val h = (action.arguments["heading"] ?: action.arguments["query"]).orEmpty().trim()
                if (h.isEmpty()) "extract_section requires a non-empty heading name" else null
            }
            BrowserOperation.EXTRACT_ELEMENT -> {
                val hasId = action.arguments["elementId"]?.toIntOrNull() != null
                val hasSelector = !action.arguments["selector"].isNullOrBlank()
                if (!hasId && !hasSelector) {
                    "extract_element requires an elementId or CSS selector"
                } else null
            }
            BrowserOperation.RESTORE_SCROLL -> {
                val yStr = action.arguments["scrollY"]
                if (yStr != null && yStr.toIntOrNull() == null) "scrollY must be an integer" else null
            }
            BrowserOperation.RECORD_PRODUCT_SPEC -> {
                val product = action.arguments["product"].orEmpty().trim()
                val field = action.arguments["field"].orEmpty().trim()
                if (product.isEmpty() || field.isEmpty()) {
                    "record_product_spec requires product and field arguments"
                } else null
            }
            BrowserOperation.GET_RESEARCH_STATUS -> null
            BrowserOperation.WAIT_FOR_IDLE -> {
                val ms = action.arguments["ms"]?.toLongOrNull() ?: 800L
                if (ms < 0L || ms > 10_000L) "wait ms must be between 0 and 10000" else null
            }
            else -> null
        }
    }

    fun validateDevice(action: AgentAction.Device): String? {
        return when (action.capability) {
            DeviceCapability.GET_PACKAGE_DETAILS, DeviceCapability.OPEN_INSTALLED_APP -> {
                val pkg = action.arguments["package"]?.trim().orEmpty()
                if (!packageNameRegex.matches(pkg)) {
                    "Invalid Android package name: '$pkg'"
                } else null
            }
            DeviceCapability.READ_DEVICE_SETTINGS -> {
                val key = action.arguments["key"]?.trim().orEmpty()
                if (key.isNotEmpty() && key !in DeviceCapabilityPolicy.readableSettingsAllowList) {
                    "Setting '$key' is not in the readable allow-list"
                } else null
            }
            DeviceCapability.CHANGE_APPROVED_SETTING -> {
                val key = action.arguments["key"]?.trim().orEmpty()
                val value = action.arguments["value"]?.trim().orEmpty()
                if (key !in DeviceCapabilityPolicy.writableSettingsAllowList) {
                    "Setting '$key' is not in the writable allow-list"
                } else if (value.isEmpty()) {
                    "change_approved_setting requires a non-empty value"
                } else {
                    validateSettingValue(key, value)
                }
            }
            DeviceCapability.LIST_LAUNCHABLE_APPS, DeviceCapability.GET_DEVICE_INFO -> null
        }
    }

    private fun validateHttpUrl(rawUrl: String): String? {
        if (rawUrl.isBlank()) return "URL must not be blank"
        val normalized = if ("://" !in rawUrl) "https://$rawUrl" else rawUrl
        val uri = runCatching { URI(normalized) }.getOrNull()
            ?: return "Malformed URL: '$rawUrl'"
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme !in allowedWebSchemes) {
            return "Blocked URL scheme '$scheme'. Only http and https are allowed."
        }
        if (uri.host.isNullOrBlank()) {
            return "URL must include a valid host: '$rawUrl'"
        }
        return null
    }

    private fun validateSettingValue(key: String, value: String): String? = when (key) {
        "screen_brightness" -> {
            val v = value.toIntOrNull()
            if (v == null || v !in 0..255) "screen_brightness must be an integer 0..255" else null
        }
        "screen_off_timeout" -> {
            val v = value.toLongOrNull()
            if (v == null || v !in 15_000L..1_800_000L) "screen_off_timeout must be 15000..1800000 ms" else null
        }
        "accelerometer_rotation" -> {
            if (value != "0" && value != "1") "accelerometer_rotation must be 0 or 1" else null
        }
        "font_scale" -> {
            val v = value.toFloatOrNull()
            if (v == null || v !in 0.8f..1.6f) "font_scale must be between 0.8 and 1.6" else null
        }
        else -> "Unsupported setting key '$key'"
    }

    fun normalizeHttpUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        return if ("://" !in trimmed) "https://$trimmed" else trimmed
    }

    /**
     * Safely unwraps search-engine redirect URLs (e.g. Google /goto?url=... or /url?q=...)
     * when the destination parameter is a valid http/https URL.
     */
    fun resolveRedirectUrl(rawUrl: String): String {
        val normalized = normalizeHttpUrl(rawUrl)
        val uri = runCatching { URI(normalized) }.getOrNull() ?: return normalized
        val host = uri.host?.lowercase().orEmpty()
        val path = uri.path?.lowercase().orEmpty()
        val isGoogleRedirect = (host == "google.com" || host.endsWith(".google.com")) &&
            (path == "/url" || path == "/goto")
        if (!isGoogleRedirect) return normalized
        val rawQuery = uri.rawQuery.orEmpty()
        if (rawQuery.isBlank()) return normalized
        for (pair in rawQuery.split('&')) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val key = pair.substring(0, idx).lowercase()
            if (key != "url" && key != "q") continue
            val encodedVal = pair.substring(idx + 1)
            val decoded = runCatching { java.net.URLDecoder.decode(encodedVal, "UTF-8") }.getOrNull()?.trim().orEmpty()
            if (decoded.isBlank()) continue
            val destUri = runCatching { URI(decoded) }.getOrNull() ?: continue
            val scheme = destUri.scheme?.lowercase().orEmpty()
            if (scheme in allowedWebSchemes && !destUri.host.isNullOrBlank()) {
                return decoded
            }
        }
        return normalized
    }

    fun redactSensitiveArgs(
        args: Map<String, String>,
        sensitiveFromResult: Boolean = false
    ): Map<String, String> =
        de.baumann.browser.ai.security.CredentialRedactor.redactActionArgs(args, sensitiveFromResult)
}
