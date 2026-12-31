package de.baumann.browser.ai

import de.baumann.browser.ai.shizuku.ShizukuConnection

/**
 * Routes each planned action to the narrowest execution surface.
 * Device actions require a live, user-authorized Shizuku Binder and an
 * explicit confirmation when marked consequential.
 */
class HybridActionRouter(
    private val shizuku: ShizukuConnection,
    private val browserExecutor: BrowserActionExecutor,
    private val deviceExecutor: DeviceActionExecutor
) {
    suspend fun execute(
        action: AgentAction,
        userConfirmed: Boolean = false
    ): ActionResult {
        return when (action) {
            is AgentAction.Browser -> browserExecutor.execute(action)
            is AgentAction.Device -> {
                if (!action.requiresShizuku) {
                    ActionResult.Rejected("Device action is not marked for Shizuku routing")
                } else if (!DeviceCapabilityPolicy.isAllowed(action.capability)) {
                    ActionResult.Rejected("Device capability is not allow-listed")
                } else if ((action.requiresUserConfirmation || DeviceCapabilityPolicy.requiresConfirmation(action.capability)) && !userConfirmed) {
                    ActionResult.NeedsUserConfirmation
                } else if (!shizuku.hasGrantedAccess()) {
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
    FILL_FIELD,
    SCROLL,
    SWITCH_TAB,
    CLOSE_TAB,
    CAPTURE_SCREENSHOT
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

    // Confirmation is enforced locally; the model cannot disable this policy.
    fun requiresConfirmation(capability: DeviceCapability): Boolean = when (capability) {
        DeviceCapability.CHANGE_APPROVED_SETTING -> true
        else -> false
    }
}
