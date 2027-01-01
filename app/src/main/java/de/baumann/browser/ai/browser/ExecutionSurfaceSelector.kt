package de.baumann.browser.ai.browser

import de.baumann.browser.ai.AgentAction
import de.baumann.browser.ai.BrowserOperation
import de.baumann.browser.ai.model.AgentConfig
import de.baumann.browser.ai.model.DomSnapshot

/**
 * Browser execution surface. Native Android WebView is ALWAYS the primary engine;
 * Remote Playwright is strictly an optional secondary fallback for difficult sites
 * and external cross-origin frames.
 */
enum class ExecutionSurface {
    NATIVE_WEBVIEW,
    REMOTE_PLAYWRIGHT
}

data class SurfaceSelection(
    val surface: ExecutionSurface,
    val reason: String
)

/**
 * Pure, deterministic routing policy that keeps Android WebView primary and
 * escalates individual actions/pages to an optional remote Playwright bridge
 * only when hard native WebView limitations block progress.
 */
object ExecutionSurfaceSelector {

    private val neverRemoteOperations = setOf(
        BrowserOperation.FILL_VAULT_CREDENTIAL,
        BrowserOperation.LIST_TABS,
        BrowserOperation.SWITCH_TAB,
        BrowserOperation.CLOSE_TAB,
        BrowserOperation.OCR_SCREEN,
        BrowserOperation.CAPTURE_SCREENSHOT,
        BrowserOperation.RECORD_PRODUCT_SPEC,
        BrowserOperation.GET_RESEARCH_STATUS
    )

    fun selectSurface(
        action: AgentAction.Browser,
        snapshot: DomSnapshot,
        config: AgentConfig,
        crossOriginFailureCount: Int = 0,
        nativeScrollExhausted: Boolean = false
    ): SurfaceSelection {
        // Security invariant: credentials and local-only operations NEVER leave the device.
        if (action.operation in neverRemoteOperations) {
            return SurfaceSelection(ExecutionSurface.NATIVE_WEBVIEW, "local_only_operation")
        }

        if (!config.remotePlaywrightEnabled || config.remotePlaywrightEndpoint.isBlank()) {
            return SurfaceSelection(ExecutionSurface.NATIVE_WEBVIEW, "remote_playwright_disabled")
        }

        val explicitRemote = action.arguments["surface"]?.equals("remote_playwright", ignoreCase = true) == true
        if (explicitRemote) {
            return SurfaceSelection(ExecutionSurface.REMOTE_PLAYWRIGHT, "explicit_remote_surface")
        }

        if (!config.remotePlaywrightAutoEscalate) {
            return SurfaceSelection(ExecutionSurface.NATIVE_WEBVIEW, "auto_escalate_disabled")
        }

        // Escalate only for hard native WebView limitations.
        if (snapshot.dominantInaccessibleIframe != null) {
            val frame = snapshot.dominantInaccessibleIframe!!
            return SurfaceSelection(
                ExecutionSurface.REMOTE_PLAYWRIGHT,
                "dominant_cross_origin_iframe:${frame.origin.ifBlank { frame.id }}"
            )
        }

        if (crossOriginFailureCount >= 2) {
            return SurfaceSelection(
                ExecutionSurface.REMOTE_PLAYWRIGHT,
                "repeated_cross_origin_failures:$crossOriginFailureCount"
            )
        }

        if (nativeScrollExhausted && action.operation == BrowserOperation.SCROLL) {
            return SurfaceSelection(
                ExecutionSurface.REMOTE_PLAYWRIGHT,
                "native_scroll_strategies_exhausted"
            )
        }

        return SurfaceSelection(ExecutionSurface.NATIVE_WEBVIEW, "native_primary")
    }
}
