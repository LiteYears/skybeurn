package de.baumann.browser.ai.browser

import android.webkit.WebView
import de.baumann.browser.ai.ActionArgumentValidator
import de.baumann.browser.ai.ActionResult
import de.baumann.browser.ai.AgentAction
import de.baumann.browser.ai.BrowserActionExecutor
import de.baumann.browser.ai.BrowserOperation
import de.baumann.browser.ai.vision.VisionEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Executes typed, validated browser operations on the active WebView.
 * All dynamic arguments are JSON-quoted before insertion into static JS templates.
 */
class BrowserAutomationEngine(
    private val tabBridge: BrowserTabBridge,
    private val domObserver: DomObserver = DomObserver(),
    private val visionEngine: VisionEngine = VisionEngine()
) : BrowserActionExecutor {

    override suspend fun execute(action: AgentAction.Browser): ActionResult {
        return when (action.operation) {
            BrowserOperation.NAVIGATE -> navigate(action.arguments["url"].orEmpty())
            BrowserOperation.READ_PAGE -> readPage()
            BrowserOperation.CLICK_ELEMENT -> clickElement(
                elementId = action.arguments["elementId"]?.toIntOrNull(),
                selector = action.arguments["selector"]
            )
            BrowserOperation.FILL_FIELD -> fillField(
                elementId = action.arguments["elementId"]?.toIntOrNull(),
                selector = action.arguments["selector"],
                text = action.arguments["text"].orEmpty()
            )
            BrowserOperation.PRESS_ENTER -> pressEnter(action.arguments["elementId"]?.toIntOrNull())
            BrowserOperation.SCROLL -> scroll(action.arguments["direction"] ?: "down")
            BrowserOperation.GO_BACK -> historyAction(forward = false)
            BrowserOperation.GO_FORWARD -> historyAction(forward = true)
            BrowserOperation.RELOAD -> reload()
            BrowserOperation.NEW_TAB -> newTab(action.arguments["url"])
            BrowserOperation.SWITCH_TAB -> switchTab(action.arguments["index"]?.toIntOrNull() ?: 0)
            BrowserOperation.CLOSE_TAB -> closeTab(action.arguments["index"]?.toIntOrNull())
            BrowserOperation.LIST_TABS -> listTabs()
            BrowserOperation.CAPTURE_SCREENSHOT -> captureScreenshot()
            BrowserOperation.WAIT_FOR_IDLE -> waitForIdle(action.arguments["ms"]?.toLongOrNull() ?: 800L)
        }
    }

    private suspend fun navigate(rawUrl: String): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        val target = ActionArgumentValidator.normalizeHttpUrl(rawUrl)
        withContext(Dispatchers.Main.immediate) {
            webView.loadUrl(target)
        }
        waitForPageSettle(webView, maxWaitMs = 5500L)
        val afterUrl = withContext(Dispatchers.Main.immediate) { webView.url.orEmpty() }
        val afterTitle = withContext(Dispatchers.Main.immediate) { webView.title.orEmpty() }
        return ActionResult.Success(
            summary = "Navigated to $afterUrl (${afterTitle.ifBlank { "Untitled" }})",
            data = mapOf("targetUrl" to target, "url" to afterUrl, "title" to afterTitle)
        )
    }

    private suspend fun readPage(): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        val snap = domObserver.observe(webView)
        return ActionResult.Success(
            summary = "Read page '${snap.title.ifBlank { snap.url }}' (${snap.elements.size} interactive elements)",
            data = mapOf(
                "url" to snap.url,
                "title" to snap.title,
                "elementCount" to snap.elements.size.toString(),
                "excerpt" to snap.visibleText.take(600)
            )
        )
    }

    private suspend fun clickElement(elementId: Int?, selector: String?): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        val script = buildTargetScript(elementId, selector) + """
  if (!el) return JSON.stringify({ ok: false, reason: 'Element not found' });
  try {
    el.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'center' });
    var tag = el.tagName ? el.tagName.toLowerCase() : '';
    var label = (el.getAttribute('aria-label') || el.innerText || el.value || tag).replace(/\s+/g, ' ').trim().slice(0, 60);
    if (el.focus) el.focus();
    el.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, cancelable: true }));
    el.dispatchEvent(new MouseEvent('mouseup', { bubbles: true, cancelable: true }));
    el.click();
    return JSON.stringify({ ok: true, label: label, tag: tag });
  } catch (e) {
    return JSON.stringify({ ok: false, reason: String(e) });
  }
})();
"""
        val res = evalJson(webView, script)
        return if (res?.optBoolean("ok") == true) {
            delay(600L)
            waitForPageSettle(webView, maxWaitMs = 2500L)
            val label = res.optString("label", "element")
            ActionResult.Success(
                summary = "Clicked '$label'",
                data = mapOf("clickedLabel" to label, "tag" to res.optString("tag"))
            )
        } else {
            ActionResult.Failed(res?.optString("reason") ?: "Could not click element")
        }
    }

    private suspend fun fillField(elementId: Int?, selector: String?, text: String): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        val quotedText = JSONObject.quote(text)
        val script = buildTargetScript(elementId, selector) + """
  if (!el) return JSON.stringify({ ok: false, reason: 'Input field not found' });
  try {
    el.scrollIntoView({ behavior: 'instant', block: 'center' });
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
    return JSON.stringify({ ok: true, matched: matched, sensitive: isSensitive, label: label });
  } catch (e) {
    return JSON.stringify({ ok: false, reason: String(e) });
  }
})();
"""
        val res = evalJson(webView, script)
        return if (res?.optBoolean("ok") == true) {
            val isSensitive = res.optBoolean("sensitive", false)
            val label = res.optString("label", "field")
            val shown = if (isSensitive) "••••••" else text.take(40)
            ActionResult.Success(
                summary = "Filled '$label' with '$shown'",
                data = mapOf(
                    "label" to label,
                    "valueMatched" to res.optBoolean("matched", false).toString(),
                    "sensitive" to isSensitive.toString()
                )
            )
        } else {
            ActionResult.Failed(res?.optString("reason") ?: "Could not fill field")
        }
    }

    private suspend fun pressEnter(elementId: Int?): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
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
            delay(650L)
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

    private suspend fun scroll(direction: String): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
        val dir = direction.lowercase()
        val script = """
(function() {
  var before = Math.round(window.scrollY || window.pageYOffset || 0);
  var vh = window.innerHeight || 600;
  var dir = ${JSONObject.quote(dir)};
  if (dir === 'top') window.scrollTo(0, 0);
  else if (dir === 'bottom') window.scrollTo(0, Math.max(document.body.scrollHeight, document.documentElement.scrollHeight));
  else if (dir === 'up') window.scrollBy(0, -Math.round(vh * 0.75));
  else window.scrollBy(0, Math.round(vh * 0.75));
  var after = Math.round(window.scrollY || window.pageYOffset || 0);
  return JSON.stringify({ ok: true, before: before, after: after, direction: dir });
})();
"""
        val res = evalJson(webView, script)
        return if (res?.optBoolean("ok") == true) {
            val before = res.optInt("before")
            val after = res.optInt("after")
            ActionResult.Success(
                summary = "Scrolled $dir (y: $before -> $after)",
                data = mapOf("direction" to dir, "beforeY" to before.toString(), "afterY" to after.toString())
            )
        } else {
            ActionResult.Failed("Scroll failed")
        }
    }

    private suspend fun historyAction(forward: Boolean): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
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

    private suspend fun reload(): ActionResult {
        val webView = tabBridge.activeWebView()
            ?: return ActionResult.Failed("No active browser tab")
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
            delay(500L)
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
            if (progress >= 100 && System.currentTimeMillis() - start >= 350L) {
                break
            }
            delay(200L)
        }
    }

    private fun buildTargetScript(elementId: Int?, selector: String?): String {
        val findById = if (elementId != null) {
            "el = document.querySelector('[data-sky-id=\"$elementId\"]');"
        } else ""
        val findBySelector = if (!selector.isNullOrBlank()) {
            "if (!el) { try { el = document.querySelector(${JSONObject.quote(selector)}); } catch (_) {} }"
        } else ""
        return """
(function() {
  var el = null;
  $findById
  $findBySelector
"""
    }
}
