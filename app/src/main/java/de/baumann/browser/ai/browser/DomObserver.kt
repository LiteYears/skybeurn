package de.baumann.browser.ai.browser

import android.webkit.WebView
import de.baumann.browser.ai.model.DomElement
import de.baumann.browser.ai.model.DomSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume

/**
 * Extracts a structured, sanitized DOM snapshot and assigns stable temporary
 * `data-sky-id` markers to visible interactive elements.
 *
 * Security:
 * - Never returns password, OTP, or credit card input values.
 * - Executes only a static, trusted script — never model-provided JavaScript.
 */
class DomObserver {

    suspend fun observe(webView: WebView?, timeoutMs: Long = 3500L): DomSnapshot {
        if (webView == null) return DomSnapshot()
        val raw = withContext(Dispatchers.Main.immediate) {
            withTimeoutOrNull(timeoutMs) {
                evaluateJs(webView, OBSERVE_SCRIPT)
            }
        } ?: return DomSnapshot()

        return parseSnapshot(raw)
    }

    suspend fun evaluateJs(webView: WebView, script: String): String? =
        suspendCancellableCoroutine { cont ->
            try {
                webView.evaluateJavascript(script) { value ->
                    if (cont.isActive) {
                        cont.resume(unquoteJsResult(value))
                    }
                }
            } catch (_: Throwable) {
                if (cont.isActive) cont.resume(null)
            }
        }

    internal fun parseSnapshot(jsonText: String): DomSnapshot {
        return runCatching {
            val obj = JSONObject(jsonText)
            val elementsArray = obj.optJSONArray("elements") ?: JSONArray()
            val elements = ArrayList<DomElement>(elementsArray.length())
            for (i in 0 until elementsArray.length()) {
                val item = elementsArray.optJSONObject(i) ?: continue
                elements.add(
                    DomElement(
                        id = item.optInt("id", i + 1),
                        tag = item.optString("tag", ""),
                        role = item.optString("role", ""),
                        label = item.optString("label", ""),
                        text = item.optString("text", ""),
                        href = item.optString("href", ""),
                        inputType = item.optString("inputType", ""),
                        selector = item.optString("selector", ""),
                        disabled = item.optBoolean("disabled", false),
                        isSensitive = item.optBoolean("sensitive", false),
                        left = item.optDouble("left", 0.0).toFloat(),
                        top = item.optDouble("top", 0.0).toFloat(),
                        right = item.optDouble("right", 0.0).toFloat(),
                        bottom = item.optDouble("bottom", 0.0).toFloat()
                    )
                )
            }
            DomSnapshot(
                url = obj.optString("url", ""),
                title = obj.optString("title", ""),
                scrollX = obj.optInt("scrollX", 0),
                scrollY = obj.optInt("scrollY", 0),
                maxScrollY = obj.optInt("maxScrollY", 0),
                viewportWidth = obj.optInt("viewportWidth", 0),
                viewportHeight = obj.optInt("viewportHeight", 0),
                visibleText = obj.optString("text", ""),
                elements = elements
            )
        }.getOrDefault(DomSnapshot())
    }

    private fun unquoteJsResult(raw: String?): String? {
        if (raw == null || raw == "null") return null
        return if (raw.startsWith("\"") && raw.endsWith("\"") && raw.length >= 2) {
            runCatching { JSONArray("[$raw]").getString(0) }.getOrNull()
        } else {
            raw
        }
    }

    companion object {
        private const val OBSERVE_SCRIPT = """
(function() {
  try {
    var vw = window.innerWidth || document.documentElement.clientWidth || 0;
    var vh = window.innerHeight || document.documentElement.clientHeight || 0;
    var sx = window.scrollX || window.pageXOffset || 0;
    var sy = window.scrollY || window.pageYOffset || 0;
    var docH = Math.max(document.body ? document.body.scrollHeight : 0, document.documentElement ? document.documentElement.scrollHeight : 0);
    var maxSy = Math.max(0, docH - vh);

    // Clear previous markers
    var old = document.querySelectorAll('[data-sky-id]');
    for (var i = 0; i < old.length; i++) old[i].removeAttribute('data-sky-id');

    function isVisible(el) {
      var rect = el.getBoundingClientRect();
      if (rect.width < 2 || rect.height < 2) return false;
      if (rect.bottom < 0 || rect.top > vh + 80 || rect.right < 0 || rect.left > vw + 40) return false;
      var style = window.getComputedStyle(el);
      if (!style) return true;
      if (style.display === 'none' || style.visibility === 'hidden' || parseFloat(style.opacity || '1') === 0) return false;
      return true;
    }

    function isSensitive(el) {
      var type = (el.getAttribute('type') || '').toLowerCase();
      var ac = (el.getAttribute('autocomplete') || '').toLowerCase();
      var name = (el.getAttribute('name') || '').toLowerCase();
      if (type === 'password') return true;
      if (ac.indexOf('cc-') === 0 || ac.indexOf('password') >= 0 || ac === 'one-time-code') return true;
      if (/(password|passwd|cvv|cvc|card.?number|otp|pin)/.test(name)) return true;
      return false;
    }

    function buildSelector(el) {
      if (el.id) return '#' + el.id.replace(/([^a-zA-Z0-9_-])/g, '\\$1');
      var name = el.getAttribute('name');
      if (name) return el.tagName.toLowerCase() + '[name="' + name.replace(/"/g, '\\"') + '"]';
      return el.tagName.toLowerCase();
    }

    var candidates = document.querySelectorAll(
      'a[href], button, input, textarea, select, [role="button"], [role="link"], [role="textbox"], [role="searchbox"], [role="tab"], [contenteditable="true"]'
    );
    var elements = [];
    var nextId = 1;
    for (var j = 0; j < candidates.length && elements.length < 80; j++) {
      var el = candidates[j];
      if (!isVisible(el)) continue;
      var rect = el.getBoundingClientRect();
      var sensitive = isSensitive(el);
      el.setAttribute('data-sky-id', String(nextId));
      var tag = el.tagName.toLowerCase();
      var label = el.getAttribute('aria-label') || el.getAttribute('placeholder') || el.getAttribute('title') || '';
      var text = '';
      if (tag === 'input' || tag === 'textarea') {
        text = sensitive ? '' : (el.value || '').slice(0, 60);
      } else {
        text = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim().slice(0, 80);
      }
      elements.push({
        id: nextId,
        tag: tag,
        role: el.getAttribute('role') || '',
        label: label.replace(/\s+/g, ' ').trim().slice(0, 80),
        text: text,
        href: (el.getAttribute('href') || '').slice(0, 120),
        inputType: (el.getAttribute('type') || '').toLowerCase(),
        selector: buildSelector(el),
        disabled: !!el.disabled || el.getAttribute('aria-disabled') === 'true',
        sensitive: sensitive,
        left: Math.round(rect.left),
        top: Math.round(rect.top),
        right: Math.round(rect.right),
        bottom: Math.round(rect.bottom)
      });
      nextId++;
    }

    var rawText = '';
    if (document.body) {
      rawText = (document.body.innerText || '').replace(/\s+/g, ' ').trim().slice(0, 4000);
    }

    return JSON.stringify({
      url: location.href || '',
      title: document.title || '',
      scrollX: Math.round(sx),
      scrollY: Math.round(sy),
      maxScrollY: Math.round(maxSy),
      viewportWidth: Math.round(vw),
      viewportHeight: Math.round(vh),
      text: rawText,
      elements: elements
    });
  } catch (e) {
    return JSON.stringify({ url: location.href || '', title: document.title || '', text: '', elements: [] });
  }
})();
"""
    }
}
