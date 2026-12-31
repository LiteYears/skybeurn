package de.baumann.browser.ai

import de.baumann.browser.ai.model.DomElement
import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.model.OffscreenLink
import org.junit.Assert.assertTrue
import org.junit.Test

class DomSnapshotPromptTest {

    @Test
    fun toPromptSummary_includesOffscreenLinksAndScrollStatus() {
        val snap = DomSnapshot(
            url = "https://huggingface.co/",
            title = "Hugging Face",
            scrollY = 518,
            maxScrollY = 518,
            viewportWidth = 390,
            viewportHeight = 844,
            elements = listOf(
                DomElement(
                    id = 1,
                    tag = "button",
                    role = "",
                    label = "menu-button",
                    text = "",
                    href = "",
                    inputType = "",
                    selector = "button",
                    disabled = false,
                    isSensitive = false,
                    left = 340f, top = 12f, right = 380f, bottom = 52f
                )
            ),
            offscreenLinks = listOf(
                OffscreenLink(label = "Sign Up", href = "https://huggingface.co/join", tag = "a")
            )
        )

        val text = snap.toPromptSummary()
        assertTrue(text.contains("AT BOTTOM (100%)"))
        assertTrue(text.contains("menu-button"))
        assertTrue(text.contains("[OFFSCREEN]"))
        assertTrue(text.contains("https://huggingface.co/join"))
    }
}
