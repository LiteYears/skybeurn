package de.baumann.browser.ai.browser

import android.webkit.WebView
import de.baumann.browser.ai.model.DomElement
import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.model.OffscreenLink
import de.baumann.browser.ai.model.ScrollContainer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume

/**
 * Extracts a fast, high-precision semantic DOM + layout snapshot including:
 * - Page headings (h1-h3) and active blocking overlays/modals/cookie banners
 * - Interactive elements across main document, Shadow DOM roots, and same-origin iframes
 * - Full accessibility labeling (aria-label, aria-labelledby, <label for>, SVG titles, legend)
 * - Rich element state flags (checked, selected, expanded, invalid, required, readonly, value)
 * - Ranked nested & horizontal scrollable containers (tagged with `data-sky-scroll-id`)
 * - Active form validation errors so the planner adapts immediately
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
                val visLeft = left.coerceIn(0f, vw)
                val visTop = top.coerceIn(0f, vh)
                val visRight = right.coerceIn(0f, vw)
                val visBottom = bottom.coerceIn(0f, vh)
                val useVis = (visRight - visLeft) >= 2f && (visBottom - visTop) >= 2f
                val cx = if (useVis) (visLeft + visRight) / 2f else (left + right) / 2f
                val cy = if (useVis) (visTop + visBottom) / 2f else (top + bottom) / 2f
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
                        normX = (cx / vw).coerceIn(0f, 1f),
                        normY = (cy / vh).coerceIn(0f, 1f),
                        occluded = item.optBoolean("occluded", false),
                        stateFlags = item.optString("state", ""),
                        inShadowOrFrame = item.optBoolean("deep", false)
                    )
                )
            }

            val scrollersArr = obj.optJSONArray("scrollContainers") ?: JSONArray()
            val scrollers = ArrayList<ScrollContainer>(scrollersArr.length())
            for (i in 0 until scrollersArr.length()) {
                val item = scrollersArr.optJSONObject(i) ?: continue
                scrollers.add(
                    ScrollContainer(
                        id = item.optInt("id", i + 1),
                        label = item.optString("label", "scrollable area"),
                        axis = item.optString("axis", "y"),
                        scrollTop = item.optInt("scrollTop", 0),
                        maxScrollTop = item.optInt("maxScrollTop", 0),
                        scrollLeft = item.optInt("scrollLeft", 0),
                        maxScrollLeft = item.optInt("maxScrollLeft", 0),
                        isWindow = item.optBoolean("isWindow", false),
                        isDialog = item.optBoolean("isDialog", false),
                        left = item.optDouble("left", 0.0).toFloat(),
                        top = item.optDouble("top", 0.0).toFloat(),
                        right = item.optDouble("right", vw.toDouble()).toFloat(),
                        bottom = item.optDouble("bottom", vh.toDouble()).toFloat()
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

            val validationArr = obj.optJSONArray("validationErrors") ?: JSONArray()
            val validationErrors = ArrayList<String>(validationArr.length())
            for (i in 0 until validationArr.length()) {
                val ve = validationArr.optString(i, "").trim()
                if (ve.isNotEmpty()) validationErrors.add(ve)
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
                offscreenLinks = offscreen,
                scrollContainers = scrollers,
                validationErrors = validationErrors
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

    // Clear previous tracking attributes across document, shadow roots, and same-origin iframes.
    function collectRoots(root, out, depth) {
      if (!root || depth > 3 || out.length > 25) return;
      out.push({ root: root, offsetX: 0, offsetY: 0, deep: depth > 0 });
      try {
        var nodes = root.querySelectorAll('*');
        var limit = Math.min(nodes.length, 600);
        for (var i = 0; i < limit; i++) {
          var n = nodes[i];
          if (n.shadowRoot) {
            out.push({ root: n.shadowRoot, offsetX: 0, offsetY: 0, deep: true });
          }
          if (n.tagName === 'IFRAME') {
            try {
              var idoc = n.contentDocument;
              if (idoc && idoc.body) {
                var ir = n.getBoundingClientRect();
                if (ir.width > 12 && ir.height > 12) {
                  out.push({ root: idoc, offsetX: ir.left, offsetY: ir.top, deep: true });
                }
              }
            } catch (_) {}
          }
        }
      } catch (_) {}
    }

    var roots = [];
    collectRoots(document, roots, 0);

    for (var ri = 0; ri < roots.length; ri++) {
      var r = roots[ri].root;
      try {
        var oldIds = r.querySelectorAll('[data-sky-id]');
        for (var oi0 = 0; oi0 < oldIds.length; oi0++) oldIds[oi0].removeAttribute('data-sky-id');
        var oldScr = r.querySelectorAll('[data-sky-scroll-id]');
        for (var os0 = 0; os0 < oldScr.length; os0++) oldScr[os0].removeAttribute('data-sky-scroll-id');
      } catch (_) {}
    }

    // Store discovered element references on window for fast deep-root targeting without re-walking.
    window.__skyElements = {};
    window.__skyScrollers = {};

    function isRendered(el) {
      var rect = el.getBoundingClientRect();
      if (rect.width < 2 || rect.height < 2) return false;
      var win = (el.ownerDocument && el.ownerDocument.defaultView) || window;
      var style = win.getComputedStyle(el);
      if (style && (style.display === 'none' || style.visibility === 'hidden' || parseFloat(style.opacity || '1') <= 0.02)) {
        return false;
      }
      return true;
    }

    function isInViewport(rect) {
      return rect.bottom >= -8 && rect.top <= vh + 96 && rect.right >= -8 && rect.left <= vw + 48;
    }

    function isOccluded(el, rect, doc, offX, offY) {
      var left = Math.max(1, rect.left + offX);
      var top = Math.max(1, rect.top + offY);
      var right = Math.min(vw - 1, rect.right + offX);
      var bottom = Math.min(vh - 1, rect.bottom + offY);
      if (right <= left || bottom <= top) return false;
      var pts = [
        [(left + right) / 2, (top + bottom) / 2],
        [left + (right - left) * 0.25, top + (bottom - top) * 0.25],
        [left + (right - left) * 0.75, top + (bottom - top) * 0.75]
      ];
      var blocked = 0;
      for (var pi = 0; pi < pts.length; pi++) {
        var px = pts[pi][0] - offX;
        var py = pts[pi][1] - offY;
        var hit = doc.elementFromPoint ? doc.elementFromPoint(px, py) : null;
        if (!hit) continue;
        var selfOk = hit === el || el.contains(hit) || hit.contains(el);
        if (!selfOk && hit.tagName === 'LABEL' && el.id && hit.getAttribute('for') === el.id) {
          selfOk = true;
        }
        if (!selfOk) blocked++;
      }
      return blocked >= 2;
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
      var testId = el.getAttribute('data-testid');
      if (testId) return '[data-testid="' + testId.replace(/"/g, '\\"') + '"]';
      var name = el.getAttribute('name');
      if (name) return el.tagName.toLowerCase() + '[name="' + name.replace(/"/g, '\\"') + '"]';
      var aria = el.getAttribute('aria-label');
      if (aria && aria.length <= 40) return el.tagName.toLowerCase() + '[aria-label="' + aria.replace(/"/g, '\\"') + '"]';
      return el.tagName.toLowerCase();
    }

    function absoluteHref(el, doc) {
      var raw = el.getAttribute('href') || '';
      if (!raw || raw.indexOf('javascript:') === 0 || raw === '#') return '';
      try {
        return new URL(raw, (doc && doc.location ? doc.location.href : location.href)).href.slice(0, 140);
      } catch (e) {
        return raw.slice(0, 140);
      }
    }

    function describeLabel(el, doc) {
      var direct = el.getAttribute('aria-label') || el.getAttribute('placeholder') || el.getAttribute('title') || el.getAttribute('data-testid') || '';
      if (direct && direct.trim()) return direct.replace(/\s+/g, ' ').trim().slice(0, 80);

      var labelledBy = el.getAttribute('aria-labelledby');
      if (labelledBy && doc.getElementById) {
        var parts = labelledBy.split(/\s+/);
        var collected = [];
        for (var li = 0; li < parts.length; li++) {
          var lNode = doc.getElementById(parts[li]);
          if (lNode && lNode.textContent) collected.push(lNode.textContent.replace(/\s+/g, ' ').trim());
        }
        if (collected.length) return collected.join(' ').slice(0, 80);
      }

      if (el.id && doc.querySelector) {
        try {
          var lab = doc.querySelector('label[for="' + el.id.replace(/"/g, '\\"') + '"]');
          if (lab && lab.innerText) return lab.innerText.replace(/\s+/g, ' ').trim().slice(0, 80);
        } catch (_) {}
      }

      if (el.closest) {
        var wrapLabel = el.closest('label');
        if (wrapLabel && wrapLabel.innerText) {
          var wt = wrapLabel.innerText.replace(/\s+/g, ' ').trim();
          if (wt) return wt.slice(0, 70);
        }
      }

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
        if (cls.indexOf('close') >= 0 || cls.indexOf('dismiss') >= 0) return 'close-button';
        return 'icon-button';
      }
      return '';
    }

    function readStateFlags(el) {
      var flags = [];
      if (el.checked === true || el.getAttribute('aria-checked') === 'true') flags.push('CHECKED');
      if (el.getAttribute('aria-selected') === 'true') flags.push('SELECTED');
      var exp = el.getAttribute('aria-expanded');
      if (exp === 'true') flags.push('EXPANDED');
      else if (exp === 'false') flags.push('COLLAPSED');
      if (el.required || el.getAttribute('aria-required') === 'true') flags.push('REQUIRED');
      if (el.readOnly || el.getAttribute('aria-readonly') === 'true') flags.push('READONLY');
      if (el.getAttribute('aria-invalid') === 'true') flags.push('INVALID');
      try {
        if (el.willValidate && el.checkValidity && !el.checkValidity()) {
          if (flags.indexOf('INVALID') < 0) flags.push('INVALID');
        }
      } catch (_) {}
      return flags.join(',');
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

    // Detect active form validation errors
    var validationErrors = [];
    var seenVal = {};
    var invalidNodes = document.querySelectorAll('[aria-invalid="true"], [role="alert"], .error, .invalid-feedback, [class*="error-message" i]');
    for (var vi = 0; vi < invalidNodes.length && validationErrors.length < 6; vi++) {
      var vn = invalidNodes[vi];
      if (!isRendered(vn)) continue;
      var vt = (vn.validationMessage || vn.innerText || '').replace(/\s+/g, ' ').trim().slice(0, 90);
      if (vt && !seenVal[vt]) {
        seenVal[vt] = true;
        validationErrors.push(vt);
      }
    }

    // Detect nested & horizontal scrollable containers
    var scrollContainers = [];
    var nextScrollId = 1;
    var scrollCandidates = document.querySelectorAll('div, main, section, aside, article, ul, ol, nav, tbody, [role="region"], [role="dialog"], [role="feed"], [role="listbox"], [style*="overflow"]');
    for (var sci = 0; sci < scrollCandidates.length && nextScrollId <= 10; sci++) {
      var sc = scrollCandidates[sci];
      if (sc === document.body || sc === document.documentElement) continue;
      if (!isRendered(sc)) continue;
      var scRect = sc.getBoundingClientRect();
      if (scRect.width < 80 || scRect.height < 60) continue;
      if (scRect.bottom < 0 || scRect.top > vh || scRect.right < 0 || scRect.left > vw) continue;
      var scStyle = window.getComputedStyle(sc);
      if (!scStyle) continue;
      var oy = scStyle.overflowY || '';
      var ox = scStyle.overflowX || '';
      var canY = (oy === 'auto' || oy === 'scroll' || oy === 'overlay') && (sc.scrollHeight - sc.clientHeight > 20);
      var canX = (ox === 'auto' || ox === 'scroll' || ox === 'overlay') && (sc.scrollWidth - sc.clientWidth > 20);
      if (!canY && !canX) continue;
      var isDlg = !!(sc.closest && sc.closest('[role="dialog"], [aria-modal="true"], dialog[open]'));
      var scLabel = (sc.getAttribute('aria-label') || sc.id || sc.getAttribute('role') || sc.tagName.toLowerCase()).slice(0, 40);
      sc.setAttribute('data-sky-scroll-id', String(nextScrollId));
      window.__skyScrollers[String(nextScrollId)] = sc;
      scrollContainers.push({
        id: nextScrollId,
        label: scLabel,
        axis: (canY && canX) ? 'xy' : (canY ? 'y' : 'x'),
        scrollTop: Math.round(sc.scrollTop || 0),
        maxScrollTop: Math.max(0, Math.round(sc.scrollHeight - sc.clientHeight)),
        scrollLeft: Math.round(sc.scrollLeft || 0),
        maxScrollLeft: Math.max(0, Math.round(sc.scrollWidth - sc.clientWidth)),
        isWindow: false,
        isDialog: isDlg,
        left: Math.round(scRect.left),
        top: Math.round(scRect.top),
        right: Math.round(scRect.right),
        bottom: Math.round(scRect.bottom)
      });
      nextScrollId++;
    }
    // Sort modal scrollers first, then by largest visible area.
    scrollContainers.sort(function(a, b) {
      if (a.isDialog !== b.isDialog) return a.isDialog ? -1 : 1;
      var areaA = (a.right - a.left) * (a.bottom - a.top);
      var areaB = (b.right - b.left) * (b.bottom - b.top);
      return areaB - areaA;
    });

    // Detect large interactive <canvas> elements
    var hasCanvas = false;
    var canvases = document.querySelectorAll('canvas');
    for (var ci = 0; ci < canvases.length; ci++) {
      var cr = canvases[ci].getBoundingClientRect();
      if (cr.width >= 150 && cr.height >= 150) { hasCanvas = true; break; }
    }

    var selectorList =
      'a[href], button, summary, input, textarea, select, [role="button"], [role="link"], [role="menuitem"], ' +
      '[role="textbox"], [role="searchbox"], [role="tab"], [role="checkbox"], [role="radio"], [role="switch"], ' +
      '[role="combobox"], [role="option"], [role="slider"], [role="spinbutton"], [contenteditable="true"], [onclick]';

    var elements = [];
    var offscreenLinks = [];
    var seenOffHref = {};
    var priorityRegex = /(join|sign.?up|signup|register|create.?account|log.?in|login|sign.?in|signin|account|search|menu|pricing|docs|models|accept|agree|dismiss|close|submit|next|continue)/i;
    var nextId = 1;

    for (var rIdx = 0; rIdx < roots.length; rIdx++) {
      var entry = roots[rIdx];
      var root = entry.root;
      var doc = root.ownerDocument || (root.nodeType === 9 ? root : document);
      var candidates = [];
      try { candidates = root.querySelectorAll(selectorList); } catch (_) { continue; }

      for (var j = 0; j < candidates.length; j++) {
        var el = candidates[j];
        var tag = el.tagName.toLowerCase();
        var href = tag === 'a' ? absoluteHref(el, doc) : '';
        var label = describeLabel(el, doc);
        var text = '';
        var sensitive = isSensitive(el);
        if (tag === 'input' || tag === 'textarea') {
          text = sensitive ? '' : (el.value || '').slice(0, 60);
        } else if (tag === 'select') {
          var selOpt = el.options && el.selectedIndex >= 0 ? el.options[el.selectedIndex] : null;
          text = selOpt ? (selOpt.text || selOpt.value || '').replace(/\s+/g, ' ').trim().slice(0, 60) : '';
        } else {
          text = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim().slice(0, 80);
        }

        if (isRendered(el)) {
          var rawRect = el.getBoundingClientRect();
          var rect = {
            left: rawRect.left + entry.offsetX,
            top: rawRect.top + entry.offsetY,
            right: rawRect.right + entry.offsetX,
            bottom: rawRect.bottom + entry.offsetY
          };
          if (isInViewport(rect) && elements.length < 100) {
            el.setAttribute('data-sky-id', String(nextId));
            window.__skyElements[String(nextId)] = el;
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
              occluded: isOccluded(el, rawRect, doc, entry.offsetX, entry.offsetY),
              state: readStateFlags(el),
              deep: entry.deep,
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
    }

    var rawText = '';
    if (document.body) {
      rawText = (document.body.innerText || '').replace(/\s+/g, ' ').trim().slice(0, 3800);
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
      validationErrors: validationErrors,
      hasCanvas: hasCanvas,
      scrollContainers: scrollContainers,
      elements: elements,
      offscreenLinks: offscreenLinks
    });
  } catch (e) {
    return JSON.stringify({ url: location.href || '', title: document.title || '', text: '', headings: [], overlays: [], validationErrors: [], hasCanvas: false, scrollContainers: [], elements: [], offscreenLinks: [] });
  }
})();
"""
    }
}
