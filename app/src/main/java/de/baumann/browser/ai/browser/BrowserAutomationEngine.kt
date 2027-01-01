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
import de.baumann.browser.ai.ui.CursorController
import de.baumann.browser.ai.vision.VisionEngine
import de.baumann.browser.ai.vision.VisionOcrEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Executes typed, validated browser operations on the active WebView while driving
 * the human-like animated AI cursor across target elements and smooth scrolls.
 *
 * Accuracy upgrades:
 * - `click_element` supports elementId, CSS selector, OR fuzzy visible text fallback.
 * - `click_element` performs `elementFromPoint` hit-testing and reports covering overlays.
 * - `click_at` dispatches real Android MotionEvent taps + DOM click synthesis for OCR/canvas UIs.
 * - `fill_field` supports `label` fallback and optional `submit=true` to save a turn.
 * - `ocr_screen` scans the viewport with on-device ML Kit OCR.
 */
class BrowserAutomationEngine(
    private val tabBridge: BrowserTabBridge,
    private val domObserver: DomObserver = DomObserver(),
    private val visionEngine: VisionEngine = VisionEngine(),
    private val ocrEngine: VisionOcrEngine = VisionOcrEngine(),
    private val cursorProvider: () -> CursorController? = { null },
    private val isCursorEnabled: () -> Boolean = { true }
) : BrowserActionExecutor {

    override suspend fun execute(action: AgentAction.Browser): ActionResult {
        val cursor = if (isCursorEnabled()) cursorProvider() else null
        return when (action.operation) {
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
                cursor = cursor
            )
            BrowserOperation.PRESS_ENTER -> pressEnter(action.arguments["elementId"]?.toIntOrNull(), cursor)
            BrowserOperation.SCROLL -> scroll(action.arguments["direction"] ?: "down", cursor)
            BrowserOperation.GO_BACK -> historyAction(forward = false, cursor = cursor)
            BrowserOperation.GO_FORWARD -> historyAction(forward = true, cursor = cursor)
            BrowserOperation.RELOAD -> reload(cursor)
            BrowserOperation.NEW_TAB -> newTab(action.arguments["url"])
            BrowserOperation.SWITCH_TAB -> switchTab(action.arguments["index"]?.toIntOrNull() ?: 0)
            BrowserOperation.CLOSE_TAB -> closeTab(action.arguments["index"]?.toIntOrNull())
            BrowserOperation.LIST_TABS -> listTabs()
            BrowserOperation.CAPTURE_SCREENSHOT -> captureScreenshot()
            BrowserOperation.OCR_SCREEN -> ocrScreen(cursor)
            BrowserOperation.WAIT_FOR_IDLE -> waitForIdle(action.arguments["ms"]?.toLongOrNull() ?: 800L)
        }
    }

    private suspend fun navigate(rawUrl: String, cursor: CursorController?): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        val target = ActionArgumentValidator.normalizeHttpUrl(rawUrl)
        cursor?.moveToNormalized(0.5f, 0.25f, label = "Opening ${target.removePrefix("https://").removePrefix("http://").take(22)}")
        withContext(Dispatchers.Main.immediate) {
            webView.loadUrl(target)
        }
        waitForPageSettle(webView, maxWaitMs = 6000L)
        val afterUrl = withContext(Dispatchers.Main.immediate) { webView.url.orEmpty() }
        val afterTitle = withContext(Dispatchers.Main.immediate) { webView.title.orEmpty() }
        return ActionResult.Success(
            summary = "Navigated to $afterUrl (${afterTitle.ifBlank { "Untitled" }})",
            data = mapOf("targetUrl" to target, "url" to afterUrl, "title" to afterTitle)
        )
    }

    private suspend fun readPage(cursor: CursorController?): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        cursor?.moveToNormalized(0.5f, 0.35f, label = "Scanning page…")
        val snap = domObserver.observe(webView)
        return ActionResult.Success(
            summary = "Read page '${snap.title.ifBlank { snap.url }}' (${snap.elements.size} visible, ${snap.headings.size} headings, ${snap.overlays.size} overlays)",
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
    el.scrollIntoView({ behavior: 'smooth', block: 'center', inline: 'center' });
    var rect = el.getBoundingClientRect();
    var vw = window.innerWidth || document.documentElement.clientWidth || 1;
    var vh = window.innerHeight || document.documentElement.clientHeight || 1;
    var label = (el.getAttribute('aria-label') || el.innerText || el.value || el.tagName || 'element').replace(/\s+/g, ' ').trim().slice(0, 40);
    return JSON.stringify({
      ok: true,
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

        // Wait briefly for smooth scroll to settle, then re-measure accurate coords.
        delay(200L)
        val remeasured = evalJson(webView, buildMeasureScript(elementId, selector, textMatch)) ?: located
        val (nx, ny, bounds) = computeNormalizedCoords(webView, remeasured)
        val lbl = remeasured.optString("label", located.optString("label", "element"))
        cursor?.clickAtNormalized(nx, ny, label = "Clicking $lbl", bounds = bounds)

        val clickScript = buildTargetScript(elementId, selector, textMatch) + """
  if (!el) return JSON.stringify({ ok: false, reason: 'Element disappeared before click' });
  try {
    var rect = el.getBoundingClientRect();
    var cx = Math.max(1, Math.min((window.innerWidth || 1) - 1, (rect.left + rect.right) / 2));
    var cy = Math.max(1, Math.min((window.innerHeight || 1) - 1, (rect.top + rect.bottom) / 2));
    var hit = document.elementFromPoint(cx, cy);
    var coveredBy = '';
    if (hit && hit !== el && !el.contains(hit) && !hit.contains(el)) {
      coveredBy = (hit.getAttribute('aria-label') || hit.innerText || hit.tagName || 'overlay').replace(/\s+/g, ' ').trim().slice(0, 50);
    }
    var tag = el.tagName ? el.tagName.toLowerCase() : '';
    var label = (el.getAttribute('aria-label') || el.innerText || el.value || tag).replace(/\s+/g, ' ').trim().slice(0, 60);
    if (el.focus) el.focus();
    var evOpts = { bubbles: true, cancelable: true, clientX: cx, clientY: cy, view: window };
    el.dispatchEvent(new PointerEvent('pointerdown', evOpts));
    el.dispatchEvent(new MouseEvent('mousedown', evOpts));
    el.dispatchEvent(new PointerEvent('pointerup', evOpts));
    el.dispatchEvent(new MouseEvent('mouseup', evOpts));
    el.click();
    return JSON.stringify({ ok: true, label: label, tag: tag, coveredBy: coveredBy });
  } catch (e) {
    return JSON.stringify({ ok: false, reason: String(e) });
  }
})();
"""
        val res = evalJson(webView, clickScript)
        return if (res?.optBoolean("ok") == true) {
            delay(500L)
            waitForPageSettle(webView, maxWaitMs = 2600L)
            val label = res.optString("label", "element")
            val coveredBy = res.optString("coveredBy", "")
            val summary = if (coveredBy.isNotEmpty()) {
                "Clicked '$label' (note: visually covered by '$coveredBy' — consider dismissing overlay if nothing changed)"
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
        val displayLabel = label.ifBlank { "($cx, $cy)" }
        cursor?.clickAtNormalized(cx, cy, label = "Tap $displayLabel")

        // 1. Dispatch real Android MotionEvent touch tap onto WebView (works for canvas, iframes, native inputs).
        withContext(Dispatchers.Main.immediate) {
            val px = cx * webView.width.toFloat()
            val py = cy * webView.height.toFloat()
            val downTime = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, px, py, 0).apply {
                source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            }
            val up = MotionEvent.obtain(downTime, downTime + 45L, MotionEvent.ACTION_UP, px, py, 0).apply {
                source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            }
            webView.dispatchTouchEvent(down)
            webView.dispatchTouchEvent(up)
            down.recycle()
            up.recycle()
        }

        // 2. Query DOM at that coordinate so we can report what was tapped.
        val probeScript = """
(function() {
  var vw = window.innerWidth || 1;
  var vh = window.innerHeight || 1;
  var el = document.elementFromPoint(${cx} * vw, ${cy} * vh);
  if (!el) return JSON.stringify({ hit: '' });
  var lbl = (el.getAttribute('aria-label') || el.innerText || el.value || el.tagName || '').replace(/\s+/g, ' ').trim().slice(0, 50);
  return JSON.stringify({ hit: lbl, tag: (el.tagName || '').toLowerCase() });
})();
"""
        val probed = evalJson(webView, probeScript)
        delay(500L)
        waitForPageSettle(webView, maxWaitMs = 2400L)
        val hitLabel = probed?.optString("hit").orEmpty().ifBlank { displayLabel }
        return ActionResult.Success(
            summary = "Tapped '$hitLabel' at (${"%.2f".format(cx)}, ${"%.2f".format(cy)})",
            data = mapOf("x" to cx.toString(), "y" to cy.toString(), "hit" to hitLabel)
        )
    }

    private suspend fun fillField(
        elementId: Int?,
        selector: String?,
        labelMatch: String?,
        text: String,
        submit: Boolean,
        cursor: CursorController?
    ): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")

        val located = evalJson(webView, buildMeasureScript(elementId, selector, labelMatch))
        if (located?.optBoolean("ok") == true && cursor != null) {
            val (nx, ny, bounds) = computeNormalizedCoords(webView, located)
            cursor.clickAtNormalized(nx, ny, label = "Typing into ${located.optString("label", "field").take(18)}", bounds = bounds)
        }

        val quotedText = JSONObject.quote(text)
        val script = buildTargetScript(elementId, selector, labelMatch) + """
  if (!el) return JSON.stringify({ ok: false, reason: 'Input field not found' });
  try {
    el.scrollIntoView({ behavior: 'smooth', block: 'center' });
    var tag = (el.tagName || '').toLowerCase();
    var type = (el.getAttribute('type') || '').toLowerCase();
    var isSensitive = type === 'password' || ((el.getAttribute('autocomplete') || '').toLowerCase().indexOf('cc-') === 0);
    var nextVal = $quotedText;
    if (el.focus) el.focus();
    if (el.isContentEditable) {
      el.textContent = nextVal;
    } else {
      var proto = tag === 'textarea' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
      var setter = Object.getOwnPropertyDescriptor(proto, 'value');
      if (setter && setter.set) setter.set.call(el, nextVal);
      else el.value = nextVal;
    }
    el.dispatchEvent(new Event('input', { bubbles: true }));
    el.dispatchEvent(new Event('change', { bubbles: true }));
    var matched = el.isContentEditable ? (el.textContent === nextVal) : (el.value === nextVal);
    var label = (el.getAttribute('aria-label') || el.getAttribute('placeholder') || el.getAttribute('name') || tag).slice(0, 50);
    var submitted = false;
    if (${if (submit) "true" else "false"}) {
      var evOpts = { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true };
      el.dispatchEvent(new KeyboardEvent('keydown', evOpts));
      el.dispatchEvent(new KeyboardEvent('keypress', evOpts));
      el.dispatchEvent(new KeyboardEvent('keyup', evOpts));
      if (el.form) {
        if (typeof el.form.requestSubmit === 'function') el.form.requestSubmit();
        else el.form.submit();
      }
      submitted = true;
    }
    return JSON.stringify({ ok: true, matched: matched, sensitive: isSensitive, label: label, submitted: submitted });
  } catch (e) {
    return JSON.stringify({ ok: false, reason: String(e) });
  }
})();
"""
        val res = evalJson(webView, script)
        return if (res?.optBoolean("ok") == true) {
            if (submit) {
                delay(600L)
                waitForPageSettle(webView, maxWaitMs = 3500L)
            }
            val isSensitive = res.optBoolean("sensitive", false)
            val label = res.optString("label", "field")
            val shown = if (isSensitive) "••••••" else text.take(40)
            val submittedSuffix = if (res.optBoolean("submitted", false)) " & submitted" else ""
            ActionResult.Success(
                summary = "Filled '$label' with '$shown'$submittedSuffix",
                data = mapOf(
                    "label" to label,
                    "valueMatched" to res.optBoolean("matched", false).toString(),
                    "sensitive" to isSensitive.toString(),
                    "submitted" to res.optBoolean("submitted", false).toString()
                )
            )
        } else {
            ActionResult.Failed(res?.optString("reason") ?: "Could not fill field")
        }
    }

    private suspend fun ocrScreen(cursor: CursorController?): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        cursor?.setStatusLabel("Running OCR…")
        val regions = ocrEngine.scanViewport(webView)
        val preview = regions.take(15).joinToString("; ") {
            "@(${"%.2f".format(it.normX)},${"%.2f".format(it.normY)}) \"${it.text.take(30)}\""
        }
        return ActionResult.Success(
            summary = if (regions.isEmpty()) "OCR found no readable text on screen" else "OCR found ${regions.size} text regions: $preview",
            data = mapOf("regionCount" to regions.size.toString())
        )
    }

    private suspend fun pressEnter(elementId: Int?, cursor: CursorController?): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        cursor?.setStatusLabel("Pressing Enter…")
        val targetJs = if (elementId != null) {
            "var el = document.querySelector('[data-sky-id=\"$elementId\"]') || document.activeElement;"
        } else {
            "var el = document.activeElement;"
        }
        val script = """
(function() {
  $targetJs
  if (!el) return JSON.stringify({ ok: false, reason: 'No active element' });
  try {
    var evOpts = { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true };
    el.dispatchEvent(new KeyboardEvent('keydown', evOpts));
    el.dispatchEvent(new KeyboardEvent('keypress', evOpts));
    el.dispatchEvent(new KeyboardEvent('keyup', evOpts));
    if (el.form) {
      if (typeof el.form.requestSubmit === 'function') el.form.requestSubmit();
      else el.form.submit();
      return JSON.stringify({ ok: true, submittedForm: true });
    }
    return JSON.stringify({ ok: true, submittedForm: false });
  } catch (e) {
    return JSON.stringify({ ok: false, reason: String(e) });
  }
})();
"""
        val res = evalJson(webView, script)
        return if (res?.optBoolean("ok") == true) {
            delay(600L)
            waitForPageSettle(webView, maxWaitMs = 3500L)
            val submitted = res.optBoolean("submittedForm", false)
            ActionResult.Success(
                summary = if (submitted) "Submitted form via Enter" else "Dispatched Enter key",
                data = mapOf("submittedForm" to submitted.toString())
            )
        } else {
            ActionResult.Failed(res?.optString("reason") ?: "Could not press Enter")
        }
    }

    private suspend fun scroll(direction: String, cursor: CursorController?): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        val dir = direction.lowercase()
        val beforeScript = "Math.round(window.scrollY || window.pageYOffset || 0);"
        val before = withContext(Dispatchers.Main.immediate) {
            domObserver.evaluateJs(webView, beforeScript)?.toIntOrNull() ?: 0
        }

        val scrollJs = """
(function() {
  var vh = window.innerHeight || 600;
  var dir = ${JSONObject.quote(dir)};
  if (dir === 'top') window.scrollTo({ top: 0, behavior: 'smooth' });
  else if (dir === 'bottom') window.scrollTo({ top: Math.max(document.body.scrollHeight, document.documentElement.scrollHeight), behavior: 'smooth' });
  else if (dir === 'up') window.scrollBy({ top: -Math.round(vh * 0.78), behavior: 'smooth' });
  else window.scrollBy({ top: Math.round(vh * 0.78), behavior: 'smooth' });
  return JSON.stringify({ ok: true });
})();
"""
        withContext(Dispatchers.Main.immediate) {
            domObserver.evaluateJs(webView, scrollJs)
        }
        cursor?.playScroll(dir)
        delay(320L)

        val after = withContext(Dispatchers.Main.immediate) {
            domObserver.evaluateJs(webView, beforeScript)?.toIntOrNull() ?: before
        }
        return ActionResult.Success(
            summary = "Scrolled $dir (y: $before -> $after)",
            data = mapOf("direction" to dir, "beforeY" to before.toString(), "afterY" to after.toString())
        )
    }

    private suspend fun historyAction(forward: Boolean, cursor: CursorController?): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        cursor?.moveToNormalized(if (forward) 0.75f else 0.25f, 0.85f, label = if (forward) "Going forward" else "Going back")
        val acted = withContext(Dispatchers.Main.immediate) {
            if (forward && webView.canGoForward()) {
                webView.goForward(); true
            } else if (!forward && webView.canGoBack()) {
                webView.goBack(); true
            } else false
        }
        return if (acted) {
            waitForPageSettle(webView, 3000L)
            val url = withContext(Dispatchers.Main.immediate) { webView.url.orEmpty() }
            ActionResult.Success(
                summary = if (forward) "Went forward to $url" else "Went back to $url",
                data = mapOf("url" to url)
            )
        } else {
            ActionResult.Failed(if (forward) "Cannot go forward" else "Cannot go back")
        }
    }

    private suspend fun reload(cursor: CursorController?): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        cursor?.moveToNormalized(0.5f, 0.15f, label = "Reloading page…")
        withContext(Dispatchers.Main.immediate) { webView.reload() }
        waitForPageSettle(webView, 4000L)
        val url = withContext(Dispatchers.Main.immediate) { webView.url.orEmpty() }
        return ActionResult.Success("Reloaded $url", mapOf("url" to url))
    }

    private suspend fun newTab(url: String?): ActionResult {
        val normalized = url?.takeIf { it.isNotBlank() }?.let { ActionArgumentValidator.normalizeHttpUrl(it) }
        val ok = withContext(Dispatchers.Main.immediate) {
            tabBridge.openNewTab(normalized, foreground = true)
        }
        return if (ok) {
            delay(450L)
            ActionResult.Success(
                summary = if (normalized != null) "Opened new tab at $normalized" else "Opened new blank tab",
                data = mapOf("tabCount" to tabBridge.listTabs().size.toString())
            )
        } else {
            ActionResult.Failed("Failed to open new tab")
        }
    }

    private suspend fun switchTab(index: Int): ActionResult {
        val ok = withContext(Dispatchers.Main.immediate) { tabBridge.switchToTab(index) }
        return if (ok) {
            val active = tabBridge.listTabs().firstOrNull { it.isActive }
            ActionResult.Success(
                summary = "Switched to tab #$index (${active?.title ?: ""})",
                data = mapOf("activeIndex" to index.toString(), "url" to (active?.url ?: ""))
            )
        } else {
            ActionResult.Failed("Tab index $index out of range")
        }
    }

    private suspend fun closeTab(index: Int?): ActionResult {
        val ok = withContext(Dispatchers.Main.immediate) { tabBridge.closeTab(index) }
        return if (ok) {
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
        val bounded = ms.coerceIn(0L, 10_000L)
        delay(bounded)
        return ActionResult.Success("Waited ${bounded}ms", mapOf("ms" to bounded.toString()))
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
            if (progress >= 100 && System.currentTimeMillis() - start >= 400L) {
                break
            }
            delay(180L)
        }
    }

    private fun buildTargetScript(elementId: Int?, selector: String?, textMatch: String?): String {
        val findById = if (elementId != null) {
            "el = document.querySelector('[data-sky-id=\"$elementId\"]');"
        } else ""
        val findBySelector = if (!selector.isNullOrBlank()) {
            "if (!el) { try { el = document.querySelector(${JSONObject.quote(selector)}); } catch (_) {} }"
        } else ""
        val findByText = if (!textMatch.isNullOrBlank()) {
            val quoted = JSONObject.quote(textMatch.trim().lowercase())
            """
  if (!el) {
    var targetText = $quoted;
    var nodes = document.querySelectorAll('a, button, input, textarea, [role="button"], [role="link"], [role="menuitem"], [role="tab"], summary');
    var bestPartial = null;
    for (var ti = 0; ti < nodes.length; ti++) {
      var cand = nodes[ti];
      var r = cand.getBoundingClientRect();
      if (r.width < 2 || r.height < 2) continue;
      var txt = ((cand.innerText || cand.getAttribute('aria-label') || cand.getAttribute('placeholder') || cand.getAttribute('title') || cand.value || '') + '').replace(/\s+/g, ' ').trim().toLowerCase();
      if (!txt) continue;
      if (txt === targetText) { el = cand; break; }
      if (!bestPartial && txt.indexOf(targetText) >= 0) bestPartial = cand;
    }
    if (!el && bestPartial) el = bestPartial;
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

        // Aim at the visible intersection so partially scrolled elements keep the visual reticle centered on screen.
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
