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
                    hostMatch -> VerificationResult(true, "Loaded $targetHost", "Active URL is ${after.url}", 0.95f, stateChanged = changed)
                    changed -> VerificationResult(true, "Loaded $targetUrl", "Redirected/loaded ${after.url}", 0.72f, stateChanged = true)
                    else -> VerificationResult(false, "Loaded $targetUrl", "URL remained ${after.url}", 0.8f, retryable = true, failureCause = de.baumann.browser.ai.model.FailureCause.LOADING_OR_TRANSITION)
                }
            }
            BrowserOperation.READ_PAGE -> {
                val ok = !after.isBlank || after.visibleText.isNotBlank() || after.elements.isNotEmpty()
                VerificationResult(
                    passed = ok,
                    expected = "Readable DOM snapshot",
                    actual = "${after.elements.size} elements, ${after.visibleText.length} chars, ${after.overlayInfos.size} overlays",
                    confidence = if (ok) 0.9f else 0.5f,
                    failureCause = if (ok) de.baumann.browser.ai.model.FailureCause.NONE else de.baumann.browser.ai.model.FailureCause.LOADING_OR_TRANSITION
                )
            }
            BrowserOperation.CLICK_ELEMENT,
            BrowserOperation.CLICK_AT -> {
                val urlChanged = after.url != before.url
                val textChanged = after.visibleText != before.visibleText
                val elemDelta = after.elements.size != before.elements.size
                val scrollChanged = after.scrollY != before.scrollY
                val stateChangedFlags = after.elements.map { it.stateFlags } != before.elements.map { it.stateFlags }
                val overlayChanged = after.overlays.size != before.overlays.size ||
                    after.overlayInfos.size != before.overlayInfos.size ||
                    after.overlayFingerprint != before.overlayFingerprint
                val overlayRemoved = de.baumann.browser.ai.browser.BrowserStateSynchronizer.didOverlayDisappear(before, after)
                val coveredBy = result.data["coveredBy"].orEmpty()
                val anyChange = urlChanged || textChanged || elemDelta || scrollChanged || stateChangedFlags || overlayChanged
                if (anyChange) {
                    val evidence = buildList {
                        if (urlChanged) add("URL changed")
                        if (overlayRemoved) add("overlay removed")
                        else if (overlayChanged) add("overlays ${before.overlayInfos.size.coerceAtLeast(before.overlays.size)}->${after.overlayInfos.size.coerceAtLeast(after.overlays.size)}")
                        if (stateChangedFlags && !elemDelta) add("control state changed")
                        if (elemDelta) add("elements ${before.elements.size}->${after.elements.size}")
                        if (scrollChanged) add("scrollY ${before.scrollY}->${after.scrollY}")
                        if (textChanged && !urlChanged) add("DOM text updated")
                    }.joinToString(", ")
                    VerificationResult(
                        passed = true,
                        expected = "UI state responds to click",
                        actual = evidence,
                        confidence = 0.92f,
                        stateChanged = true,
                        overlayRemoved = overlayRemoved
                    )
                } else {
                    val cause = when {
                        coveredBy.isNotBlank() || after.blockingOverlays.isNotEmpty() ->
                            de.baumann.browser.ai.model.FailureCause.OVERLAY_BLOCKING
                        action.operation == BrowserOperation.CLICK_AT ->
                            de.baumann.browser.ai.model.FailureCause.WRONG_TARGET_OR_COORDS
                        else ->
                            de.baumann.browser.ai.model.FailureCause.NO_DOM_CHANGE
                    }
                    val detail = if (coveredBy.isNotBlank()) {
                        "Click blocked by '$coveredBy' with no DOM change"
                    } else {
                        "No DOM/viewport change observed after click"
                    }
                    VerificationResult(
                        passed = false,
                        expected = "UI state responds to click",
                        actual = detail,
                        confidence = 0.78f,
                        retryable = false,
                        failureCause = cause,
                        stateChanged = false
                    )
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
                val cause = when {
                    validationMsg.isNotBlank() -> de.baumann.browser.ai.model.FailureCause.VALIDATION_ERROR
                    !matched -> de.baumann.browser.ai.model.FailureCause.NO_DOM_CHANGE
                    else -> de.baumann.browser.ai.model.FailureCause.NONE
                }
                VerificationResult(
                    passed = matched && validationMsg.isBlank(),
                    expected = "Field receives requested valid value",
                    actual = detail,
                    confidence = if (matched) 0.95f else 0.8f,
                    retryable = !matched && validationMsg.isBlank(),
                    failureCause = cause,
                    stateChanged = matched
                )
            }
            BrowserOperation.SELECT_OPTION -> {
                val matched = result.data["valueMatched"] == "true"
                VerificationResult(
                    passed = matched,
                    expected = "Dropdown option selected",
                    actual = result.summary,
                    confidence = if (matched) 0.95f else 0.75f,
                    retryable = !matched,
                    failureCause = if (matched) de.baumann.browser.ai.model.FailureCause.NONE else de.baumann.browser.ai.model.FailureCause.NO_DOM_CHANGE,
                    stateChanged = matched
                )
            }
            BrowserOperation.PRESS_ENTER -> {
                val urlChanged = after.url != before.url
                val submitted = result.data["submittedForm"] == "true"
                val textChanged = after.visibleText != before.visibleText
                if (urlChanged || submitted || textChanged) {
                    VerificationResult(
                        passed = true,
                        expected = "Form submits or Enter handled",
                        actual = if (urlChanged) "Navigated to ${after.url}" else "Form submission dispatched",
                        confidence = if (urlChanged) 0.92f else 0.75f,
                        stateChanged = urlChanged || textChanged
                    )
                } else {
                    VerificationResult(
                        passed = false,
                        expected = "Form submits or Enter handled",
                        actual = "No navigation or DOM change after Enter",
                        confidence = 0.7f,
                        retryable = false,
                        failureCause = de.baumann.browser.ai.model.FailureCause.NO_DOM_CHANGE,
                        stateChanged = false
                    )
                }
            }
            BrowserOperation.PRESS_KEY -> {
                val key = action.arguments["key"].orEmpty()
                val isEscape = key.equals("Escape", ignoreCase = true)
                val hadOverlay = before.overlayInfos.isNotEmpty() || before.overlays.isNotEmpty()
                val overlayRemoved = hadOverlay && de.baumann.browser.ai.browser.BrowserStateSynchronizer.didOverlayDisappear(before, after)
                val uiChanged = after.url != before.url ||
                    overlayRemoved ||
                    after.overlays.size != before.overlays.size ||
                    after.overlayInfos.size != before.overlayInfos.size ||
                    after.elements.size != before.elements.size ||
                    after.visibleText != before.visibleText
                if (isEscape && hadOverlay && !overlayRemoved) {
                    VerificationResult(
                        passed = false,
                        expected = "Escape dismisses active overlay",
                        actual = "Overlay remained visible after Escape",
                        confidence = 0.88f,
                        retryable = false,
                        failureCause = de.baumann.browser.ai.model.FailureCause.OVERLAY_NOT_DISMISSED,
                        stateChanged = false,
                        overlayRemoved = false
                    )
                } else {
                    VerificationResult(
                        passed = true,
                        expected = "Key '$key' dispatched",
                        actual = when {
                            overlayRemoved -> "Overlay dismissed via $key"
                            uiChanged -> "${result.summary} (UI updated)"
                            else -> result.summary
                        },
                        confidence = if (uiChanged) 0.9f else 0.6f,
                        stateChanged = uiChanged,
                        overlayRemoved = overlayRemoved
                    )
                }
            }
            BrowserOperation.DISMISS_OVERLAY -> {
                val targetId = action.arguments["overlayId"]?.toIntOrNull()
                val hadOverlay = before.overlayInfos.isNotEmpty() || before.overlays.isNotEmpty()
                val removed = if (hadOverlay) {
                    de.baumann.browser.ai.browser.BrowserStateSynchronizer.didOverlayDisappear(before, after, targetId)
                } else {
                    result.data["removed"] == "true"
                }
                val anyChange = removed || after.overlayFingerprint != before.overlayFingerprint || after.visibleText != before.visibleText
                if (removed) {
                    VerificationResult(
                        passed = true,
                        expected = "Overlay removed",
                        actual = "Overlay dismissed and verified absent (${result.data["strategy"].orEmpty()})",
                        confidence = 0.96f,
                        stateChanged = true,
                        overlayRemoved = true
                    )
                } else {
                    VerificationResult(
                        passed = false,
                        expected = "Overlay removed",
                        actual = "Overlay still present after ${result.data["strategy"].orEmpty().ifBlank { "dismiss" }} attempt",
                        confidence = 0.88f,
                        retryable = false,
                        failureCause = de.baumann.browser.ai.model.FailureCause.OVERLAY_NOT_DISMISSED,
                        stateChanged = anyChange,
                        overlayRemoved = false
                    )
                }
            }
            BrowserOperation.EXTRACT_CONTENT -> {
                val chars = result.data["charCount"]?.toIntOrNull() ?: 0
                val ok = chars > 0 || result.data["excerpt"].orEmpty().isNotBlank()
                VerificationResult(
                    passed = ok,
                    expected = "Extract underlying DOM content",
                    actual = if (ok) "Extracted $chars chars directly from DOM" else "No matching content found in DOM",
                    confidence = if (ok) 0.92f else 0.7f,
                    retryable = false,
                    failureCause = if (ok) de.baumann.browser.ai.model.FailureCause.NONE else de.baumann.browser.ai.model.FailureCause.ELEMENT_NOT_FOUND,
                    targetVisible = ok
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
                val targetVisible = result.data["targetVisible"] == "true"
                val contentExpanded = result.data["contentExpanded"] == "true" ||
                    (after.docHeight > before.docHeight + 40) ||
                    (after.maxScrollY > before.maxScrollY + 40)
                val requestedTarget = !action.arguments["targetText"].isNullOrBlank() || !action.arguments["heading"].isNullOrBlank()
                val moved = when {
                    scrolledToTarget -> true
                    contentExpanded -> true
                    dir in setOf("down", "bottom", "right") -> afterPos > beforePos || beforePos >= maxPos
                    dir in setOf("up", "top", "left") -> afterPos < beforePos || beforePos <= 0
                    else -> afterPos != beforePos
                }
                val passed = if (requestedTarget && result.data.containsKey("targetVisible")) {
                    targetVisible
                } else {
                    moved
                }
                val axisLabel = result.data["axis"]?.uppercase() ?: "Y"
                val extra = buildString {
                    if (contentExpanded) append(" [lazy-loaded]")
                    if (scrolledToTarget) append(if (targetVisible) " [target visible]" else " [target occluded/hidden]")
                }
                VerificationResult(
                    passed = passed,
                    expected = if (requestedTarget) "Locate and reveal target section" else "Scroll $dir",
                    actual = "scroll$axisLabel $beforePos -> $afterPos (max=$maxPos)$extra",
                    confidence = if (passed) 0.92f else 0.72f,
                    retryable = !passed && !scrolledToTarget,
                    failureCause = when {
                        passed -> de.baumann.browser.ai.model.FailureCause.NONE
                        scrolledToTarget && !targetVisible -> de.baumann.browser.ai.model.FailureCause.OVERLAY_BLOCKING
                        else -> de.baumann.browser.ai.model.FailureCause.SCROLL_STUCK
                    },
                    stateChanged = afterPos != beforePos || contentExpanded,
                    contentExpanded = contentExpanded,
                    targetVisible = targetVisible
                )
            }
            BrowserOperation.GO_BACK, BrowserOperation.GO_FORWARD -> {
                val changed = after.url != before.url
                VerificationResult(
                    passed = changed,
                    expected = "History navigation updates URL",
                    actual = "${before.url} -> ${after.url}",
                    confidence = if (changed) 0.9f else 0.65f,
                    failureCause = if (changed) de.baumann.browser.ai.model.FailureCause.NONE else de.baumann.browser.ai.model.FailureCause.NO_DOM_CHANGE,
                    stateChanged = changed
                )
            }
            BrowserOperation.RELOAD -> VerificationResult(true, "Tab reloaded", after.url.ifBlank { "Reload complete" }, 0.85f, stateChanged = true)
            BrowserOperation.NEW_TAB,
            BrowserOperation.SWITCH_TAB,
            BrowserOperation.CLOSE_TAB,
            BrowserOperation.LIST_TABS -> VerificationResult(true, "Tab operation complete", result.summary, 0.9f, stateChanged = true)
            BrowserOperation.CAPTURE_SCREENSHOT -> {
                val hasSize = (result.data["width"]?.toIntOrNull() ?: 0) > 0
                VerificationResult(hasSize, "Screenshot captured", result.summary, if (hasSize) 0.95f else 0.8f)
            }
            BrowserOperation.OCR_SCREEN -> {
                val count = result.data["regionCount"]?.toIntOrNull() ?: 0
                VerificationResult(true, "OCR text map scanned", "$count text regions found", if (count > 0) 0.92f else 0.6f)
            }
            BrowserOperation.WAIT_FOR_IDLE -> {
                val changed = after.visibleText != before.visibleText || after.overlayFingerprint != before.overlayFingerprint || after.docHeight != before.docHeight
                VerificationResult(true, "Wait elapsed", result.summary, 0.8f, stateChanged = changed)
            }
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
