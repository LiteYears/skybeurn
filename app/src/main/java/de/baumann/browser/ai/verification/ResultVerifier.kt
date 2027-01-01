package de.baumann.browser.ai.verification

import de.baumann.browser.ai.ActionResult
import de.baumann.browser.ai.AgentAction
import de.baumann.browser.ai.BrowserOperation
import de.baumann.browser.ai.DeviceCapability
import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.model.VerificationResult
import java.net.URI

/**
 * Postcondition verifier comparing pre/post DOM observations and executor payloads
 * after every routed action. Results feed back into both the planner and live timeline.
 */
class ResultVerifier {

    fun verify(
        action: AgentAction,
        result: ActionResult,
        before: DomSnapshot,
        after: DomSnapshot
    ): VerificationResult {
        when (result) {
            is ActionResult.Failed -> return VerificationResult(
                passed = false,
                expected = "Action succeeds",
                actual = result.reason,
                confidence = 0.95f,
                retryable = true
            )
            is ActionResult.Rejected -> return VerificationResult(
                passed = false,
                expected = "Action passes local policy",
                actual = "Rejected: ${result.reason}",
                confidence = 1.0f,
                retryable = false
            )
            ActionResult.NeedsShizukuPermission -> return VerificationResult(
                passed = false,
                expected = "Shizuku permission granted",
                actual = "Waiting for user to grant Shizuku access",
                confidence = 1.0f,
                retryable = true
            )
            ActionResult.NeedsUserConfirmation -> return VerificationResult(
                passed = false,
                expected = "Local user confirmation",
                actual = "Waiting for user approval",
                confidence = 1.0f,
                retryable = false
            )
            is ActionResult.Success -> {
                return when (action) {
                    is AgentAction.Browser -> verifyBrowser(action, result, before, after)
                    is AgentAction.Device -> verifyDevice(action, result)
                }
            }
        }
    }

    private fun verifyBrowser(
        action: AgentAction.Browser,
        result: ActionResult.Success,
        before: DomSnapshot,
        after: DomSnapshot
    ): VerificationResult {
        return when (action.operation) {
            BrowserOperation.NAVIGATE -> {
                val targetUrl = result.data["targetUrl"] ?: action.arguments["url"].orEmpty()
                val targetHost = hostOf(targetUrl)
                val afterHost = hostOf(after.url.ifBlank { result.data["url"].orEmpty() })
                val hostMatch = targetHost.isNotBlank() && (afterHost == targetHost || afterHost.endsWith(".$targetHost"))
                val changed = after.url != before.url && after.url.isNotBlank()
                when {
                    hostMatch -> VerificationResult(true, "Loaded $targetHost", "Active URL is ${after.url}", 0.95f)
                    changed -> VerificationResult(true, "Loaded $targetUrl", "Redirected/loaded ${after.url}", 0.72f)
                    else -> VerificationResult(false, "Loaded $targetUrl", "URL remained ${after.url}", 0.8f, retryable = true)
                }
            }
            BrowserOperation.READ_PAGE -> {
                val ok = !after.isBlank || after.visibleText.isNotBlank() || after.elements.isNotEmpty()
                VerificationResult(
                    passed = ok,
                    expected = "Readable DOM snapshot",
                    actual = "${after.elements.size} elements, ${after.visibleText.length} chars",
                    confidence = if (ok) 0.9f else 0.5f
                )
            }
            BrowserOperation.CLICK_ELEMENT,
            BrowserOperation.CLICK_AT -> {
                val urlChanged = after.url != before.url
                val textChanged = after.visibleText != before.visibleText
                val elemDelta = after.elements.size != before.elements.size
                val scrollChanged = after.scrollY != before.scrollY
                val stateChanged = after.elements.map { it.stateFlags } != before.elements.map { it.stateFlags }
                val overlayChanged = after.overlays.size != before.overlays.size
                if (urlChanged || textChanged || elemDelta || scrollChanged || stateChanged || overlayChanged) {
                    val evidence = buildList {
                        if (urlChanged) add("URL changed")
                        if (overlayChanged) add("overlays ${before.overlays.size}->${after.overlays.size}")
                        if (stateChanged && !elemDelta) add("control state changed")
                        if (elemDelta) add("elements ${before.elements.size}->${after.elements.size}")
                        if (scrollChanged) add("scrollY ${before.scrollY}->${after.scrollY}")
                        if (textChanged && !urlChanged) add("DOM text updated")
                    }.joinToString(", ")
                    VerificationResult(true, "UI state responds to click", evidence, 0.90f)
                } else {
                    VerificationResult(true, "Click dispatched", "Click sent; no major DOM delta observed yet", 0.50f)
                }
            }
            BrowserOperation.FILL_FIELD -> {
                val matched = result.data["valueMatched"] == "true"
                val isSensitive = result.data["sensitive"] == "true"
                val validationMsg = result.data["validationError"].orEmpty()
                val detail = when {
                    validationMsg.isNotBlank() && isSensitive -> "Sensitive field updated (validation: ${validationMsg.take(80)})"
                    validationMsg.isNotBlank() -> "Validation error: ${validationMsg.take(90)}"
                    isSensitive && matched -> "Sensitive field updated (value redacted)"
                    isSensitive -> "Sensitive field value mismatch"
                    matched -> "Input value confirmed in DOM"
                    else -> "Input value did not match after dispatch"
                }
                VerificationResult(
                    passed = matched && validationMsg.isBlank(),
                    expected = "Field receives requested valid value",
                    actual = detail,
                    confidence = if (matched) 0.95f else 0.8f,
                    retryable = !matched && validationMsg.isBlank()
                )
            }
            BrowserOperation.SELECT_OPTION -> {
                val matched = result.data["valueMatched"] == "true"
                VerificationResult(
                    passed = matched,
                    expected = "Dropdown option selected",
                    actual = result.summary,
                    confidence = if (matched) 0.95f else 0.75f,
                    retryable = !matched
                )
            }
            BrowserOperation.PRESS_ENTER -> {
                val urlChanged = after.url != before.url
                val submitted = result.data["submittedForm"] == "true"
                if (urlChanged || submitted || after.visibleText != before.visibleText) {
                    VerificationResult(
                        passed = true,
                        expected = "Form submits or Enter handled",
                        actual = if (urlChanged) "Navigated to ${after.url}" else "Form submission dispatched",
                        confidence = if (urlChanged) 0.92f else 0.7f
                    )
                } else {
                    VerificationResult(true, "Enter dispatched", "No navigation detected after Enter", 0.45f)
                }
            }
            BrowserOperation.PRESS_KEY -> {
                val uiChanged = after.url != before.url ||
                    after.overlays.size != before.overlays.size ||
                    after.elements.size != before.elements.size ||
                    after.visibleText != before.visibleText
                VerificationResult(
                    passed = true,
                    expected = "Key '${action.arguments["key"].orEmpty()}' dispatched",
                    actual = if (uiChanged) "${result.summary} (UI updated)" else result.summary,
                    confidence = if (uiChanged) 0.88f else 0.65f
                )
            }
            BrowserOperation.SCROLL -> {
                val beforePos = result.data["beforePos"]?.toIntOrNull()
                    ?: result.data["beforeY"]?.toIntOrNull()
                    ?: before.scrollY
                val afterPos = result.data["afterPos"]?.toIntOrNull()
                    ?: result.data["afterY"]?.toIntOrNull()
                    ?: after.scrollY
                val maxPos = result.data["maxPos"]?.toIntOrNull() ?: before.maxScrollY
                val dir = action.arguments["direction"]?.lowercase() ?: "down"
                val scrolledToTarget = result.data["scrolledToTarget"] == "true"
                val moved = when {
                    scrolledToTarget -> true
                    dir in setOf("down", "bottom", "right") -> afterPos > beforePos || beforePos >= maxPos
                    dir in setOf("up", "top", "left") -> afterPos < beforePos || beforePos <= 0
                    else -> afterPos != beforePos
                }
                val axisLabel = result.data["axis"]?.uppercase() ?: "Y"
                VerificationResult(
                    passed = moved,
                    expected = "Scroll $dir",
                    actual = "scroll$axisLabel $beforePos -> $afterPos (max=$maxPos)",
                    confidence = if (moved) 0.92f else 0.65f,
                    retryable = !moved
                )
            }
            BrowserOperation.GO_BACK, BrowserOperation.GO_FORWARD -> {
                val changed = after.url != before.url
                VerificationResult(
                    passed = changed,
                    expected = "History navigation updates URL",
                    actual = "${before.url} -> ${after.url}",
                    confidence = if (changed) 0.9f else 0.55f
                )
            }
            BrowserOperation.RELOAD -> VerificationResult(true, "Tab reloaded", after.url.ifBlank { "Reload complete" }, 0.85f)
            BrowserOperation.NEW_TAB,
            BrowserOperation.SWITCH_TAB,
            BrowserOperation.CLOSE_TAB,
            BrowserOperation.LIST_TABS -> VerificationResult(true, "Tab operation complete", result.summary, 0.9f)
            BrowserOperation.CAPTURE_SCREENSHOT -> {
                val hasSize = (result.data["width"]?.toIntOrNull() ?: 0) > 0
                VerificationResult(hasSize, "Screenshot captured", result.summary, if (hasSize) 0.95f else 0.8f)
            }
            BrowserOperation.OCR_SCREEN -> {
                val count = result.data["regionCount"]?.toIntOrNull() ?: 0
                VerificationResult(true, "OCR text map scanned", "$count text regions found", if (count > 0) 0.92f else 0.6f)
            }
            BrowserOperation.WAIT_FOR_IDLE -> VerificationResult(true, "Wait elapsed", result.summary, 0.8f)
        }
    }

    private fun verifyDevice(action: AgentAction.Device, result: ActionResult.Success): VerificationResult {
        return when (action.capability) {
            DeviceCapability.LIST_LAUNCHABLE_APPS -> {
                val count = result.data["count"]?.toIntOrNull() ?: 0
                VerificationResult(count >= 0, "Launchable app list", "$count apps reported", 0.9f)
            }
            DeviceCapability.GET_PACKAGE_DETAILS -> {
                val pkg = result.data["package"].orEmpty()
                val ok = pkg == action.arguments["package"]
                VerificationResult(ok, "Package details for ${action.arguments["package"]}", result.summary, if (ok) 0.95f else 0.6f)
            }
            DeviceCapability.OPEN_INSTALLED_APP -> {
                val ok = result.data["launched"] == "true"
                VerificationResult(ok, "App launch intent started", result.summary, if (ok) 0.85f else 0.7f)
            }
            DeviceCapability.READ_DEVICE_SETTINGS -> {
                val hasData = result.data.isNotEmpty()
                VerificationResult(hasData, "Allow-listed settings read", result.summary, if (hasData) 0.9f else 0.5f)
            }
            DeviceCapability.GET_DEVICE_INFO -> {
                val hasModel = !result.data["model"].isNullOrBlank()
                VerificationResult(hasModel, "Device & Shizuku info read", result.summary, if (hasModel) 0.95f else 0.6f)
            }
            DeviceCapability.CHANGE_APPROVED_SETTING -> {
                val requested = result.data["requested"].orEmpty()
                val actual = result.data["actual"].orEmpty()
                val exactMatch = requested.isNotEmpty() && actual.isNotEmpty() &&
                    (actual == requested || actual.toFloatOrNull() == requested.toFloatOrNull())
                VerificationResult(
                    passed = exactMatch,
                    expected = "${result.data["key"]}=$requested",
                    actual = "${result.data["key"]}=$actual",
                    confidence = if (exactMatch) 0.98f else 0.75f,
                    retryable = !exactMatch
                )
            }
        }
    }

    private fun hostOf(rawUrl: String): String {
        if (rawUrl.isBlank()) return ""
        val normalized = if ("://" !in rawUrl) "https://$rawUrl" else rawUrl
        return runCatching { URI(normalized).host?.lowercase()?.removePrefix("www.").orEmpty() }.getOrDefault("")
    }
}
