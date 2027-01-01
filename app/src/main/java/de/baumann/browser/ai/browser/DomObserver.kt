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
                        inShadowOrFrame = item.optBoolean("deep", false),
                        frameId = item.optString("frameId", "")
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

            val headingNodesArr = obj.optJSONArray("headingNodes") ?: JSONArray()
            val headingNodes = ArrayList<de.baumann.browser.ai.model.HeadingNode>(headingNodesArr.length())
            for (i in 0 until headingNodesArr.length()) {
                val hn = headingNodesArr.optJSONObject(i) ?: continue
                val text = hn.optString("text", "").trim()
                if (text.isEmpty()) continue
                headingNodes.add(
                    de.baumann.browser.ai.model.HeadingNode(
                        level = hn.optInt("level", 2).coerceIn(1, 6),
                        text = text,
                        selector = hn.optString("selector", ""),
                        top = hn.optDouble("top", 0.0).toFloat(),
                        inViewport = hn.optBoolean("inViewport", false)
                    )
                )
            }

            val overlaysArr = obj.optJSONArray("overlays") ?: JSONArray()
            val overlays = ArrayList<String>(overlaysArr.length())
            for (i in 0 until overlaysArr.length()) {
                val ov = overlaysArr.optString(i, "").trim()
                if (ov.isNotEmpty()) overlays.add(ov)
            }

            val overlayInfosArr = obj.optJSONArray("overlayInfos") ?: JSONArray()
            val overlayInfos = ArrayList<de.baumann.browser.ai.model.OverlayInfo>(overlayInfosArr.length())
            for (i in 0 until overlayInfosArr.length()) {
                val item = overlayInfosArr.optJSONObject(i) ?: continue
                val controlsArr = item.optJSONArray("dismissControls") ?: JSONArray()
                val controls = ArrayList<de.baumann.browser.ai.model.OverlayControl>(controlsArr.length())
                for (ci in 0 until controlsArr.length()) {
                    val c = controlsArr.optJSONObject(ci) ?: continue
                    controls.add(
                        de.baumann.browser.ai.model.OverlayControl(
                            label = c.optString("label", ""),
                            tag = c.optString("tag", "button"),
                            role = c.optString("role", ""),
                            selector = c.optString("selector", ""),
                            elementId = c.optInt("elementId", -1),
                            matchKind = c.optString("matchKind", "semantic"),
                            confidence = c.optDouble("confidence", 0.5).toFloat(),
                            isUnlabeledSvg = c.optBoolean("isUnlabeledSvg", false),
                            normX = c.optDouble("normX", 0.0).toFloat(),
                            normY = c.optDouble("normY", 0.0).toFloat(),
                            inCorner = c.optBoolean("inCorner", false)
                        )
                    )
                }
                val kindName = item.optString("kind", "UNKNOWN")
                val roleStr = item.optString("role", "")
                val selectorHint = item.optString("containerSelector", "")
                val textPreview = item.optString("textPreview", "")
                val isBackdrop = item.optBoolean("isBackdrop", false)
                val pos = item.optString("position", "")
                val cov = item.optDouble("viewportCoverage", 0.0).toFloat()
                val parsedKind = runCatching { de.baumann.browser.ai.model.OverlayKind.valueOf(kindName) }
                    .getOrElse {
                        OverlayController.classifyOverlayKind(
                            role = roleStr,
                            ariaModal = item.optBoolean("ariaModal", false),
                            selectorHint = selectorHint,
                            text = textPreview,
                            isBackdrop = isBackdrop,
                            position = pos,
                            viewportCoverage = cov
                        )
                    }
                overlayInfos.add(
                    de.baumann.browser.ai.model.OverlayInfo(
                        id = item.optInt("id", i + 1),
                        kind = parsedKind,
                        containerSelector = selectorHint,
                        textPreview = textPreview,
                        zIndex = item.optInt("zIndex", 0),
                        position = pos,
                        viewportCoverage = cov,
                        blocksCenter = item.optBoolean("blocksCenter", false),
                        isBackdrop = isBackdrop,
                        dismissControls = controls,
                        left = item.optDouble("left", 0.0).toFloat(),
                        top = item.optDouble("top", 0.0).toFloat(),
                        right = item.optDouble("right", 0.0).toFloat(),
                        bottom = item.optDouble("bottom", 0.0).toFloat()
                    )
                )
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

            val iframesArr = obj.optJSONArray("iframes") ?: JSONArray()
            val iframes = ArrayList<de.baumann.browser.ai.model.IframeInfo>(iframesArr.length())
            for (i in 0 until iframesArr.length()) {
                val item = iframesArr.optJSONObject(i) ?: continue
                val id = item.optString("id", "frame-${i + 1}")
                val left = item.optDouble("left", 0.0).toFloat()
                val top = item.optDouble("top", 0.0).toFloat()
                val right = item.optDouble("right", 0.0).toFloat()
                val bottom = item.optDouble("bottom", 0.0).toFloat()
                val box = de.baumann.browser.ai.model.NormalizedBox(
                    left = (left / vw).coerceIn(0f, 1f),
                    top = (top / vh).coerceIn(0f, 1f),
                    right = (right / vw).coerceIn(0f, 1f),
                    bottom = (bottom / vh).coerceIn(0f, 1f)
                )
                val cov = item.optDouble("coverage", box.area.toDouble()).toFloat().coerceIn(0f, 1f)
                iframes.add(
                    de.baumann.browser.ai.model.IframeInfo(
                        id = id,
                        parentId = item.optString("parentId", ""),
                        depth = item.optInt("depth", 0),
                        name = item.optString("name", ""),
                        title = item.optString("title", ""),
                        src = item.optString("src", ""),
                        origin = item.optString("origin", ""),
                        accessible = item.optBoolean("accessible", false),
                        inaccessibleReason = item.optString("inaccessibleReason", ""),
                        box = box,
                        viewportCoverage = cov,
                        isSandboxed = item.optBoolean("sandboxed", false)
                    )
                )
            }

            val calibration = de.baumann.browser.ai.model.CoordinateCalibration(
                cssViewportWidth = vw,
                cssViewportHeight = vh,
                devicePixelRatio = obj.optDouble("dpr", 1.0).toFloat().coerceAtLeast(0.5f),
                visualViewportOffsetX = obj.optDouble("vvOffsetX", 0.0).toFloat(),
                visualViewportOffsetY = obj.optDouble("vvOffsetY", 0.0).toFloat(),
                visualViewportScale = obj.optDouble("vvScale", 1.0).toFloat().coerceAtLeast(0.25f)
            )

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
                validationErrors = validationErrors,
                docWidth = obj.optInt("docWidth", vw.toInt()),
                docHeight = obj.optInt("docHeight", vh.toInt()),
                maxScrollX = obj.optInt("maxScrollX", 0),
                readyState = obj.optString("readyState", ""),
                overlayInfos = overlayInfos,
                headingNodes = headingNodes,
                iframes = iframes,
                calibration = calibration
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
    var docW = Math.max(
      document.body ? document.body.scrollWidth : 0,
      document.documentElement ? document.documentElement.scrollWidth : 0
    );
    var maxSy = Math.max(0, docH - vh);
    var maxSx = Math.max(0, docW - vw);

    var vv = window.visualViewport || null;
    var vvOffsetX = vv ? (vv.offsetLeft || 0) : 0;
    var vvOffsetY = vv ? (vv.offsetTop || 0) : 0;
    var vvScale = vv ? (vv.scale || 1) : 1;
    var dpr = window.devicePixelRatio || 1;

    var iframes = [];
    var nextFrameNum = 1;

    function safeOrigin(rawSrc) {
      try {
        if (!rawSrc || rawSrc === 'about:blank') return '';
        var u = new URL(rawSrc, location.href);
        return u.origin || '';
      } catch (_) {
        return '';
      }
    }

    // Collect roots & full iframe metadata recursively across shadow roots and same-origin iframes.
    // Strictly respects cross-origin isolation: inaccessible iframes are recorded as metadata only.
    function collectRoots(root, out, depth, parentOffX, parentOffY, parentFrameId) {
      if (!root || depth > 3 || out.length > 25) return;
      out.push({ root: root, offsetX: parentOffX, offsetY: parentOffY, deep: depth > 0, frameId: parentFrameId });
      try {
        var nodes = root.querySelectorAll('*');
        var limit = Math.min(nodes.length, 600);
        for (var i = 0; i < limit; i++) {
          var n = nodes[i];
          if (n.shadowRoot) {
            out.push({ root: n.shadowRoot, offsetX: parentOffX, offsetY: parentOffY, deep: true, frameId: parentFrameId });
          }
          if (n.tagName === 'IFRAME' && iframes.length < 16) {
            var ir = n.getBoundingClientRect();
            if (ir.width < 12 || ir.height < 12) continue;
            var fid = parentFrameId ? (parentFrameId + '.' + nextFrameNum) : ('frame-' + nextFrameNum);
            nextFrameNum++;
            var absL = ir.left + parentOffX;
            var absT = ir.top + parentOffY;
            var absR = ir.right + parentOffX;
            var absB = ir.bottom + parentOffY;
            var visW = Math.max(0, Math.min(vw, absR) - Math.max(0, absL));
            var visH = Math.max(0, Math.min(vh, absB) - Math.max(0, absT));
            var cov = (visW * visH) / Math.max(1, vw * vh);
            var rawSrc = n.getAttribute('src') || '';
            var sandboxAttr = n.getAttribute('sandbox');
            var isSandboxed = sandboxAttr !== null;
            var originStr = safeOrigin(rawSrc);
            var accessible = false;
            var inaccessibleReason = '';
            var idoc = null;
            try {
              idoc = n.contentDocument;
              if (idoc && idoc.body) {
                // Confirm readable DOM under same-origin policy
                void idoc.body.childNodes.length;
                accessible = true;
              } else if (!rawSrc || rawSrc === 'about:blank') {
                inaccessibleReason = 'empty';
              } else if (isSandboxed && String(sandboxAttr).indexOf('allow-same-origin') < 0) {
                inaccessibleReason = 'sandboxed';
              } else {
                inaccessibleReason = 'cross-origin';
              }
            } catch (_) {
              accessible = false;
              inaccessibleReason = (isSandboxed && String(sandboxAttr).indexOf('allow-same-origin') < 0) ? 'sandboxed' : 'cross-origin';
            }

            iframes.push({
              id: fid,
              parentId: parentFrameId || '',
              depth: depth,
              name: (n.getAttribute('name') || '').slice(0, 48),
              title: (n.getAttribute('title') || n.getAttribute('aria-label') || '').slice(0, 60),
              src: rawSrc.slice(0, 120),
              origin: originStr,
              accessible: accessible,
              inaccessibleReason: inaccessibleReason,
              sandboxed: isSandboxed,
              left: Math.round(absL),
              top: Math.round(absT),
              right: Math.round(absR),
              bottom: Math.round(absB),
              coverage: Math.round(cov * 1000) / 1000
            });

            if (accessible && idoc && depth < 3) {
              collectRoots(idoc, out, depth + 1, absL, absT, fid);
            }
          }
        }
      } catch (_) {}
    }

    var roots = [];
    collectRoots(document, roots, 0, 0, 0, '');

    for (var ri = 0; ri < roots.length; ri++) {
      var r = roots[ri].root;
      try {
        var oldIds = r.querySelectorAll('[data-sky-id]');
        for (var oi0 = 0; oi0 < oldIds.length; oi0++) oldIds[oi0].removeAttribute('data-sky-id');
        var oldScr = r.querySelectorAll('[data-sky-scroll-id]');
        for (var os0 = 0; os0 < oldScr.length; os0++) oldScr[os0].removeAttribute('data-sky-scroll-id');
        var oldOv = r.querySelectorAll('[data-sky-overlay-id]');
        for (var ov0 = 0; ov0 < oldOv.length; ov0++) oldOv[ov0].removeAttribute('data-sky-overlay-id');
      } catch (_) {}
    }

    // Store discovered element references on window for fast deep-root targeting without re-walking.
    window.__skyElements = {};
    window.__skyScrollers = {};
    window.__skyOverlays = {};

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

    // Semantic layout headings hierarchy (h1-h6)
    var headings = [];
    var headingNodes = [];
    var hNodes = document.querySelectorAll('h1, h2, h3, h4, h5, h6');
    for (var hi = 0; hi < hNodes.length && headingNodes.length < 24; hi++) {
      if (!isRendered(hNodes[hi])) continue;
      var ht = (hNodes[hi].innerText || '').replace(/\s+/g, ' ').trim().slice(0, 80);
      if (!ht) continue;
      var hRect = hNodes[hi].getBoundingClientRect();
      var lvl = parseInt(hNodes[hi].tagName.slice(1), 10) || 2;
      var inVp = hRect.width > 0 && hRect.height > 0 && hRect.bottom > 0 && hRect.top < vh && hRect.right > 0 && hRect.left < vw;
      headingNodes.push({
        level: lvl,
        text: ht,
        selector: buildSelector(hNodes[hi]),
        top: Math.round(hRect.top + sy),
        inViewport: inVp
      });
      if (lvl <= 3 && headings.length < 12) {
        headings.push(hNodes[hi].tagName + ': ' + ht);
      }
    }

    var overlays = [];
    var overlayInfos = [];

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
              frameId: entry.frameId || '',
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

    // Intelligent overlay/modal/cookie/newsletter/backdrop/fixed-element detection
    var semanticDismissRe = /\b(close|dismiss|no\s+thanks|maybe\s+later|not\s+now|skip|reject(\s+all)?|decline|continue(\s+without|\s+reading|\s+to\s+site)?|got\s+it|accept(\s+all)?|agree|cancel)\b|^[×✕✖x]$/i;
    var attrDismissRe = /(close|dismiss|cancel|skip|reject|opt.?out|modal.?x|btn.?x)/i;
    var overlaySel = '[role="dialog"], [aria-modal="true"], dialog[open], [class*="cookie" i], [id*="cookie" i], [class*="consent" i], [id*="consent" i], [class*="modal" i], [id*="modal" i], [class*="newsletter" i], [id*="newsletter" i], [class*="popup" i], [id*="popup" i], [class*="overlay" i], [class*="backdrop" i], [class*="paywall" i], [class*="tp-modal" i], [class*="sp_message" i], [id*="onetrust" i], [class*="didomi" i]';

    var centerHit = document.elementFromPoint ? document.elementFromPoint(vw * 0.5, vh * 0.5) : null;
    var ovCandidates = [];
    var seenOv = [];
    function pushCandidate(el) {
      if (!el || el === document.body || el === document.documentElement) return;
      if (seenOv.indexOf(el) >= 0) return;
      seenOv.push(el);
      ovCandidates.push(el);
    }
    var matchedOv = document.querySelectorAll(overlaySel);
    for (var mi = 0; mi < matchedOv.length && mi < 40; mi++) pushCandidate(matchedOv[mi]);
    // Also detect fixed/sticky high z-index overlays and transparent backdrops
    var allFixed = document.querySelectorAll('div, section, aside, dialog, [style*="position"], [style*="z-index"]');
    for (var fi = 0; fi < allFixed.length && ovCandidates.length < 55; fi++) {
      var fel = allFixed[fi];
      if (!isRendered(fel)) continue;
      var fst = window.getComputedStyle(fel);
      if (!fst) continue;
      if (fst.position === 'fixed' || fst.position === 'sticky') {
        var fz = parseInt(fst.zIndex, 10) || 0;
        var fr = fel.getBoundingClientRect();
        var fcov = (Math.max(0, Math.min(vw, fr.right) - Math.max(0, fr.left)) * Math.max(0, Math.min(vh, fr.bottom) - Math.max(0, fr.top))) / Math.max(1, vw * vh);
        if ((fz >= 10 && fcov >= 0.14) || fcov >= 0.45) {
          pushCandidate(fel);
        }
      }
    }

    function parseZIndex(el) {
      var st = window.getComputedStyle(el);
      var z = st ? parseInt(st.zIndex, 10) : NaN;
      return isNaN(z) ? 0 : z;
    }

    function isLikelySvgClose(el, ovRect) {
      var svg = el.tagName.toLowerCase() === 'svg' ? el : (el.querySelector && el.querySelector('svg'));
      if (!svg) return false;
      var r = el.getBoundingClientRect();
      if (r.width < 12 || r.height < 12 || r.width > 96 || r.height > 96) return false;
      var ratio = r.width / Math.max(1, r.height);
      if (ratio < 0.45 || ratio > 2.2) return false;
      var hasShape = svg.querySelector('path, line, polyline, polygon, circle, use');
      if (!hasShape) return false;
      var nearRight = r.right >= ovRect.right - Math.max(90, ovRect.width * 0.25);
      var nearTop = r.top <= ovRect.top + Math.max(90, ovRect.height * 0.25);
      return nearRight && nearTop;
    }

    function inspectDismissControls(ov, ovRect, doc) {
      var found = [];
      var ctrlNodes = ov.querySelectorAll('button, a, [role="button"], [tabindex], svg, [class*="close" i], [data-dismiss], [data-testid*="close" i]');
      var limit = Math.min(ctrlNodes.length, 60);
      var seenCtrl = [];
      for (var ci = 0; ci < limit && found.length < 8; ci++) {
        var c = ctrlNodes[ci];
        if (!isRendered(c)) continue;
        // Skip raw svg if its parent button/link is already inspectable
        if (c.tagName.toLowerCase() === 'svg' && c.closest && c.closest('button, a, [role="button"]')) continue;
        if (seenCtrl.indexOf(c) >= 0) continue;
        seenCtrl.push(c);

        var cRect = c.getBoundingClientRect();
        if (cRect.width < 10 || cRect.height < 10) continue;
        var rawLabel = describeLabel(c, doc);
        var rawText = (c.innerText || c.textContent || '').replace(/\s+/g, ' ').trim().slice(0, 60);
        var combined = (rawLabel + ' ' + rawText).trim();
        var clsIdTest = ((typeof c.className === 'string' ? c.className : '') + ' ' + (c.id || '') + ' ' + (c.getAttribute('data-testid') || '') + ' ' + (c.getAttribute('data-dismiss') || '')).toLowerCase();
        var nearRight = cRect.right >= ovRect.right - Math.max(100, ovRect.width * 0.25);
        var nearTop = cRect.top <= ovRect.top + Math.max(100, ovRect.height * 0.25);
        var inCorner = nearRight && nearTop;

        var matchKind = '';
        var conf = 0;
        var isUnlabeledSvg = false;
        if (combined && semanticDismissRe.test(combined)) {
          matchKind = 'semantic';
          conf = /(close|dismiss|reject|no thanks|maybe later|not now|skip|decline)/i.test(combined) ? 0.95 : 0.85;
        } else if (attrDismissRe.test(clsIdTest)) {
          matchKind = 'attribute';
          conf = inCorner ? 0.86 : 0.75;
        } else if (isLikelySvgClose(c, ovRect)) {
          matchKind = 'svg_icon';
          isUnlabeledSvg = !rawText && (!rawLabel || rawLabel === 'icon-button' || rawLabel === 'close-button');
          conf = inCorner ? 0.72 : 0.52;
        } else if (rawText && /^(×|✕|✖|x)$/i.test(rawText)) {
          matchKind = 'text_fallback';
          conf = inCorner ? 0.88 : 0.7;
        }
        if (!matchKind) continue;

        var existingId = parseInt(c.getAttribute('data-sky-id') || '-1', 10);
        if (isNaN(existingId) || existingId <= 0) {
          c.setAttribute('data-sky-id', String(nextId));
          window.__skyElements[String(nextId)] = c;
          existingId = nextId;
          nextId++;
        }
        var cx = Math.max(0, Math.min(1, ((cRect.left + cRect.right) / 2) / Math.max(1, vw)));
        var cy = Math.max(0, Math.min(1, ((cRect.top + cRect.bottom) / 2) / Math.max(1, vh)));
        found.push({
          label: (rawLabel || rawText || (isUnlabeledSvg ? 'svg-close-icon' : 'close')).slice(0, 60),
          tag: c.tagName.toLowerCase(),
          role: c.getAttribute('role') || '',
          selector: buildSelector(c),
          elementId: existingId,
          matchKind: matchKind,
          confidence: conf,
          isUnlabeledSvg: isUnlabeledSvg,
          normX: Math.round(cx * 1000) / 1000,
          normY: Math.round(cy * 1000) / 1000,
          inCorner: inCorner
        });
      }
      found.sort(function(a, b) { return b.confidence - a.confidence; });
      return found;
    }

    var nextOvId = 1;
    for (var oi = 0; oi < ovCandidates.length && overlayInfos.length < 6; oi++) {
      var ov = ovCandidates[oi];
      if (!isRendered(ov)) continue;
      var ovRect = ov.getBoundingClientRect();
      if (ovRect.width < 120 || ovRect.height < 40) continue;
      var visW = Math.max(0, Math.min(vw, ovRect.right) - Math.max(0, ovRect.left));
      var visH = Math.max(0, Math.min(vh, ovRect.bottom) - Math.max(0, ovRect.top));
      var coverage = (visW * visH) / Math.max(1, vw * vh);
      if (coverage < 0.04) continue;

      var ovSt = window.getComputedStyle(ov);
      var ovPos = ovSt ? (ovSt.position || '') : '';
      var ovZ = parseZIndex(ov);
      var ovBg = ovSt ? (ovSt.backgroundColor || '') : '';
      var ovText = (ov.innerText || '').replace(/\s+/g, ' ').trim().slice(0, 110);
      var ovHint = ((ov.id || '') + ' ' + (typeof ov.className === 'string' ? ov.className : '') + ' ' + (ov.getAttribute('role') || '')).toLowerCase();
      var isBackdrop = (coverage >= 0.7 && ovText.length < 20) || (ovHint.indexOf('backdrop') >= 0 && ovText.length < 30);
      if (isBackdrop && ovBg === 'rgba(0, 0, 0, 0)' && ovZ <= 0) continue;

      var blocksCenter = !!(centerHit && (centerHit === ov || ov.contains(centerHit)));
      var controls = inspectDismissControls(ov, ovRect, document);
      var roleVal = ov.getAttribute('role') || '';
      var ariaModal = ov.getAttribute('aria-modal') === 'true';

      var kind = 'UNKNOWN';
      var combinedOv = (ovHint + ' ' + ovText.toLowerCase());
      if (isBackdrop) kind = 'BACKDROP';
      else if (/(cookie|consent|gdpr|onetrust|didomi|sp_message|qc-cmp|usercentrics|privacy.?choice)/.test(combinedOv)) kind = 'COOKIE_CONSENT';
      else if (/(paywall|subscriber.?only|membership.?required|unlock.?article)/.test(combinedOv)) kind = 'PAYWALL';
      else if (/(newsletter|subscribe|mailing.?list|email.?updates|sign.?up.?for|inbox)/.test(combinedOv)) kind = 'NEWSLETTER';
      else if (/(promo|offer|deal|discount|limited.?time|interstitial|ad-modal|piano|tp-modal)/.test(combinedOv)) kind = 'PROMOTIONAL';
      else if (roleVal === 'dialog' || ariaModal || ovHint.indexOf('modal') >= 0 || ovHint.indexOf('dialog') >= 0) kind = 'DIALOG';
      else if (ovPos === 'fixed' && coverage >= 0.45) kind = 'PROMOTIONAL';
      else if (ovPos === 'fixed') kind = 'FIXED_BANNER';
      else if (ovPos === 'sticky') kind = 'STICKY_HEADER';

      // Ignore regular sticky headers that don't block content and have low coverage
      if (kind === 'STICKY_HEADER' && coverage < 0.22 && !blocksCenter) continue;

      ov.setAttribute('data-sky-overlay-id', String(nextOvId));
      window.__skyOverlays[String(nextOvId)] = ov;
      if (ovText) overlays.push(ovText.slice(0, 90));
      overlayInfos.push({
        id: nextOvId,
        kind: kind,
        role: roleVal,
        ariaModal: ariaModal,
        containerSelector: buildSelector(ov),
        textPreview: ovText,
        zIndex: ovZ,
        position: ovPos,
        viewportCoverage: Math.round(coverage * 1000) / 1000,
        blocksCenter: blocksCenter,
        isBackdrop: isBackdrop,
        dismissControls: controls,
        left: Math.round(ovRect.left),
        top: Math.round(ovRect.top),
        right: Math.round(ovRect.right),
        bottom: Math.round(ovRect.bottom)
      });
      nextOvId++;
    }

    var rawText = '';
    if (document.body) {
      var ct = (document.contentType || '').toLowerCase();
      var preEl = document.body.children && document.body.children.length === 1 && document.body.children[0].tagName === 'PRE' ? document.body.children[0] : null;
      var bodyCandidate = (preEl ? (preEl.textContent || '') : (document.body.innerText || document.body.textContent || '')).trim();
      var isJsonBody = ct.indexOf('json') >= 0 || ct.indexOf('text/plain') >= 0 || (bodyCandidate.charAt(0) === '{' || bodyCandidate.charAt(0) === '[');
      if (isJsonBody) {
        rawText = bodyCandidate.slice(0, 12000);
      } else {
        rawText = bodyCandidate.replace(/\s+/g, ' ').trim().slice(0, 3800);
      }
    }

    return JSON.stringify({
      url: location.href || '',
      title: document.title || '',
      readyState: document.readyState || '',
      scrollX: Math.round(sx),
      scrollY: Math.round(sy),
      maxScrollX: Math.round(maxSx),
      maxScrollY: Math.round(maxSy),
      docWidth: Math.round(docW),
      docHeight: Math.round(docH),
      viewportWidth: Math.round(vw),
      viewportHeight: Math.round(vh),
      dpr: Math.round(dpr * 100) / 100,
      vvOffsetX: Math.round(vvOffsetX * 10) / 10,
      vvOffsetY: Math.round(vvOffsetY * 10) / 10,
      vvScale: Math.round(vvScale * 1000) / 1000,
      iframes: iframes,
      text: rawText,
      headings: headings,
      headingNodes: headingNodes,
      overlays: overlays,
      overlayInfos: overlayInfos,
      validationErrors: validationErrors,
      hasCanvas: hasCanvas,
      scrollContainers: scrollContainers,
      elements: elements,
      offscreenLinks: offscreenLinks
    });
  } catch (e) {
    return JSON.stringify({ url: location.href || '', title: document.title || '', readyState: '', iframes: [], text: '', headings: [], headingNodes: [], overlays: [], overlayInfos: [], validationErrors: [], hasCanvas: false, scrollContainers: [], elements: [], offscreenLinks: [] });
  }
})();
"""
    }
}
