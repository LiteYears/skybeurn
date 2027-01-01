package de.baumann.browser.ai.browser

import de.baumann.browser.ai.AgentAction
import de.baumann.browser.ai.BrowserOperation
import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.model.EscalationStrategy
import de.baumann.browser.ai.model.OverlayControl
import de.baumann.browser.ai.model.OverlayInfo
import de.baumann.browser.ai.model.OverlayKind

/**
 * Dedicated overlay/modal detection, classification, and resolution planner.
 *
 * Applies the explicit 7-step strategy escalation ladder without ever blindly
 * guessing close-button coordinates:
 * 1. ACCESSIBLE_ROLE_LOOKUP   - semantic aria-label/role/text close, reject, dismiss, continue
 * 2. DOM_OVERLAY_INSPECTION   - overlay container class/id/data-testid controls
 * 3. UNLABELED_SVG_INSPECTION - unlabeled icon-only SVG close buttons in dialog corners
 * 4. VISUAL_TARGETING         - OCR/visual match for a dismiss control (never blind guessing)
 * 5. KEYBOARD_OR_OUTSIDE_CLICK - Escape or backdrop click (bounded, verified)
 * 6. DIRECT_DOM_EXTRACTION    - read underlying article content directly from DOM
 * 7. ALTERNATIVE_SOURCE       - navigate to an alternative source
 */
class OverlayController {

    data class OverlayResolutionPlan(
        val overlay: OverlayInfo?,
        val strategy: EscalationStrategy,
        val action: AgentAction.Browser?,
        val control: OverlayControl? = null,
        val traceLines: List<String> = emptyList(),
        val explanation: String = ""
    )

    /**
     * Selects the highest-priority blocking overlay in the snapshot.
     */
    fun primaryBlockingOverlay(snapshot: DomSnapshot): OverlayInfo? {
        if (snapshot.overlayInfos.isEmpty()) return null
        return snapshot.overlayInfos
            .sortedWith(
                compareByDescending<OverlayInfo> { it.blocksCenter }
                    .thenByDescending { kindPriority(it.kind) }
                    .thenByDescending { it.viewportCoverage }
                    .thenByDescending { it.zIndex }
            )
            .firstOrNull { ov ->
                ov.blocksCenter ||
                    ov.viewportCoverage >= 0.25f ||
                    ov.kind in setOf(
                        OverlayKind.DIALOG,
                        OverlayKind.NEWSLETTER,
                        OverlayKind.COOKIE_CONSENT,
                        OverlayKind.PROMOTIONAL,
                        OverlayKind.PAYWALL
                    )
            }
    }

    /**
     * Builds the next untested dismissal or fallback plan for [overlay] (or the primary
     * blocking overlay in [snapshot]), strictly respecting [testedStrategies].
     */
    fun planResolution(
        snapshot: DomSnapshot,
        testedStrategies: Set<EscalationStrategy>,
        targetOverlayId: Int? = null,
        requestedGoal: String = ""
    ): OverlayResolutionPlan {
        val overlay = if (targetOverlayId != null) {
            snapshot.overlayInfos.firstOrNull { it.id == targetOverlayId }
        } else {
            primaryBlockingOverlay(snapshot)
        } ?: return OverlayResolutionPlan(
            overlay = null,
            strategy = EscalationStrategy.DIRECT_DOM_EXTRACTION,
            action = null,
            traceLines = listOf("[VERIFY] No blocking overlay detected."),
            explanation = "No active blocking overlay."
        )

        val traces = mutableListOf<String>()
        val kindLabel = overlay.kind.name.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }
        traces += "[OBSERVE] $kindLabel overlay detected."
        traces += "[INSPECT] Container identified (${overlay.containerSelector.ifBlank { "overlay#${overlay.id}" }}, z=${overlay.zIndex}, cov=${(overlay.viewportCoverage * 100).toInt()}%)."

        // Strategy 1: Accessible role/name lookup (close, dismiss, reject, decline, continue, no thanks)
        if (EscalationStrategy.ACCESSIBLE_ROLE_LOOKUP !in testedStrategies) {
            val semantic = overlay.dismissControls
                .filter { it.matchKind == "semantic" || it.matchKind == "text_fallback" }
                .maxByOrNull { it.confidence }
            if (semantic != null) {
                traces += "[INSPECT] Close control found in ${overlay.kind.name.lowercase()} ('${semantic.label}')."
                traces += "[ACTION] Dismiss ${overlay.kind.name.lowercase()} overlay via accessible control."
                val args = buildMap {
                    put("overlayId", overlay.id.toString())
                    put("strategy", "semantic")
                    if (semantic.elementId > 0) put("elementId", semantic.elementId.toString())
                    if (semantic.selector.isNotBlank()) put("selector", semantic.selector)
                    if (semantic.label.isNotBlank()) put("label", semantic.label)
                }
                return OverlayResolutionPlan(
                    overlay = overlay,
                    strategy = EscalationStrategy.ACCESSIBLE_ROLE_LOOKUP,
                    action = AgentAction.Browser(BrowserOperation.DISMISS_OVERLAY, args),
                    control = semantic,
                    traceLines = traces,
                    explanation = "Semantic dismiss control '${semantic.label}' found in overlay."
                )
            }
        }

        // Strategy 2: DOM inspection of overlay container (class/id/data-testid close controls)
        if (EscalationStrategy.DOM_OVERLAY_INSPECTION !in testedStrategies) {
            val attrCtrl = overlay.dismissControls
                .filter { it.matchKind == "attribute" }
                .maxByOrNull { it.confidence }
            if (attrCtrl != null) {
                traces += "[INSPECT] DOM close selector found in container ('${attrCtrl.selector.ifBlank { attrCtrl.label }}')."
                traces += "[ACTION] Dismiss ${overlay.kind.name.lowercase()} overlay via DOM inspection."
                val args = buildMap {
                    put("overlayId", overlay.id.toString())
                    put("strategy", "dom")
                    if (attrCtrl.elementId > 0) put("elementId", attrCtrl.elementId.toString())
                    if (attrCtrl.selector.isNotBlank()) put("selector", attrCtrl.selector)
                }
                return OverlayResolutionPlan(
                    overlay = overlay,
                    strategy = EscalationStrategy.DOM_OVERLAY_INSPECTION,
                    action = AgentAction.Browser(BrowserOperation.DISMISS_OVERLAY, args),
                    control = attrCtrl,
                    traceLines = traces,
                    explanation = "DOM attribute dismiss control found inside overlay container."
                )
            }
        }

        // Strategy 3: Unlabeled SVG / icon-only controls inside overlay container (prefer corner X icon)
        if (EscalationStrategy.UNLABELED_SVG_INSPECTION !in testedStrategies) {
            val svgCtrl = overlay.dismissControls
                .filter { it.isUnlabeledSvg || it.matchKind == "svg_icon" }
                .sortedWith(compareByDescending<OverlayControl> { it.inCorner }.thenByDescending { it.confidence })
                .firstOrNull()
            if (svgCtrl != null) {
                traces += "[INSPECT] Unlabeled SVG close button located${if (svgCtrl.inCorner) " in dialog corner" else ""}."
                traces += "[ACTION] Click SVG dismiss control inside overlay."
                val args = buildMap {
                    put("overlayId", overlay.id.toString())
                    put("strategy", "svg")
                    if (svgCtrl.elementId > 0) put("elementId", svgCtrl.elementId.toString())
                    if (svgCtrl.selector.isNotBlank()) put("selector", svgCtrl.selector)
                }
                return OverlayResolutionPlan(
                    overlay = overlay,
                    strategy = EscalationStrategy.UNLABELED_SVG_INSPECTION,
                    action = AgentAction.Browser(BrowserOperation.DISMISS_OVERLAY, args),
                    control = svgCtrl,
                    traceLines = traces,
                    explanation = "Unlabeled SVG icon dismiss button detected in overlay container."
                )
            }
        }

        // Strategy 4: Visual/OCR targeting ONLY when OCR actually located a dismiss token
        if (EscalationStrategy.VISUAL_TARGETING !in testedStrategies) {
            val ocrDismiss = snapshot.ocrRegions.firstOrNull { region ->
                DISMISS_REGEX.containsMatchIn(region.text.trim())
            }
            if (ocrDismiss != null) {
                traces += "[INSPECT] OCR located dismiss text '${ocrDismiss.text}' at (${"%.2f".format(ocrDismiss.normX)},${"%.2f".format(ocrDismiss.normY)})."
                traces += "[ACTION] Tap visually grounded dismiss target."
                return OverlayResolutionPlan(
                    overlay = overlay,
                    strategy = EscalationStrategy.VISUAL_TARGETING,
                    action = AgentAction.Browser(
                        BrowserOperation.CLICK_AT,
                        mapOf(
                            "x" to ocrDismiss.normX.toString(),
                            "y" to ocrDismiss.normY.toString(),
                            "label" to ocrDismiss.text.take(30)
                        )
                    ),
                    traceLines = traces,
                    explanation = "Visual OCR dismiss control '${ocrDismiss.text}' located."
                )
            }
        }

        // Strategy 5: Keyboard dismissal (Escape) or outside backdrop click — never repeated on same overlay state!
        if (EscalationStrategy.KEYBOARD_OR_OUTSIDE_CLICK !in testedStrategies && overlay.dismissible) {
            traces += "[ACTION] Dismiss overlay via Escape key / backdrop interaction."
            return OverlayResolutionPlan(
                overlay = overlay,
                strategy = EscalationStrategy.KEYBOARD_OR_OUTSIDE_CLICK,
                action = AgentAction.Browser(
                    BrowserOperation.DISMISS_OVERLAY,
                    mapOf("overlayId" to overlay.id.toString(), "strategy" to "escape")
                ),
                traceLines = traces,
                explanation = "No direct close button succeeded; attempting single Escape/outside-click dismissal."
            )
        }

        // Strategy 6: Extract underlying content directly from DOM (bypassing undismissible overlay)
        if (EscalationStrategy.DIRECT_DOM_EXTRACTION !in testedStrategies) {
            traces += "[INSPECT] Overlay has no remaining dismissal control; extracting underlying DOM content."
            traces += "[ACTION] Extract underlying page content directly."
            val args = buildMap {
                if (requestedGoal.isNotBlank()) put("query", requestedGoal.take(120))
            }
            return OverlayResolutionPlan(
                overlay = overlay,
                strategy = EscalationStrategy.DIRECT_DOM_EXTRACTION,
                action = AgentAction.Browser(BrowserOperation.EXTRACT_CONTENT, args),
                traceLines = traces,
                explanation = "Overlay could not be dismissed; switching to direct DOM extraction."
            )
        }

        // Strategy 7: Alternative source recommendation
        traces += "[STATE] All local overlay strategies exhausted; recommend alternative source."
        return OverlayResolutionPlan(
            overlay = overlay,
            strategy = EscalationStrategy.ALTERNATIVE_SOURCE,
            action = null,
            traceLines = traces,
            explanation = "Overlay blocks interaction and all local dismissal/extraction strategies were exhausted. Navigate to an alternative source or call ask_user."
        )
    }

    fun availableStrategies(
        overlay: OverlayInfo?,
        testedStrategies: Set<EscalationStrategy>,
        hasOcrDismiss: Boolean = false
    ): List<EscalationStrategy> {
        if (overlay == null) return emptyList()
        return EscalationStrategy.entries.filter { strat ->
            if (strat in testedStrategies) return@filter false
            when (strat) {
                EscalationStrategy.ACCESSIBLE_ROLE_LOOKUP ->
                    overlay.dismissControls.any { it.matchKind == "semantic" || it.matchKind == "text_fallback" }
                EscalationStrategy.DOM_OVERLAY_INSPECTION ->
                    overlay.dismissControls.any { it.matchKind == "attribute" }
                EscalationStrategy.UNLABELED_SVG_INSPECTION ->
                    overlay.dismissControls.any { it.isUnlabeledSvg || it.matchKind == "svg_icon" }
                EscalationStrategy.VISUAL_TARGETING -> hasOcrDismiss
                EscalationStrategy.KEYBOARD_OR_OUTSIDE_CLICK -> overlay.dismissible
                EscalationStrategy.DIRECT_DOM_EXTRACTION -> true
                EscalationStrategy.ALTERNATIVE_SOURCE -> true
            }
        }
    }

    companion object {
        val DISMISS_REGEX = Regex(
            """^(?:close|dismiss|no\s+thanks|maybe\s+later|not\s+now|skip|reject(?:\s+all)?|decline|continue(?:\s+without|\s+reading|\s+to\s+site)?|got\s+it|ok|accept(?:\s+all)?|agree|×|✕|✖|x)$""",
            RegexOption.IGNORE_CASE
        )

        private fun kindPriority(kind: OverlayKind): Int = when (kind) {
            OverlayKind.NEWSLETTER -> 9
            OverlayKind.PROMOTIONAL -> 8
            OverlayKind.DIALOG -> 7
            OverlayKind.COOKIE_CONSENT -> 6
            OverlayKind.PAYWALL -> 5
            OverlayKind.FIXED_BANNER -> 4
            OverlayKind.BACKDROP -> 3
            OverlayKind.STICKY_HEADER -> 1
            OverlayKind.UNKNOWN -> 2
        }

        fun classifyOverlayKind(
            role: String,
            ariaModal: Boolean,
            selectorHint: String,
            text: String,
            isBackdrop: Boolean,
            position: String,
            viewportCoverage: Float
        ): OverlayKind {
            val hint = selectorHint.lowercase()
            val t = text.lowercase()
            return when {
                isBackdrop -> OverlayKind.BACKDROP
                Regex("""(cookie|consent|gdpr|onetrust|didomi|sp_message|qc-cmp|usercentrics|privacy.?choice)""").containsMatchIn("$hint $t") ->
                    OverlayKind.COOKIE_CONSENT
                Regex("""(paywall|subscriber.?only|membership.?required|unlock.?article)""").containsMatchIn("$hint $t") ->
                    OverlayKind.PAYWALL
                Regex("""(newsletter|subscribe|mailing.?list|email.?updates|sign.?up.?for|get.?the.?best.?tech|inbox)""").containsMatchIn("$hint $t") ->
                    OverlayKind.NEWSLETTER
                Regex("""(promo|offer|deal|discount|black.?friday|cyber.?monday|limited.?time|interstitial|ad-modal|piano|tp-modal)""").containsMatchIn("$hint $t") ->
                    OverlayKind.PROMOTIONAL
                role.equals("dialog", ignoreCase = true) || ariaModal || hint.contains("modal") || hint.contains("dialog") ->
                    OverlayKind.DIALOG
                position == "fixed" && viewportCoverage >= 0.45f -> OverlayKind.PROMOTIONAL
                position == "fixed" -> OverlayKind.FIXED_BANNER
                position == "sticky" -> OverlayKind.STICKY_HEADER
                else -> OverlayKind.UNKNOWN
            }
        }
    }
}
