package de.baumann.browser.ai.browser

import android.webkit.WebView
import de.baumann.browser.ai.model.DomElement
import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.model.HeadingNode
import de.baumann.browser.ai.model.InvalidationReason
import de.baumann.browser.ai.model.OcrRegion
import de.baumann.browser.ai.model.OverlayInfo
import de.baumann.browser.ai.model.ScrollContainer
import de.baumann.browser.ai.vision.VisionOcrEngine

/**
 * Canonical browser-state synchronization layer.
 *
 * Maintains separate, revisioned representations of:
 * - Current DOM / accessibility tree ([DomTreeState])
 * - Current viewport and visible elements ([ViewportState])
 * - Scroll position and document dimensions ([ScrollState])
 * - Active tab and navigation URL ([TabNavigationState])
 * - Overlay, dialog, and popup state ([OverlayState])
 * - Observation timestamp, revision, and invalidation metadata ([ObservationMeta])
 *
 * Snapshots are invalidated immediately after navigation, scrolling, clicking,
 * typing, key presses, modal transitions, and tab switches so the planner never
 * acts on stale DOM or viewport assumptions.
 */
class BrowserStateSynchronizer(
    private val staleTimeoutMs: Long = 1200L,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    data class ObservationMeta(
        val revision: Long = 0L,
        val capturedAt: Long = 0L,
        val invalidated: Boolean = true,
        val invalidationReason: InvalidationReason = InvalidationReason.INITIAL
    )

    data class DomTreeState(
        val visibleText: String = "",
        val headings: List<HeadingNode> = emptyList(),
        val validationErrors: List<String> = emptyList(),
        val hasCanvas: Boolean = false,
        val readyState: String = "",
        val revision: Long = 0L
    )

    data class ViewportState(
        val width: Int = 0,
        val height: Int = 0,
        val visibleElements: List<DomElement> = emptyList(),
        val ocrRegions: List<OcrRegion> = emptyList(),
        val ocrKey: String = "",
        val revision: Long = 0L
    )

    data class ScrollState(
        val scrollX: Int = 0,
        val scrollY: Int = 0,
        val maxScrollX: Int = 0,
        val maxScrollY: Int = 0,
        val docWidth: Int = 0,
        val docHeight: Int = 0,
        val containers: List<ScrollContainer> = emptyList(),
        val revision: Long = 0L
    )

    data class TabNavigationState(
        val activeTabIndex: Int = 0,
        val tabCount: Int = 1,
        val url: String = "",
        val title: String = "",
        val revision: Long = 0L
    )

    data class OverlayState(
        val overlays: List<OverlayInfo> = emptyList(),
        val legacySummaries: List<String> = emptyList(),
        val fingerprint: String = "",
        val revision: Long = 0L
    ) {
        val hasBlockingOverlay: Boolean
            get() = overlays.any { it.blocksCenter || it.viewportCoverage >= 0.35f } ||
                overlays.isNotEmpty() || legacySummaries.isNotEmpty()
    }

    data class SynchronizedBrowserState(
        val meta: ObservationMeta = ObservationMeta(),
        val domTree: DomTreeState = DomTreeState(),
        val viewport: ViewportState = ViewportState(),
        val scroll: ScrollState = ScrollState(),
        val navigation: TabNavigationState = TabNavigationState(),
        val overlay: OverlayState = OverlayState(),
        val snapshot: DomSnapshot = DomSnapshot(stale = true, invalidationReason = InvalidationReason.INITIAL.name)
    ) {
        val isFresh: Boolean
            get() = !meta.invalidated && meta.revision > 0L

        fun toShortSummary(): String {
            val ovSummary = when {
                overlay.overlays.isNotEmpty() -> "${overlay.overlays.size} overlay(s) [${overlay.overlays.joinToString(",") { it.kind.name }}]"
                overlay.legacySummaries.isNotEmpty() -> "${overlay.legacySummaries.size} overlay(s)"
                else -> "no overlays"
            }
            return "rev=${meta.revision} url=${navigation.url.ifBlank { "blank" }} " +
                "scroll=${scroll.scrollY}/${scroll.maxScrollY} doc=${scroll.docWidth}x${scroll.docHeight} " +
                "elems=${viewport.visibleElements.size} $ovSummary"
        }
    }

    @Volatile
    private var revisionCounter: Long = 0L

    @Volatile
    private var state: SynchronizedBrowserState = SynchronizedBrowserState()

    val current: SynchronizedBrowserState
        get() = state

    fun isStale(nowMs: Long = clock()): Boolean {
        val currentMeta = state.meta
        return currentMeta.invalidated ||
            currentMeta.revision == 0L ||
            (nowMs - currentMeta.capturedAt) >= staleTimeoutMs
    }

    /**
     * Marks the cached browser state as stale so the next observation must refresh
     * from the live WebView DOM rather than reusing old viewport/element data.
     */
    fun invalidate(reason: InvalidationReason) {
        val prev = state
        state = prev.copy(
            meta = prev.meta.copy(
                invalidated = true,
                invalidationReason = reason
            ),
            snapshot = prev.snapshot.copy(
                stale = true,
                invalidationReason = reason.name
            )
        )
    }

    /**
     * Commits a freshly captured [DomSnapshot] into the separate synchronized
     * state layers with a monotonically increasing revision.
     */
    fun commitSnapshot(
        raw: DomSnapshot,
        tabIndex: Int = 0,
        tabCount: Int = 1,
        ocrRegions: List<OcrRegion>? = null,
        ocrKey: String = ""
    ): SynchronizedBrowserState {
        val nextRev = ++revisionCounter
        val now = clock()
        val resolvedOcr = ocrRegions ?: if (ocrKey.isNotEmpty() && ocrKey == state.viewport.ocrKey && !state.meta.invalidated) {
            state.viewport.ocrRegions
        } else {
            emptyList()
        }

        val enriched = raw.copy(
            revision = nextRev,
            capturedAt = now,
            activeTabIndex = tabIndex,
            tabCount = tabCount,
            ocrRegions = resolvedOcr,
            stale = false,
            invalidationReason = ""
        )

        val domState = DomTreeState(
            visibleText = enriched.visibleText,
            headings = enriched.headingNodes,
            validationErrors = enriched.validationErrors,
            hasCanvas = enriched.hasCanvas,
            readyState = enriched.readyState,
            revision = nextRev
        )
        val viewportState = ViewportState(
            width = enriched.viewportWidth,
            height = enriched.viewportHeight,
            visibleElements = enriched.elements,
            ocrRegions = resolvedOcr,
            ocrKey = ocrKey,
            revision = nextRev
        )
        val scrollState = ScrollState(
            scrollX = enriched.scrollX,
            scrollY = enriched.scrollY,
            maxScrollX = enriched.maxScrollX,
            maxScrollY = enriched.maxScrollY,
            docWidth = enriched.docWidth,
            docHeight = enriched.docHeight,
            containers = enriched.scrollContainers,
            revision = nextRev
        )
        val navState = TabNavigationState(
            activeTabIndex = tabIndex,
            tabCount = tabCount,
            url = enriched.url,
            title = enriched.title,
            revision = nextRev
        )
        val overlayState = OverlayState(
            overlays = enriched.overlayInfos,
            legacySummaries = enriched.overlays,
            fingerprint = enriched.overlayFingerprint,
            revision = nextRev
        )

        val next = SynchronizedBrowserState(
            meta = ObservationMeta(
                revision = nextRev,
                capturedAt = now,
                invalidated = false,
                invalidationReason = InvalidationReason.INITIAL
            ),
            domTree = domState,
            viewport = viewportState,
            scroll = scrollState,
            navigation = navState,
            overlay = overlayState,
            snapshot = enriched
        )
        state = next
        return next
    }

    /**
     * Observes the live WebView if stale or forced, syncing tab metadata and
     * optional OCR grounding without ever reusing an invalidated snapshot.
     */
    suspend fun refresh(
        webView: WebView?,
        tabBridge: BrowserTabBridge?,
        domObserver: DomObserver,
        force: Boolean = false,
        ocrEngine: VisionOcrEngine? = null,
        allowOcr: Boolean = false,
        ocrNeeded: (DomSnapshot) -> Boolean = { false }
    ): SynchronizedBrowserState {
        val now = clock()
        if (!force && !isStale(now)) {
            val snap = state.snapshot
            if (allowOcr && ocrEngine != null && snap.ocrRegions.isEmpty() && ocrNeeded(snap)) {
                val key = ocrCacheKey(snap)
                val regions = ocrEngine.scanViewport(webView)
                return commitSnapshot(
                    raw = snap,
                    tabIndex = state.navigation.activeTabIndex,
                    tabCount = state.navigation.tabCount,
                    ocrRegions = regions,
                    ocrKey = key
                )
            }
            return state
        }

        val tabs = runCatching { tabBridge?.listTabs().orEmpty() }.getOrDefault(emptyList())
        val activeIndex = tabs.firstOrNull { it.isActive }?.index ?: 0
        val tabCount = tabs.size.coerceAtLeast(1)

        val observed = domObserver.observe(webView)
        val liveCalibration = if (webView != null) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                val loc = IntArray(2)
                webView.getLocationInWindow(loc)
                observed.calibration.copy(
                    webViewWidthPx = webView.width,
                    webViewHeightPx = webView.height,
                    windowOffsetX = loc[0],
                    windowOffsetY = loc[1]
                )
            }
        } else {
            observed.calibration
        }

        val hasCachedOcr = state.viewport.ocrRegions.isNotEmpty() &&
            observed.url.substringBefore('#') == state.navigation.url.substringBefore('#')
        val shouldCaptureVisual = allowOcr &&
            ocrEngine != null &&
            webView != null &&
            (hasCachedOcr || ocrNeeded(observed))
        val visualSig = if (shouldCaptureVisual) {
            runCatching { ocrEngine!!.captureVisualSignature(webView) }.getOrNull()
        } else null

        val needsHybridFallback = observed.elements.size <= 5 || observed.hasInaccessibleIframe || observed.hasCanvas
        val a11yTargets = if (webView != null && needsHybridFallback) {
            runCatching { AccessibilityTreeInspector.inspect(webView) }.getOrDefault(emptyList())
        } else emptyList()

        val raw = observed.copy(
            calibration = liveCalibration,
            accessibilityTargets = a11yTargets,
            visualSignature = visualSig
        )

        val ocrKey = ocrCacheKey(raw)
        val sameExactViewport = raw.url == state.navigation.url &&
            kotlin.math.abs(raw.scrollY - state.scroll.scrollY) < 20 &&
            kotlin.math.abs(raw.scrollX - state.scroll.scrollX) < 20 &&
            kotlin.math.abs(raw.docHeight - state.scroll.docHeight) < 40 &&
            raw.overlayFingerprint == state.overlay.fingerprint
        val visualChanged = !sameExactViewport &&
            visualSig != null && state.snapshot.visualSignature != null &&
            de.baumann.browser.ai.vision.VisualDeltaVerifier.compare(
                state.snapshot.visualSignature,
                visualSig
            )?.significant == true
        val reuseOcr = !visualChanged &&
            ocrKey == state.viewport.ocrKey &&
            raw.overlayFingerprint == state.overlay.fingerprint &&
            raw.url == state.navigation.url &&
            state.viewport.ocrRegions.isNotEmpty()

        val regions = when {
            !allowOcr || ocrEngine == null -> emptyList()
            reuseOcr -> state.viewport.ocrRegions
            ocrNeeded(raw) -> ocrEngine.scanViewport(webView)
            else -> emptyList()
        }

        return commitSnapshot(
            raw = raw,
            tabIndex = activeIndex,
            tabCount = tabCount,
            ocrRegions = regions,
            ocrKey = if (regions.isNotEmpty()) ocrKey else ""
        )
    }

    /**
     * Checks whether a cached snapshot is safe to represent the current viewport.
     */
    fun getFreshSnapshotOrNull(nowMs: Long = clock()): DomSnapshot? {
        return if (isStale(nowMs)) null else state.snapshot
    }

    companion object {
        fun ocrCacheKey(snapshot: DomSnapshot): String =
            "${snapshot.url}|${snapshot.scrollX / 80}|${snapshot.scrollY / 80}|${snapshot.viewportWidth}x${snapshot.viewportHeight}|${snapshot.overlayFingerprint.hashCode()}"

        fun hasMateriallyChanged(before: DomSnapshot, after: DomSnapshot): Boolean {
            if (before.url != after.url) return true
            if (before.overlayFingerprint != after.overlayFingerprint) return true
            if (before.overlays.size != after.overlays.size) return true
            if (kotlin.math.abs(after.scrollY - before.scrollY) >= 24) return true
            if (kotlin.math.abs(after.scrollX - before.scrollX) >= 24) return true
            if (kotlin.math.abs(after.docHeight - before.docHeight) >= 40) return true
            if (after.elements.size != before.elements.size) return true
            if (after.elements.map { it.stateFlags } != before.elements.map { it.stateFlags }) return true
            if (after.visibleText.replace(Regex("\\s+"), " ").trim() !=
                before.visibleText.replace(Regex("\\s+"), " ").trim()
            ) return true
            return false
        }

        fun didOverlayDisappear(before: DomSnapshot, after: DomSnapshot, targetOverlayId: Int? = null): Boolean {
            if (targetOverlayId != null && before.overlayInfos.any { it.id == targetOverlayId }) {
                val targetBefore = before.overlayInfos.first { it.id == targetOverlayId }
                val stillPresent = after.overlayInfos.any { it.fingerprint == targetBefore.fingerprint }
                if (!stillPresent) return true
                if (targetBefore.blocksCenter && after.overlayInfos.none { it.fingerprint == targetBefore.fingerprint && it.blocksCenter }) {
                    return true
                }
                return false
            }
            if (before.overlayInfos.isNotEmpty()) {
                return after.overlayInfos.size < before.overlayInfos.size ||
                    before.blockingOverlays.size > after.blockingOverlays.size
            }
            return after.overlays.size < before.overlays.size
        }
    }
}
