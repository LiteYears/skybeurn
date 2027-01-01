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
            is ActionResult.NeedsVaultCredentials -> return VerificationResult(
                passed = false,
                expected = "Domain-matched vault credentials",
                actual = "Waiting for user to enter credentials for '${result.host}' in the Vault prompt",
                confidence = 1.0f,
                retryable = true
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
                val afterUrl = after.url.ifBlank { result.data["url"].orEmpty() }
                val afterTitle = after.title.ifBlank { result.data["title"].orEmpty() }
                val afterHost = hostOf(afterUrl)
                val hostMatch = targetHost.isNotBlank() && (afterHost == targetHost || afterHost.endsWith(".$targetHost"))
                val changed = after.url != before.url && after.url.isNotBlank()
                val errorPage = result.data["errorPage"] == "true" || isErrorPage(afterTitle, afterUrl, after.visibleText)
                val loadStatus = result.data["loadStatus"].orEmpty()
                val researchProgress = result.data["researchProgress"].orEmpty()
                val statusTag = listOf(loadStatus, researchProgress).filter { it.isNotBlank() }.joinToString(", ")
                val suffix = if (statusTag.isNotBlank()) " [$statusTag]" else ""
                when {
                    errorPage || loadStatus == "ERROR_PAGE" -> VerificationResult(
                        passed = false,
                        expected = "Loaded usable page at $targetUrl",
                        actual = "ERROR_PAGE: '${afterTitle.ifBlank { afterUrl }}' (research NOT advanced)",
                        confidence = 0.95f,
                        retryable = false,
                        failureCause = de.baumann.browser.ai.model.FailureCause.NAVIGATION_CHANGED,
                        stateChanged = changed
                    )
                    hostMatch -> VerificationResult(true, "Loaded $targetHost", "Active URL is $afterUrl$suffix", 0.95f, stateChanged = changed)
                    changed -> VerificationResult(true, "Loaded $targetUrl", "Redirected/loaded $afterUrl$suffix", 0.72f, stateChanged = true)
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
                val a11yChanged = after.accessibilityTargets.map { it.label } != before.accessibilityTargets.map { it.label }
                val overlayChanged = after.overlays.size != before.overlays.size ||
                    after.overlayInfos.size != before.overlayInfos.size ||
                    after.overlayFingerprint != before.overlayFingerprint
                val overlayRemoved = de.baumann.browser.ai.browser.BrowserStateSynchronizer.didOverlayDisappear(before, after)
                val beforeOcrSet = before.ocrRegions.map { it.text.lowercase().trim() }.filter { it.isNotBlank() }.toSet()
                val afterOcrSet = after.ocrRegions.map { it.text.lowercase().trim() }.filter { it.isNotBlank() }.toSet()
                val newOcrLines = if (beforeOcrSet.isNotEmpty() && afterOcrSet.isNotEmpty()) {
                    afterOcrSet - beforeOcrSet
                } else {
                    emptySet()
                }
                val ocrChanged = newOcrLines.isNotEmpty() ||
                    (beforeOcrSet.isNotEmpty() && afterOcrSet.isNotEmpty() && (beforeOcrSet - afterOcrSet).size >= 2)

                val tapX = result.data["tapX"]?.toFloatOrNull() ?: action.arguments["x"]?.toFloatOrNull()
                val tapY = result.data["tapY"]?.toFloatOrNull() ?: action.arguments["y"]?.toFloatOrNull()
                val visualDelta = de.baumann.browser.ai.vision.VisualDeltaVerifier.compare(
                    before = before.visualSignature,
                    after = after.visualSignature,
                    targetX = tapX,
                    targetY = tapY
                )
                val visualChanged = visualDelta?.significant == true
                val isIframeContainer = result.data["isIframeContainer"] == "true" ||
                    result.data["tag"].equals("iframe", ignoreCase = true)
                val iframeAccessible = result.data["iframeAccessible"] != "false"
                val iframeOrigin = result.data["iframeOrigin"].orEmpty()

                val coveredBy = result.data["coveredBy"].orEmpty()
                val anyChange = urlChanged || textChanged || elemDelta || scrollChanged ||
                    stateChangedFlags || a11yChanged || overlayChanged || ocrChanged || visualChanged
                if (anyChange) {
                    val evidence = buildList {
                        if (urlChanged) add("URL changed")
                        if (overlayRemoved) add("overlay removed")
                        else if (overlayChanged) add("overlays ${before.overlayInfos.size.coerceAtLeast(before.overlays.size)}->${after.overlayInfos.size.coerceAtLeast(after.overlays.size)}")
                        if (stateChangedFlags && !elemDelta) add("control state changed")
                        if (a11yChanged) add("accessibility state updated")
                        if (elemDelta) add("elements ${before.elements.size}->${after.elements.size}")
                        if (scrollChanged) add("scrollY ${before.scrollY}->${after.scrollY}")
                        if (textChanged && !urlChanged) add("DOM text updated")
                        if (ocrChanged) {
                            val sample = newOcrLines.take(3).joinToString(", ") { it.take(24) }
                            add(if (sample.isNotBlank()) "OCR updated (+$sample)" else "OCR layout changed")
                        }
                        if (visualChanged) {
                            val scope = if (visualDelta.localSignificant) "local visual change" else "visual change"
                            add("$scope (${visualDelta.summary()})")
                        }
                    }.joinToString(", ")
                    val strongEvidence = urlChanged || overlayRemoved || textChanged || elemDelta || stateChangedFlags || a11yChanged
                    val conf = when {
                        strongEvidence -> 0.92f
                        ocrChanged -> 0.84f
                        visualChanged -> 0.72f
                        else -> 0.78f
                    }
                    VerificationResult(
                        passed = true,
                        expected = "UI state responds to click",
                        actual = evidence,
                        confidence = conf,
                        stateChanged = true,
                        overlayRemoved = overlayRemoved
                    )
                } else {
                    val cause = when {
                        coveredBy.isNotBlank() || after.blockingOverlays.isNotEmpty() ->
                            de.baumann.browser.ai.model.FailureCause.OVERLAY_BLOCKING
                        isIframeContainer && !iframeAccessible ->
                            de.baumann.browser.ai.model.FailureCause.CROSS_ORIGIN_IFRAME
                        isIframeContainer ->
                            de.baumann.browser.ai.model.FailureCause.TARGET_IS_CONTAINER
                        action.operation == BrowserOperation.CLICK_AT ->
                            de.baumann.browser.ai.model.FailureCause.WRONG_TARGET_OR_COORDS
                        else ->
                            de.baumann.browser.ai.model.FailureCause.NO_DOM_CHANGE
                    }
                    val detail = when {
                        coveredBy.isNotBlank() ->
                            "Click blocked by '$coveredBy' with no DOM change"
                        isIframeContainer && !iframeAccessible ->
                            "Touch landed on cross-origin iframe container (${iframeOrigin.ifBlank { "isolated" }}) with NO DOM, OCR, or visual change — do NOT retry same coordinates"
                        isIframeContainer ->
                            "Touch targeted iframe container rather than an inner control with no state change"
                        action.operation == BrowserOperation.CLICK_AT -> {
                            val visNote = visualDelta?.let { " (visual ${it.summary()})" }.orEmpty()
                            "Tap dispatched, but NO DOM, OCR, or visual change observed$visNote — do NOT repeat these coordinates"
                        }
                        else ->
                            "No DOM/viewport/OCR/visual change observed after click"
                    }
                    VerificationResult(
                        passed = false,
                        expected = "UI state responds to click",
                        actual = detail,
                        confidence = 0.85f,
                        retryable = false,
                        failureCause = cause,
                        stateChanged = false
                    )
                }
            }
            BrowserOperation.FILL_FIELD,
            BrowserOperation.FILL_VAULT_CREDENTIAL -> {
                val matched = result.data["valueMatched"] == "true"
                val truncated = result.data["truncated"] == "true"
                val isSensitive = result.data["sensitive"] == "true"
                val submitBlocked = result.data["submitBlocked"] == "true"
                val expectedLen = result.data["expectedLength"]
                val actualLen = result.data["actualLength"]
                val validationMsg = result.data["validationError"].orEmpty()
                val detail = when {
                    validationMsg.isNotBlank() && isSensitive -> "Sensitive field updated (validation: ${validationMsg.take(80)})"
                    validationMsg.isNotBlank() -> "Validation error: ${validationMsg.take(90)}"
                    isSensitive && matched -> "Sensitive field updated (value redacted)"
                    isSensitive -> "Sensitive field value mismatch"
                    truncated && submitBlocked -> "Input truncated ($actualLen/$expectedLen chars); premature form submission blocked"
                    truncated -> "Input truncated ($actualLen/$expectedLen chars)"
                    matched -> "Input value confirmed in DOM (${actualLen ?: "exact"} chars)"
                    else -> "Input value did not match after dispatch (${actualLen ?: "?"}/${expectedLen ?: "?"} chars)"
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
                    confidence = if (matched) 0.95f else 0.85f,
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
            BrowserOperation.EXTRACT_CONTENT,
            BrowserOperation.EXTRACT_SECTION -> {
                val chars = result.data["charCount"]?.toIntOrNull() ?: 0
                val requestedQuery = action.arguments["heading"] ?: action.arguments["query"] ?: action.arguments["section"]
                val foundTarget = result.data["foundTarget"] != "false"
                val scope = result.data["scope"].orEmpty()
                val targetHeading = result.data["targetHeading"].orEmpty()
                val startOff = result.data["startOffset"]?.toIntOrNull() ?: 0
                val endOff = result.data["endOffset"]?.toIntOrNull() ?: chars
                val truncated = result.data["truncated"] == "true"
                val hasText = chars > 0 || result.data["excerpt"].orEmpty().isNotBlank()
                val ok = hasText && (requestedQuery.isNullOrBlank() || foundTarget)
                val detail = when {
                    !requestedQuery.isNullOrBlank() && !foundTarget ->
                        "HEADING_NOT_FOUND: requested section '$requestedQuery' missing"
                    ok && targetHeading.isNotBlank() ->
                        "Extracted $chars chars from '$targetHeading' ($startOff..$endOff)${if (truncated) " [truncated]" else ""}"
                    ok ->
                        "Extracted $chars chars from ${scope.ifBlank { "DOM" }} ($startOff..$endOff)${if (truncated) " [truncated]" else ""}"
                    else ->
                        "No matching content found in DOM"
                }
                VerificationResult(
                    passed = ok,
                    expected = if (!requestedQuery.isNullOrBlank()) "Extract section '$requestedQuery'" else "Extract underlying DOM content",
                    actual = detail,
                    confidence = if (ok) 0.92f else 0.85f,
                    retryable = false,
                    failureCause = if (ok) de.baumann.browser.ai.model.FailureCause.NONE else de.baumann.browser.ai.model.FailureCause.ELEMENT_NOT_FOUND,
                    targetVisible = ok
                )
            }
            BrowserOperation.FIND_IN_DOCUMENT -> {
                val matchCount = result.data["matchCount"]?.toIntOrNull() ?: 0
                val hasExcerpt = result.data["excerpt"].orEmpty().isNotBlank()
                val ok = matchCount > 0 || hasExcerpt
                VerificationResult(
                    passed = ok,
                    expected = "Find matches for '${action.arguments["query"].orEmpty()}'",
                    actual = if (ok) "Found $matchCount matching snippet(s) in document" else "No matching snippets found in document",
                    confidence = if (ok) 0.9f else 0.8f,
                    retryable = false,
                    failureCause = if (ok) de.baumann.browser.ai.model.FailureCause.NONE else de.baumann.browser.ai.model.FailureCause.ELEMENT_NOT_FOUND,
                    targetVisible = ok
                )
            }
            BrowserOperation.FIND_HEADING -> {
                val found = result.data["foundTarget"] == "true"
                val heading = result.data["targetHeading"].orEmpty()
                VerificationResult(
                    passed = found,
                    expected = "Locate heading '${action.arguments["heading"] ?: action.arguments["query"].orEmpty()}'",
                    actual = if (found) "Located heading '$heading'" else "HEADING_NOT_FOUND: no matching HTML heading",
                    confidence = if (found) 0.92f else 0.85f,
                    retryable = false,
                    failureCause = if (found) de.baumann.browser.ai.model.FailureCause.NONE else de.baumann.browser.ai.model.FailureCause.ELEMENT_NOT_FOUND,
                    targetVisible = found
                )
            }
            BrowserOperation.EXTRACT_ELEMENT -> {
                val chars = result.data["charCount"]?.toIntOrNull() ?: 0
                val ok = chars > 0 || result.data["excerpt"].orEmpty().isNotBlank()
                VerificationResult(
                    passed = ok,
                    expected = "Extract DOM element text",
                    actual = if (ok) "Extracted $chars chars from element" else "Element empty or not found",
                    confidence = if (ok) 0.9f else 0.8f,
                    retryable = false,
                    failureCause = if (ok) de.baumann.browser.ai.model.FailureCause.NONE else de.baumann.browser.ai.model.FailureCause.ELEMENT_NOT_FOUND,
                    targetVisible = ok
                )
            }
            BrowserOperation.EXTRACT_PAGE_CONTENT -> {
                val chars = result.data["charCount"]?.toIntOrNull() ?: 0
                val startOff = result.data["startOffset"]?.toIntOrNull() ?: 0
                val endOff = result.data["endOffset"]?.toIntOrNull() ?: chars
                val ok = chars > 0 || result.data["excerpt"].orEmpty().isNotBlank()
                VerificationResult(
                    passed = ok,
                    expected = "Extract main article content",
                    actual = if (ok) "Extracted $chars chars ($startOff..$endOff)" else "No article content found",
                    confidence = if (ok) 0.92f else 0.8f,
                    retryable = false,
                    failureCause = if (ok) de.baumann.browser.ai.model.FailureCause.NONE else de.baumann.browser.ai.model.FailureCause.ELEMENT_NOT_FOUND,
                    targetVisible = ok
                )
            }
            BrowserOperation.RESTORE_SCROLL -> {
                val targetY = result.data["targetY"]?.toIntOrNull()
                val afterY = result.data["afterY"]?.toIntOrNull() ?: after.scrollY
                val ok = targetY == null || kotlin.math.abs(afterY - targetY) <= 120
                VerificationResult(
                    passed = ok,
                    expected = "Restore scroll position",
                    actual = "scrollY ${result.data["beforeY"] ?: before.scrollY} -> $afterY",
                    confidence = if (ok) 0.9f else 0.7f,
                    stateChanged = afterY != before.scrollY
                )
            }
            BrowserOperation.RECORD_PRODUCT_SPEC -> {
                val status = result.data["verificationStatus"].orEmpty()
                val product = action.arguments["product"].orEmpty()
                val field = action.arguments["field"].orEmpty()
                VerificationResult(
                    passed = true,
                    expected = "Record $product.$field in research ledger",
                    actual = "$product.$field recorded [$status]",
                    confidence = 0.95f,
                    stateChanged = true
                )
            }
            BrowserOperation.GET_RESEARCH_STATUS -> VerificationResult(
                passed = true,
                expected = "Read research ledger status",
                actual = result.summary,
                confidence = 0.98f,
                stateChanged = false
            )
            BrowserOperation.SCROLL -> {
                val beforePos = result.data["beforePos"]?.toIntOrNull()
                    ?: result.data["beforeY"]?.toIntOrNull()
                    ?: before.scrollY
                val afterPos = result.data["afterPos"]?.toIntOrNull()
                    ?: result.data["afterY"]?.toIntOrNull()
                    ?: after.scrollY
                val maxPos = result.data["maxPos"]?.toIntOrNull() ?: before.maxScrollY
                val dir = action.arguments["direction"]?.lowercase() ?: "down"
                val scrollStatusStr = result.data["scrollStatus"].orEmpty()
                val scrollStatus = runCatching {
                    de.baumann.browser.ai.model.ScrollVerificationStatus.valueOf(scrollStatusStr)
                }.getOrNull()
                val alreadyVisible = result.data["alreadyVisible"] == "true"
                val scrolledToTarget = result.data["scrolledToTarget"] == "true"
                val targetVisible = result.data["targetVisible"] == "true" ||
                    scrollStatus == de.baumann.browser.ai.model.ScrollVerificationStatus.TARGET_VISIBLE
                val occluded = result.data["occluded"] == "true" ||
                    scrollStatus == de.baumann.browser.ai.model.ScrollVerificationStatus.TARGET_OCCLUDED
                val contentExpanded = result.data["contentExpanded"] == "true" ||
                    (after.docHeight > before.docHeight + 40) ||
                    (after.maxScrollY > before.maxScrollY + 40)
                val requestedTarget = !action.arguments["targetText"].isNullOrBlank() || !action.arguments["heading"].isNullOrBlank()
                val stuck = de.baumann.browser.ai.browser.BrowserActionHelpers.isScrollStuck(
                    direction = dir,
                    beforePos = beforePos,
                    afterPos = afterPos,
                    maxPos = maxPos,
                    alreadyVisible = alreadyVisible,
                    contentExpanded = contentExpanded
                )
                val moved = when {
                    alreadyVisible -> true
                    contentExpanded -> true
                    stuck -> false
                    dir == "top" -> afterPos <= 24 || afterPos < beforePos
                    dir in setOf("down", "bottom", "right") -> afterPos > beforePos || beforePos >= maxPos
                    dir in setOf("up", "left") -> afterPos < beforePos || beforePos <= 0
                    else -> afterPos != beforePos
                }
                val passed = when {
                    scrollStatus == de.baumann.browser.ai.model.ScrollVerificationStatus.SCROLL_EXECUTION_FAILED -> false
                    alreadyVisible && requestedTarget && !occluded -> true
                    scrollStatus != null && requestedTarget ->
                        scrollStatus == de.baumann.browser.ai.model.ScrollVerificationStatus.TARGET_VISIBLE
                    requestedTarget && result.data.containsKey("targetVisible") -> targetVisible
                    dir == "top" && !requestedTarget -> afterPos <= 24 || (beforePos <= 12 && afterPos <= 12)
                    stuck -> false
                    else -> moved
                }
                val axisLabel = result.data["axis"]?.uppercase() ?: "Y"
                val stratTag = result.data["strategyUsed"]?.takeIf { it.isNotBlank() }?.let { " via=$it" }.orEmpty()
                val extra = buildString {
                    if (alreadyVisible) append(" [ALREADY_VISIBLE — no scroll needed]")
                    if (contentExpanded) append(" [lazy-loaded]")
                    if (stuck && !requestedTarget) append(" [NO_PROGRESS]")
                    if (scrollStatus != null && !alreadyVisible) append(" [$scrollStatus]")
                    else if (scrolledToTarget && !alreadyVisible) append(if (targetVisible) " [target visible]" else if (occluded) " [target occluded]" else " [target outside viewport]")
                    append(stratTag)
                }
                val failureCause = when {
                    passed -> de.baumann.browser.ai.model.FailureCause.NONE
                    scrollStatus == de.baumann.browser.ai.model.ScrollVerificationStatus.TARGET_NOT_FOUND ->
                        de.baumann.browser.ai.model.FailureCause.ELEMENT_NOT_FOUND
                    scrollStatus == de.baumann.browser.ai.model.ScrollVerificationStatus.TARGET_OCCLUDED ->
                        de.baumann.browser.ai.model.FailureCause.OVERLAY_BLOCKING
                    scrollStatus == de.baumann.browser.ai.model.ScrollVerificationStatus.TARGET_OUTSIDE_VIEWPORT ->
                        de.baumann.browser.ai.model.FailureCause.SCROLL_STUCK
                    scrollStatus == de.baumann.browser.ai.model.ScrollVerificationStatus.SCROLL_EXECUTION_FAILED ->
                        de.baumann.browser.ai.model.FailureCause.SCROLL_STUCK
                    scrolledToTarget && occluded -> de.baumann.browser.ai.model.FailureCause.OVERLAY_BLOCKING
                    else -> de.baumann.browser.ai.model.FailureCause.SCROLL_STUCK
                }
                VerificationResult(
                    passed = passed,
                    expected = if (requestedTarget) "Locate and reveal target section" else "Scroll $dir",
                    actual = "scroll$axisLabel $beforePos -> $afterPos (max=$maxPos)$extra",
                    confidence = if (passed) 0.92f else 0.88f,
                    retryable = false,
                    failureCause = failureCause,
                    stateChanged = (!alreadyVisible && afterPos != beforePos) || contentExpanded,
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
            BrowserOperation.NEW_TAB -> {
                val loadStatus = result.data["loadStatus"].orEmpty()
                val researchProgress = result.data["researchProgress"].orEmpty()
                val errPage = result.data["errorPage"] == "true" ||
                    loadStatus == "ERROR_PAGE" ||
                    isErrorPage(after.title.ifBlank { result.data["title"].orEmpty() }, after.url.ifBlank { result.data["url"].orEmpty() }, after.visibleText)
                if (errPage) {
                    VerificationResult(
                        passed = false,
                        expected = "Open usable page in new tab",
                        actual = "Tab opened but landed on ERROR_PAGE: ${result.data["title"]?.ifBlank { result.data["url"] } ?: after.title} (research NOT advanced; URL blocklisted)",
                        confidence = 0.94f,
                        retryable = false,
                        failureCause = de.baumann.browser.ai.model.FailureCause.NAVIGATION_CHANGED,
                        stateChanged = true
                    )
                } else {
                    val progressNote = when (researchProgress) {
                        "NEW_WORKING_SOURCE" -> "tab opened, page loaded, NOT YET INSPECTED"
                        "ALREADY_INSPECTED" -> "tab opened, domain already inspected"
                        "SEARCH_ENGINE" -> "tab opened on search engine (not a research source)"
                        else -> "tab opened (${loadStatus.ifBlank { "unverified load" }})"
                    }
                    VerificationResult(
                        passed = true,
                        expected = "Tab operation complete",
                        actual = "${result.summary} [$progressNote]",
                        confidence = 0.9f,
                        stateChanged = true
                    )
                }
            }
            BrowserOperation.SWITCH_TAB -> {
                val changed = after.url != before.url || after.visibleText != before.visibleText || after.title != before.title
                VerificationResult(
                    passed = true,
                    expected = "Switch reveals target tab state",
                    actual = if (changed) "${result.summary} [active page changed]" else "${result.summary} [no change — same page/content]",
                    confidence = if (changed) 0.9f else 0.6f,
                    stateChanged = changed
                )
            }
            BrowserOperation.CLOSE_TAB -> VerificationResult(
                passed = true,
                expected = "Tab closed",
                actual = result.summary,
                confidence = 0.9f,
                stateChanged = after.activeTabIndex != before.activeTabIndex || after.url != before.url
            )
            BrowserOperation.LIST_TABS -> VerificationResult(
                passed = true,
                expected = "Open tabs listed",
                actual = result.summary,
                confidence = 0.9f,
                stateChanged = false
            )
            BrowserOperation.CAPTURE_SCREENSHOT -> {
                val hasSize = (result.data["width"]?.toIntOrNull() ?: 0) > 0
                VerificationResult(hasSize, "Screenshot captured", result.summary, if (hasSize) 0.95f else 0.8f)
            }
            BrowserOperation.OCR_SCREEN -> {
                val count = result.data["regionCount"]?.toIntOrNull() ?: 0
                VerificationResult(true, "OCR text map scanned", "$count text regions found", if (count > 0) 0.92f else 0.6f)
            }
            BrowserOperation.WAIT_FOR_IDLE -> {
                val reason = result.data["terminationReason"].orEmpty()
                val productive = result.data["productive"] == "true"
                val changed = productive ||
                    after.visibleText != before.visibleText ||
                    after.overlayFingerprint != before.overlayFingerprint ||
                    after.docHeight != before.docHeight
                VerificationResult(
                    passed = true,
                    expected = "Wait until DOM/load settles",
                    actual = if (reason.isNotBlank()) "Wait ended: $reason (${result.data["ms"] ?: "?"}ms)" else result.summary,
                    confidence = if (changed) 0.9f else 0.7f,
                    stateChanged = changed
                )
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

    companion object {
        private val ERROR_TITLE_PATTERNS = listOf(
            "error 400", "400 bad request", "error 403", "403 forbidden",
            "error 404", "404 not found", "404 error", "page not found",
            "error 500", "500 internal server error", "error 502", "error 503",
            "webpage not available", "can't reach this page", "err_name_not_resolved",
            "err_connection_refused", "err_connection_timed_out", "nothing here"
        )

        private val SOFT_404_BODY_PATTERNS = listOf(
            "400. that’s an error", "400. that's an error", "the requested url /goto",
            "couldn't find that page", "couldn’t find that page",
            "page you're looking for", "page you’re looking for",
            "this page does not exist", "this page doesn't exist", "this page doesn’t exist",
            "page has been removed", "sorry, we couldn't find", "sorry, we couldn’t find"
        )

        fun isErrorPage(title: String, url: String, visibleText: String = ""): Boolean {
            val t = title.lowercase()
            val u = url.lowercase()
            val body = visibleText.lowercase().take(650)
            if (u.startsWith("chrome-error://") || u.startsWith("about:neterror")) return true
            if (ERROR_TITLE_PATTERNS.any { t.contains(it) }) return true
            if (t.contains("error") && (u.contains("/goto?") || body.contains("that’s an error") || body.contains("that's an error"))) {
                return true
            }
            if (SOFT_404_BODY_PATTERNS.any { body.contains(it) }) return true
            if (Regex("""\b404\b""").containsMatchIn(t)) return true
            return false
        }
    }
}
