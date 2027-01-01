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
    private val onStateInvalidated: (de.baumann.browser.ai.model.InvalidationReason) -> Unit = {}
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
            BrowserOperation.EXTRACT_CONTENT -> extractContent(
                query = action.arguments["query"] ?: action.arguments["section"] ?: action.arguments["heading"],
                offset = action.arguments["offset"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
                maxChars = action.arguments["maxChars"]?.toIntOrNull()?.coerceIn(200, 8000) ?: 3600,
                cursor = cursor
            )
            BrowserOperation.GO_BACK -> historyAction(forward = false, cursor = cursor)
            BrowserOperation.GO_FORWARD -> historyAction(forward = true, cursor = cursor)
            BrowserOperation.RELOAD -> reload(cursor)
            BrowserOperation.NEW_TAB -> newTab(action.arguments["url"])
            BrowserOperation.SWITCH_TAB -> switchTab(action.arguments["index"]?.toIntOrNull() ?: 0)
            BrowserOperation.CLOSE_TAB -> closeTab(action.arguments["index"]?.toIntOrNull())
            BrowserOperation.LIST_TABS -> listTabs()
            BrowserOperation.CAPTURE_SCREENSHOT -> captureScreenshot()
            BrowserOperation.OCR_SCREEN -> ocrScreen(cursor)
            BrowserOperation.WAIT_FOR_IDLE -> waitForIdle(action.arguments["ms"]?.toLongOrNull() ?: 600L)
        }
        // Explicitly invalidate cached browser state after any layout/navigation/input action.
        when (action.operation) {
            BrowserOperation.NAVIGATE, BrowserOperation.GO_BACK, BrowserOperation.GO_FORWARD, BrowserOperation.RELOAD ->
                onStateInvalidated(de.baumann.browser.ai.model.InvalidationReason.NAVIGATION)
            BrowserOperation.SCROLL ->
                onStateInvalidated(de.baumann.browser.ai.model.InvalidationReason.SCROLL)
            BrowserOperation.CLICK_ELEMENT, BrowserOperation.CLICK_AT ->
                onStateInvalidated(de.baumann.browser.ai.model.InvalidationReason.CLICK)
            BrowserOperation.FILL_FIELD, BrowserOperation.SELECT_OPTION ->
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
        val isErr = de.baumann.browser.ai.verification.ResultVerifier.isErrorPage(afterTitle, afterUrl)
        return if (isErr) {
            ActionResult.Failed("Navigation landed on error page: '${afterTitle.ifBlank { afterUrl }}' ($afterUrl)")
        } else {
            ActionResult.Success(
                summary = "Navigated to $afterUrl (${afterTitle.ifBlank { "Untitled" }})",
                data = mapOf("targetUrl" to target, "url" to afterUrl, "title" to afterTitle, "errorPage" to "false")
            )
        }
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
        cursor?.tapAtNormalized(cx, cy, label = "Tap ${displayLabel.take(18)}")

        withContext(Dispatchers.Main.immediate) {
            val px = cx * webView.width.toFloat()
            val py = cy * webView.height.toFloat()
            val downTime = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, px, py, 0).apply {
                source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            }
            val up = MotionEvent.obtain(downTime, downTime + 38L, MotionEvent.ACTION_UP, px, py, 0).apply {
                source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            }
            webView.dispatchTouchEvent(down)
            webView.dispatchTouchEvent(up)
            down.recycle()
            up.recycle()
        }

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
        delay(160L)
        waitForPageSettle(webView, maxWaitMs = 2000L)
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
        clearFirst: Boolean,
        cursor: CursorController?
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

        val isSensitive = focused.optBoolean("sensitive", false)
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

        // 3. Human-like character-by-character typing (with safe chunking for long blobs or INSTANT mode).
        val useInstant = speed == TypingSpeed.INSTANT || text.isEmpty()
        if (useInstant) {
            val q = JSONObject.quote(text)
            evalJson(webView, buildInsertChunkScript(q))
        } else {
            val maxCharByChar = 110
            val chunkSize = if (text.length > maxCharByChar) (text.length / 45).coerceAtLeast(3) else 1
            var idx = 0
            while (idx < text.length) {
                val end = (idx + chunkSize).coerceAtMost(text.length)
                val piece = text.substring(idx, end)
                val quotedPiece = JSONObject.quote(piece)
                evalJson(webView, buildInsertChunkScript(quotedPiece))
                if (end < text.length) {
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
                idx = end
            }
        }

        cursor?.setTypingIndicator(false)

        // 4. Fire change event, check DOM match & dynamic form validation, optionally submit.
        val expectedQuoted = JSONObject.quote(text)
        val finishScript = """
(function() {
  var el = window.__skyTypingTarget;
  if (!el) return JSON.stringify({ ok: false, reason: 'Field lost during typing' });
  var expected = $expectedQuoted;
  el.dispatchEvent(new Event('change', { bubbles: true }));
  var currentVal = el.isContentEditable ? (el.textContent || '') : (el.value || '');
  var matched = ${if (clearFirst) "currentVal === expected" else "currentVal.indexOf(expected) >= 0"};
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
  if (${if (submit) "true" else "false"}) {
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
  }
  window.__skyTypingTarget = null;
  return JSON.stringify({ ok: true, matched: matched, validationError: validationError, submitted: submitted });
})();
"""
        val res = evalJson(webView, finishScript)
        return if (res?.optBoolean("ok") == true) {
            if (submit) {
                delay(260L)
                waitForPageSettle(webView, maxWaitMs = 3000L)
            }
            val matched = res.optBoolean("matched", false)
            val validationErr = res.optString("validationError", "")
            val submitted = res.optBoolean("submitted", false)
            val shown = if (isSensitive) "••••••" else text.take(40)
            val suffix = buildString {
                if (submitted) append(" & submitted")
                if (validationErr.isNotBlank()) append(" [validation: $validationErr]")
            }
            ActionResult.Success(
                summary = "Typed '$shown' into '$fieldLabel'$suffix",
                data = mapOf(
                    "label" to fieldLabel,
                    "valueMatched" to matched.toString(),
                    "sensitive" to isSensitive.toString(),
                    "submitted" to submitted.toString(),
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
        cursor: CursorController?
    ): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        val dir = direction.lowercase()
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

  // 1. Check headings hierarchy first (h1..h6)
  var headings = document.querySelectorAll('h1, h2, h3, h4, h5, h6');
  var bestHScore = 0;
  for (var hi = 0; hi < headings.length; hi++) {
    var h = headings[hi];
    var ht = (h.innerText || h.textContent || '').replace(/\s+/g, ' ').trim();
    var hl = ht.toLowerCase();
    if (!hl || hl.indexOf(q) < 0) continue;
    var hScore = hl === q ? 100 : (hl.indexOf(q) === 0 ? 85 : 65);
    if (h.closest && h.closest('article, main')) hScore += 15;
    if (hScore > bestHScore) { bestHScore = hScore; targetEl = h; foundText = ht.slice(0, 70); matchedTag = h.tagName.toLowerCase(); }
  }

  // 2. Fallback to text nodes (preferring main/article over nav/footer/overlays)
  if (!targetEl && !preferHeading) {
    var walker = document.createTreeWalker(document.body || document.documentElement, NodeFilter.SHOW_TEXT, null);
    var node;
    var bestScore = 0;
    while ((node = walker.nextNode())) {
      var el = node.parentElement;
      if (!el || isExcluded(el)) continue;
      var txt = (node.nodeValue || '').replace(/\s+/g, ' ').trim();
      var low = txt.toLowerCase();
      if (!low || low.indexOf(q) < 0) continue;
      var score = low === q ? 90 : (low.length < 120 ? 70 : 50);
      if (el.closest && el.closest('article, main')) score += 20;
      if (el.closest && el.closest('nav, footer, [role="dialog"], [class*="cookie" i]')) score -= 25;
      if (score > bestScore) { bestScore = score; targetEl = el; foundText = txt.slice(0, 70); matchedTag = (el.tagName || '').toLowerCase(); }
    }
  }

  if (!targetEl) return JSON.stringify({ ok: false });
  var beforeY = Math.round(window.scrollY || 0);
  targetEl.scrollIntoView({ behavior: 'auto', block: 'center', inline: 'center' });
  window.__skyScrollTarget = targetEl;
  return JSON.stringify({ ok: true, found: foundText, tag: matchedTag, beforeY: beforeY });
})();
"""
            val found = evalJson(webView, findAndScroll)
            if (found?.optBoolean("ok") == true) {
                cursor?.playScroll(dir)
                delay(180L)
                // Re-measure target after potential dynamic layout shift and verify visibility/occlusion
                val verifyJs = """
(function() {
  var el = window.__skyScrollTarget;
  if (!el) return JSON.stringify({ visible: false, afterY: Math.round(window.scrollY || 0) });
  var r = el.getBoundingClientRect();
  var vw = window.innerWidth || 1;
  var vh = window.innerHeight || 1;
  var inVp = r.bottom >= 0 && r.top <= vh && r.right >= 0 && r.left <= vw;
  var cx = Math.max(1, Math.min(vw - 1, (Math.max(0, r.left) + Math.min(vw, r.right)) / 2));
  var cy = Math.max(1, Math.min(vh - 1, (Math.max(0, r.top) + Math.min(vh, r.bottom)) / 2));
  var hit = document.elementFromPoint ? document.elementFromPoint(cx, cy) : null;
  var occluded = false;
  var occludedBy = '';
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
  var docH = Math.max(document.body ? document.body.scrollHeight : 0, document.documentElement ? document.documentElement.scrollHeight : 0);
  window.__skyScrollTarget = null;
  return JSON.stringify({
    visible: inVp && !occluded,
    inVp: inVp,
    occluded: occluded,
    occludedBy: occludedBy,
    afterY: Math.round(window.scrollY || 0),
    maxY: Math.max(0, Math.round(docH - vh))
  });
})();
"""
                val vRes = evalJson(webView, verifyJs)
                val targetVisible = vRes?.optBoolean("visible", true) ?: true
                val occluded = vRes?.optBoolean("occluded", false) ?: false
                val occludedBy = vRes?.optString("occludedBy", "").orEmpty()
                val beforeY = found.optInt("beforeY", 0)
                val afterY = vRes?.optInt("afterY", beforeY) ?: beforeY
                val maxY = vRes?.optInt("maxY", afterY) ?: afterY
                val foundTxt = found.optString("found", sectionQuery)
                val occLabel = if (occludedBy.isNotBlank()) "occluded by $occludedBy" else "occluded by overlay"
                return ActionResult.Success(
                    summary = "Scrolled to '${foundTxt}' (${if (targetVisible) "visible" else if (occluded) occLabel else "outside viewport"})",
                    data = mapOf(
                        "direction" to dir,
                        "scrolledToTarget" to "true",
                        "targetVisible" to targetVisible.toString(),
                        "occluded" to occluded.toString(),
                        "occludedBy" to occludedBy,
                        "beforeY" to beforeY.toString(),
                        "afterY" to afterY.toString(),
                        "beforePos" to beforeY.toString(),
                        "afterPos" to afterY.toString(),
                        "maxPos" to maxY.toString(),
                        "matchedTag" to found.optString("tag")
                    )
                )
            }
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
        val where = if (label == "window") "" else " [$label]"
        val lazySuffix = if (contentExpanded) " [lazy-loaded: docH $beforeDocH->$afterDocH]" else ""
        return ActionResult.Success(
            summary = "Scrolled $dir$where (${axis}: $before -> $after / $afterMax)$lazySuffix",
            data = mapOf(
                "direction" to dir,
                "axis" to axis,
                "container" to label,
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

    private suspend fun extractContent(
        query: String?,
        offset: Int = 0,
        maxChars: Int = 3600,
        cursor: CursorController?
    ): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        cursor?.setStatusLabel("Extracting content…")
        val cleanQuery = query?.trim().orEmpty()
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
    return !!el.closest('[role="dialog"], [aria-modal="true"], dialog[open], [class*="cookie" i], [id*="cookie" i], [class*="consent" i], [class*="newsletter" i], [class*="paywall" i], [class*="popup" i], script, style, noscript, nav, footer');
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
  if (!root) return JSON.stringify({ ok: false, reason: 'NO_DOCUMENT_ROOT', scope: q ? 'section' : 'page', foundTarget: false, charCount: 0, totalChars: 0, startOffset: 0, endOffset: 0, truncated: false, targetHeading: '', selector: '', excerpt: '' });

  var chunks = [];
  var seen = Object.create(null);

  if (q) {
    // Search headings across article/main first, then full document if wrapped outside main.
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
      var ht = (h.innerText || h.textContent || '').replace(/\s+/g, ' ').trim();
      var hl = ht.toLowerCase();
      if (!hl || hl.indexOf(q) < 0) continue;
      var score = hl === q ? 100 : (hl.indexOf(q) === 0 ? 85 : 65);
      if (h.closest && h.closest('article, main')) score += 15;
      if (score > bestScore) { bestScore = score; target = h; }
    }

    if (!target) {
      return JSON.stringify({
        ok: false,
        reason: 'HEADING_NOT_FOUND',
        scope: 'section',
        foundTarget: false,
        targetHeading: q,
        selector: '',
        charCount: 0,
        totalChars: 0,
        startOffset: 0,
        endOffset: 0,
        truncated: false,
        excerpt: ''
      });
    }

    var targetLevel = headingLevel(target) || 2;
    var targetTitle = (target.innerText || target.textContent || '').replace(/\s+/g, ' ').trim();
    var targetSel = selectorFor(target);
    dedupPush(chunks, seen, targetTitle);

    // Traverse siblings, climbing up out of wrapper divs/headers if heading is nested.
    var cursorNode = target;
    var climbed = 0;
    var collectedFromSibs = 0;
    while (cursorNode && climbed < 3) {
      var sib = cursorNode.nextElementSibling;
      var sibSteps = 0;
      var hitBoundary = false;
      while (sib && sibSteps < 24) {
        var lvl = headingLevel(sib);
        if (lvl > 0 && lvl <= targetLevel) { hitBoundary = true; break; }
        var innerH = sib.querySelector && sib.querySelector('h1, h2, h3, h4, h5, h6');
        if (innerH && !isOverlayNoise(innerH)) {
          var ilvl = headingLevel(innerH);
          if (ilvl > 0 && ilvl <= targetLevel && collectedFromSibs > 0) { hitBoundary = true; break; }
        }
        if (!isOverlayNoise(sib)) {
          var st = sib.innerText || sib.textContent || '';
          var beforeLen = chunks.length;
          dedupPush(chunks, seen, st);
          if (chunks.length > beforeLen) collectedFromSibs++;
        }
        sib = sib.nextElementSibling;
        sibSteps++;
      }
      if (hitBoundary || collectedFromSibs >= 2) break;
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
  }

  // Page-level extraction with deduplication and pagination offset.
  var blocks = root.querySelectorAll('h1, h2, h3, h4, p, li, tr');
  for (var bi = 0; bi < blocks.length; bi++) {
    var b = blocks[bi];
    if (isOverlayNoise(b)) continue;
    var bt = (b.innerText || b.textContent || '').replace(/\s+/g, ' ').trim();
    if (bt.length >= 12) dedupPush(chunks, seen, bt);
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
    targetHeading: '',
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
        val reason = res?.optString("reason", "").orEmpty()
        val scope = res?.optString("scope", if (cleanQuery.isNotBlank()) "section" else "page").orEmpty()
        val foundTarget = res?.optBoolean("foundTarget", false) == true
        val targetHeading = res?.optString("targetHeading", cleanQuery).orEmpty()
        val selector = res?.optString("selector", "").orEmpty()
        val excerpt = res?.optString("excerpt", "").orEmpty()
        val charCount = res?.optInt("charCount", excerpt.length) ?: 0
        val totalChars = res?.optInt("totalChars", charCount) ?: charCount
        val startOffset = res?.optInt("startOffset", safeOffset) ?: safeOffset
        val endOffset = res?.optInt("endOffset", startOffset + charCount) ?: (startOffset + charCount)
        val truncated = res?.optBoolean("truncated", endOffset < totalChars) == true

        if (!ok || (cleanQuery.isNotBlank() && !foundTarget)) {
            val failReason = if (reason == "HEADING_NOT_FOUND") {
                "HEADING_NOT_FOUND: Requested section '$cleanQuery' was not found in DOM (no fallback excerpt returned)"
            } else {
                reason.ifBlank { "No extractable article content found in DOM" }
            }
            return ActionResult.Failed(failReason)
        }

        val truncTag = if (truncated) " [truncated, total=$totalChars]" else ""
        val scopeTag = if (scope == "section" && targetHeading.isNotBlank()) " section='$targetHeading'" else " scope=page"
        return ActionResult.Success(
            summary = "Extracted $charCount chars$scopeTag ($startOffset..$endOffset)$truncTag: ${excerpt.take(180)}",
            data = mapOf(
                "scope" to scope,
                "foundTarget" to foundTarget.toString(),
                "targetHeading" to targetHeading,
                "selector" to selector,
                "charCount" to charCount.toString(),
                "totalChars" to totalChars.toString(),
                "startOffset" to startOffset.toString(),
                "endOffset" to endOffset.toString(),
                "truncated" to truncated.toString(),
                "excerpt" to excerpt
            )
        )
    }

    private suspend fun ocrScreen(cursor: CursorController?): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        cursor?.setStatusLabel("Scanning text…")
        val regions = ocrEngine.scanViewport(webView)
        val preview = regions.take(15).joinToString("; ") {
            "@(${"%.2f".format(it.normX)},${"%.2f".format(it.normY)}) \"${it.text.take(30)}\""
        }
        return ActionResult.Success(
            summary = if (regions.isEmpty()) "OCR found no readable text on screen" else "OCR found ${regions.size} text regions: $preview",
            data = mapOf("regionCount" to regions.size.toString())
        )
    }

    private suspend fun historyAction(forward: Boolean, cursor: CursorController?): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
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
                val isErr = de.baumann.browser.ai.verification.ResultVerifier.isErrorPage(afterTitle, afterUrl)
                if (isErr) {
                    val tabsNow = withContext(Dispatchers.Main.immediate) { tabBridge.listTabs() }
                    val failedIdx = tabsNow.firstOrNull { it.isActive }?.index
                    if (prevCount >= 1 && failedIdx != null && tabsNow.size > 1) {
                        withContext(Dispatchers.Main.immediate) { tabBridge.closeTab(failedIdx) }
                    }
                    return ActionResult.Failed("New tab landed on error page '${afterTitle.ifBlank { afterUrl }}' ($afterUrl); closed failed tab to preserve previous tab.")
                }
                return ActionResult.Success(
                    summary = "Opened new tab at $afterUrl (${afterTitle.ifBlank { "Untitled" }})",
                    data = mapOf(
                        "tabCount" to tabBridge.listTabs().size.toString(),
                        "url" to afterUrl,
                        "title" to afterTitle,
                        "targetUrl" to normalized,
                        "errorPage" to "false"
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
