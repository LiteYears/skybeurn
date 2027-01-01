package de.baumann.browser.ai.browser

import android.graphics.RectF
import android.os.SystemClock
import android.view.MotionEvent
import android.webkit.WebView
import de.baumann.browser.ai.ActionArgumentValidator
import de.baumann.browser.ai.ActionResult
import de.baumann.browser.ai.AgentAction
import de.baumann.browser.ai.BrowserActionExecutor
import de.baumann.browser.ai.BrowserOperation
import de.baumann.browser.ai.model.TypingSpeed
import de.baumann.browser.ai.ui.CursorController
import de.baumann.browser.ai.vision.VisionEngine
import de.baumann.browser.ai.vision.VisionOcrEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.random.Random

/**
 * Executes typed, validated browser operations on the active WebView while driving
 * the refined, low-latency AI cursor across target elements and smooth nested scrolls.
 *
 * Key capabilities:
 * - Shadow DOM & same-origin iframe piercing via `window.__skyElements` cache.
 * - Smart scroll-into-view only when a target is outside the comfortable visible band.
 * - Full pointer/mouse/touch event sequences + elementFromPoint occlusion checks.
 * - Human-like character-by-character typing with configurable [TypingSpeed],
 *   focus/clear/input events, contenteditable support, and live validation readback.
 * - Precision scrolling across window, nested modal/container scrollers, and horizontal axes.
 * - `select_option` and `press_key` for dropdowns, dialogs, and keyboard-first flows.
 */
class BrowserAutomationEngine(
    private val tabBridge: BrowserTabBridge,
    private val domObserver: DomObserver = DomObserver(),
    private val visionEngine: VisionEngine = VisionEngine(),
    private val ocrEngine: VisionOcrEngine = VisionOcrEngine(),
    private val cursorProvider: () -> CursorController? = { null },
    private val isCursorEnabled: () -> Boolean = { true },
    private val typingSpeedProvider: () -> TypingSpeed = { TypingSpeed.NATURAL },
    private val onStateInvalidated: (de.baumann.browser.ai.model.InvalidationReason) -> Unit = {},
    private val navigationTracker: TabNavigationTracker = TabNavigationTracker(),
    private val researchOrchestrator: de.baumann.browser.ai.research.ResearchOrchestrator? = null,
    private val credentialVault: de.baumann.browser.ai.security.CredentialVault? = null
) : BrowserActionExecutor {

    override suspend fun execute(action: AgentAction.Browser): ActionResult {
        val cursor = if (isCursorEnabled()) cursorProvider() else null
        val result = when (action.operation) {
            BrowserOperation.NAVIGATE -> navigate(action.arguments["url"].orEmpty(), cursor)
            BrowserOperation.READ_PAGE -> readPage(cursor)
            BrowserOperation.CLICK_ELEMENT -> clickElement(
                elementId = action.arguments["elementId"]?.toIntOrNull(),
                selector = action.arguments["selector"],
                textMatch = action.arguments["text"],
                cursor = cursor
            )
            BrowserOperation.CLICK_AT -> clickAt(
                normX = action.arguments["x"]?.toFloatOrNull() ?: 0.5f,
                normY = action.arguments["y"]?.toFloatOrNull() ?: 0.5f,
                label = action.arguments["label"].orEmpty(),
                cursor = cursor
            )
            BrowserOperation.FILL_FIELD -> fillField(
                elementId = action.arguments["elementId"]?.toIntOrNull(),
                selector = action.arguments["selector"],
                labelMatch = action.arguments["label"],
                text = action.arguments["text"].orEmpty(),
                submit = action.arguments["submit"]?.toBooleanStrictOrNull() ?: false,
                clearFirst = action.arguments["clearFirst"]?.toBooleanStrictOrNull() ?: true,
                cursor = cursor
            )
            BrowserOperation.FILL_VAULT_CREDENTIAL -> fillVaultCredential(
                field = action.arguments["field"].orEmpty(),
                elementId = action.arguments["elementId"]?.toIntOrNull(),
                selector = action.arguments["selector"],
                labelMatch = action.arguments["label"],
                submit = action.arguments["submit"]?.toBooleanStrictOrNull() ?: false,
                cursor = cursor
            )
            BrowserOperation.SELECT_OPTION -> selectOption(
                elementId = action.arguments["elementId"]?.toIntOrNull(),
                selector = action.arguments["selector"],
                labelMatch = action.arguments["label"],
                value = action.arguments["value"].orEmpty(),
                cursor = cursor
            )
            BrowserOperation.PRESS_ENTER -> pressEnter(action.arguments["elementId"]?.toIntOrNull(), cursor)
            BrowserOperation.PRESS_KEY -> pressKey(
                key = action.arguments["key"].orEmpty().ifBlank { "Enter" },
                elementId = action.arguments["elementId"]?.toIntOrNull(),
                cursor = cursor
            )
            BrowserOperation.SCROLL -> scroll(
                direction = action.arguments["direction"] ?: "down",
                containerId = action.arguments["containerId"]?.toIntOrNull(),
                amount = action.arguments["amount"] ?: "medium",
                targetText = action.arguments["targetText"],
                heading = action.arguments["heading"],
                strategy = action.arguments["strategy"],
                cursor = cursor
            )
            BrowserOperation.DISMISS_OVERLAY -> dismissOverlay(
                overlayId = action.arguments["overlayId"]?.toIntOrNull(),
                strategy = action.arguments["strategy"] ?: "auto",
                elementId = action.arguments["elementId"]?.toIntOrNull(),
                selector = action.arguments["selector"],
                labelMatch = action.arguments["label"],
                cursor = cursor
            )
            BrowserOperation.EXTRACT_CONTENT -> extractContentRouted(
                query = action.arguments["query"] ?: action.arguments["section"] ?: action.arguments["heading"],
                explicitScope = action.arguments["scope"],
                elementId = action.arguments["elementId"]?.toIntOrNull(),
                selector = action.arguments["selector"],
                offset = action.arguments["offset"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
                maxChars = action.arguments["maxChars"]?.toIntOrNull()?.coerceIn(200, 8000) ?: 3600,
                cursor = cursor
            )
            BrowserOperation.FIND_IN_DOCUMENT -> findInDocument(
                query = (action.arguments["query"] ?: action.arguments["keywords"]).orEmpty(),
                maxMatches = action.arguments["maxMatches"]?.toIntOrNull()?.coerceIn(1, 20) ?: 8,
                maxChars = action.arguments["maxChars"]?.toIntOrNull()?.coerceIn(200, 8000) ?: 3600,
                cursor = cursor
            )
            BrowserOperation.FIND_HEADING -> findHeading(
                heading = (action.arguments["heading"] ?: action.arguments["query"]).orEmpty(),
                cursor = cursor
            )
            BrowserOperation.EXTRACT_SECTION -> extractSection(
                heading = (action.arguments["heading"] ?: action.arguments["query"]).orEmpty(),
                offset = action.arguments["offset"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
                maxChars = action.arguments["maxChars"]?.toIntOrNull()?.coerceIn(200, 8000) ?: 3600,
                cursor = cursor
            )
            BrowserOperation.EXTRACT_ELEMENT -> extractElement(
                elementId = action.arguments["elementId"]?.toIntOrNull(),
                selector = action.arguments["selector"],
                maxChars = action.arguments["maxChars"]?.toIntOrNull()?.coerceIn(200, 8000) ?: 3600,
                cursor = cursor
            )
            BrowserOperation.EXTRACT_PAGE_CONTENT -> extractPageContent(
                offset = action.arguments["offset"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
                maxChars = action.arguments["maxChars"]?.toIntOrNull()?.coerceIn(200, 8000) ?: 3600,
                cursor = cursor
            )
            BrowserOperation.RESTORE_SCROLL -> restoreScroll(
                explicitScrollY = action.arguments["scrollY"]?.toIntOrNull(),
                cursor = cursor
            )
            BrowserOperation.RECORD_PRODUCT_SPEC -> recordProductSpec(action.arguments)
            BrowserOperation.GET_RESEARCH_STATUS -> getResearchStatus()
            BrowserOperation.GO_BACK -> historyAction(forward = false, cursor = cursor)
            BrowserOperation.GO_FORWARD -> historyAction(forward = true, cursor = cursor)
            BrowserOperation.RELOAD -> reload(cursor)
            BrowserOperation.NEW_TAB -> newTab(action.arguments["url"])
            BrowserOperation.SWITCH_TAB -> switchTab(action.arguments["index"]?.toIntOrNull() ?: 0)
            BrowserOperation.CLOSE_TAB -> closeTab(action.arguments["index"]?.toIntOrNull())
            BrowserOperation.LIST_TABS -> listTabs()
            BrowserOperation.CAPTURE_SCREENSHOT -> captureScreenshot()
            BrowserOperation.OCR_SCREEN -> ocrScreen(action.arguments["query"], cursor)
            BrowserOperation.WAIT_FOR_IDLE -> waitForIdle(action.arguments["ms"]?.toLongOrNull() ?: 1500L)
        }
        // Keep per-tab scroll vs navigation flag accurate.
        // Read-only observation/extraction/wait ops MUST NOT clear scroll state so GO_BACK stays guarded.
        val activeIdx = activeTabIndex()
        when (action.operation) {
            BrowserOperation.CLICK_ELEMENT,
            BrowserOperation.CLICK_AT,
            BrowserOperation.FILL_FIELD,
            BrowserOperation.FILL_VAULT_CREDENTIAL,
            BrowserOperation.SELECT_OPTION,
            BrowserOperation.PRESS_ENTER,
            BrowserOperation.PRESS_KEY,
            BrowserOperation.DISMISS_OVERLAY -> navigationTracker.recordNonScrollAction(activeIdx)
            else -> Unit
        }
        // Explicitly invalidate cached browser state after any layout/navigation/input action.
        when (action.operation) {
            BrowserOperation.NAVIGATE, BrowserOperation.GO_BACK, BrowserOperation.GO_FORWARD, BrowserOperation.RELOAD ->
                onStateInvalidated(de.baumann.browser.ai.model.InvalidationReason.NAVIGATION)
            BrowserOperation.SCROLL, BrowserOperation.RESTORE_SCROLL ->
                onStateInvalidated(de.baumann.browser.ai.model.InvalidationReason.SCROLL)
            BrowserOperation.CLICK_ELEMENT, BrowserOperation.CLICK_AT ->
                onStateInvalidated(de.baumann.browser.ai.model.InvalidationReason.CLICK)
            BrowserOperation.FILL_FIELD, BrowserOperation.FILL_VAULT_CREDENTIAL, BrowserOperation.SELECT_OPTION ->
                onStateInvalidated(de.baumann.browser.ai.model.InvalidationReason.INPUT)
            BrowserOperation.PRESS_ENTER, BrowserOperation.PRESS_KEY ->
                onStateInvalidated(de.baumann.browser.ai.model.InvalidationReason.KEY_PRESS)
            BrowserOperation.DISMISS_OVERLAY ->
                onStateInvalidated(de.baumann.browser.ai.model.InvalidationReason.MODAL_TRANSITION)
            BrowserOperation.NEW_TAB, BrowserOperation.SWITCH_TAB, BrowserOperation.CLOSE_TAB ->
                onStateInvalidated(de.baumann.browser.ai.model.InvalidationReason.TAB_SWITCH)
            else -> Unit
        }
        return result
    }

    private fun activeTabIndex(): Int =
        runCatching { tabBridge.listTabs().firstOrNull { it.isActive }?.index ?: 0 }.getOrDefault(0)

    private suspend fun navigate(rawUrl: String, cursor: CursorController?): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        val target = ActionArgumentValidator.resolveRedirectUrl(rawUrl)
        cursor?.moveToNormalized(
            0.5f,
            0.18f,
            label = "Opening ${target.removePrefix("https://").removePrefix("http://").take(20)}"
        )
        withContext(Dispatchers.Main.immediate) {
            webView.loadUrl(target)
        }
        waitForPageSettle(webView, maxWaitMs = 5200L)
        val afterUrl = withContext(Dispatchers.Main.immediate) { webView.url.orEmpty() }
        val afterTitle = withContext(Dispatchers.Main.immediate) { webView.title.orEmpty() }
        val bodySnippet = readBodySnippet(webView)
        val isErr = de.baumann.browser.ai.verification.ResultVerifier.isErrorPage(afterTitle, afterUrl, bodySnippet)
        return if (isErr) {
            val errReason = afterTitle.ifBlank { "ERROR_PAGE" }
            researchOrchestrator?.recordDeadUrl(target, errReason)
            if (afterUrl.isNotBlank() && afterUrl != target) {
                researchOrchestrator?.recordDeadUrl(afterUrl, errReason)
            }
            ActionResult.Failed("Navigation landed on error page: '$errReason' ($afterUrl). URL added to dead-URL blocklist — pick an alternative source.")
        } else {
            val tabIdx = activeTabIndex()
            val progressTag = classifyResearchProgress(afterUrl)
            navigationTracker.recordNavigation(tabIdx, afterUrl)
            researchOrchestrator?.recordSourceVisited(afterUrl, afterTitle, tabIdx)
            val loadStatus = if (bodySnippet.length < 40) "EMPTY_OR_BLOCKED" else "LOADED_OK"
            ActionResult.Success(
                summary = "Navigated to $afterUrl (${afterTitle.ifBlank { "Untitled" }}) [$loadStatus, $progressTag]",
                data = mapOf(
                    "targetUrl" to target,
                    "url" to afterUrl,
                    "title" to afterTitle,
                    "errorPage" to "false",
                    "loadStatus" to loadStatus,
                    "researchProgress" to progressTag
                )
            )
        }
    }

    private suspend fun readBodySnippet(webView: WebView): String =
        withContext(Dispatchers.Main.immediate) {
            domObserver.evaluateJs(webView, "(document.body && document.body.innerText ? document.body.innerText : '').replace(/\\s+/g,' ').trim().slice(0, 650)")
        }?.trim('"').orEmpty()

    private fun classifyResearchProgress(url: String): String {
        val orch = researchOrchestrator ?: return "LOADED"
        val host = de.baumann.browser.ai.research.ResearchOrchestrator.extractHost(url)
        if (host.isBlank() || orch.isSearchEngineUrl(url, host)) return "SEARCH_ENGINE"
        return if (host in orch.ledger.inspectedHosts) "ALREADY_INSPECTED" else "NEW_WORKING_SOURCE"
    }

    private suspend fun readPage(cursor: CursorController?): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        cursor?.moveToNormalized(0.5f, 0.32f, label = "Scanning page…")
        val snap = domObserver.observe(webView)
        return ActionResult.Success(
            summary = "Read '${snap.title.ifBlank { snap.url }}' (${snap.elements.size} elements, ${snap.scrollContainers.size} scrollers, ${snap.overlays.size} overlays)",
            data = mapOf(
                "url" to snap.url,
                "title" to snap.title,
                "elementCount" to snap.elements.size.toString(),
                "excerpt" to snap.visibleText.take(600)
            )
        )
    }

    private suspend fun clickElement(
        elementId: Int?,
        selector: String?,
        textMatch: String?,
        cursor: CursorController?
    ): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")

        val locateScript = buildTargetScript(elementId, selector, textMatch) + """
  if (!el) return JSON.stringify({ ok: false, reason: 'Element not found' });
  try {
    var rect = el.getBoundingClientRect();
    var vw = window.innerWidth || document.documentElement.clientWidth || 1;
    var vh = window.innerHeight || document.documentElement.clientHeight || 1;
    var needsScroll = rect.top < vh * 0.10 || rect.bottom > vh * 0.90 || rect.left < 0 || rect.right > vw;
    if (needsScroll) {
      el.scrollIntoView({ behavior: 'auto', block: 'center', inline: 'center' });
      rect = el.getBoundingClientRect();
    }
    var label = (el.getAttribute('aria-label') || el.innerText || el.value || el.tagName || 'element').replace(/\s+/g, ' ').trim().slice(0, 36);
    return JSON.stringify({
      ok: true,
      needsScroll: needsScroll,
      label: label,
      left: rect.left, top: rect.top, right: rect.right, bottom: rect.bottom,
      vw: vw, vh: vh
    });
  } catch (e) {
    return JSON.stringify({ ok: false, reason: String(e) });
  }
})();
"""
        val located = evalJson(webView, locateScript)
        if (located?.optBoolean("ok") != true) {
            return ActionResult.Failed(located?.optString("reason") ?: "Element not found")
        }

        // Only wait when we actually scrolled; re-measure immediately for pixel-accurate targeting.
        val finalLoc = if (located.optBoolean("needsScroll", false)) {
            delay(70L)
            evalJson(webView, buildMeasureScript(elementId, selector, textMatch)) ?: located
        } else {
            located
        }

        val (nx, ny, bounds) = computeNormalizedCoords(webView, finalLoc)
        val lbl = finalLoc.optString("label", located.optString("label", "element"))
        cursor?.tapAtNormalized(nx, ny, label = "Tap ${lbl.take(18)}", bounds = bounds)

        val clickScript = buildTargetScript(elementId, selector, textMatch) + """
  if (!el) return JSON.stringify({ ok: false, reason: 'Element disappeared before click' });
  try {
    var rect = el.getBoundingClientRect();
    var vw = window.innerWidth || document.documentElement.clientWidth || 1;
    var vh = window.innerHeight || document.documentElement.clientHeight || 1;
    var cx = Math.max(1, Math.min(vw - 1, (Math.max(0, rect.left) + Math.min(vw, rect.right)) / 2));
    var cy = Math.max(1, Math.min(vh - 1, (Math.max(0, rect.top) + Math.min(vh, rect.bottom)) / 2));
    var doc = el.ownerDocument || document;
    var hit = doc.elementFromPoint ? doc.elementFromPoint(cx, cy) : null;
    var coveredBy = '';
    if (hit && hit !== el && !el.contains(hit) && !hit.contains(el)) {
      if (!(hit.tagName === 'LABEL' && el.id && hit.getAttribute('for') === el.id)) {
        coveredBy = (hit.getAttribute('aria-label') || hit.innerText || hit.tagName || 'overlay').replace(/\s+/g, ' ').trim().slice(0, 50);
      }
    }
    var tag = el.tagName ? el.tagName.toLowerCase() : '';
    var label = (el.getAttribute('aria-label') || el.innerText || el.value || tag).replace(/\s+/g, ' ').trim().slice(0, 60);
    if (el.focus) { try { el.focus({ preventScroll: true }); } catch (_) { el.focus(); } }
    var pOpts = { bubbles: true, cancelable: true, composed: true, clientX: cx, clientY: cy, pointerId: 1, pointerType: 'touch', isPrimary: true, button: 0, buttons: 1, view: window };
    var mOpts = { bubbles: true, cancelable: true, composed: true, clientX: cx, clientY: cy, button: 0, buttons: 1, view: window };
    el.dispatchEvent(new PointerEvent('pointerover', pOpts));
    el.dispatchEvent(new PointerEvent('pointerdown', pOpts));
    el.dispatchEvent(new MouseEvent('mousedown', mOpts));
    var upOpts = { bubbles: true, cancelable: true, composed: true, clientX: cx, clientY: cy, pointerId: 1, pointerType: 'touch', isPrimary: true, button: 0, buttons: 0, view: window };
    var muOpts = { bubbles: true, cancelable: true, composed: true, clientX: cx, clientY: cy, button: 0, buttons: 0, view: window };
    el.dispatchEvent(new PointerEvent('pointerup', upOpts));
    el.dispatchEvent(new MouseEvent('mouseup', muOpts));
    el.click();
    return JSON.stringify({ ok: true, label: label, tag: tag, coveredBy: coveredBy });
  } catch (e) {
    return JSON.stringify({ ok: false, reason: String(e) });
  }
})();
"""
        val res = evalJson(webView, clickScript)
        return if (res?.optBoolean("ok") == true) {
            delay(180L)
            waitForPageSettle(webView, maxWaitMs = 2200L)
            val label = res.optString("label", "element")
            val coveredBy = res.optString("coveredBy", "")
            val summary = if (coveredBy.isNotEmpty()) {
                "Clicked '$label' (covered by '$coveredBy' — dismiss overlay if unchanged)"
            } else {
                "Clicked '$label'"
            }
            ActionResult.Success(
                summary = summary,
                data = mapOf("clickedLabel" to label, "tag" to res.optString("tag"), "coveredBy" to coveredBy)
            )
        } else {
            ActionResult.Failed(res?.optString("reason") ?: "Could not click element")
        }
    }

    private suspend fun clickAt(
        normX: Float,
        normY: Float,
        label: String,
        cursor: CursorController?
    ): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        val cx = normX.coerceIn(0f, 1f)
        val cy = normY.coerceIn(0f, 1f)
        val displayLabel = label.ifBlank { "(${"%.2f".format(cx)}, ${"%.2f".format(cy)})" }

        // Gather live viewport calibration metrics before dispatching touch.
        val metricsJson = evalJson(
            webView,
            """
(function() {
  var vv = window.visualViewport;
  return JSON.stringify({
    vw: window.innerWidth || 1,
    vh: window.innerHeight || 1,
    dpr: window.devicePixelRatio || 1,
    vvOffX: vv ? (vv.offsetLeft || 0) : 0,
    vvOffY: vv ? (vv.offsetTop || 0) : 0,
    vvScale: vv ? (vv.scale || 1) : 1
  });
})();
"""
        )
        val webViewDims = withContext(Dispatchers.Main.immediate) {
            webView.width to webView.height
        }
        val calibration = de.baumann.browser.ai.model.CoordinateCalibration(
            cssViewportWidth = (metricsJson?.optDouble("vw", 1.0) ?: 1.0).toFloat().coerceAtLeast(1f),
            cssViewportHeight = (metricsJson?.optDouble("vh", 1.0) ?: 1.0).toFloat().coerceAtLeast(1f),
            devicePixelRatio = (metricsJson?.optDouble("dpr", 1.0) ?: 1.0).toFloat().coerceAtLeast(0.5f),
            visualViewportOffsetX = (metricsJson?.optDouble("vvOffX", 0.0) ?: 0.0).toFloat(),
            visualViewportOffsetY = (metricsJson?.optDouble("vvOffY", 0.0) ?: 0.0).toFloat(),
            visualViewportScale = (metricsJson?.optDouble("vvScale", 1.0) ?: 1.0).toFloat().coerceAtLeast(0.1f),
            webViewWidthPx = webViewDims.first,
            webViewHeightPx = webViewDims.second
        )
        val (px, py) = calibration.normalizedToWebViewPx(cx, cy)
        val (cssX, cssY) = calibration.normalizedToCssViewportPx(cx, cy)

        // Hit-test target element & iframe accessibility metadata BEFORE touching.
        val probeScript = """
(function() {
  var el = document.elementFromPoint(${cssX}, ${cssY});
  if (!el) return JSON.stringify({ hit: '', tag: '', isIframe: false });
  var tag = (el.tagName || '').toLowerCase();
  var isIframe = (tag === 'iframe');
  var iframeAccessible = true;
  var iframeOrigin = '';
  var iframeTitle = '';
  if (isIframe) {
    iframeTitle = (el.getAttribute('title') || el.getAttribute('name') || '').slice(0, 60);
    var src = el.getAttribute('src') || '';
    try {
      if (src) iframeOrigin = new URL(src, location.href).origin;
    } catch (_) {}
    try {
      var doc = el.contentDocument || (el.contentWindow && el.contentWindow.document);
      iframeAccessible = !!(doc && doc.documentElement);
    } catch (_) {
      iframeAccessible = false;
    }
    if (el.hasAttribute('sandbox') && (el.getAttribute('sandbox') || '').indexOf('allow-same-origin') === -1) {
      iframeAccessible = false;
    }
  }
  var lbl = (el.getAttribute('aria-label') || el.innerText || el.value || el.title || el.tagName || '')
    .replace(/\s+/g, ' ').trim().slice(0, 50);
  return JSON.stringify({
    hit: lbl,
    tag: tag,
    isIframe: isIframe,
    iframeAccessible: iframeAccessible,
    iframeOrigin: iframeOrigin,
    iframeTitle: iframeTitle
  });
})();
"""
        val probed = evalJson(webView, probeScript)
        val hitTag = probed?.optString("tag").orEmpty().lowercase()
        val isIframeContainer = probed?.optBoolean("isIframe", false) == true || hitTag == "iframe"
        val iframeAccessible = probed?.optBoolean("iframeAccessible", true) ?: true
        val iframeOrigin = probed?.optString("iframeOrigin").orEmpty()
        val iframeTitle = probed?.optString("iframeTitle").orEmpty()

        cursor?.tapAtNormalized(cx, cy, label = "Tap ${displayLabel.take(18)}")

        withContext(Dispatchers.Main.immediate) {
            webView.requestFocus()
            val downTime = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, px, py, 0).apply {
                source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            }
            val move = MotionEvent.obtain(downTime, downTime + 24L, MotionEvent.ACTION_MOVE, px, py, 0).apply {
                source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            }
            val up = MotionEvent.obtain(downTime, downTime + 64L, MotionEvent.ACTION_UP, px, py, 0).apply {
                source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            }
            webView.dispatchTouchEvent(down)
            webView.dispatchTouchEvent(move)
            webView.dispatchTouchEvent(up)
            down.recycle()
            move.recycle()
            up.recycle()
        }

        delay(220L)
        waitForPageSettle(webView, maxWaitMs = 2000L)
        val hitLabel = probed?.optString("hit").orEmpty().ifBlank { displayLabel }
        val summary = when {
            isIframeContainer && !iframeAccessible ->
                "Dispatched calibrated touch into cross-origin iframe (${iframeOrigin.ifBlank { iframeTitle.ifBlank { "isolated" } }}) at (${"%.2f".format(cx)}, ${"%.2f".format(cy)}) — awaiting state verification"
            isIframeContainer ->
                "Dispatched calibrated touch on iframe container '${iframeTitle.ifBlank { hitLabel }}' at (${"%.2f".format(cx)}, ${"%.2f".format(cy)}) — awaiting state verification"
            else ->
                "Dispatched calibrated touch on '$hitLabel' at (${"%.2f".format(cx)}, ${"%.2f".format(cy)})"
        }
        return ActionResult.Success(
            summary = summary,
            data = mapOf(
                "x" to cx.toString(),
                "y" to cy.toString(),
                "tapX" to cx.toString(),
                "tapY" to cy.toString(),
                "calibratedPx" to "%.1f".format(px),
                "calibratedPy" to "%.1f".format(py),
                "hit" to hitLabel,
                "tag" to hitTag,
                "isIframeContainer" to isIframeContainer.toString(),
                "iframeAccessible" to iframeAccessible.toString(),
                "iframeOrigin" to iframeOrigin,
                "iframeTitle" to iframeTitle
            )
        )
    }

    private suspend fun fillVaultCredential(
        field: String,
        elementId: Int?,
        selector: String?,
        labelMatch: String?,
        submit: Boolean,
        cursor: CursorController?
    ): ActionResult {
        val vault = credentialVault
            ?: return ActionResult.Failed("Credential Vault is not initialized.")
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        val activeUrl = withContext(Dispatchers.Main) { webView.url.orEmpty() }
        val resolution = vault.resolveSecret(activeUrl, field)
        return when (resolution) {
            is de.baumann.browser.ai.security.VaultSecretResolution.Missing ->
                ActionResult.NeedsVaultCredentials(
                    host = resolution.host,
                    field = resolution.field,
                    reason = resolution.reason
                )
            is de.baumann.browser.ai.security.VaultSecretResolution.Blocked ->
                ActionResult.Rejected(resolution.reason)
            is de.baumann.browser.ai.security.VaultSecretResolution.Found -> {
                val fallbackLabel = labelMatch?.takeIf { it.isNotBlank() }
                    ?: if (resolution.isPassword) "password" else "email"
                val fillResult = fillField(
                    elementId = elementId,
                    selector = selector,
                    labelMatch = fallbackLabel,
                    text = resolution.value,
                    submit = submit,
                    clearFirst = true,
                    cursor = cursor,
                    forceSensitive = resolution.isPassword
                )
                if (fillResult is ActionResult.Success) {
                    val maskedLabel = if (resolution.isPassword) "vault password ••••••" else "vault username (${resolution.summary.maskedUsername})"
                    val fieldName = fillResult.data["label"].orEmpty().ifBlank { fallbackLabel }
                    val extra = buildString {
                        if (fillResult.data["submitted"] == "true") append(" & submitted")
                        if (fillResult.data["submitBlocked"] == "true") append(" [submit blocked]")
                        val err = fillResult.data["validationError"].orEmpty()
                        if (err.isNotBlank()) append(" [validation: $err]")
                    }
                    fillResult.copy(
                        summary = "Filled $maskedLabel into '$fieldName' (${resolution.summary.domain})$extra",
                        data = fillResult.data + mapOf(
                            "vaultDomain" to resolution.summary.domain,
                            "vaultField" to (if (resolution.isPassword) "password" else "username")
                        )
                    )
                } else {
                    fillResult
                }
            }
        }
    }

    private suspend fun fillField(
        elementId: Int?,
        selector: String?,
        labelMatch: String?,
        text: String,
        submit: Boolean,
        clearFirst: Boolean,
        cursor: CursorController?,
        forceSensitive: Boolean = false
    ): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        val speed = typingSpeedProvider()

        // 1. Focus target field, scroll into view if needed, and determine sensitivity & label.
        val focusScript = buildTargetScript(elementId, selector, labelMatch) + """
  if (!el) return JSON.stringify({ ok: false, reason: 'Input field not found' });
  try {
    var rect = el.getBoundingClientRect();
    var vw = window.innerWidth || 1;
    var vh = window.innerHeight || 1;
    if (rect.top < vh * 0.12 || rect.bottom > vh * 0.85) {
      el.scrollIntoView({ behavior: 'auto', block: 'center' });
      rect = el.getBoundingClientRect();
    }
    var tag = (el.tagName || '').toLowerCase();
    var type = (el.getAttribute('type') || '').toLowerCase();
    var isSensitive = type === 'password' || ((el.getAttribute('autocomplete') || '').toLowerCase().indexOf('cc-') === 0) || /(password|passwd|otp|pin|cvv)/.test((el.getAttribute('name') || '').toLowerCase());
    var label = (el.getAttribute('aria-label') || el.getAttribute('placeholder') || el.getAttribute('name') || tag).replace(/\s+/g, ' ').trim().slice(0, 40);
    window.__skyTypingTarget = el;
    if (el.focus) { try { el.focus({ preventScroll: true }); } catch (_) { el.focus(); } }
    el.dispatchEvent(new FocusEvent('focusin', { bubbles: true }));
    el.dispatchEvent(new Event('focus', { bubbles: false }));
    return JSON.stringify({
      ok: true, tag: tag, sensitive: isSensitive, label: label,
      editable: !!el.isContentEditable,
      left: rect.left, top: rect.top, right: rect.right, bottom: rect.bottom,
      vw: vw, vh: vh
    });
  } catch (e) {
    return JSON.stringify({ ok: false, reason: String(e) });
  }
})();
"""
        val focused = evalJson(webView, focusScript)
        if (focused?.optBoolean("ok") != true) {
            return ActionResult.Failed(focused?.optString("reason") ?: "Input field not found")
        }

        val isSensitive = forceSensitive || focused.optBoolean("sensitive", false)
        val fieldLabel = focused.optString("label", "field")
        val (nx, ny, bounds) = computeNormalizedCoords(webView, focused)
        val bubbleLabel = if (isSensitive) "Typing secret…" else "Typing into ${fieldLabel.take(16)}"

        if (cursor != null) {
            cursor.tapAtNormalized(nx, ny, label = bubbleLabel, bounds = bounds)
            cursor.setTypingIndicator(true, bubbleLabel)
        }

        // 2. Clear existing value naturally when requested.
        if (clearFirst) {
            val clearJs = """
(function() {
  var el = window.__skyTypingTarget;
  if (!el) return JSON.stringify({ ok: false });
  if (el.isContentEditable) {
    try {
      var sel = window.getSelection();
      var range = document.createRange();
      range.selectNodeContents(el);
      sel.removeAllRanges();
      sel.addRange(range);
      document.execCommand('delete', false, null);
    } catch (_) { el.textContent = ''; }
  } else {
    var tag = (el.tagName || '').toLowerCase();
    var proto = tag === 'textarea' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
    var setter = Object.getOwnPropertyDescriptor(proto, 'value');
    if (setter && setter.set) setter.set.call(el, '');
    else el.value = '';
  }
  el.dispatchEvent(new KeyboardEvent('keydown', { key: 'Backspace', code: 'Backspace', keyCode: 8, which: 8, bubbles: true }));
  el.dispatchEvent(new InputEvent('input', { bubbles: true, inputType: 'deleteContentBackward' }));
  el.dispatchEvent(new KeyboardEvent('keyup', { key: 'Backspace', code: 'Backspace', keyCode: 8, which: 8, bubbles: true }));
  return JSON.stringify({ ok: true });
})();
"""
            evalJson(webView, clearJs)
        }

        // 3. Unicode code-point-safe typing with exact value tracking (no dropped surrogate pairs or chars).
        val useInstant = speed == TypingSpeed.INSTANT || text.isEmpty()
        if (useInstant) {
            val q = JSONObject.quote(text)
            evalJson(webView, buildInsertChunkScript(q))
        } else {
            val chunks = BrowserActionHelpers.chunkForTyping(text)
            for (idx in chunks.indices) {
                val piece = chunks[idx]
                val quotedPiece = JSONObject.quote(piece)
                evalJson(webView, buildInsertChunkScript(quotedPiece))
                if (idx < chunks.lastIndex) {
                    val lastChar = piece.last()
                    val baseDelay = Random.nextLong(speed.minCharDelayMs, speed.maxCharDelayMs + 1)
                    val extra = when {
                        lastChar == ' ' -> Random.nextLong(0L, speed.spacePauseBonusMs + 1)
                        lastChar in charArrayOf('.', ',', '!', '?', ';', ':', '@', '-', '/') ->
                            Random.nextLong(0L, speed.punctuationPauseBonusMs + 1)
                        else -> 0L
                    }
                    delay(baseDelay + extra)
                }
            }
        }

        cursor?.setTypingIndicator(false)

        // 4. Fire change event, verify exact value (with 1 atomic resync fallback if reactive JS truncated),
        //    and NEVER submit if the final value does not match expected!
        val expectedQuoted = JSONObject.quote(text)
        val finishScript = """
(function() {
  var el = window.__skyTypingTarget;
  if (!el) return JSON.stringify({ ok: false, reason: 'Field lost during typing' });
  var expected = $expectedQuoted;
  function readVal() {
    return el.isContentEditable ? (el.textContent || '') : (el.value || '');
  }
  function setAtomicVal(val) {
    if (el.isContentEditable) {
      el.textContent = val;
    } else {
      var tag = (el.tagName || '').toLowerCase();
      var proto = tag === 'textarea' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
      var setter = Object.getOwnPropertyDescriptor(proto, 'value');
      if (setter && setter.set) setter.set.call(el, val);
      else el.value = val;
    }
    try {
      el.dispatchEvent(new InputEvent('input', { data: val, inputType: 'insertReplacementText', bubbles: true }));
    } catch (_) {
      el.dispatchEvent(new Event('input', { bubbles: true }));
    }
  }

  var currentVal = readVal();
  var matches = ${if (clearFirst) "currentVal === expected" else "currentVal.indexOf(expected) >= 0"};
  var resynced = false;
  if (!matches && ${if (clearFirst) "true" else "false"}) {
    setAtomicVal(expected);
    currentVal = readVal();
    matches = currentVal === expected;
    resynced = true;
  }

  el.dispatchEvent(new Event('change', { bubbles: true }));
  var validationError = '';
  try {
    if (el.getAttribute('aria-invalid') === 'true' || (el.willValidate && el.checkValidity && !el.checkValidity())) {
      validationError = (el.validationMessage || 'Invalid value').slice(0, 100);
    }
  } catch (_) {}
  if (!validationError && el.form) {
    try {
      var errNode = el.form.querySelector('[role="alert"], .error, .invalid-feedback');
      if (errNode && errNode.offsetParent !== null) {
        var et = (errNode.innerText || '').replace(/\s+/g, ' ').trim();
        if (et) validationError = et.slice(0, 100);
      }
    } catch (_) {}
  }

  var submitted = false;
  var submitBlocked = false;
  if (${if (submit) "true" else "false"}) {
    if (matches && !validationError) {
      var evOpts = { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true };
      el.dispatchEvent(new KeyboardEvent('keydown', evOpts));
      el.dispatchEvent(new KeyboardEvent('keypress', evOpts));
      el.dispatchEvent(new KeyboardEvent('keyup', evOpts));
      if (el.form) {
        if (typeof el.form.requestSubmit === 'function') {
          try { el.form.requestSubmit(); } catch (_) { el.form.submit(); }
        } else {
          el.form.submit();
        }
      }
      submitted = true;
    } else {
      submitBlocked = true;
    }
  }
  window.__skyTypingTarget = null;
  return JSON.stringify({
    ok: true,
    matched: matches,
    actualValue: ${if (isSensitive) "''" else "currentVal"},
    actualLength: currentVal.length,
    expectedLength: expected.length,
    resynced: resynced,
    validationError: validationError,
    submitted: submitted,
    submitBlocked: submitBlocked
  });
})();
"""
        val res = evalJson(webView, finishScript)
        return if (res?.optBoolean("ok") == true) {
            val submitted = res.optBoolean("submitted", false)
            if (submitted) {
                delay(260L)
                waitForPageSettle(webView, maxWaitMs = 3000L)
            }
            val actualValue = if (isSensitive) "" else res.optString("actualValue", "")
            val actualLength = res.optInt("actualLength", if (isSensitive) text.length else actualValue.length)
            val fillCheck = if (isSensitive) {
                BrowserActionHelpers.FillVerification(
                    matched = res.optBoolean("matched", false),
                    truncated = actualLength < text.length,
                    expectedLength = text.length,
                    actualLength = actualLength,
                    shouldAllowSubmit = res.optBoolean("matched", false)
                )
            } else {
                BrowserActionHelpers.verifyFillResult(text, actualValue, clearFirst)
            }
            val validationErr = res.optString("validationError", "")
            val submitBlocked = res.optBoolean("submitBlocked", false)
            val shown = if (isSensitive) "••••••" else actualValue.ifEmpty { text }
            val suffix = buildString {
                if (submitted) append(" & submitted")
                if (submitBlocked) append(" [submit blocked: value mismatch]")
                if (validationErr.isNotBlank()) append(" [validation: $validationErr]")
            }
            ActionResult.Success(
                summary = "Typed '$shown' into '$fieldLabel'$suffix",
                data = mapOf(
                    "label" to fieldLabel,
                    "valueMatched" to fillCheck.matched.toString(),
                    "truncated" to fillCheck.truncated.toString(),
                    "expectedLength" to fillCheck.expectedLength.toString(),
                    "actualLength" to fillCheck.actualLength.toString(),
                    "typedText" to (if (isSensitive) "" else actualValue),
                    "sensitive" to isSensitive.toString(),
                    "submitted" to submitted.toString(),
                    "submitBlocked" to submitBlocked.toString(),
                    "validationError" to validationErr
                )
            )
        } else {
            ActionResult.Failed(res?.optString("reason") ?: "Could not complete typing")
        }
    }

    private fun buildInsertChunkScript(quotedChunk: String): String = """
(function() {
  var el = window.__skyTypingTarget;
  if (!el) return JSON.stringify({ ok: false });
  var ch = $quotedChunk;
  var keyName = ch.length === 1 ? ch : 'Process';
  var keyCode = ch.length === 1 ? ch.charCodeAt(0) : 229;
  var kOpts = { key: keyName, keyCode: keyCode, which: keyCode, bubbles: true, cancelable: true };
  el.dispatchEvent(new KeyboardEvent('keydown', kOpts));
  el.dispatchEvent(new KeyboardEvent('keypress', kOpts));
  try {
    el.dispatchEvent(new InputEvent('beforeinput', { data: ch, inputType: 'insertText', bubbles: true, cancelable: true }));
  } catch (_) {}
  if (el.isContentEditable) {
    var okExec = false;
    try { okExec = document.execCommand('insertText', false, ch); } catch (_) {}
    if (!okExec) el.textContent = (el.textContent || '') + ch;
  } else {
    var tag = (el.tagName || '').toLowerCase();
    var proto = tag === 'textarea' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
    var setter = Object.getOwnPropertyDescriptor(proto, 'value');
    var nextVal = (el.value || '') + ch;
    if (setter && setter.set) setter.set.call(el, nextVal);
    else el.value = nextVal;
  }
  try {
    el.dispatchEvent(new InputEvent('input', { data: ch, inputType: 'insertText', bubbles: true }));
  } catch (_) {
    el.dispatchEvent(new Event('input', { bubbles: true }));
  }
  el.dispatchEvent(new KeyboardEvent('keyup', kOpts));
  return JSON.stringify({ ok: true });
})();
"""

    private suspend fun selectOption(
        elementId: Int?,
        selector: String?,
        labelMatch: String?,
        value: String,
        cursor: CursorController?
    ): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        val located = evalJson(webView, buildMeasureScript(elementId, selector, labelMatch))
        if (located?.optBoolean("ok") == true && cursor != null) {
            val (nx, ny, bounds) = computeNormalizedCoords(webView, located)
            cursor.tapAtNormalized(nx, ny, label = "Select ${value.take(16)}", bounds = bounds)
        }
        val quotedTarget = JSONObject.quote(value.trim().lowercase())
        val script = buildTargetScript(elementId, selector, labelMatch) + """
  if (!el) return JSON.stringify({ ok: false, reason: 'Select element not found' });
  if ((el.tagName || '').toLowerCase() !== 'select') return JSON.stringify({ ok: false, reason: 'Target is not a <select> dropdown' });
  var target = $quotedTarget;
  var opts = el.options || [];
  var chosenIdx = -1;
  for (var i = 0; i < opts.length; i++) {
    var t = (opts[i].text || '').trim().toLowerCase();
    var v = (opts[i].value || '').trim().toLowerCase();
    if (t === target || v === target) { chosenIdx = i; break; }
    if (chosenIdx < 0 && (t.indexOf(target) >= 0 || v.indexOf(target) >= 0)) chosenIdx = i;
  }
  if (chosenIdx < 0) return JSON.stringify({ ok: false, reason: 'Option not found in dropdown' });
  el.selectedIndex = chosenIdx;
  el.value = opts[chosenIdx].value;
  el.dispatchEvent(new Event('input', { bubbles: true }));
  el.dispatchEvent(new Event('change', { bubbles: true }));
  return JSON.stringify({ ok: true, chosen: (opts[chosenIdx].text || opts[chosenIdx].value || '').trim() });
})();
"""
        val res = evalJson(webView, script)
        return if (res?.optBoolean("ok") == true) {
            delay(120L)
            val chosen = res.optString("chosen", value)
            ActionResult.Success(
                summary = "Selected option '$chosen'",
                data = mapOf("valueMatched" to "true", "chosen" to chosen)
            )
        } else {
            ActionResult.Failed(res?.optString("reason") ?: "Could not select option")
        }
    }

    private suspend fun pressEnter(elementId: Int?, cursor: CursorController?): ActionResult =
        pressKey("Enter", elementId, cursor)

    private suspend fun pressKey(key: String, elementId: Int?, cursor: CursorController?): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        val normalizedKey = when (key.lowercase()) {
            "enter" -> "Enter"
            "escape", "esc" -> "Escape"
            "tab" -> "Tab"
            "backspace" -> "Backspace"
            "arrowdown" -> "ArrowDown"
            "arrowup" -> "ArrowUp"
            "arrowleft" -> "ArrowLeft"
            "arrowright" -> "ArrowRight"
            "space", " " -> " "
            else -> key
        }
        val keyCode = when (normalizedKey) {
            "Enter" -> 13
            "Escape" -> 27
            "Tab" -> 9
            "Backspace" -> 8
            "ArrowDown" -> 40
            "ArrowUp" -> 38
            "ArrowLeft" -> 37
            "ArrowRight" -> 39
            " " -> 32
            else -> 0
        }
        cursor?.setStatusLabel("Key: ${if (normalizedKey == " ") "Space" else normalizedKey}")
        val targetJs = if (elementId != null) {
            "var el = (window.__skyElements && window.__skyElements['$elementId']) || document.querySelector('[data-sky-id=\"$elementId\"]') || document.activeElement || document.body;"
        } else {
            "var el = document.activeElement || document.body;"
        }
        val script = """
(function() {
  $targetJs
  if (!el) return JSON.stringify({ ok: false, reason: 'No active element' });
  try {
    var k = ${JSONObject.quote(normalizedKey)};
    var evOpts = { key: k, code: k === ' ' ? 'Space' : k, keyCode: $keyCode, which: $keyCode, bubbles: true, cancelable: true, composed: true };
    el.dispatchEvent(new KeyboardEvent('keydown', evOpts));
    if (k === 'Enter' || k === ' ') el.dispatchEvent(new KeyboardEvent('keypress', evOpts));
    el.dispatchEvent(new KeyboardEvent('keyup', evOpts));
    var submittedForm = false;
    if (k === 'Enter' && el.form) {
      if (typeof el.form.requestSubmit === 'function') {
        try { el.form.requestSubmit(); } catch (_) { el.form.submit(); }
      } else {
        el.form.submit();
      }
      submittedForm = true;
    }
    return JSON.stringify({ ok: true, submittedForm: submittedForm });
  } catch (e) {
    return JSON.stringify({ ok: false, reason: String(e) });
  }
})();
"""
        val res = evalJson(webView, script)
        return if (res?.optBoolean("ok") == true) {
            delay(if (normalizedKey == "Enter") 240L else 120L)
            if (normalizedKey == "Enter") waitForPageSettle(webView, maxWaitMs = 2400L)
            val submitted = res.optBoolean("submittedForm", false)
            ActionResult.Success(
                summary = if (submitted) "Submitted form via Enter" else "Pressed $normalizedKey",
                data = mapOf("key" to normalizedKey, "submittedForm" to submitted.toString())
            )
        } else {
            ActionResult.Failed(res?.optString("reason") ?: "Could not press key $normalizedKey")
        }
    }

    private suspend fun scroll(
        direction: String,
        containerId: Int?,
        amount: String,
        targetText: String?,
        heading: String? = null,
        strategy: String? = null,
        cursor: CursorController?
    ): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        val dir = direction.lowercase()
        val requestedStrategy = strategy?.lowercase().orEmpty().ifBlank { if (dir == "top") "top" else "element" }
        val factor = when (amount.lowercase()) {
            "small" -> 0.35
            "large" -> 0.90
            "page" -> 0.85
            else -> 0.68
        }
        val horizontal = dir == "left" || dir == "right"

        // Heading-based or target-text navigation with visibility & occlusion verification
        val sectionQuery = heading?.takeIf { it.isNotBlank() } ?: targetText?.takeIf { it.isNotBlank() }
        val preferHeading = !heading.isNullOrBlank()
        if (sectionQuery != null) {
            val quoted = JSONObject.quote(sectionQuery.trim().lowercase())
            val findAndScroll = """
(function() {
  var q = $quoted;
  var preferHeading = ${if (preferHeading) "true" else "false"};
  var targetEl = null;
  var foundText = '';
  var matchedTag = '';

  function isExcluded(el) {
    if (!el) return true;
    var tag = (el.tagName || '').toLowerCase();
    if (tag === 'script' || tag === 'style' || tag === 'noscript') return true;
    if (el.closest && el.closest('[role="dialog"], [aria-modal="true"], dialog[open], [class*="cookie" i], [class*="newsletter" i]')) {
      return false; // still inspect if explicitly asked, just lower priority
    }
    return false;
  }

  function normText(s) {
    return (s || '').toLowerCase().replace(/[^a-z0-9]+/g, ' ').trim();
  }
  var genericSuffix = { specs:1, specification:1, specifications:1, section:1, review:1, details:1, overview:1, price:1, info:1 };
  var qNorm = normText(q);
  var rawTokens = qNorm ? qNorm.split(' ').filter(function(t) { return t.length >= 2; }) : [];
  var coreTokens = rawTokens.filter(function(t) { return !genericSuffix[t]; });
  if (coreTokens.length === 0) coreTokens = rawTokens;

  function scoreMatch(rawText, isHeading) {
    var nl = normText(rawText);
    if (!nl) return 0;
    if (nl === qNorm) return isHeading ? 120 : 95;
    if (qNorm && nl.indexOf(qNorm) === 0) return isHeading ? 105 : 85;
    if (qNorm && nl.indexOf(qNorm) >= 0) return isHeading ? 92 : (nl.length < 120 ? 75 : 58);
    if (coreTokens.length === 0) return 0;
    var hits = 0;
    for (var ti = 0; ti < coreTokens.length; ti++) {
      if (nl.indexOf(coreTokens[ti]) >= 0) hits++;
    }
    var ratio = hits / coreTokens.length;
    if (hits === coreTokens.length && coreTokens.length >= 1) return isHeading ? 88 : 68;
    if (coreTokens.length >= 2 && ratio >= 0.66) return isHeading ? 64 : 46;
    return 0;
  }

  // 1. Check headings hierarchy first (h1..h6, ARIA heading, summary, strong lead titles, anchored IDs)
  var headings = document.querySelectorAll('h1, h2, h3, h4, h5, h6, [role="heading"], summary');
  var bestHScore = 0;
  for (var hi = 0; hi < headings.length; hi++) {
    var h = headings[hi];
    var ht = (h.innerText || h.textContent || '').replace(/\s+/g, ' ').trim();
    var hScore = scoreMatch(ht, true);
    if (hScore === 0 && h.id) hScore = scoreMatch(h.id, true);
    if (hScore === 0) continue;
    if (h.closest && h.closest('article, main')) hScore += 15;
    if (h.closest && h.closest('nav, footer')) hScore -= 25;
    if (hScore > bestHScore) { bestHScore = hScore; targetEl = h; foundText = ht.slice(0, 70); matchedTag = (h.tagName || '').toLowerCase(); }
  }

  // 2. Fallback to text nodes (even when preferHeading was requested, prefer matching section body over false TARGET_NOT_FOUND)
  if (!targetEl) {
    var walker = document.createTreeWalker(document.body || document.documentElement, NodeFilter.SHOW_TEXT, null);
    var node;
    var bestScore = 0;
    while ((node = walker.nextNode())) {
      var el = node.parentElement;
      if (!el || isExcluded(el)) continue;
      var txt = (node.nodeValue || '').replace(/\s+/g, ' ').trim();
      var score = scoreMatch(txt, false);
      if (score === 0) continue;
      if (el.closest && el.closest('article, main')) score += 20;
      if (el.closest && el.closest('nav, footer, [role="dialog"], [class*="cookie" i]')) score -= 25;
      if (el.tagName && /^(STRONG|B|SPAN|A)$/.test(el.tagName) && txt.length < 70) score += 10;
      if (score > bestScore) { bestScore = score; targetEl = el; foundText = txt.slice(0, 70); matchedTag = (el.tagName || '').toLowerCase(); }
    }
  }

  if (!targetEl) return JSON.stringify({ ok: false });
  var beforeY = Math.round(window.scrollY || 0);
  var vw0 = window.innerWidth || 1;
  var vh0 = window.innerHeight || 1;
  var docH0 = Math.max(document.body ? document.body.scrollHeight : 0, document.documentElement ? document.documentElement.scrollHeight : 0);
  var r0 = targetEl.getBoundingClientRect();
  var docTop0 = Math.round(r0.top + beforeY);
  var intW0 = Math.max(0, Math.min(vw0, r0.right) - Math.max(0, r0.left));
  var intH0 = Math.max(0, Math.min(vh0, r0.bottom) - Math.max(0, r0.top));
  var inVp0 = intW0 > 0 && intH0 > 0;
  var vpRatio0 = Math.round(((intW0 * intH0) / Math.max(1, r0.width * r0.height)) * 100) / 100;
  var occluded0 = false;
  if (inVp0 && document.elementFromPoint) {
    var cx0 = Math.max(1, Math.min(vw0 - 1, (Math.max(0, r0.left) + Math.min(vw0, r0.right)) / 2));
    var cy0 = Math.max(1, Math.min(vh0 - 1, (Math.max(0, r0.top) + Math.min(vh0, r0.bottom)) / 2));
    var hit0 = document.elementFromPoint(cx0, cy0);
    if (hit0 && hit0 !== targetEl && !targetEl.contains(hit0) && !hit0.contains(targetEl)) {
      var st0 = window.getComputedStyle ? window.getComputedStyle(hit0) : null;
      var isOv0 = !!(hit0.closest && hit0.closest('[role="dialog"], [aria-modal="true"], dialog[open], [data-sky-overlay-id], [class*="cookie" i], [class*="newsletter" i], [class*="paywall" i], [class*="modal" i]'));
      var isFix0 = !!(st0 && (st0.position === 'fixed' || st0.position === 'sticky'));
      if (st0 && st0.pointerEvents !== 'none' && st0.display !== 'none' && st0.visibility !== 'hidden' && (isOv0 || isFix0)) {
        occluded0 = true;
      }
    }
  }
  window.__skyScrollTarget = targetEl;
  // Inspect bounding rect FIRST: if target is already meaningfully visible and unoccluded, do NOT scroll again!
  var alreadyComfortable = inVp0 && !occluded0 && vpRatio0 >= 0.7 && r0.top >= 0 && r0.bottom <= vh0;
  if (alreadyComfortable) {
    return JSON.stringify({
      ok: true,
      alreadyVisible: true,
      strategyUsed: 'already_visible',
      found: foundText,
      tag: matchedTag,
      beforeY: beforeY,
      docTop: docTop0,
      rectLeft: Math.round(r0.left),
      rectTop: Math.round(r0.top),
      rectRight: Math.round(r0.right),
      rectBottom: Math.round(r0.bottom),
      vpRatio: vpRatio0
    });
  }

  var strat = ${JSONObject.quote(requestedStrategy)};
  if (strat === 'container') {
    var anc = targetEl.parentElement;
    var scrolledAnc = false;
    while (anc && anc !== document.body && anc !== document.documentElement) {
      var ast = window.getComputedStyle ? window.getComputedStyle(anc) : null;
      if (ast && (ast.overflowY === 'auto' || ast.overflowY === 'scroll' || ast.overflowY === 'overlay') && (anc.scrollHeight - anc.clientHeight > 16)) {
        var ar = anc.getBoundingClientRect();
        anc.scrollTop = Math.max(0, Math.round(anc.scrollTop + (r0.top - ar.top) - anc.clientHeight * 0.3));
        scrolledAnc = true;
        break;
      }
      anc = anc.parentElement;
    }
    if (!scrolledAnc) {
      var se = document.scrollingElement || document.documentElement || document.body;
      var destC = Math.max(0, Math.min(Math.max(0, docH0 - vh0), docTop0 - Math.round(vh0 * 0.28)));
      if (se) se.scrollTop = destC;
      window.scrollTo(window.scrollX || 0, destC);
    }
  } else if (strat === 'incremental') {
    var stepPx = Math.round(vh0 * $factor);
    var deltaInc = r0.top < 0 ? -stepPx : stepPx;
    window.scrollTo(window.scrollX || 0, Math.max(0, Math.min(Math.max(0, docH0 - vh0), beforeY + deltaInc)));
  } else {
    // Precise scroll-to-element via computed document offset first, fallback scrollIntoView.
    var destY = Math.max(0, Math.min(Math.max(0, docH0 - vh0), docTop0 - Math.round(vh0 * 0.28)));
    window.scrollTo(window.scrollX || 0, destY);
    if (Math.abs((window.scrollY || 0) - beforeY) < 4) {
      targetEl.scrollIntoView({ behavior: 'auto', block: 'center', inline: 'nearest' });
    }
  }
  return JSON.stringify({
    ok: true,
    alreadyVisible: false,
    strategyUsed: strat,
    found: foundText,
    tag: matchedTag,
    beforeY: beforeY,
    docTop: docTop0
  });
})();
"""
            val found = evalJson(webView, findAndScroll)
            if (found == null) {
                return ActionResult.Success(
                    summary = "Scroll execution failed while locating '$sectionQuery'",
                    data = mapOf(
                        "direction" to dir,
                        "scrollStatus" to de.baumann.browser.ai.model.ScrollVerificationStatus.SCROLL_EXECUTION_FAILED.name,
                        "targetExists" to "false",
                        "targetVisible" to "false",
                        "scrolledToTarget" to "false"
                    )
                )
            }
            if (!found.optBoolean("ok")) {
                // Never silently fall through to a generic window scroll when an explicit target does not exist!
                val curUrl = withContext(Dispatchers.Main.immediate) { webView.url.orEmpty() }
                return ActionResult.Success(
                    summary = "Target '$sectionQuery' not found in DOM (${de.baumann.browser.ai.model.ScrollVerificationStatus.TARGET_NOT_FOUND.name})",
                    data = mapOf(
                        "direction" to dir,
                        "url" to curUrl,
                        "scrollStatus" to de.baumann.browser.ai.model.ScrollVerificationStatus.TARGET_NOT_FOUND.name,
                        "targetExists" to "false",
                        "targetVisible" to "false",
                        "scrolledToTarget" to "false",
                        "occluded" to "false",
                        "viewportIntersection" to "false"
                    )
                )
            }

            val alreadyVisible = found.optBoolean("alreadyVisible", false)
            val usedStrategy = found.optString("strategyUsed", requestedStrategy)
            if (!alreadyVisible) {
                cursor?.playScroll(dir)
                delay(180L)
            }
            // Separate visibility verification measuring target rect, viewport intersection, and overlay intersection.
            val verifyJs = """
(function() {
  var el = window.__skyScrollTarget;
  var docH = Math.max(document.body ? document.body.scrollHeight : 0, document.documentElement ? document.documentElement.scrollHeight : 0);
  var vw = window.innerWidth || 1;
  var vh = window.innerHeight || 1;
  if (!el || !el.isConnected) {
    return JSON.stringify({
      targetExists: false,
      inVp: false,
      vpRatio: 0,
      occluded: false,
      occludedBy: '',
      afterY: Math.round(window.scrollY || 0),
      maxY: Math.max(0, Math.round(docH - vh))
    });
  }
  var r = el.getBoundingClientRect();
  var intW = Math.max(0, Math.min(vw, r.right) - Math.max(0, r.left));
  var intH = Math.max(0, Math.min(vh, r.bottom) - Math.max(0, r.top));
  var targetArea = Math.max(1, r.width * r.height);
  var vpRatio = Math.round(((intW * intH) / targetArea) * 100) / 100;
  var inVp = intW > 0 && intH > 0;
  var occluded = false;
  var occludedBy = '';
  if (inVp) {
    var cx = Math.max(1, Math.min(vw - 1, (Math.max(0, r.left) + Math.min(vw, r.right)) / 2));
    var cy = Math.max(1, Math.min(vh - 1, (Math.max(0, r.top) + Math.min(vh, r.bottom)) / 2));
    var hit = document.elementFromPoint ? document.elementFromPoint(cx, cy) : null;
    if (hit && hit !== el && !el.contains(hit) && !hit.contains(el)) {
      var st = window.getComputedStyle ? window.getComputedStyle(hit) : null;
      var pointerNone = st && st.pointerEvents === 'none';
      var hidden = st && (st.display === 'none' || st.visibility === 'hidden' || parseFloat(st.opacity || '1') <= 0.05);
      var isOverlayEl = !!(hit.closest && hit.closest('[role="dialog"], [aria-modal="true"], dialog[open], [data-sky-overlay-id], [class*="cookie" i], [class*="consent" i], [class*="newsletter" i], [class*="paywall" i], [class*="modal" i], [class*="popup" i]'));
      var isFixedOrSticky = !!(st && (st.position === 'fixed' || st.position === 'sticky'));
      var sameParent = !!(el.parentElement && (el.parentElement === hit.parentElement || el.parentElement.contains(hit)));
      if (!pointerNone && !hidden && !sameParent && (isOverlayEl || isFixedOrSticky)) {
        occluded = true;
        occludedBy = (hit.tagName || '').toLowerCase() + (hit.id ? '#' + hit.id : '') + (isOverlayEl ? '[overlay]' : '[fixed]');
      }
    }
  }
  window.__skyScrollTarget = null;
  return JSON.stringify({
    targetExists: true,
    inVp: inVp,
    vpRatio: vpRatio,
    rectLeft: Math.round(r.left),
    rectTop: Math.round(r.top),
    rectRight: Math.round(r.right),
    rectBottom: Math.round(r.bottom),
    occluded: occluded,
    occludedBy: occludedBy,
    afterY: Math.round(window.scrollY || 0),
    maxY: Math.max(0, Math.round(docH - vh))
  });
})();
"""
            val vRes = evalJson(webView, verifyJs)
            val beforeY = found.optInt("beforeY", 0)
            val afterY = vRes?.optInt("afterY", beforeY) ?: beforeY
            val maxY = vRes?.optInt("maxY", afterY) ?: afterY
            val targetExists = vRes?.optBoolean("targetExists", false) ?: false
            val inVp = vRes?.optBoolean("inVp", false) ?: false
            val vpRatio = vRes?.optDouble("vpRatio", 0.0) ?: 0.0
            val occluded = vRes?.optBoolean("occluded", false) ?: false
            val occludedBy = vRes?.optString("occludedBy", "").orEmpty()
            val scrollStatus = BrowserActionHelpers.classifyScrollStatus(
                executionOk = vRes != null,
                targetRequested = true,
                targetExists = targetExists,
                inViewport = inVp,
                occluded = occluded
            )
            val curUrl = withContext(Dispatchers.Main.immediate) { webView.url.orEmpty() }
            if (!alreadyVisible && afterY != beforeY) {
                navigationTracker.recordScroll(activeTabIndex(), curUrl, beforeY, afterY)
            }
            val foundTxt = found.optString("found", sectionQuery)
            val rectL = vRes?.optInt("rectLeft", found.optInt("rectLeft", 0)) ?: 0
            val rectT = vRes?.optInt("rectTop", found.optInt("rectTop", 0)) ?: 0
            val rectR = vRes?.optInt("rectRight", found.optInt("rectRight", 0)) ?: 0
            val rectB = vRes?.optInt("rectBottom", found.optInt("rectBottom", 0)) ?: 0
            val docTop = found.optInt("docTop", rectT + afterY)
            val rectDesc = "$rectL,$rectT,$rectR,$rectB"
            val statusDetail = when {
                alreadyVisible && scrollStatus == de.baumann.browser.ai.model.ScrollVerificationStatus.TARGET_VISIBLE ->
                    "already visible (vp=${(vpRatio * 100).toInt()}%, no scroll needed)"
                scrollStatus == de.baumann.browser.ai.model.ScrollVerificationStatus.TARGET_VISIBLE ->
                    "visible (vp=${(vpRatio * 100).toInt()}%, y=$beforeY->$afterY via $usedStrategy)"
                scrollStatus == de.baumann.browser.ai.model.ScrollVerificationStatus.TARGET_OCCLUDED ->
                    "occluded by ${occludedBy.ifBlank { "overlay" }}"
                scrollStatus == de.baumann.browser.ai.model.ScrollVerificationStatus.TARGET_OUTSIDE_VIEWPORT ->
                    "outside viewport (y=$beforeY->$afterY via $usedStrategy)"
                scrollStatus == de.baumann.browser.ai.model.ScrollVerificationStatus.TARGET_NOT_FOUND -> "not found in DOM"
                else -> "scroll execution failed"
            }
            return ActionResult.Success(
                summary = if (alreadyVisible) "Target '$foundTxt' $statusDetail" else "Scrolled to '$foundTxt' ($statusDetail)",
                data = mapOf(
                    "direction" to dir,
                    "scrollStatus" to scrollStatus.name,
                    "strategyUsed" to usedStrategy,
                    "alreadyVisible" to alreadyVisible.toString(),
                    "scrolledToTarget" to (!alreadyVisible && targetExists).toString(),
                    "targetExists" to targetExists.toString(),
                    "targetVisible" to (scrollStatus == de.baumann.browser.ai.model.ScrollVerificationStatus.TARGET_VISIBLE).toString(),
                    "viewportIntersection" to inVp.toString(),
                    "viewportRatio" to vpRatio.toString(),
                    "targetRect" to rectDesc,
                    "docTop" to docTop.toString(),
                    "rectLeft" to rectL.toString(),
                    "rectTop" to rectT.toString(),
                    "rectRight" to rectR.toString(),
                    "rectBottom" to rectB.toString(),
                    "occluded" to occluded.toString(),
                    "occludedBy" to occludedBy,
                    "beforeY" to beforeY.toString(),
                    "afterY" to afterY.toString(),
                    "beforePos" to beforeY.toString(),
                    "afterPos" to afterY.toString(),
                    "maxPos" to maxY.toString(),
                    "matchedTag" to found.optString("tag"),
                    "targetText" to foundTxt
                )
            )
        }

        // Smart container resolution: explicit containerId -> modal dialog scroller -> nested container -> window.
        val initScript = """
(function() {
  var dir = ${JSONObject.quote(dir)};
  var isHoriz = ${if (horizontal) "true" else "false"};
  var factor = $factor;
  var explicitId = ${containerId ?: -1};
  var target = null;

  function canScrollAxis(el) {
    if (!el || el === document.body || el === document.documentElement) return false;
    var st = window.getComputedStyle(el);
    if (!st) return false;
    if (isHoriz) {
      return (st.overflowX === 'auto' || st.overflowX === 'scroll' || st.overflowX === 'overlay') && (el.scrollWidth - el.clientWidth > 12);
    }
    return (st.overflowY === 'auto' || st.overflowY === 'scroll' || st.overflowY === 'overlay') && (el.scrollHeight - el.clientHeight > 12);
  }

  if (explicitId >= 0) {
    target = (window.__skyScrollers && window.__skyScrollers[String(explicitId)]) ||
      document.querySelector('[data-sky-scroll-id="' + explicitId + '"]');
  }

  var docH = Math.max(document.body ? document.body.scrollHeight : 0, document.documentElement ? document.documentElement.scrollHeight : 0);
  var docW = Math.max(document.body ? document.body.scrollWidth : 0, document.documentElement ? document.documentElement.scrollWidth : 0);
  var winMaxY = Math.max(0, docH - (window.innerHeight || 0));
  var winMaxX = Math.max(0, docW - (window.innerWidth || 0));

  if (!target) {
    // Prefer visible dialog/modal scrollers first.
    var dlgs = document.querySelectorAll('[role="dialog"], [aria-modal="true"], dialog[open]');
    for (var di = 0; di < dlgs.length && !target; di++) {
      var d = dlgs[di];
      if (canScrollAxis(d)) { target = d; break; }
      var inner = d.querySelectorAll('*');
      for (var ii = 0; ii < inner.length; ii++) {
        if (canScrollAxis(inner[ii])) { target = inner[ii]; break; }
      }
    }
  }

  if (!target && ((isHoriz && winMaxX <= 12) || (!isHoriz && winMaxY <= 12))) {
    var bestArea = 0;
    var keys = window.__skyScrollers ? Object.keys(window.__skyScrollers) : [];
    for (var ki = 0; ki < keys.length; ki++) {
      var cand = window.__skyScrollers[keys[ki]];
      if (!canScrollAxis(cand)) continue;
      var r = cand.getBoundingClientRect();
      var area = Math.max(0, r.width) * Math.max(0, r.height);
      if (area > bestArea) { bestArea = area; target = cand; }
    }
  }

  var isWin = !target;
  window.__skyActiveScroller = isWin ? null : target;
  var label = isWin ? 'window' : ((target.getAttribute('aria-label') || target.id || target.tagName || 'container').slice(0, 32));
  var before = isWin ? (isHoriz ? (window.scrollX || 0) : (window.scrollY || 0)) : (isHoriz ? target.scrollLeft : target.scrollTop);
  var span = isWin ? (isHoriz ? (window.innerWidth || 360) : (window.innerHeight || 600)) : (isHoriz ? target.clientWidth : target.clientHeight);
  var maxPos = isWin ? (isHoriz ? winMaxX : winMaxY) : Math.max(0, isHoriz ? (target.scrollWidth - target.clientWidth) : (target.scrollHeight - target.clientHeight));

  var dest = before;
  if (dir === 'top') dest = 0;
  else if (dir === 'bottom') dest = maxPos;
  else if (dir === 'up' || dir === 'left') dest = Math.max(0, before - Math.round(span * factor));
  else dest = Math.min(maxPos, before + Math.round(span * factor));

  // Smooth frame-based cubic-out easing for crisp, reliable positioning.
  var startVal = before;
  var delta = dest - startVal;
  var durationMs = Math.min(260, Math.max(120, Math.abs(delta) * 0.25));
  var startTime = performance.now();
  window.__skyScrollDone = false;

  if (Math.abs(delta) < 2) {
    window.__skyScrollDone = true;
  } else if (dir === 'top' || ${JSONObject.quote(requestedStrategy)} === 'container') {
    // Immediate multi-method scroll for reliable scroll-to-top and container fallback.
    if (isWin) {
      window.scrollTo(window.scrollX || 0, dest);
      var se = document.scrollingElement || document.documentElement;
      if (se) se.scrollTop = dest;
      if (document.documentElement) document.documentElement.scrollTop = dest;
      if (document.body) document.body.scrollTop = dest;
    } else {
      if (isHoriz) target.scrollLeft = dest;
      else target.scrollTop = dest;
    }
    window.__skyScrollDone = true;
  } else {
    function step(now) {
      var p = Math.min(1, (now - startTime) / durationMs);
      var eased = 1 - Math.pow(1 - p, 3);
      var val = Math.round(startVal + delta * eased);
      if (isWin) {
        if (isHoriz) window.scrollTo(val, window.scrollY || 0);
        else window.scrollTo(window.scrollX || 0, val);
      } else {
        if (isHoriz) target.scrollLeft = val;
        else target.scrollTop = val;
      }
      if (p < 1) requestAnimationFrame(step);
      else window.__skyScrollDone = true;
    }
    requestAnimationFrame(step);
  }

  return JSON.stringify({ ok: true, isWin: isWin, label: label, before: Math.round(before), targetPos: Math.round(dest), maxPos: Math.round(maxPos), beforeDocH: Math.round(docH), axis: isHoriz ? 'x' : 'y' });
})();
"""
        val initRes = evalJson(webView, initScript)
            ?: return ActionResult.Failed("Scroll execution failed")
        val label = initRes.optString("label", "window")
        val before = initRes.optInt("before", 0)
        val beforeDocH = initRes.optInt("beforeDocH", 0)
        val maxPos = initRes.optInt("maxPos", 0)
        val axis = initRes.optString("axis", "y")

        cursor?.playScroll(dir)

        // Wait until rAF scroll finishes (capped at 360ms).
        val waitStart = System.currentTimeMillis()
        while (System.currentTimeMillis() - waitStart < 360L) {
            val done = withContext(Dispatchers.Main.immediate) {
                domObserver.evaluateJs(webView, "Boolean(window.__skyScrollDone);") == "true"
            }
            if (done) break
            delay(35L)
        }
        // Brief settle to detect lazy-loaded content / infinite scroll height growth
        delay(120L)

        val afterScript = """
(function() {
  var sc = window.__skyActiveScroller;
  var pos = ${if (horizontal) "sc ? sc.scrollLeft : (window.scrollX || 0)" else "sc ? sc.scrollTop : (window.scrollY || 0)"};
  var docH = Math.max(document.body ? document.body.scrollHeight : 0, document.documentElement ? document.documentElement.scrollHeight : 0);
  var newMax = sc ? Math.max(0, ${if (horizontal) "sc.scrollWidth - sc.clientWidth" else "sc.scrollHeight - sc.clientHeight"}) : Math.max(0, docH - (window.innerHeight || 0));
  return JSON.stringify({ pos: Math.round(pos), docH: Math.round(docH), maxPos: Math.round(newMax) });
})();
"""
        val afterRes = evalJson(webView, afterScript)
        val after = afterRes?.optInt("pos", initRes.optInt("targetPos", before)) ?: before
        val afterDocH = afterRes?.optInt("docH", beforeDocH) ?: beforeDocH
        val afterMax = afterRes?.optInt("maxPos", maxPos) ?: maxPos
        val contentExpanded = (afterDocH > beforeDocH + 40) || (afterMax > maxPos + 40)
        val curUrl = withContext(Dispatchers.Main.immediate) { webView.url.orEmpty() }
        if (!horizontal && label == "window") {
            navigationTracker.recordScroll(activeTabIndex(), curUrl, before, after)
        }
        val scrollStuck = BrowserActionHelpers.isScrollStuck(
            direction = dir,
            beforePos = before,
            afterPos = after,
            maxPos = afterMax,
            contentExpanded = contentExpanded
        )
        val scrollStatus = if (afterRes == null || scrollStuck) {
            de.baumann.browser.ai.model.ScrollVerificationStatus.SCROLL_EXECUTION_FAILED
        } else {
            de.baumann.browser.ai.model.ScrollVerificationStatus.TARGET_VISIBLE
        }
        val where = if (label == "window") "" else " [$label]"
        val lazySuffix = if (contentExpanded) " [lazy-loaded: docH $beforeDocH->$afterDocH]" else ""
        val stuckSuffix = if (scrollStuck) " [NO_PROGRESS]" else ""
        return ActionResult.Success(
            summary = "Scrolled $dir$where (${axis}: $before -> $after / $afterMax)$lazySuffix$stuckSuffix",
            data = mapOf(
                "direction" to dir,
                "axis" to axis,
                "container" to label,
                "strategyUsed" to requestedStrategy,
                "scrollStatus" to scrollStatus.name,
                "beforePos" to before.toString(),
                "afterPos" to after.toString(),
                "maxPos" to afterMax.toString(),
                "beforeY" to before.toString(),
                "afterY" to after.toString(),
                "contentExpanded" to contentExpanded.toString()
            )
        )
    }

    private suspend fun dismissOverlay(
        overlayId: Int?,
        strategy: String,
        elementId: Int?,
        selector: String?,
        labelMatch: String?,
        cursor: CursorController?
    ): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        val strat = strategy.lowercase()
        cursor?.setStatusLabel("Dismissing overlay…")

        // Escape strategy (single dispatch + verify removal)
        if (strat == "escape") {
            pressKey("Escape", null, cursor)
            delay(180L)
            val removed = checkOverlayRemoved(webView, overlayId)
            return ActionResult.Success(
                summary = if (removed) "Dismissed overlay via Escape" else "Escape dispatched; overlay still visible",
                data = mapOf("strategy" to "escape", "removed" to removed.toString())
            )
        }

        // Outside backdrop click strategy
        if (strat == "outside") {
            val outsideJs = """
(function() {
  var ov = ${if (overlayId != null) "(window.__skyOverlays && window.__skyOverlays['$overlayId']) || document.querySelector('[data-sky-overlay-id=\"$overlayId\"]')" else "document.querySelector('[data-sky-overlay-id], [role=\"dialog\"], [aria-modal=\"true\"]')"};
  var ptX = 12, ptY = 12;
  if (ov) {
    var r = ov.getBoundingClientRect();
    if (r.top > 20) { ptX = (window.innerWidth || 300) / 2; ptY = Math.max(8, r.top / 2); }
    else if (r.left > 20) { ptX = Math.max(8, r.left / 2); ptY = (window.innerHeight || 500) / 2; }
  }
  var hit = document.elementFromPoint ? document.elementFromPoint(ptX, ptY) : document.body;
  if (hit && hit.click) hit.click();
  return JSON.stringify({ ok: true, hit: hit ? (hit.tagName || '').toLowerCase() : '' });
})();
"""
            evalJson(webView, outsideJs)
            delay(180L)
            val removed = checkOverlayRemoved(webView, overlayId)
            return ActionResult.Success(
                summary = if (removed) "Dismissed overlay via outside click" else "Outside click did not remove overlay",
                data = mapOf("strategy" to "outside", "removed" to removed.toString())
            )
        }

        // Explicit elementId/selector/label click inside overlay first
        if (elementId != null || !selector.isNullOrBlank() || !labelMatch.isNullOrBlank()) {
            val res = clickElement(elementId, selector, labelMatch, cursor)
            if (res is ActionResult.Success) {
                delay(180L)
                val removed = checkOverlayRemoved(webView, overlayId)
                return ActionResult.Success(
                    summary = if (removed) "Dismissed overlay via '${res.data["clickedLabel"] ?: strat}'" else "Clicked '${res.data["clickedLabel"] ?: strat}' but overlay remained",
                    data = mapOf("strategy" to strat, "removed" to removed.toString())
                )
            }
        }

        // Auto/semantic/dom/svg inspection inside the actual overlay container
        val dismissScript = """
(function() {
  var strat = ${JSONObject.quote(strat)};
  var ovId = ${overlayId ?: -1};
  var ov = ovId >= 0 ? ((window.__skyOverlays && window.__skyOverlays[String(ovId)]) || document.querySelector('[data-sky-overlay-id="' + ovId + '"]')) : null;
  if (!ov) {
    ov = document.querySelector('[data-sky-overlay-id="1"]') ||
      document.querySelector('[role="dialog"], [aria-modal="true"], dialog[open], [class*="newsletter" i], [class*="cookie" i], [class*="consent" i]');
  }
  if (!ov) return JSON.stringify({ ok: false, reason: 'No overlay container found' });

  var semanticRe = /\b(close|dismiss|no\s+thanks|maybe\s+later|not\s+now|skip|reject(\s+all)?|decline|continue(\s+without|\s+reading|\s+to\s+site)?|got\s+it|accept(\s+all)?|agree|cancel)\b|^[×✕✖x]$/i;
  var attrRe = /(close|dismiss|cancel|skip|reject|opt.?out|modal.?x|btn.?x)/i;
  var ovRect = ov.getBoundingClientRect();
  var candidates = ov.querySelectorAll('button, a, [role="button"], [tabindex], [data-dismiss], [class*="close" i]');
  var best = null;
  var bestScore = 0;

  for (var i = 0; i < candidates.length && i < 60; i++) {
    var c = candidates[i];
    var r = c.getBoundingClientRect();
    if (r.width < 10 || r.height < 10) continue;
    var st = window.getComputedStyle(c);
    if (st && (st.display === 'none' || st.visibility === 'hidden' || parseFloat(st.opacity || '1') <= 0.02)) continue;
    var label = ((c.getAttribute('aria-label') || '') + ' ' + (c.getAttribute('title') || '') + ' ' + (c.innerText || c.textContent || '')).replace(/\s+/g, ' ').trim();
    var attrs = ((typeof c.className === 'string' ? c.className : '') + ' ' + (c.id || '') + ' ' + (c.getAttribute('data-testid') || '') + ' ' + (c.getAttribute('data-dismiss') || '')).toLowerCase();
    var nearRight = r.right >= ovRect.right - Math.max(100, ovRect.width * 0.25);
    var nearTop = r.top <= ovRect.top + Math.max(100, ovRect.height * 0.25);
    var inCorner = nearRight && nearTop;
    var hasSvg = !!(c.querySelector && c.querySelector('svg path, svg line, svg polyline, svg polygon'));
    var score = 0;
    if ((strat === 'auto' || strat === 'semantic') && label && semanticRe.test(label)) {
      score = /(close|dismiss|reject|no thanks|maybe later|not now|skip|decline)/i.test(label) ? 100 : 88;
    } else if ((strat === 'auto' || strat === 'dom') && attrRe.test(attrs)) {
      score = inCorner ? 85 : 75;
    } else if ((strat === 'auto' || strat === 'svg') && hasSvg && r.width <= 96 && r.height <= 96) {
      score = inCorner ? 70 : 48;
    }
    if (score > bestScore) { bestScore = score; best = c; }
  }

  if (!best) return JSON.stringify({ ok: false, reason: 'No matching dismiss control found in overlay for strategy ' + strat });
  var lbl = (best.getAttribute('aria-label') || best.innerText || best.getAttribute('title') || 'close-control').replace(/\s+/g, ' ').trim().slice(0, 48);
  var br = best.getBoundingClientRect();
  best.dispatchEvent(new PointerEvent('pointerdown', { bubbles: true, cancelable: true }));
  best.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, cancelable: true }));
  best.dispatchEvent(new PointerEvent('pointerup', { bubbles: true, cancelable: true }));
  best.dispatchEvent(new MouseEvent('mouseup', { bubbles: true, cancelable: true }));
  best.click();
  return JSON.stringify({ ok: true, label: lbl, score: bestScore, left: br.left, top: br.top, right: br.right, bottom: br.bottom, vw: window.innerWidth || 1, vh: window.innerHeight || 1 });
})();
"""
        val clicked = evalJson(webView, dismissScript)
        if (clicked?.optBoolean("ok") != true) {
            return ActionResult.Failed(clicked?.optString("reason") ?: "Could not dismiss overlay")
        }
        if (cursor != null) {
            val (nx, ny, bounds) = computeNormalizedCoords(webView, clicked)
            cursor.tapAtNormalized(nx, ny, label = "Dismiss ${clicked.optString("label", "overlay").take(14)}", bounds = bounds)
        }
        delay(220L)
        val removed = checkOverlayRemoved(webView, overlayId)
        val label = clicked.optString("label", "close-control")
        return ActionResult.Success(
            summary = if (removed) "Dismissed overlay via '$label'" else "Clicked '$label' inside overlay; verifying state",
            data = mapOf("strategy" to strat, "label" to label, "removed" to removed.toString())
        )
    }

    private suspend fun checkOverlayRemoved(webView: WebView, overlayId: Int?): Boolean {
        val checkJs = """
(function() {
  var ovId = ${overlayId ?: -1};
  var ov = ovId >= 0 ? ((window.__skyOverlays && window.__skyOverlays[String(ovId)]) || document.querySelector('[data-sky-overlay-id="' + ovId + '"]')) : null;
  if (!ov) return true;
  if (!ov.isConnected) return true;
  var r = ov.getBoundingClientRect();
  if (r.width < 10 || r.height < 10) return true;
  var st = window.getComputedStyle(ov);
  return !!(st && (st.display === 'none' || st.visibility === 'hidden' || parseFloat(st.opacity || '1') <= 0.05));
})();
"""
        return withContext(Dispatchers.Main.immediate) {
            domObserver.evaluateJs(webView, checkJs) == "true"
        }
    }

    private suspend fun extractContentRouted(
        query: String?,
        explicitScope: String?,
        elementId: Int?,
        selector: String?,
        offset: Int,
        maxChars: Int,
        cursor: CursorController?
    ): ActionResult {
        val routed = de.baumann.browser.ai.research.DocumentExtractionRouter.route(
            query = query,
            explicitScope = explicitScope,
            elementId = elementId,
            selector = selector
        )
        return when (routed.intent) {
            de.baumann.browser.ai.model.DocumentQueryIntent.EXTRACT_ELEMENT ->
                extractElement(routed.elementId, routed.selector.ifBlank { null }, maxChars, cursor)
            de.baumann.browser.ai.model.DocumentQueryIntent.EXTRACT_PAGE_CONTENT ->
                extractPageContent(offset, maxChars, cursor)
            de.baumann.browser.ai.model.DocumentQueryIntent.FIND_IN_DOCUMENT ->
                findInDocument(routed.normalizedQuery, maxMatches = 8, maxChars = maxChars, cursor = cursor)
            de.baumann.browser.ai.model.DocumentQueryIntent.FIND_HEADING ->
                findHeading(routed.normalizedQuery, cursor)
            de.baumann.browser.ai.model.DocumentQueryIntent.EXTRACT_SECTION ->
                extractSection(routed.normalizedQuery, offset, maxChars, cursor)
        }
    }

    private suspend fun findInDocument(
        query: String,
        maxMatches: Int = 8,
        maxChars: Int = 3600,
        cursor: CursorController?
    ): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) {
            return extractPageContent(offset = 0, maxChars = maxChars, cursor = cursor)
        }
        val keywords = de.baumann.browser.ai.research.DocumentExtractionRouter.extractKeywords(cleanQuery)
        if (keywords.isEmpty()) {
            return extractPageContent(offset = 0, maxChars = maxChars, cursor = cursor)
        }
        cursor?.setStatusLabel("Searching page…")
        // Handle JSON / API response pages directly by parsing full body and searching keys/values.
        val rawBodyCheck = evalJson(
            webView,
            "(function(){var ct=(document.contentType||'').toLowerCase();var pre=document.body&&document.body.children&&document.body.children.length===1&&document.body.children[0].tagName==='PRE'?document.body.children[0]:null;var t=(pre?(pre.textContent||''):(document.body?(document.body.innerText||document.body.textContent||''):'')).trim();return JSON.stringify({ct:ct,body:t.slice(0,24000)});})();"
        )
        val rawJsonBody = rawBodyCheck?.optString("body", "").orEmpty()
        val rawUrl = withContext(Dispatchers.Main.immediate) { webView.url.orEmpty() }
        if (de.baumann.browser.ai.browser.JsonPageParser.looksLikeJson(rawJsonBody, rawUrl)) {
            val jsonHits = de.baumann.browser.ai.browser.JsonPageParser.searchEntries(
                rawBody = rawJsonBody,
                keywords = keywords,
                url = rawUrl,
                maxMatches = maxMatches.coerceIn(1, 25),
                maxChars = maxChars.coerceIn(200, 8000)
            )
            if (jsonHits.isNotBlank()) {
                val title = withContext(Dispatchers.Main.immediate) { webView.title.orEmpty() }
                val outcome = researchOrchestrator?.recordExtractionAttemptDetailed(rawUrl, cleanQuery, jsonHits)
                    ?: de.baumann.browser.ai.model.ExtractionOutcome.NEW_CONTENT
                researchOrchestrator?.recordContentInspected(rawUrl, title, activeTabIndex())
                researchOrchestrator?.recordEvidence(rawUrl, cleanQuery, "json", jsonHits)
                return ActionResult.Success(
                    summary = "Found JSON fields (${jsonHits.length} chars) for [${keywords.take(5).joinToString(", ")}]: ${jsonHits.take(180)}",
                    data = mapOf(
                        "scope" to "json_search",
                        "foundTarget" to "true",
                        "charCount" to jsonHits.length.toString(),
                        "totalChars" to jsonHits.length.toString(),
                        "keywords" to keywords.joinToString(","),
                        "duplicate" to (outcome == de.baumann.browser.ai.model.ExtractionOutcome.DUPLICATE_CONTENT).toString(),
                        "extractionOutcome" to outcome.name,
                        "excerpt" to jsonHits
                    )
                )
            }
        }
        val kwJson = org.json.JSONArray(keywords).toString()
        val safeMaxMatches = maxMatches.coerceIn(1, 20)
        val safeMaxChars = maxChars.coerceIn(200, 8000)
        val script = """
(function() {
  var kws = $kwJson;
  var maxM = $safeMaxMatches;
  var maxLen = $safeMaxChars;
  function isNoise(el) {
    if (!el || !el.closest) return false;
    return !!el.closest('[role="dialog"], [aria-modal="true"], dialog[open], [class*="cookie" i], [id*="cookie" i], [class*="consent" i], [class*="newsletter" i], [class*="paywall" i], [class*="popup" i], script, style, noscript, svg, template, .ambox, .hatnote, [role="note"], .mw-editsection, .noprint, .navbox, nav, footer');
  }
  function selectorFor(el) {
    if (!el || !el.tagName) return '';
    var s = el.tagName.toLowerCase();
    if (el.id) return s + '#' + el.id;
    if (typeof el.className === 'string' && el.className.trim()) {
      var cls = el.className.trim().split(/\s+/).slice(0, 2).join('.');
      if (cls) s += '.' + cls;
    }
    return s.slice(0, 80);
  }
  var root = document.querySelector('article') || document.querySelector('main') || document.body;
  if (!root) return JSON.stringify({ ok: false, reason: 'NO_DOCUMENT_ROOT', matchCount: 0, excerpt: '' });

  var nodes = root.querySelectorAll('h1, h2, h3, h4, h5, h6, p, li, tr, td, blockquote');
  var topEl = null;
  var scored = [];
  var seen = Object.create(null);
  for (var i = 0; i < nodes.length; i++) {
    var el = nodes[i];
    if (isNoise(el)) continue;
    var text = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim();
    if (text.length < 10 || text.length > 900) continue;
    var lower = text.toLowerCase();
    var hits = 0;
    var score = 0;
    for (var k = 0; k < kws.length; k++) {
      var kw = kws[k];
      if (lower.indexOf(kw) >= 0) {
        hits++;
        score += (el.tagName && /^H[1-6]$/i.test(el.tagName)) ? 14 : 10;
        if (lower.indexOf(' ' + kw + ' ') >= 0 || lower.indexOf(kw) === 0) score += 2;
      }
    }
    if (hits === 0) continue;
    if (hits >= 2) score += hits * 6;
    var key = lower.slice(0, 140);
    if (seen[key]) continue;
    seen[key] = true;
    scored.push({ score: score, hits: hits, tag: (el.tagName || '').toLowerCase(), sel: selectorFor(el), text: text, el: el });
  }
  scored.sort(function(a, b) { return b.score - a.score || b.hits - a.hits || a.text.length - b.text.length; });
  var sectionHeading = '';
  var sectionSelector = '';
  if (scored.length > 0) {
    topEl = scored[0].el;
    if (topEl && topEl.tagName && /^H[1-6]$/i.test(topEl.tagName)) {
      sectionHeading = scored[0].text.slice(0, 80);
      sectionSelector = scored[0].sel;
    } else if (topEl) {
      var allHeadings = root.querySelectorAll('h1, h2, h3, h4, h5, h6, [role="heading"]');
      for (var hi = allHeadings.length - 1; hi >= 0; hi--) {
        var hh = allHeadings[hi];
        if (isNoise(hh)) continue;
        if (hh.compareDocumentPosition && (hh.compareDocumentPosition(topEl) & Node.DOCUMENT_POSITION_FOLLOWING)) {
          sectionHeading = (hh.innerText || hh.textContent || '').replace(/\s+/g, ' ').trim().slice(0, 80);
          sectionSelector = selectorFor(hh);
          break;
        }
      }
    }
  }
  var picked = scored.slice(0, maxM);
  var out = [];
  var total = 0;
  for (var pi = 0; pi < picked.length; pi++) {
    var line = '[' + picked[pi].tag + '] ' + picked[pi].text;
    if (total + line.length > maxLen && out.length > 0) break;
    out.push(line);
    total += line.length + 1;
  }
  var excerpt = out.join('\n').slice(0, maxLen);
  return JSON.stringify({
    ok: picked.length > 0,
    scope: 'search',
    foundTarget: picked.length > 0,
    matchCount: scored.length,
    returnedCount: out.length,
    charCount: excerpt.length,
    totalChars: excerpt.length,
    topSelector: picked.length > 0 ? picked[0].sel : '',
    sectionHeading: sectionHeading,
    sectionSelector: sectionSelector,
    excerpt: excerpt
  });
})();
"""
        val res = evalJson(webView, script)
        val ok = res?.optBoolean("ok", false) == true
        val matchCount = res?.optInt("matchCount", 0) ?: 0
        val excerpt = de.baumann.browser.ai.browser.BrowserActionHelpers.sanitizeExtractedText(res?.optString("excerpt", "").orEmpty())
        val charCount = excerpt.length
        val topSelector = res?.optString("topSelector", "").orEmpty()
        val sectionHeading = res?.optString("sectionHeading", "").orEmpty()
        val sectionSelector = res?.optString("sectionSelector", "").orEmpty()
        if (!ok || excerpt.isBlank()) {
            return ActionResult.Failed("NO_DOCUMENT_MATCH: No content matched keywords [${keywords.joinToString(", ")}] in document")
        }
        val url = withContext(Dispatchers.Main.immediate) { webView.url.orEmpty() }
        val title = withContext(Dispatchers.Main.immediate) { webView.title.orEmpty() }
        val outcome = researchOrchestrator?.recordExtractionAttemptDetailed(url, cleanQuery, excerpt)
            ?: de.baumann.browser.ai.model.ExtractionOutcome.NEW_CONTENT
        val isDupContent = outcome == de.baumann.browser.ai.model.ExtractionOutcome.DUPLICATE_CONTENT
        val isDupQuery = outcome == de.baumann.browser.ai.model.ExtractionOutcome.DUPLICATE_QUERY
        researchOrchestrator?.recordContentInspected(url, title, activeTabIndex())
        researchOrchestrator?.recordEvidence(url, cleanQuery, sectionHeading, excerpt)
        val dupNote = when (outcome) {
            de.baumann.browser.ai.model.ExtractionOutcome.DUPLICATE_CONTENT -> " [DUPLICATE_CONTENT — identical text already seen]"
            de.baumann.browser.ai.model.ExtractionOutcome.DUPLICATE_QUERY -> " [DUPLICATE_QUERY — new content returned]"
            de.baumann.browser.ai.model.ExtractionOutcome.NEW_CONTENT -> ""
        }
        val anchorNote = if (sectionHeading.isNotBlank()) " [Section: '$sectionHeading']" else ""
        return ActionResult.Success(
            summary = "Found $matchCount matching blocks ($charCount chars)$anchorNote for [${keywords.take(5).joinToString(", ")}]$dupNote: ${excerpt.take(180)}",
            data = mapOf(
                "scope" to "search",
                "foundTarget" to "true",
                "matchCount" to matchCount.toString(),
                "charCount" to charCount.toString(),
                "totalChars" to charCount.toString(),
                "selector" to topSelector,
                "sectionHeading" to sectionHeading,
                "sectionSelector" to sectionSelector,
                "keywords" to keywords.joinToString(","),
                "duplicate" to isDupContent.toString(),
                "duplicateQuery" to isDupQuery.toString(),
                "extractionOutcome" to outcome.name,
                "excerpt" to excerpt
            )
        )
    }

    private suspend fun findHeading(heading: String, cursor: CursorController?): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        val clean = heading.trim()
        if (clean.isBlank()) {
            return ActionResult.Failed("find_heading requires a non-empty heading query")
        }
        if (de.baumann.browser.ai.research.DocumentExtractionRouter.isMultiEntityOrResearchQuery(clean)) {
            return ActionResult.Failed("MULTI_ENTITY_QUERY: '$clean' looks like a multi-entity/spec research query, not a literal heading. Use find_in_document instead.")
        }
        cursor?.setStatusLabel("Locating heading…")
        val qQuoted = JSONObject.quote(clean.lowercase())
        val script = """
(function() {
  var q = $qQuoted;
  function isNoise(el) {
    if (!el || !el.closest) return false;
    return !!el.closest('[role="dialog"], [aria-modal="true"], dialog[open], [class*="cookie" i], [id*="cookie" i], [class*="consent" i], [class*="newsletter" i], [class*="popup" i], script, style, noscript, nav, footer');
  }
  function selectorFor(el) {
    if (!el || !el.tagName) return '';
    var s = el.tagName.toLowerCase();
    if (el.id) return s + '#' + el.id;
    if (typeof el.className === 'string' && el.className.trim()) {
      var cls = el.className.trim().split(/\s+/).slice(0, 2).join('.');
      if (cls) s += '.' + cls;
    }
    return s.slice(0, 80);
  }
  var headings = document.querySelectorAll('h1, h2, h3, h4, h5, h6');
  var best = null;
  var bestScore = 0;
  for (var i = 0; i < headings.length; i++) {
    var h = headings[i];
    if (isNoise(h)) continue;
    var ht = (h.innerText || h.textContent || '').replace(/\s+/g, ' ').trim();
    var hl = ht.toLowerCase();
    if (!hl || hl.indexOf(q) < 0) continue;
    var score = hl === q ? 100 : (hl.indexOf(q) === 0 ? 85 : 65);
    if (h.closest && h.closest('article, main')) score += 15;
    if (score > bestScore) { bestScore = score; best = h; }
  }
  if (!best) return JSON.stringify({ ok: false, foundTarget: false, reason: 'HEADING_NOT_FOUND', targetHeading: q });
  var r = best.getBoundingClientRect();
  var vw = window.innerWidth || 1;
  var vh = window.innerHeight || 1;
  var inVp = r.width > 0 && r.height > 0 && r.bottom > 0 && r.top < vh && r.right > 0 && r.left < vw;
  var m = /^H([1-6])$/i.exec(best.tagName || '');
  var level = m ? parseInt(m[1], 10) : 2;
  var sy = Math.round(window.scrollY || 0);
  return JSON.stringify({
    ok: true,
    foundTarget: true,
    scope: 'heading',
    level: level,
    targetHeading: (best.innerText || best.textContent || '').replace(/\s+/g, ' ').trim(),
    selector: selectorFor(best),
    left: Math.round(r.left),
    top: Math.round(r.top),
    right: Math.round(r.right),
    bottom: Math.round(r.bottom),
    docTop: Math.round(r.top + sy),
    scrollY: sy,
    inViewport: inVp
  });
})();
"""
        val res = evalJson(webView, script)
        if (res?.optBoolean("ok", false) != true) {
            return ActionResult.Failed("HEADING_NOT_FOUND: Heading '$clean' not found in DOM")
        }
        val targetHeading = res.optString("targetHeading", clean)
        val level = res.optInt("level", 2)
        val selector = res.optString("selector", "")
        val left = res.optInt("left", 0)
        val top = res.optInt("top", 0)
        val right = res.optInt("right", 0)
        val bottom = res.optInt("bottom", 0)
        val docTop = res.optInt("docTop", top)
        val scrollY = res.optInt("scrollY", 0)
        val inViewport = res.optBoolean("inViewport", false)
        return ActionResult.Success(
            summary = "Located H$level heading '$targetHeading' (docTop=$docTop, vpTop=$top, inViewport=$inViewport)",
            data = mapOf(
                "scope" to "heading",
                "foundTarget" to "true",
                "targetHeading" to targetHeading,
                "level" to level.toString(),
                "selector" to selector,
                "left" to left.toString(),
                "top" to top.toString(),
                "right" to right.toString(),
                "bottom" to bottom.toString(),
                "docTop" to docTop.toString(),
                "scrollY" to scrollY.toString(),
                "inViewport" to inViewport.toString()
            )
        )
    }

    private suspend fun extractSection(
        heading: String,
        offset: Int = 0,
        maxChars: Int = 3600,
        cursor: CursorController?
    ): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        val cleanQuery = heading.trim()
        if (cleanQuery.isBlank()) {
            return extractPageContent(offset = offset, maxChars = maxChars, cursor = cursor)
        }
        if (de.baumann.browser.ai.research.DocumentExtractionRouter.isMultiEntityOrResearchQuery(cleanQuery)) {
            return findInDocument(query = cleanQuery, maxMatches = 8, maxChars = maxChars, cursor = cursor)
        }
        cursor?.setStatusLabel("Extracting section…")
        val qQuoted = JSONObject.quote(cleanQuery.lowercase())
        val safeOffset = offset.coerceAtLeast(0)
        val safeMax = maxChars.coerceIn(200, 8000)
        val script = """
(function() {
  var q = $qQuoted;
  var reqOffset = $safeOffset;
  var maxLen = $safeMax;
  function isOverlayNoise(el) {
    if (!el || !el.closest) return false;
    return !!el.closest('[role="dialog"], [aria-modal="true"], dialog[open], [class*="cookie" i], [id*="cookie" i], [class*="consent" i], [class*="newsletter" i], [class*="paywall" i], [class*="popup" i], script, style, noscript, svg, template, nav, footer');
  }
  function isBannerOrTemplateNoise(el) {
    if (!el || !el.tagName) return true;
    var tag = el.tagName.toLowerCase();
    if (tag === 'style' || tag === 'script' || tag === 'noscript' || tag === 'svg' || tag === 'template' || tag === 'figure' || tag === 'link' || tag === 'meta') return true;
    if (el.getAttribute && el.getAttribute('role') === 'note') return true;
    var cls = (typeof el.className === 'string' ? el.className : '').toLowerCase();
    if (/(?:^|\s)(ambox|hatnote|shortdescription|mw-editsection|mw-empty-elt|noprint|navbox|metadata|thumb|infobox|sidebar|sistersitebox|portal|catlinks|reflist|mw-references-wrap|dablink)(?:\s|$)/.test(cls)) return true;
    return false;
  }
  function cleanTextOf(el) {
    if (!el) return '';
    try {
      var clone = el.cloneNode(true);
      if (clone.querySelectorAll) {
        var drop = clone.querySelectorAll('style, script, noscript, svg, template, .mw-editsection, .ambox, .hatnote, [role="note"], .noprint, .navbox, .metadata, .shortdescription');
        for (var di = 0; di < drop.length; di++) {
          if (drop[di].parentNode) drop[di].parentNode.removeChild(drop[di]);
        }
      }
      var raw = (clone.innerText || clone.textContent || '');
      // Strip any leaked CSS blocks such as ".mw-parser-output .ambox{...}"
      raw = raw.replace(/\.[a-zA-Z0-9_-]+(?:\s+[.#]?[a-zA-Z0-9_-]+)*\s*\{[^}]*\}/g, ' ');
      raw = raw.replace(/@media[^{]*\{[^}]*\{[^}]*\}[^}]*\}/g, ' ');
      return raw.replace(/\s+/g, ' ').trim();
    } catch (_) {
      return (el.innerText || el.textContent || '')
        .replace(/\.[a-zA-Z0-9_-]+(?:\s+[.#]?[a-zA-Z0-9_-]+)*\s*\{[^}]*\}/g, ' ')
        .replace(/\s+/g, ' ')
        .trim();
    }
  }
  function selectorFor(el) {
    if (!el || !el.tagName) return '';
    var s = el.tagName.toLowerCase();
    if (el.id) return s + '#' + el.id;
    if (typeof el.className === 'string' && el.className.trim()) {
      var cls = el.className.trim().split(/\s+/).slice(0, 2).join('.');
      if (cls) s += '.' + cls;
    }
    return s.slice(0, 80);
  }
  function headingLevel(el) {
    if (!el || !el.tagName) return 0;
    var m = /^H([1-6])$/i.exec(el.tagName);
    return m ? parseInt(m[1], 10) : 0;
  }
  function dedupPush(list, seen, raw) {
    var t = (raw || '').replace(/\s+/g, ' ').trim();
    if (t.length < 4) return;
    var key = t.toLowerCase();
    if (seen[key]) return;
    seen[key] = true;
    list.push(t);
  }

  var root = document.querySelector('article') || document.querySelector('main') || document.body;
  if (!root) return JSON.stringify({ ok: false, reason: 'NO_DOCUMENT_ROOT', scope: 'section', foundTarget: false, charCount: 0, totalChars: 0, startOffset: 0, endOffset: 0, truncated: false, targetHeading: '', selector: '', excerpt: '' });

  var chunks = [];
  var seen = Object.create(null);
  var headings = [];
  var rootHeadings = root.querySelectorAll('h1, h2, h3, h4, h5, h6');
  for (var i = 0; i < rootHeadings.length; i++) headings.push(rootHeadings[i]);
  if (root !== document.body && document.body) {
    var allHeadings = document.body.querySelectorAll('h1, h2, h3, h4, h5, h6');
    for (var j = 0; j < allHeadings.length; j++) {
      if (headings.indexOf(allHeadings[j]) < 0) headings.push(allHeadings[j]);
    }
  }

  var target = null;
  var bestScore = 0;
  for (var hi = 0; hi < headings.length; hi++) {
    var h = headings[hi];
    if (isOverlayNoise(h)) continue;
    var ht = cleanTextOf(h);
    var hl = ht.toLowerCase();
    if (!hl || hl.indexOf(q) < 0) continue;
    var score = hl === q ? 100 : (hl.indexOf(q) === 0 ? 85 : 65);
    if (h.closest && h.closest('article, main')) score += 15;
    if (score > bestScore) { bestScore = score; target = h; }
  }

  if (!target) {
    return JSON.stringify({
      ok: false, reason: 'HEADING_NOT_FOUND', scope: 'section', foundTarget: false,
      targetHeading: q, selector: '', charCount: 0, totalChars: 0, startOffset: 0, endOffset: 0, truncated: false, excerpt: ''
    });
  }

  var targetLevel = headingLevel(target) || 2;
  var targetTitle = cleanTextOf(target);
  var targetSel = selectorFor(target);
  dedupPush(chunks, seen, targetTitle);

  // Climb past Wikipedia Vector 2022 .mw-heading wrapper so siblings are actual section body nodes.
  var cursorNode = target;
  if (cursorNode.parentElement && typeof cursorNode.parentElement.className === 'string' &&
      cursorNode.parentElement.className.indexOf('mw-heading') >= 0) {
    cursorNode = cursorNode.parentElement;
  }

  var climbed = 0;
  var collectedParagraphs = 0;
  var collectedChars = 0;
  while (cursorNode && climbed < 3) {
    var sib = cursorNode.nextElementSibling;
    var sibSteps = 0;
    var hitBoundary = false;
    while (sib && sibSteps < 40) {
      var lvl = headingLevel(sib);
      if (lvl > 0 && lvl <= targetLevel) { hitBoundary = true; break; }
      var sibCls = typeof sib.className === 'string' ? sib.className : '';
      if (sibCls.indexOf('mw-heading') >= 0) {
        var wrappedH = sib.querySelector && sib.querySelector('h1, h2, h3, h4, h5, h6');
        var wlvl = wrappedH ? headingLevel(wrappedH) : 0;
        if (wlvl > 0 && wlvl <= targetLevel) { hitBoundary = true; break; }
        if (wlvl > targetLevel) {
          var subTitle = cleanTextOf(wrappedH);
          if (subTitle) dedupPush(chunks, seen, subTitle);
        }
        sib = sib.nextElementSibling;
        sibSteps++;
        continue;
      }
      var innerH = sib.querySelector && sib.querySelector('h1, h2, h3, h4, h5, h6');
      if (innerH && !isOverlayNoise(innerH) && !isBannerOrTemplateNoise(sib)) {
        var ilvl = headingLevel(innerH);
        if (ilvl > 0 && ilvl <= targetLevel && collectedParagraphs > 0) { hitBoundary = true; break; }
      }
      if (!isOverlayNoise(sib) && !isBannerOrTemplateNoise(sib)) {
        var st = cleanTextOf(sib);
        var sibTag = sib.tagName ? sib.tagName.toLowerCase() : '';
        var isProse = sibTag === 'p' || sibTag === 'ul' || sibTag === 'ol' || sibTag === 'blockquote' || sibTag === 'div' || sibTag === 'section';
        if (isProse && st.length >= 20) {
          var beforeLen = chunks.length;
          dedupPush(chunks, seen, st);
          if (chunks.length > beforeLen) {
            collectedParagraphs++;
            collectedChars += st.length;
          }
        }
      }
      if (collectedParagraphs >= 4 && collectedChars >= 600) break;
      if (collectedChars >= maxLen + reqOffset) break;
      sib = sib.nextElementSibling;
      sibSteps++;
    }
    if (hitBoundary || collectedParagraphs >= 4 || collectedChars >= maxLen + reqOffset) break;
    cursorNode = cursorNode.parentElement;
    if (!cursorNode || cursorNode === document.body || cursorNode === root) break;
    climbed++;
  }

  var fullSec = chunks.join('\n');
  var totalSec = fullSec.length;
  var startSec = Math.min(reqOffset, totalSec);
  var outSec = fullSec.slice(startSec, startSec + maxLen);
  var endSec = startSec + outSec.length;
  return JSON.stringify({
    ok: outSec.length > 0,
    reason: outSec.length > 0 ? '' : 'EMPTY_SECTION',
    scope: 'section',
    foundTarget: true,
    targetHeading: targetTitle,
    selector: targetSel,
    charCount: outSec.length,
    totalChars: totalSec,
    startOffset: startSec,
    endOffset: endSec,
    truncated: endSec < totalSec,
    excerpt: outSec
  });
})();
"""
        val res = evalJson(webView, script)
        val ok = res?.optBoolean("ok", false) == true
        val reason = res?.optString("reason", "").orEmpty()
        val foundTarget = res?.optBoolean("foundTarget", false) == true
        val targetHeading = res?.optString("targetHeading", cleanQuery).orEmpty()
        val selector = res?.optString("selector", "").orEmpty()
        val excerpt = de.baumann.browser.ai.browser.BrowserActionHelpers.sanitizeExtractedText(res?.optString("excerpt", "").orEmpty())
        val charCount = excerpt.length
        val totalChars = res?.optInt("totalChars", charCount)?.coerceAtLeast(charCount) ?: charCount
        val startOffset = res?.optInt("startOffset", safeOffset) ?: safeOffset
        val endOffset = startOffset + charCount
        val truncated = res?.optBoolean("truncated", endOffset < totalChars) == true

        if (!ok || !foundTarget) {
            val failReason = if (reason == "HEADING_NOT_FOUND") {
                "HEADING_NOT_FOUND: Requested section '$cleanQuery' was not found in DOM (use find_in_document for keyword search)"
            } else {
                reason.ifBlank { "No extractable section content found in DOM" }
            }
            return ActionResult.Failed(failReason)
        }
        val url = withContext(Dispatchers.Main.immediate) { webView.url.orEmpty() }
        val title = withContext(Dispatchers.Main.immediate) { webView.title.orEmpty() }
        val outcome = researchOrchestrator?.recordExtractionAttemptDetailed(url, cleanQuery, excerpt)
            ?: de.baumann.browser.ai.model.ExtractionOutcome.NEW_CONTENT
        val isDupContent = outcome == de.baumann.browser.ai.model.ExtractionOutcome.DUPLICATE_CONTENT
        val isDupQuery = outcome == de.baumann.browser.ai.model.ExtractionOutcome.DUPLICATE_QUERY
        researchOrchestrator?.recordContentInspected(url, title, activeTabIndex())
        researchOrchestrator?.recordEvidence(url, cleanQuery, targetHeading, excerpt)

        val dupNote = when (outcome) {
            de.baumann.browser.ai.model.ExtractionOutcome.DUPLICATE_CONTENT -> " [DUPLICATE_CONTENT — identical text already seen]"
            de.baumann.browser.ai.model.ExtractionOutcome.DUPLICATE_QUERY -> " [DUPLICATE_QUERY — new content returned]"
            de.baumann.browser.ai.model.ExtractionOutcome.NEW_CONTENT -> ""
        }
        val truncTag = if (truncated) " [truncated, total=$totalChars]" else ""
        return ActionResult.Success(
            summary = "Extracted $charCount chars section='$targetHeading' ($startOffset..$endOffset)$truncTag$dupNote: ${excerpt.take(180)}",
            data = mapOf(
                "scope" to "section",
                "foundTarget" to "true",
                "targetHeading" to targetHeading,
                "selector" to selector,
                "charCount" to charCount.toString(),
                "totalChars" to totalChars.toString(),
                "startOffset" to startOffset.toString(),
                "endOffset" to endOffset.toString(),
                "truncated" to truncated.toString(),
                "duplicate" to isDupContent.toString(),
                "duplicateQuery" to isDupQuery.toString(),
                "extractionOutcome" to outcome.name,
                "excerpt" to excerpt
            )
        )
    }

    private suspend fun extractElement(
        elementId: Int?,
        selector: String?,
        maxChars: Int = 3600,
        cursor: CursorController?
    ): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        if (elementId == null && selector.isNullOrBlank()) {
            return ActionResult.Failed("extract_element requires elementId or CSS selector")
        }
        cursor?.setStatusLabel("Extracting element…")
        val safeMax = maxChars.coerceIn(200, 8000)
        val script = buildTargetScript(elementId, selector, null) + """
  if (!el) return JSON.stringify({ ok: false, reason: 'ELEMENT_NOT_FOUND', scope: 'element', foundTarget: false, charCount: 0, excerpt: '' });
  var text = (el.innerText || el.textContent || el.value || '').replace(/\s+/g, ' ').trim();
  var out = text.slice(0, $safeMax);
  var sel = (el.tagName || '').toLowerCase() + (el.id ? '#' + el.id : '');
  return JSON.stringify({
    ok: out.length > 0,
    reason: out.length > 0 ? '' : 'EMPTY_ELEMENT',
    scope: 'element',
    foundTarget: true,
    selector: sel,
    charCount: out.length,
    totalChars: text.length,
    truncated: out.length < text.length,
    excerpt: out
  });
})();
"""
        val res = evalJson(webView, script)
        if (res?.optBoolean("ok", false) != true) {
            return ActionResult.Failed(res?.optString("reason").takeUnless { it.isNullOrBlank() } ?: "ELEMENT_NOT_FOUND")
        }
        val excerpt = res.optString("excerpt", "")
        val charCount = res.optInt("charCount", excerpt.length)
        val totalChars = res.optInt("totalChars", charCount)
        val sel = res.optString("selector", selector.orEmpty())
        val truncated = res.optBoolean("truncated", charCount < totalChars)
        val url = withContext(Dispatchers.Main.immediate) { webView.url.orEmpty() }
        val title = withContext(Dispatchers.Main.immediate) { webView.title.orEmpty() }
        researchOrchestrator?.recordContentInspected(url, title, activeTabIndex())
        return ActionResult.Success(
            summary = "Extracted $charCount chars from element '$sel': ${excerpt.take(180)}",
            data = mapOf(
                "scope" to "element",
                "foundTarget" to "true",
                "selector" to sel,
                "charCount" to charCount.toString(),
                "totalChars" to totalChars.toString(),
                "truncated" to truncated.toString(),
                "excerpt" to excerpt
            )
        )
    }

    private suspend fun extractPageContent(
        offset: Int = 0,
        maxChars: Int = 3600,
        cursor: CursorController?
    ): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        cursor?.setStatusLabel("Extracting article…")
        val safeOffset = offset.coerceAtLeast(0)
        val safeMax = maxChars.coerceIn(200, 8000)
        // Handle JSON / API response pages as structured text instead of returning EMPTY_PAGE.
        val rawBodyCheck = evalJson(
            webView,
            "(function(){var ct=(document.contentType||'').toLowerCase();var pre=document.body&&document.body.children&&document.body.children.length===1&&document.body.children[0].tagName==='PRE'?document.body.children[0]:null;var t=(pre?(pre.textContent||''):(document.body?(document.body.innerText||document.body.textContent||''):'')).trim();return JSON.stringify({ct:ct,body:t.slice(0,24000)});})();"
        )
        val rawJsonBody = rawBodyCheck?.optString("body", "").orEmpty()
        val rawUrl = withContext(Dispatchers.Main.immediate) { webView.url.orEmpty() }
        val jsonParsed = de.baumann.browser.ai.browser.JsonPageParser.parseBody(rawJsonBody, rawUrl)
        if (jsonParsed.isJson && jsonParsed.formattedSummary.isNotBlank()) {
            val fullText = jsonParsed.formattedSummary
            val startIdx = safeOffset.coerceAtMost(fullText.length)
            val slice = fullText.substring(startIdx, (startIdx + safeMax).coerceAtMost(fullText.length))
            val endIdx = startIdx + slice.length
            val title = withContext(Dispatchers.Main.immediate) { webView.title.orEmpty() }
            val outcome = researchOrchestrator?.recordExtractionAttemptDetailed(rawUrl, "page:$safeOffset", slice)
                ?: de.baumann.browser.ai.model.ExtractionOutcome.NEW_CONTENT
            researchOrchestrator?.recordContentInspected(rawUrl, title, activeTabIndex())
            researchOrchestrator?.recordEvidence(rawUrl, "page:$safeOffset", title, slice)
            return ActionResult.Success(
                summary = "Extracted ${slice.length} chars scope=json ($startIdx..$endIdx/${fullText.length}): ${slice.take(180)}",
                data = mapOf(
                    "scope" to "json",
                    "foundTarget" to "true",
                    "selector" to "pre",
                    "charCount" to slice.length.toString(),
                    "totalChars" to fullText.length.toString(),
                    "startOffset" to startIdx.toString(),
                    "endOffset" to endIdx.toString(),
                    "truncated" to (endIdx < fullText.length).toString(),
                    "duplicate" to (outcome == de.baumann.browser.ai.model.ExtractionOutcome.DUPLICATE_CONTENT).toString(),
                    "extractionOutcome" to outcome.name,
                    "excerpt" to slice
                )
            )
        }
        val script = """
(function() {
  var reqOffset = $safeOffset;
  var maxLen = $safeMax;
  function isOverlayNoise(el) {
    if (!el || !el.closest) return false;
    return !!el.closest('[role="dialog"], [aria-modal="true"], dialog[open], [class*="cookie" i], [id*="cookie" i], [class*="consent" i], [class*="newsletter" i], [class*="paywall" i], [class*="popup" i], script, style, noscript, svg, template, .ambox, .hatnote, [role="note"], .mw-editsection, .noprint, .navbox, nav, footer');
  }
  function selectorFor(el) {
    if (!el || !el.tagName) return '';
    var s = el.tagName.toLowerCase();
    if (el.id) return s + '#' + el.id;
    return s.slice(0, 80);
  }
  function dedupPush(list, seen, raw) {
    var t = (raw || '').replace(/\s+/g, ' ').trim();
    if (t.length < 12) return;
    var key = t.toLowerCase();
    if (seen[key]) return;
    seen[key] = true;
    list.push(t);
  }
  var root = document.querySelector('article') || document.querySelector('main') || document.body;
  if (!root) return JSON.stringify({ ok: false, reason: 'NO_DOCUMENT_ROOT', scope: 'page', foundTarget: false, charCount: 0, totalChars: 0, startOffset: 0, endOffset: 0, truncated: false, selector: '', excerpt: '' });
  var chunks = [];
  var seen = Object.create(null);
  var blocks = root.querySelectorAll('h1, h2, h3, h4, p, li, tr');
  for (var bi = 0; bi < blocks.length; bi++) {
    var b = blocks[bi];
    if (isOverlayNoise(b)) continue;
    dedupPush(chunks, seen, b.innerText || b.textContent || '');
  }
  var fullPage = chunks.join('\n');
  var totalPage = fullPage.length;
  var startPage = Math.min(reqOffset, totalPage);
  var outPage = fullPage.slice(startPage, startPage + maxLen);
  var endPage = startPage + outPage.length;
  return JSON.stringify({
    ok: outPage.length > 0,
    reason: outPage.length > 0 ? '' : 'EMPTY_PAGE',
    scope: 'page',
    foundTarget: outPage.length > 0,
    selector: selectorFor(root),
    charCount: outPage.length,
    totalChars: totalPage,
    startOffset: startPage,
    endOffset: endPage,
    truncated: endPage < totalPage,
    excerpt: outPage
  });
})();
"""
        val res = evalJson(webView, script)
        val ok = res?.optBoolean("ok", false) == true
        val excerpt = de.baumann.browser.ai.browser.BrowserActionHelpers.sanitizeExtractedText(res?.optString("excerpt", "").orEmpty())
        val charCount = excerpt.length
        val totalChars = res?.optInt("totalChars", charCount)?.coerceAtLeast(charCount) ?: charCount
        val startOffset = res?.optInt("startOffset", safeOffset) ?: safeOffset
        val endOffset = startOffset + charCount
        val truncated = res?.optBoolean("truncated", endOffset < totalChars) == true
        val selector = res?.optString("selector", "").orEmpty()
        if (!ok || excerpt.isBlank()) {
            val rawReason = res?.optString("reason").takeUnless { it.isNullOrBlank() } ?: "No extractable article content found in DOM"
            if (rawReason == "EMPTY_PAGE") {
                val iframeCheck = evalJson(
                    webView,
                    "(function(){var fs=document.querySelectorAll('iframe');var xo=0;for(var i=0;i<fs.length;i++){try{if(!fs[i].contentDocument||!fs[i].contentDocument.body)xo++;}catch(_){xo++;}}return JSON.stringify({total:fs.length,xo:xo});})();"
                )
                val xoCount = iframeCheck?.optInt("xo", 0) ?: 0
                if (xoCount > 0) {
                    return ActionResult.Failed("EMPTY_PAGE: Cross-origin iframe detected ($xoCount isolated). Parent-page JS cannot read embedded content — use OCR/Accessibility instead of repeating extract_page_content.")
                }
            }
            return ActionResult.Failed(rawReason)
        }
        val url = withContext(Dispatchers.Main.immediate) { webView.url.orEmpty() }
        val title = withContext(Dispatchers.Main.immediate) { webView.title.orEmpty() }
        val outcome = researchOrchestrator?.recordExtractionAttemptDetailed(url, "page:$safeOffset", excerpt)
            ?: de.baumann.browser.ai.model.ExtractionOutcome.NEW_CONTENT
        val isDupContent = outcome == de.baumann.browser.ai.model.ExtractionOutcome.DUPLICATE_CONTENT
        val isDupQuery = outcome == de.baumann.browser.ai.model.ExtractionOutcome.DUPLICATE_QUERY
        researchOrchestrator?.recordContentInspected(url, title, activeTabIndex())
        researchOrchestrator?.recordEvidence(url, "page:$safeOffset", title, excerpt)
        val truncTag = if (truncated) " [truncated, total=$totalChars]" else ""
        val dupNote = when (outcome) {
            de.baumann.browser.ai.model.ExtractionOutcome.DUPLICATE_CONTENT -> " [DUPLICATE_CONTENT — identical text already seen]"
            de.baumann.browser.ai.model.ExtractionOutcome.DUPLICATE_QUERY -> " [DUPLICATE_QUERY — new content returned]"
            de.baumann.browser.ai.model.ExtractionOutcome.NEW_CONTENT -> ""
        }
        return ActionResult.Success(
            summary = "Extracted $charCount chars scope=page ($startOffset..$endOffset)$truncTag$dupNote: ${excerpt.take(180)}",
            data = mapOf(
                "scope" to "page",
                "foundTarget" to "true",
                "selector" to selector,
                "charCount" to charCount.toString(),
                "totalChars" to totalChars.toString(),
                "startOffset" to startOffset.toString(),
                "endOffset" to endOffset.toString(),
                "truncated" to truncated.toString(),
                "duplicate" to isDupContent.toString(),
                "duplicateQuery" to isDupQuery.toString(),
                "extractionOutcome" to outcome.name,
                "excerpt" to excerpt
            )
        )
    }

    private suspend fun restoreScroll(explicitScrollY: Int?, cursor: CursorController?): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        val tabIdx = activeTabIndex()
        val curUrl = withContext(Dispatchers.Main.immediate) { webView.url.orEmpty() }
        val targetY = explicitScrollY ?: navigationTracker.popScrollBookmark(tabIdx, curUrl) ?: 0
        cursor?.setStatusLabel("Restoring scroll…")
        val script = """
(function() {
  var before = Math.round(window.scrollY || 0);
  var dest = Math.max(0, $targetY);
  window.scrollTo(window.scrollX || 0, dest);
  var after = Math.round(window.scrollY || 0);
  return JSON.stringify({ ok: true, before: before, after: after, target: dest });
})();
"""
        val res = evalJson(webView, script)
            ?: return ActionResult.Failed("Scroll restoration failed")
        val before = res.optInt("before", 0)
        val after = res.optInt("after", 0)
        navigationTracker.recordScroll(tabIdx, curUrl, before, after)
        return ActionResult.Success(
            summary = "Restored scroll position on tab #$tabIdx (y: $before -> $after, target=$targetY)",
            data = mapOf(
                "beforeY" to before.toString(),
                "afterY" to after.toString(),
                "targetY" to targetY.toString(),
                "scrollStatus" to de.baumann.browser.ai.model.ScrollVerificationStatus.TARGET_VISIBLE.name
            )
        )
    }

    private fun recordProductSpec(args: Map<String, String>): ActionResult {
        val orchestrator = researchOrchestrator
            ?: return ActionResult.Failed("Research orchestrator not attached")
        val product = args["product"].orEmpty()
        val field = args["field"].orEmpty()
        val value = args["value"].orEmpty()
        val sourceUrl = args["sourceUrl"].orEmpty()
        val evidence = args["evidence"].orEmpty()
        val verified = args["verified"]?.toBooleanStrictOrNull() ?: false
        if (product.isBlank() || field.isBlank()) {
            return ActionResult.Failed("record_product_spec requires product and field")
        }
        val recorded = orchestrator.recordProductSpec(
            productName = product,
            fieldName = field,
            value = value,
            sourceUrl = sourceUrl,
            evidenceText = evidence,
            requestedVerified = verified
        )
        val missingCount = orchestrator.ledger.missingInfo.size
        return ActionResult.Success(
            summary = "Recorded $product.$field='${recorded.value.ifBlank { "MISSING" }}' [${recorded.verificationStatus}]",
            data = mapOf(
                "product" to product,
                "field" to field,
                "value" to recorded.value,
                "verificationStatus" to recorded.verificationStatus.name,
                "missingFieldsCount" to missingCount.toString()
            )
        )
    }

    private fun getResearchStatus(): ActionResult {
        val orchestrator = researchOrchestrator
            ?: return ActionResult.Failed("Research orchestrator not attached")
        val report = orchestrator.generateComparisonReport()
        val missingQueries = orchestrator.buildMissingFieldQueries()
        val ledger = orchestrator.ledger
        return ActionResult.Success(
            summary = "Phase=${ledger.researchPhase.name} | sources=${ledger.distinctHosts.size} inspected=${ledger.inspectedHosts.size} | products=${ledger.productRecords.size} | missingQueries=${missingQueries.size}",
            data = mapOf(
                "phase" to ledger.researchPhase.name,
                "distinctSources" to ledger.distinctHosts.size.toString(),
                "inspectedSources" to ledger.inspectedHosts.size.toString(),
                "missingQueries" to missingQueries.take(10).joinToString(" | "),
                "report" to report.take(3600)
            )
        )
    }

    private suspend fun ocrScreen(query: String?, cursor: CursorController?): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        val cleanQuery = query?.trim().orEmpty()
        cursor?.setStatusLabel(if (cleanQuery.isNotBlank()) "Scanning '$cleanQuery'…" else "Scanning text…")
        val regions = ocrEngine.scanViewport(
            webView = webView,
            maxDimension = 1920,
            maxRegions = 60,
            timeoutMs = 4500L,
            highAccuracy = true
        )
        val matched = if (cleanQuery.isNotBlank()) {
            de.baumann.browser.ai.vision.OcrPostProcessor.filterByQuery(regions, cleanQuery)
        } else {
            regions
        }
        val preview = matched.take(18).joinToString("; ") { r ->
            val act = if (r.isActionable) "*" else ""
            "@(${"%.2f".format(r.normX)},${"%.2f".format(r.normY)})$act \"${r.text.take(36)}\""
        }
        val summary = when {
            regions.isEmpty() -> "OCR found no readable text on screen"
            cleanQuery.isNotBlank() && matched.isEmpty() -> "OCR scanned ${regions.size} regions but found no match for '$cleanQuery'"
            cleanQuery.isNotBlank() -> "OCR matched ${matched.size}/${regions.size} regions for '$cleanQuery': $preview"
            else -> "OCR found ${regions.size} text regions (high-accuracy): $preview"
        }
        val data = buildMap {
            put("regionCount", regions.size.toString())
            put("matchCount", matched.size.toString())
            if (cleanQuery.isNotBlank()) put("query", cleanQuery)
            matched.firstOrNull()?.let { top ->
                put("topText", top.text)
                put("topX", top.normX.toString())
                put("topY", top.normY.toString())
                put("topConfidence", "%.2f".format(top.confidence))
            }
        }
        return ActionResult.Success(summary = summary, data = data)
    }

    private suspend fun historyAction(forward: Boolean, cursor: CursorController?): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        val tabIdx = activeTabIndex()
        if (!forward) {
            val webCanGoBack = withContext(Dispatchers.Main.immediate) { webView.canGoBack() }
            val decision = navigationTracker.canPerformGoBack(tabIdx, webCanGoBack)
            if (!decision.allowed) {
                return ActionResult.Failed(decision.reason)
            }
        }
        cursor?.moveToNormalized(if (forward) 0.72f else 0.28f, 0.88f, label = if (forward) "Forward" else "Back")
        val acted = withContext(Dispatchers.Main.immediate) {
            if (forward && webView.canGoForward()) {
                webView.goForward(); true
            } else if (!forward && webView.canGoBack()) {
                webView.goBack(); true
            } else false
        }
        return if (acted) {
            waitForPageSettle(webView, 2500L)
            val url = withContext(Dispatchers.Main.immediate) { webView.url.orEmpty() }
            val title = withContext(Dispatchers.Main.immediate) { webView.title.orEmpty() }
            navigationTracker.recordHistoryMove(tabIdx, forward, url)
            researchOrchestrator?.recordSourceVisited(url, title, tabIdx)
            ActionResult.Success(
                summary = if (forward) "Went forward to $url" else "Went back to $url",
                data = mapOf("url" to url, "tabIndex" to tabIdx.toString())
            )
        } else {
            ActionResult.Failed(if (forward) "Cannot go forward" else "Cannot go back")
        }
    }

    private suspend fun reload(cursor: CursorController?): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        cursor?.moveToNormalized(0.5f, 0.14f, label = "Reloading…")
        withContext(Dispatchers.Main.immediate) { webView.reload() }
        waitForPageSettle(webView, 3200L)
        val url = withContext(Dispatchers.Main.immediate) { webView.url.orEmpty() }
        return ActionResult.Success("Reloaded $url", mapOf("url" to url))
    }

    private suspend fun newTab(url: String?): ActionResult {
        val normalized = url?.takeIf { it.isNotBlank() }?.let { ActionArgumentValidator.resolveRedirectUrl(it) }
        val prevCount = withContext(Dispatchers.Main.immediate) { tabBridge.listTabs().size }
        val ok = withContext(Dispatchers.Main.immediate) {
            tabBridge.openNewTab(normalized, foreground = true)
        }
        if (!ok) {
            return ActionResult.Failed("Failed to open new tab")
        }
        if (normalized != null) {
            val activeView = withContext(Dispatchers.Main.immediate) { tabBridge.activeWebView() }
            if (activeView != null) {
                waitForPageSettle(activeView, maxWaitMs = 5200L)
                val afterUrl = withContext(Dispatchers.Main.immediate) { activeView.url.orEmpty() }
                val afterTitle = withContext(Dispatchers.Main.immediate) { activeView.title.orEmpty() }
                val bodySnippet = readBodySnippet(activeView)
                val isErr = de.baumann.browser.ai.verification.ResultVerifier.isErrorPage(afterTitle, afterUrl, bodySnippet)
                if (isErr) {
                    val errReason = afterTitle.ifBlank { "ERROR_PAGE" }
                    researchOrchestrator?.recordDeadUrl(normalized, errReason)
                    if (afterUrl.isNotBlank() && afterUrl != normalized) {
                        researchOrchestrator?.recordDeadUrl(afterUrl, errReason)
                    }
                    val tabsNow = withContext(Dispatchers.Main.immediate) { tabBridge.listTabs() }
                    val failedIdx = tabsNow.firstOrNull { it.isActive }?.index
                    if (prevCount >= 1 && failedIdx != null && tabsNow.size > 1) {
                        withContext(Dispatchers.Main.immediate) { tabBridge.closeTab(failedIdx) }
                        navigationTracker.removeTab(failedIdx)
                        researchOrchestrator?.recordTabRemoved(failedIdx)
                    }
                    return ActionResult.Failed("New tab landed on ERROR_PAGE '$errReason' ($afterUrl); closed failed tab and blocklisted URL from retry.")
                }
                val newIdx = activeTabIndex()
                val progressTag = classifyResearchProgress(afterUrl)
                val loadStatus = if (bodySnippet.length < 40) "EMPTY_OR_BLOCKED" else "LOADED_OK"
                navigationTracker.recordNavigation(newIdx, afterUrl)
                researchOrchestrator?.recordSourceVisited(afterUrl, afterTitle, newIdx)
                return ActionResult.Success(
                    summary = "Opened new tab #$newIdx at $afterUrl (${afterTitle.ifBlank { "Untitled" }}) [$loadStatus, $progressTag]",
                    data = mapOf(
                        "tabCount" to tabBridge.listTabs().size.toString(),
                        "tabIndex" to newIdx.toString(),
                        "url" to afterUrl,
                        "title" to afterTitle,
                        "targetUrl" to normalized,
                        "errorPage" to "false",
                        "loadStatus" to loadStatus,
                        "researchProgress" to progressTag
                    )
                )
            }
        }
        delay(280L)
        return ActionResult.Success(
            summary = if (normalized != null) "Opened new tab at $normalized" else "Opened new blank tab",
            data = mapOf("tabCount" to tabBridge.listTabs().size.toString(), "errorPage" to "false")
        )
    }

    private suspend fun switchTab(index: Int): ActionResult {
        val ok = withContext(Dispatchers.Main.immediate) { tabBridge.switchToTab(index) }
        return if (ok) {
            val active = tabBridge.listTabs().firstOrNull { it.isActive }
            val url = active?.url.orEmpty()
            val title = active?.title.orEmpty()
            if (url.isNotBlank()) {
                navigationTracker.recordNavigation(index, url)
                researchOrchestrator?.recordSourceVisited(url, title, index)
            }
            ActionResult.Success(
                summary = "Switched to tab #$index ($title)",
                data = mapOf("activeIndex" to index.toString(), "url" to url)
            )
        } else {
            ActionResult.Failed("Tab index $index out of range")
        }
    }

    private suspend fun closeTab(index: Int?): ActionResult {
        val closingIdx = index ?: activeTabIndex()
        val ok = withContext(Dispatchers.Main.immediate) { tabBridge.closeTab(index) }
        return if (ok) {
            navigationTracker.removeTab(closingIdx)
            researchOrchestrator?.recordTabRemoved(closingIdx)
            ActionResult.Success(
                summary = if (index != null) "Closed tab #$index" else "Closed current tab",
                data = mapOf("tabCount" to tabBridge.listTabs().size.toString())
            )
        } else {
            ActionResult.Failed("Cannot close tab (at least one tab must remain open)")
        }
    }

    private suspend fun listTabs(): ActionResult {
        val tabs = withContext(Dispatchers.Main.immediate) { tabBridge.listTabs() }
        val summary = tabs.joinToString(separator = "; ") {
            val mark = if (it.isActive) "*" else ""
            "$mark[${it.index}] ${it.title.ifBlank { it.url }}"
        }.ifBlank { "No open tabs" }
        return ActionResult.Success(
            summary = "Open tabs (${tabs.size}): $summary",
            data = mapOf("tabCount" to tabs.size.toString())
        )
    }

    private suspend fun captureScreenshot(): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        val snap = domObserver.observe(webView)
        val shot = visionEngine.captureAnnotatedScreenshot(
            webView = webView,
            elements = snap.elements,
            viewportWidth = snap.viewportWidth,
            viewportHeight = snap.viewportHeight
        ) ?: return ActionResult.Failed("Screenshot capture failed")
        return ActionResult.Success(
            summary = "Captured annotated screenshot (${shot.width}x${shot.height}, ${shot.annotatedElementCount} marks)",
            data = mapOf(
                "width" to shot.width.toString(),
                "height" to shot.height.toString(),
                "marks" to shot.annotatedElementCount.toString()
            )
        )
    }

    private suspend fun waitForIdle(ms: Long): ActionResult {
        val bounded = ms.coerceIn(0L, 5_000L)
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Success(
                summary = "Wait skipped: no active browser tab",
                data = mapOf(
                    "ms" to "0",
                    "terminationReason" to de.baumann.browser.ai.model.WaitTerminationReason.NO_WEBVIEW.name,
                    "productive" to "false",
                    "polls" to "0"
                )
            )

        val probeJs = """
(function() {
  var body = document.body;
  var textLen = body && body.innerText ? body.innerText.length : 0;
  var elCount = document.getElementsByTagName('*').length;
  var resCount = (window.performance && performance.getEntriesByType) ? performance.getEntriesByType('resource').length : 0;
  return JSON.stringify({
    readyState: document.readyState || 'loading',
    url: location.href || '',
    textLength: textLen,
    elementCount: elCount,
    resourceCount: resCount
  });
})();
"""
        suspend fun sample(): BrowserActionHelpers.IdleWaitSample {
            val progress = withContext(Dispatchers.Main.immediate) { webView.progress }
            val fallbackUrl = withContext(Dispatchers.Main.immediate) { webView.url.orEmpty() }
            val obj = evalJson(webView, probeJs)
            return BrowserActionHelpers.IdleWaitSample(
                progress = progress,
                readyState = obj?.optString("readyState", "loading") ?: "loading",
                url = obj?.optString("url", fallbackUrl).orEmpty().ifBlank { fallbackUrl },
                textLength = obj?.optInt("textLength", 0) ?: 0,
                elementCount = obj?.optInt("elementCount", 0) ?: 0,
                resourceCount = obj?.optInt("resourceCount", 0) ?: 0
            )
        }

        val startMs = System.currentTimeMillis()
        val initial = sample()
        var previous = initial
        var stablePolls = 0
        var polls = 1
        var termination = de.baumann.browser.ai.model.WaitTerminationReason.TIMEOUT
        var productive = false

        while (true) {
            delay(200L)
            val current = sample()
            polls++
            val unchanged = current.textLength == previous.textLength &&
                current.elementCount == previous.elementCount &&
                current.resourceCount == previous.resourceCount
            stablePolls = if (unchanged) stablePolls + 1 else 0
            val elapsed = System.currentTimeMillis() - startMs
            val eval = BrowserActionHelpers.evaluateIdleWait(
                initial = initial,
                previous = previous,
                current = current,
                elapsedMs = elapsed,
                maxTimeoutMs = bounded,
                stablePolls = stablePolls
            )
            previous = current
            if (eval.shouldStop) {
                termination = eval.reason ?: de.baumann.browser.ai.model.WaitTerminationReason.TIMEOUT
                productive = eval.productive
                break
            }
        }
        val elapsedMs = System.currentTimeMillis() - startMs
        return ActionResult.Success(
            summary = "Wait finished in ${elapsedMs}ms [reason=${termination.name}, productive=$productive, polls=$polls]",
            data = mapOf(
                "ms" to elapsedMs.toString(),
                "terminationReason" to termination.name,
                "productive" to productive.toString(),
                "polls" to polls.toString()
            )
        )
    }

    private suspend fun evalJson(webView: WebView, script: String): JSONObject? {
        val raw = withContext(Dispatchers.Main.immediate) {
            domObserver.evaluateJs(webView, script)
        } ?: return null
        return runCatching { JSONObject(raw) }.getOrNull()
    }

    private suspend fun waitForPageSettle(webView: WebView, maxWaitMs: Long) {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < maxWaitMs) {
            val progress = withContext(Dispatchers.Main.immediate) { webView.progress }
            if (progress >= 100 && System.currentTimeMillis() - start >= 120L) {
                val ready = withContext(Dispatchers.Main.immediate) {
                    domObserver.evaluateJs(webView, "document.readyState === 'complete' || document.readyState === 'interactive'")
                }
                if (ready == "true") break
            }
            delay(110L)
        }
    }

    private fun buildTargetScript(elementId: Int?, selector: String?, textMatch: String?): String {
        val findById = if (elementId != null) {
            "el = (window.__skyElements && window.__skyElements['$elementId']) || document.querySelector('[data-sky-id=\"$elementId\"]');"
        } else ""
        val findBySelector = if (!selector.isNullOrBlank()) {
            "if (!el) { try { el = document.querySelector(${JSONObject.quote(selector)}); } catch (_) {} }"
        } else ""
        val findByText = if (!textMatch.isNullOrBlank()) {
            val quoted = JSONObject.quote(textMatch.trim().lowercase())
            """
  if (!el) {
    var targetText = $quoted;
    var nodes = document.querySelectorAll('a, button, input, textarea, select, [role="button"], [role="link"], [role="menuitem"], [role="tab"], [role="option"], summary');
    var bestScore = 0;
    var bestNode = null;
    for (var ti = 0; ti < nodes.length; ti++) {
      var cand = nodes[ti];
      var r = cand.getBoundingClientRect();
      if (r.width < 2 || r.height < 2) continue;
      var raw = ((cand.getAttribute('aria-label') || '') + ' ' + (cand.getAttribute('placeholder') || '') + ' ' + (cand.getAttribute('title') || '') + ' ' + (cand.innerText || cand.value || '')).replace(/\s+/g, ' ').trim().toLowerCase();
      if (!raw) continue;
      var primary = (cand.innerText || cand.getAttribute('aria-label') || cand.getAttribute('placeholder') || cand.value || '').replace(/\s+/g, ' ').trim().toLowerCase();
      var score = 0;
      if (primary === targetText) score = 100;
      else if (raw === targetText) score = 95;
      else if (primary.indexOf(targetText) === 0) score = 80;
      else if (raw.indexOf(targetText) >= 0) score = 60 - Math.min(20, Math.floor(raw.length / 10));
      if (score > bestScore) { bestScore = score; bestNode = cand; }
    }
    if (bestNode) el = bestNode;
  }
"""
        } else ""
        return """
(function() {
  var el = null;
  $findById
  $findBySelector
  $findByText
"""
    }

    private fun buildMeasureScript(elementId: Int?, selector: String?, textMatch: String?): String =
        buildTargetScript(elementId, selector, textMatch) + """
  if (!el) return JSON.stringify({ ok: false });
  var rect = el.getBoundingClientRect();
  var vw = window.innerWidth || document.documentElement.clientWidth || 1;
  var vh = window.innerHeight || document.documentElement.clientHeight || 1;
  var label = (el.getAttribute('aria-label') || el.getAttribute('placeholder') || el.innerText || el.value || el.tagName || '').replace(/\s+/g, ' ').trim().slice(0, 32);
  return JSON.stringify({
    ok: true,
    label: label,
    left: rect.left, top: rect.top, right: rect.right, bottom: rect.bottom,
    vw: vw, vh: vh
  });
})();
"""

    private fun computeNormalizedCoords(webView: WebView, obj: JSONObject): Triple<Float, Float, RectF?> {
        val vw = obj.optDouble("vw", 1.0).toFloat().coerceAtLeast(1f)
        val vh = obj.optDouble("vh", 1.0).toFloat().coerceAtLeast(1f)
        val left = obj.optDouble("left", 0.0).toFloat()
        val top = obj.optDouble("top", 0.0).toFloat()
        val right = obj.optDouble("right", left + 40.0).toFloat()
        val bottom = obj.optDouble("bottom", top + 40.0).toFloat()

        val visLeft = left.coerceIn(0f, vw)
        val visTop = top.coerceIn(0f, vh)
        val visRight = right.coerceIn(0f, vw)
        val visBottom = bottom.coerceIn(0f, vh)
        val useVisible = (visRight - visLeft) >= 2f && (visBottom - visTop) >= 2f

        val targetLeft = if (useVisible) visLeft else left
        val targetTop = if (useVisible) visTop else top
        val targetRight = if (useVisible) visRight else right
        val targetBottom = if (useVisible) visBottom else bottom

        val normX = (((targetLeft + targetRight) / 2f) / vw).coerceIn(0.005f, 0.995f)
        val normY = (((targetTop + targetBottom) / 2f) / vh).coerceIn(0.005f, 0.995f)

        val viewW = webView.width.toFloat()
        val viewH = webView.height.toFloat()
        val bounds = if (viewW > 0f && viewH > 0f) {
            RectF(
                (targetLeft / vw) * viewW,
                (targetTop / vh) * viewH,
                (targetRight / vw) * viewW,
                (targetBottom / vh) * viewH
            )
        } else null
        return Triple(normX, normY, bounds)
    }
}
