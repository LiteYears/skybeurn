package de.baumann.browser.ai.vision

import android.graphics.Bitmap
import android.graphics.Canvas
import android.webkit.WebView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import de.baumann.browser.ai.model.OcrRegion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Fast on-device OCR grounding powered by Google ML Kit Text Recognition.
 * Extracts visible text lines with normalized viewport coordinates (0..1) so
 * SkyBrowser AI can read and click canvas UIs, image buttons, or overlaid text
 * even when standard DOM inspection is incomplete.
 */
class VisionOcrEngine {

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    suspend fun scanViewport(
        webView: WebView?,
        maxDimension: Int = 1080,
        maxRegions: Int = 45,
        timeoutMs: Long = 2800L
    ): List<OcrRegion> {
        if (webView == null) return emptyList()
        val captured = withContext(Dispatchers.Main.immediate) {
            val vw = webView.width
            val vh = webView.height
            if (vw <= 0 || vh <= 0) return@withContext null

            val scale = minOf(1.0f, maxDimension.toFloat() / maxOf(vw, vh).toFloat())
            val outW = (vw * scale).toInt().coerceAtLeast(1)
            val outH = (vh * scale).toInt().coerceAtLeast(1)
            val bitmap = runCatching {
                Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            }.getOrNull() ?: return@withContext null

            val canvas = Canvas(bitmap)
            canvas.save()
            canvas.scale(scale, scale)
            webView.draw(canvas)
            canvas.restore()
            Triple(bitmap, outW.toFloat(), outH.toFloat())
        } ?: return emptyList()

        val (bitmap, bmpW, bmpH) = captured
        return try {
            withTimeoutOrNull(timeoutMs) {
                recognizeBitmap(bitmap, bmpW, bmpH, maxRegions)
            } ?: emptyList()
        } finally {
            bitmap.recycle()
        }
    }

    private suspend fun recognizeBitmap(
        bitmap: Bitmap,
        bmpW: Float,
        bmpH: Float,
        maxRegions: Int
    ): List<OcrRegion> = suspendCancellableCoroutine { cont ->
        val image = InputImage.fromBitmap(bitmap, 0)
        recognizer.process(image)
            .addOnSuccessListener { result ->
                if (!cont.isActive) return@addOnSuccessListener
                val regions = ArrayList<OcrRegion>()
                for (block in result.textBlocks) {
                    for (line in block.lines) {
                        val text = line.text.replace(Regex("\\s+"), " ").trim()
                        if (text.length < 2) continue
                        val box = line.boundingBox ?: continue
                        val cx = ((box.left + box.right) / 2f / bmpW).coerceIn(0f, 1f)
                        val cy = ((box.top + box.bottom) / 2f / bmpH).coerceIn(0f, 1f)
                        regions.add(
                            OcrRegion(
                                text = text.take(80),
                                normX = cx,
                                normY = cy,
                                left = box.left.toFloat() / bmpW,
                                top = box.top.toFloat() / bmpH,
                                right = box.right.toFloat() / bmpW,
                                bottom = box.bottom.toFloat() / bmpH
                            )
                        )
                    }
                }
                val sorted = regions
                    .sortedWith(compareBy({ (it.normY * 20).toInt() }, { it.normX }))
                    .take(maxRegions)
                cont.resume(sorted)
            }
            .addOnFailureListener {
                if (cont.isActive) cont.resume(emptyList())
            }
    }
}
