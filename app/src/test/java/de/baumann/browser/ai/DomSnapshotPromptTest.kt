package de.baumann.browser.ai

import de.baumann.browser.ai.model.DomElement
import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.model.OcrRegion
import de.baumann.browser.ai.model.OffscreenLink
import org.junit.Assert.assertTrue
import org.junit.Test

class DomSnapshotPromptTest {

    @Test
    fun toPromptSummary_includesOffscreenLinksScrollStatusAndOcr() {
        val snap = DomSnapshot(
            url = "https://huggingface.co/",
            title = "Hugging Face",
            scrollY = 518,
            maxScrollY = 518,
            viewportWidth = 390,
            viewportHeight = 844,
            headings = listOf("H1: The AI community building the future"),
            overlays = listOf("Cookie consent dialog"),
            hasCanvas = true,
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
                    left = 340f, top = 12f, right = 380f, bottom = 52f,
                    normX = 0.92f, normY = 0.04f, occluded = true
                )
            ),
            offscreenLinks = listOf(
                OffscreenLink(label = "Sign Up", href = "https://huggingface.co/join", tag = "a")
            ),
            ocrRegions = listOf(
                OcrRegion(text = "Sign Up", normX = 0.82f, normY = 0.11f)
            )
        )

        val text = snap.toPromptSummary()
        assertTrue(text.contains("AT BOTTOM (100%)"))
        assertTrue(text.contains("ACTIVE OVERLAYS"))
        assertTrue(text.contains("Cookie consent dialog"))
        assertTrue(text.contains("Page structure (headings)"))
        assertTrue(text.contains("[COVERED]"))
        assertTrue(text.contains("menu-button"))
        assertTrue(text.contains("[OCR]"))
        assertTrue(text.contains("Sign Up"))
        assertTrue(text.contains("[OFFSCREEN]"))
        assertTrue(text.contains("https://huggingface.co/join"))
    }
}
