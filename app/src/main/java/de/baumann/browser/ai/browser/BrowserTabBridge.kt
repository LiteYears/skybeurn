package de.baumann.browser.ai.browser

import android.webkit.WebView
import de.baumann.browser.ai.model.TabSummary

/**
 * Weakly-coupled bridge allowing the SkyBrowser AI Agent to interact with
 * the active WebView and browser tabs without leaking Activity references.
 */
interface BrowserTabBridge {
    fun activeWebView(): WebView?
    fun listTabs(): List<TabSummary>
    fun openNewTab(url: String?, foreground: Boolean): Boolean
    fun switchToTab(index: Int): Boolean
    fun closeTab(index: Int?): Boolean
}
