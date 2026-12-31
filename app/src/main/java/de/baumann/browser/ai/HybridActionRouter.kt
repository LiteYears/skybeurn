package de.baumann.browser.ai

import de.baumann.browser.ai.shizuku.ShizukuConnection

/**
 * Routes a planned action to the narrowest execution surface.
 * Browser actions stay in WebView/DOM. Android actions are rejected unless
 * Shizuku permission is currently granted and the action is allow-listed.
 */
class HybridActionRouter(
    private val shizuku: ShizukuConnection,
    private val browserExecutor: BrowserActionExecutor,
    private val deviceExecutor: DeviceActionExecutor
) {
    suspend fun execute(action: AgentAction): ActionResult {
        return when (action) {
            is AgentAction.Browser -> browserExecutor.execute(action)
            is AgentAction.Device -> {
                if (!action.requiresShizuku) {
                    ActionResult.Rejected("Device action is not marked for Shizuku routing")
                } else if (!shizuku.hasGrantedAccess()) {
                    ActionResult.NeedsShizukuPermission
                } else if (!DeviceCapabilityPolicy.isAllowed(action.capability)) {
                    ActionResult.Rejected("Device capability is not allow-listed")
                } else {
                    deviceExecutor.execute(action)
                }
            }
        }
    }
}

sealed interface AgentAction {
    data class Browser(val operation: String, val arguments: Map<String, String>) : AgentAction
    data class Device(
        val capability: DeviceCapability,
        val arguments: Map<String, String> = emptyMap(),
        val requiresShizuku: Boolean = true,
        val requiresUserConfirmation: Boolean = false
    ) : AgentAction
}

enum class DeviceCapability {
    LIST_LAUNCHABLE_APPS,
    GET_PACKAGE_DETAILS,
    OPEN_INSTALLED_APP,
    READ_DEVICE_SETTINGS,
    CHANGE_APPROVED_SETTING
}

sealed interface ActionResult {
    data class Success(val summary: String) : ActionResult
    data class Failed(val reason: String) : ActionResult
    data class Rejected(val reason: String) : ActionResult
    data object NeedsShizukuPermission : ActionResult
    data object NeedsUserConfirmation : ActionResult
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
        DeviceCapability.CHANGE_APPROVED_SETTING
    )

    fun isAllowed(capability: DeviceCapability): Boolean = capability in allowed
}
