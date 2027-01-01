package de.baumann.browser.ai

import de.baumann.browser.ai.browser.BrowserStateSynchronizer
import de.baumann.browser.ai.model.DomElement
import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.model.OcrRegion
import de.baumann.browser.ai.vision.OcrPostProcessor
import de.baumann.browser.ai.vision.RawOcrLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrPostProcessorTest {

    @Test
    fun process_preservesSingleCharDismissTokensAndDropsNoise() {
        val raw = listOf(
            RawOcrLine("×", 0.90f, 0.08f, 0.95f, 0.12f, confidence = 0.78f),
            RawOcrLine("X", 0.90f, 0.20f, 0.94f, 0.24f, confidence = 0.25f),
            RawOcrLine("✕", 0.88f, 0.30f, 0.93f, 0.34f, confidence = 0.65f),
            RawOcrLine("---", 0.10f, 0.40f, 0.50f, 0.42f, confidence = 0.90f),
            RawOcrLine("a", 0.10f, 0.50f, 0.13f, 0.52f, confidence = 0.90f),
            RawOcrLine("garbled", 0.20f, 0.60f, 0.40f, 0.63f, confidence = 0.18f),
            RawOcrLine("$299", 0.30f, 0.70f, 0.45f, 0.74f, confidence = 0.24f),
            RawOcrLine("  |Subscribe now|  ", 0.20f, 0.80f, 0.60f, 0.85f, confidence = -1f)
        )

        val result = OcrPostProcessor.process(raw)
        val texts = result.map { it.text }
        assertTrue(texts.contains("×"))
        assertTrue(texts.contains("X"))
        assertTrue(texts.contains("✕"))
        assertTrue(texts.contains("$299"))
        assertTrue(texts.contains("Subscribe now"))
        assertFalse(texts.contains("---"))
        assertFalse(texts.contains("a"))
        assertFalse(texts.contains("garbled"))
        assertTrue(result.first { it.text == "×" }.isActionable)
        assertTrue(result.first { it.text == "$299" }.isActionable)
    }

    @Test
    fun mergePasses_deduplicatesOverlapAndKeepsHigherConfidence() {
        val pass1 = listOf(
            OcrRegion("Accept All", normX = 0.75f, normY = 0.82f, left = 0.65f, top = 0.79f, right = 0.85f, bottom = 0.85f, confidence = 0.52f, isActionable = true)
        )
        val pass2 = listOf(
            OcrRegion("Accept All", normX = 0.755f, normY = 0.822f, left = 0.655f, top = 0.792f, right = 0.855f, bottom = 0.852f, confidence = 0.93f, isActionable = true),
            OcrRegion("Reject", normX = 0.25f, normY = 0.82f, left = 0.18f, top = 0.79f, right = 0.32f, bottom = 0.85f, confidence = 0.88f, isActionable = true)
        )

        val merged = OcrPostProcessor.mergePasses(pass1, pass2)
        assertEquals(2, merged.size)
        val accept = merged.first { it.text == "Accept All" }
        assertEquals(0.93f, accept.confidence, 0.001f)
        assertEquals("Reject", merged[0].text)
        assertEquals("Accept All", merged[1].text)
    }

    @Test
    fun sortReadingOrder_clustersSameRowAcrossOldFivePercentBoundary() {
        // Old (normY * 20).toInt() split 0.048 (bucket 0) and 0.054 (bucket 1) onto different lines!
        val regions = listOf(
            OcrRegion("Right", normX = 0.75f, normY = 0.048f, left = 0.65f, top = 0.03f, right = 0.85f, bottom = 0.066f),
            OcrRegion("Left", normX = 0.20f, normY = 0.054f, left = 0.10f, top = 0.036f, right = 0.30f, bottom = 0.072f),
            OcrRegion("Below", normX = 0.20f, normY = 0.20f, left = 0.10f, top = 0.18f, right = 0.30f, bottom = 0.22f)
        )

        val sorted = OcrPostProcessor.sortReadingOrder(regions)
        assertEquals(listOf("Left", "Right", "Below"), sorted.map { it.text })
    }

    @Test
    fun filterByQuery_ranksExactPhraseAndTokenMatches() {
        val regions = listOf(
            OcrRegion("Battery life overview", 0.3f, 0.2f, 0.1f, 0.18f, 0.5f, 0.22f),
            OcrRegion("5000 mAh Battery", 0.3f, 0.4f, 0.1f, 0.38f, 0.5f, 0.42f, isActionable = true),
            OcrRegion("Battery", 0.3f, 0.6f, 0.1f, 0.58f, 0.5f, 0.62f)
        )

        val exact = OcrPostProcessor.filterByQuery(regions, "Battery")
        assertEquals("Battery", exact.first().text)

        val spec = OcrPostProcessor.filterByQuery(regions, "5000 battery")
        assertEquals("5000 mAh Battery", spec.first().text)
    }

    @Test
    fun selectForPrompt_removesRedundantDomDuplicatesButKeepsDismissAndCanvasText() {
        val dom = listOf(
            DomElement(
                id = 1,
                tag = "button",
                role = "button",
                text = "Sign In",
                label = "Sign In",
                href = "",
                inputType = "",
                selector = "#signin",
                disabled = false,
                isSensitive = false,
                left = 720f,
                top = 180f,
                right = 920f,
                bottom = 260f,
                normX = 0.80f,
                normY = 0.10f
            )
        )
        val ocr = listOf(
            OcrRegion("Sign In", normX = 0.80f, normY = 0.10f, left = 0.72f, top = 0.08f, right = 0.88f, bottom = 0.12f, isActionable = false),
            OcrRegion("×", normX = 0.92f, normY = 0.08f, left = 0.90f, top = 0.06f, right = 0.94f, bottom = 0.10f, isActionable = true),
            OcrRegion("Canvas Chart Q4", normX = 0.40f, normY = 0.50f, left = 0.20f, top = 0.48f, right = 0.60f, bottom = 0.52f, isActionable = false)
        )

        val selected = OcrPostProcessor.selectForPrompt(ocr, dom, maxCount = 10)
        val texts = selected.map { it.text }
        assertFalse(texts.contains("Sign In"))
        assertTrue(texts.contains("×"))
        assertTrue(texts.contains("Canvas Chart Q4"))
    }

    @Test
    fun ocrCacheKey_invalidatesOnHorizontalScrollAndViewportResize() {
        val base = DomSnapshot(url = "https://example.com", scrollX = 0, scrollY = 100, viewportWidth = 1080, viewportHeight = 2400)
        val scrolledX = base.copy(scrollX = 240)
        val rotated = base.copy(viewportWidth = 2400, viewportHeight = 1080)

        assertNotEquals(BrowserStateSynchronizer.ocrCacheKey(base), BrowserStateSynchronizer.ocrCacheKey(scrolledX))
        assertNotEquals(BrowserStateSynchronizer.ocrCacheKey(base), BrowserStateSynchronizer.ocrCacheKey(rotated))
    }
}
