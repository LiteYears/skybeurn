package de.baumann.browser.ai.browser

/**
 * Maintains per-tab navigation state, URL history stack, and scroll bookmarks
 * so ordinary document scrolling is never confused with browser history navigation.
 */
class TabNavigationTracker {

    data class TabNavState(
        val tabIndex: Int,
        val urlHistory: MutableList<String> = mutableListOf(),
        val historyCursor: Int = -1,
        val scrollBookmarks: MutableMap<String, Int> = mutableMapOf(),
        val lastScrollY: Int = 0,
        val previousScrollY: Int = 0,
        val lastActionWasScroll: Boolean = false,
        val hasScrolledOnCurrentPage: Boolean = false,
        val lastNavigationWasUrlChange: Boolean = false
    ) {
        val currentUrl: String
            get() = urlHistory.getOrNull(historyCursor).orEmpty()

        val canGoBackInTracker: Boolean
            get() = historyCursor > 0
    }

    data class BackNavigationDecision(
        val allowed: Boolean,
        val reason: String,
        val recommendedScrollY: Int? = null,
        val blockedByScroll: Boolean = false
    )

    private val tabs = mutableMapOf<Int, TabNavState>()

    fun stateFor(tabIndex: Int): TabNavState =
        tabs.getOrPut(tabIndex) { TabNavState(tabIndex = tabIndex) }

    fun reset() {
        tabs.clear()
    }

    fun recordNavigation(tabIndex: Int, newUrl: String) {
        if (newUrl.isBlank() || newUrl == "about:blank") return
        val current = stateFor(tabIndex)
        if (current.currentUrl == newUrl) {
            return
        }
        val trimmedHistory = if (current.historyCursor >= 0 && current.historyCursor < current.urlHistory.size - 1) {
            current.urlHistory.subList(0, current.historyCursor + 1).toMutableList()
        } else {
            current.urlHistory.toMutableList()
        }
        trimmedHistory.add(newUrl)
        while (trimmedHistory.size > 25) trimmedHistory.removeAt(0)
        tabs[tabIndex] = current.copy(
            urlHistory = trimmedHistory,
            historyCursor = trimmedHistory.lastIndex,
            lastScrollY = 0,
            previousScrollY = 0,
            lastActionWasScroll = false,
            hasScrolledOnCurrentPage = false,
            lastNavigationWasUrlChange = true
        )
    }

    fun recordScroll(tabIndex: Int, url: String, beforeY: Int, afterY: Int) {
        val current = stateFor(tabIndex)
        val bookmarks = current.scrollBookmarks.toMutableMap()
        if (url.isNotBlank()) {
            bookmarks[url] = beforeY
        }
        tabs[tabIndex] = current.copy(
            scrollBookmarks = bookmarks,
            previousScrollY = beforeY,
            lastScrollY = afterY,
            lastActionWasScroll = true,
            hasScrolledOnCurrentPage = true,
            lastNavigationWasUrlChange = false
        )
    }

    fun recordHistoryMove(tabIndex: Int, forward: Boolean, resultingUrl: String) {
        val current = stateFor(tabIndex)
        val nextCursor = if (forward) {
            (current.historyCursor + 1).coerceAtMost(current.urlHistory.lastIndex)
        } else {
            (current.historyCursor - 1).coerceAtLeast(0)
        }
        val updatedHistory = current.urlHistory.toMutableList()
        if (resultingUrl.isNotBlank() && nextCursor in updatedHistory.indices) {
            updatedHistory[nextCursor] = resultingUrl
        }
        tabs[tabIndex] = current.copy(
            urlHistory = updatedHistory,
            historyCursor = nextCursor,
            lastActionWasScroll = false,
            hasScrolledOnCurrentPage = false,
            lastNavigationWasUrlChange = true
        )
    }

    /**
     * Marks a real interactive non-scroll action (click/form input/key press).
     * Read-only inspection/wait actions MUST NOT call this so scroll recovery stays protected.
     */
    fun recordNonScrollAction(tabIndex: Int) {
        val current = stateFor(tabIndex)
        tabs[tabIndex] = current.copy(lastActionWasScroll = false)
    }

    fun popScrollBookmark(tabIndex: Int, url: String): Int? {
        val current = stateFor(tabIndex)
        return current.scrollBookmarks[url] ?: if (current.lastScrollY != current.previousScrollY) current.previousScrollY else null
    }

    fun removeTab(tabIndex: Int) {
        tabs.remove(tabIndex)
    }

    /**
     * Guards `GO_BACK` so it is never abused to recover from ordinary document scrolling.
     * Allows `GO_BACK` only when an actual browser navigation occurred and history exists.
     */
    fun canPerformGoBack(tabIndex: Int, webViewCanGoBack: Boolean): BackNavigationDecision {
        val state = stateFor(tabIndex)
        if (!webViewCanGoBack) {
            return BackNavigationDecision(
                allowed = false,
                reason = "No browser history available on tab #$tabIndex. Use `restore_scroll` or `scroll(direction='top')` instead of `go_back`.",
                recommendedScrollY = popScrollBookmark(tabIndex, state.currentUrl),
                blockedByScroll = state.hasScrolledOnCurrentPage
            )
        }
        if ((state.lastActionWasScroll || (state.hasScrolledOnCurrentPage && state.lastScrollY > 180)) &&
            !state.lastNavigationWasUrlChange
        ) {
            val prevY = popScrollBookmark(tabIndex, state.currentUrl) ?: 0
            return BackNavigationDecision(
                allowed = false,
                reason = "Refusing `go_back` to recover from document scrolling on tab #$tabIndex (current y=${state.lastScrollY}). Use `restore_scroll(scrollY=$prevY)` or `switch_tab` instead.",
                recommendedScrollY = prevY,
                blockedByScroll = true
            )
        }
        if (!state.canGoBackInTracker && state.urlHistory.size <= 1) {
            return BackNavigationDecision(
                allowed = false,
                reason = "No prior navigation recorded on tab #$tabIndex. Use `switch_tab` or `restore_scroll` instead of `go_back`.",
                recommendedScrollY = popScrollBookmark(tabIndex, state.currentUrl),
                blockedByScroll = state.hasScrolledOnCurrentPage
            )
        }
        return BackNavigationDecision(allowed = true, reason = "History navigation permitted")
    }
}
