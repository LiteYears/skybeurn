package de.baumann.browser.ai.browser

import android.webkit.WebView
import de.baumann.browser.ai.model.DomElement
import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.model.OffscreenLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume

/**
 * Extracts a fast, semantic DOM + layout snapshot including:
 * - Page headings (h1-h3) for instant layout comprehension
 * - Active blocking overlays / modals / cookie banners
 * - Interactive elements with normalized (normX, normY) coords & hit-test occlusion status
 * - SVG/icon mobile menu buttons and key offscreen navigation links
 *
 * Security:
 * - Never returns password, OTP, or credit card input values.
 * - Executes only a static, trusted script — never model-provided JavaScript.
 */
class DomObserver {

    suspend fun observe(webView: WebView?, timeoutMs: Long = 4000L): DomSnapshot {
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
            val vw = obj.optInt("viewportWidth", 1).coerceAtLeast(1).toFloat()
            val vh = obj.optInt("viewportHeight", 1).coerceAtLeast(1).toFloat()

            val elementsArray = obj.optJSONArray("elements") ?: JSONArray()
            val elements = ArrayList<DomElement>(elementsArray.length())
            for (i in 0 until elementsArray.length()) {
                val item = elementsArray.optJSONObject(i) ?: continue
                val left = item.optDouble("left", 0.0).toFloat()
                val top = item.optDouble("top", 0.0).toFloat()
                val right = item.optDouble("right", 0.0).toFloat()
                val bottom = item.optDouble("bottom", 0.0).toFloat()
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
                        left = left,
                        top = top,
                        right = right,
                        bottom = bottom,
                        normX = (((left + right) / 2f) / vw).coerceIn(0f, 1f),
                        normY = (((top + bottom) / 2f) / vh).coerceIn(0f, 1f),
                        occluded = item.optBoolean("occluded", false)
                    )
                )
            }

            val headingsArr = obj.optJSONArray("headings") ?: JSONArray()
            val headings = ArrayList<String>(headingsArr.length())
            for (i in 0 until headingsArr.length()) {
                val h = headingsArr.optString(i, "").trim()
                if (h.isNotEmpty()) headings.add(h)
            }

            val overlaysArr = obj.optJSONArray("overlays") ?: JSONArray()
            val overlays = ArrayList<String>(overlaysArr.length())
            for (i in 0 until overlaysArr.length()) {
                val ov = overlaysArr.optString(i, "").trim()
                if (ov.isNotEmpty()) overlays.add(ov)
            }

            val offArray = obj.optJSONArray("offscreenLinks") ?: JSONArray()
            val offscreen = ArrayList<OffscreenLink>(offArray.length())
            for (i in 0 until offArray.length()) {
                val item = offArray.optJSONObject(i) ?: continue
                val href = item.optString("href", "")
                if (href.isBlank()) continue
                offscreen.add(
                    OffscreenLink(
                        label = item.optString("label", href).take(60),
                        href = href.take(140),
                        tag = item.optString("tag", "a")
                    )
                )
            }

            DomSnapshot(
                url = obj.optString("url", ""),
                title = obj.optString("title", ""),
                scrollX = obj.optInt("scrollX", 0),
                scrollY = obj.optInt("scrollY", 0),
                maxScrollY = obj.optInt("maxScrollY", 0),
                viewportWidth = vw.toInt(),
                viewportHeight = vh.toInt(),
                visibleText = obj.optString("text", ""),
                headings = headings,
                overlays = overlays,
                hasCanvas = obj.optBoolean("hasCanvas", false),
                elements = elements,
                offscreenLinks = offscreen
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
    var docH = Math.max(
      document.body ? document.body.scrollHeight : 0,
      document.documentElement ? document.documentElement.scrollHeight : 0
    );
    var maxSy = Math.max(0, docH - vh);

    var old = document.querySelectorAll('[data-sky-id]');
    for (var i = 0; i < old.length; i++) old[i].removeAttribute('data-sky-id');

    function isRendered(el) {
      var rect = el.getBoundingClientRect();
      if (rect.width < 2 || rect.height < 2) return false;
      var style = window.getComputedStyle(el);
      if (style && (style.display === 'none' || style.visibility === 'hidden' || parseFloat(style.opacity || '1') <= 0.02)) {
        return false;
      }
      return true;
    }

    function isInViewport(rect) {
      return rect.bottom >= -10 && rect.top <= vh + 120 && rect.right >= -10 && rect.left <= vw + 60;
    }

    function isOccluded(el, rect) {
      var cx = Math.max(1, Math.min(vw - 1, (rect.left + rect.right) / 2));
      var cy = Math.max(1, Math.min(vh - 1, (rect.top + rect.bottom) / 2));
      if (cy < 0 || cy > vh || cx < 0 || cx > vw) return false;
      var hit = document.elementFromPoint(cx, cy);
      if (!hit) return false;
      return hit !== el && !el.contains(hit) && !hit.contains(el);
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

    function absoluteHref(el) {
      var raw = el.getAttribute('href') || '';
      if (!raw || raw.indexOf('javascript:') === 0 || raw === '#') return '';
      try {
        return new URL(raw, location.href).href.slice(0, 140);
      } catch (e) {
        return raw.slice(0, 140);
      }
    }

    function describeLabel(el) {
      var direct = el.getAttribute('aria-label') || el.getAttribute('placeholder') || el.getAttribute('title') || el.getAttribute('data-testid') || '';
      if (direct && direct.trim()) return direct.replace(/\s+/g, ' ').trim().slice(0, 80);
      var img = el.querySelector && el.querySelector('img[alt]');
      if (img && img.getAttribute('alt')) return img.getAttribute('alt').trim().slice(0, 60);
      var svgTitle = el.querySelector && el.querySelector('svg title, svg[aria-label]');
      if (svgTitle) {
        var st = svgTitle.getAttribute('aria-label') || svgTitle.textContent || '';
        if (st.trim()) return st.trim().slice(0, 60);
      }
      if (el.name) return String(el.name).slice(0, 50);
      if (el.id) return String(el.id).slice(0, 50);
      if (el.querySelector && el.querySelector('svg')) {
        var cls = (typeof el.className === 'string' ? el.className : '').toLowerCase();
        if (cls.indexOf('menu') >= 0 || cls.indexOf('nav') >= 0 || cls.indexOf('burger') >= 0) return 'menu-button';
        if (cls.indexOf('search') >= 0) return 'search-button';
        if (cls.indexOf('close') >= 0) return 'close-button';
        return 'icon-button';
      }
      return '';
    }

    // Semantic layout headings
    var headings = [];
    var hNodes = document.querySelectorAll('h1, h2, h3');
    for (var hi = 0; hi < hNodes.length && headings.length < 12; hi++) {
      if (!isRendered(hNodes[hi])) continue;
      var ht = (hNodes[hi].innerText || '').replace(/\s+/g, ' ').trim().slice(0, 70);
      if (ht) headings.push(hNodes[hi].tagName + ': ' + ht);
    }

    // Detect active modals / cookie banners / fixed overlays
    var overlays = [];
    var overlayNodes = document.querySelectorAll('[role="dialog"], [aria-modal="true"], dialog[open], [class*="cookie" i], [id*="cookie" i], [class*="consent" i]');
    for (var oi = 0; oi < overlayNodes.length && overlays.length < 6; oi++) {
      var ov = overlayNodes[oi];
      if (!isRendered(ov)) continue;
      var ovRect = ov.getBoundingClientRect();
      if (ovRect.width < 120 || ovRect.height < 40) continue;
      var ovText = (ov.innerText || '').replace(/\s+/g, ' ').trim().slice(0, 90);
      if (ovText) overlays.push(ovText);
    }

    // Detect large interactive <canvas> elements
    var hasCanvas = false;
    var canvases = document.querySelectorAll('canvas');
    for (var ci = 0; ci < canvases.length; ci++) {
      var cr = canvases[ci].getBoundingClientRect();
      if (cr.width >= 150 && cr.height >= 150) { hasCanvas = true; break; }
    }

    var candidates = document.querySelectorAll(
      'a[href], button, summary, input, textarea, select, [role="button"], [role="link"], [role="menuitem"], [role="textbox"], [role="searchbox"], [role="tab"], [contenteditable="true"], [onclick]'
    );

    var elements = [];
    var offscreenLinks = [];
    var seenOffHref = {};
    var priorityRegex = /(join|sign.?up|signup|register|create.?account|log.?in|login|sign.?in|signin|account|search|menu|pricing|docs|models|accept|agree|dismiss|close)/i;
    var nextId = 1;

    for (var j = 0; j < candidates.length; j++) {
      var el = candidates[j];
      var tag = el.tagName.toLowerCase();
      var href = tag === 'a' ? absoluteHref(el) : '';
      var label = describeLabel(el);
      var text = '';
      var sensitive = isSensitive(el);
      if (tag === 'input' || tag === 'textarea') {
        text = sensitive ? '' : (el.value || '').slice(0, 60);
      } else {
        text = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim().slice(0, 80);
      }

      if (isRendered(el)) {
        var rect = el.getBoundingClientRect();
        if (isInViewport(rect) && elements.length < 95) {
          el.setAttribute('data-sky-id', String(nextId));
          elements.push({
            id: nextId,
            tag: tag,
            role: el.getAttribute('role') || '',
            label: label,
            text: text,
            href: href,
            inputType: (el.getAttribute('type') || '').toLowerCase(),
            selector: buildSelector(el),
            disabled: !!el.disabled || el.getAttribute('aria-disabled') === 'true',
            sensitive: sensitive,
            occluded: isOccluded(el, rect),
            left: Math.round(rect.left),
            top: Math.round(rect.top),
            right: Math.round(rect.right),
            bottom: Math.round(rect.bottom)
          });
          nextId++;
          continue;
        }
      }

      if (href && !seenOffHref[href] && offscreenLinks.length < 30) {
        var combined = (text + ' ' + label + ' ' + href);
        if (priorityRegex.test(combined) || offscreenLinks.length < 10) {
          seenOffHref[href] = true;
          offscreenLinks.push({
            label: (text || label || href).replace(/\s+/g, ' ').trim().slice(0, 60),
            href: href,
            tag: tag
          });
        }
      }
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
      headings: headings,
      overlays: overlays,
      hasCanvas: hasCanvas,
      elements: elements,
      offscreenLinks: offscreenLinks
    });
  } catch (e) {
    return JSON.stringify({ url: location.href || '', title: document.title || '', text: '', headings: [], overlays: [], hasCanvas: false, elements: [], offscreenLinks: [] });
  }
})();
"""
    }
}
