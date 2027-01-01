package de.baumann.browser.ai.vision

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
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
 * High-accuracy on-device OCR grounding powered by Google ML Kit Text Recognition.
 *
 * Key upgrades over basic `webView.draw(canvas)` scanning:
 * - Captures hardware-accelerated layers (`<canvas>`, composited iframes, overlays) via [PixelCopy]
 *   with safe fallback to software [WebView.draw].
 * - Higher capture resolution (`1600px` default, `1920px` high-accuracy mode) so small prices,
 *   table cells, and dismiss labels stay legible.
 * - Adaptive second pass with grayscale contrast boost (and automatic inversion for dark-mode pages)
 *   when initial results are sparse or `highAccuracy = true`.
 * - Confidence filtering, single-char dismiss symbol preservation (`X`, `×`, `✕`), deduplication,
 *   and row-clustered reading order via [OcrPostProcessor].
 */
class VisionOcrEngine {

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    suspend fun scanViewport(
        webView: WebView?,
        maxDimension: Int = 1600,
        maxRegions: Int = 50,
        timeoutMs: Long = 3500L,
        highAccuracy: Boolean = false
    ): List<OcrRegion> {
        if (webView == null) return emptyList()
        val captured = captureWebViewBitmap(webView, maxDimension) ?: return emptyList()
        val (bitmap, bmpW, bmpH) = captured

        return try {
            withTimeoutOrNull(timeoutMs) {
                val primaryRaw = recognizeRawLines(bitmap, bmpW, bmpH)
                val primaryRegions = OcrPostProcessor.process(
                    rawLines = primaryRaw,
                    maxRegions = maxRegions,
                    minConfidence = 0.35f
                )

                val sparseThreshold = if (highAccuracy) 6 else 3
                val shouldRunEnhancedPass = highAccuracy || primaryRegions.size < sparseThreshold
                if (!shouldRunEnhancedPass) {
                    return@withTimeoutOrNull primaryRegions
                }

                val isDarkBackground = isLikelyDarkBackground(bitmap)
                val enhanced = createContrastEnhancedBitmap(bitmap, invertForDarkMode = isDarkBackground)
                if (enhanced != null) {
                    try {
                        val secondaryRaw = recognizeRawLines(enhanced, bmpW, bmpH)
                        val secondaryRegions = OcrPostProcessor.process(
                            rawLines = secondaryRaw,
                            maxRegions = maxRegions,
                            minConfidence = 0.30f
                        )
                        OcrPostProcessor.mergePasses(
                            primary = primaryRegions,
                            secondary = secondaryRegions,
                            maxRegions = maxRegions
                        )
                    } finally {
                        if (!enhanced.isRecycled) enhanced.recycle()
                    }
                } else {
                    primaryRegions
                }
            } ?: emptyList()
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    /**
     * Captures a compact downsampled visual fingerprint (`24x24` grid) in milliseconds
     * without running ML Kit OCR — used to verify local/global visual state changes
     * inside cross-origin iframes and canvas interfaces.
     */
    suspend fun captureVisualSignature(
        webView: WebView?,
        gridSize: Int = VisualDeltaVerifier.DEFAULT_GRID
    ): VisualSignature? {
        if (webView == null) return null
        val captured = captureWebViewBitmap(webView, maxDimension = 360) ?: return null
        val (bitmap, _, _) = captured
        return try {
            val n = gridSize.coerceIn(8, 48)
            val w = bitmap.width
            val h = bitmap.height
            if (w <= 0 || h <= 0) return null
            val cells = IntArray(n * n)
            for (y in 0 until n) {
                val py = ((y + 0.5f) * h / n).toInt().coerceIn(0, h - 1)
                for (x in 0 until n) {
                    val px = ((x + 0.5f) * w / n).toInt().coerceIn(0, w - 1)
                    cells[y * n + x] = bitmap.getPixel(px, py)
                }
            }
            VisualSignature(n, cells)
        } catch (_: Throwable) {
            null
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    fun close() {
        runCatching { recognizer.close() }
    }

    private suspend fun captureWebViewBitmap(
        webView: WebView,
        maxDimension: Int
    ): Triple<Bitmap, Float, Float>? {
        val metrics = withContext(Dispatchers.Main.immediate) {
            val vw = webView.width
            val vh = webView.height
            if (vw <= 0 || vh <= 0) return@withContext null
            val scale = minOf(1.0f, maxDimension.toFloat() / maxOf(vw, vh).toFloat())
            val outW = (vw * scale).toInt().coerceAtLeast(1)
            val outH = (vh * scale).toInt().coerceAtLeast(1)
            val loc = IntArray(2)
            webView.getLocationInWindow(loc)
            val activity = findActivity(webView.context)
            CaptureTarget(vw, vh, outW, outH, scale, Rect(loc[0], loc[1], loc[0] + vw, loc[1] + vh), activity)
        } ?: return null

        val bitmap = runCatching {
            Bitmap.createBitmap(metrics.outW, metrics.outH, Bitmap.Config.ARGB_8888)
        }.getOrNull() ?: return null

        // Try hardware-accurate PixelCopy first (API 26+, minSdk is 29).
        val copied = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && metrics.activity?.window != null) {
            val pixelCopyOk = withTimeoutOrNull(700L) {
                requestPixelCopy(metrics.activity.window, metrics.windowRect, bitmap)
            } == true
            pixelCopyOk && !isLikelyBlankBitmap(bitmap)
        } else {
            false
        }

        if (!copied) {
            val drew = withContext(Dispatchers.Main.immediate) {
                runCatching {
                    bitmap.eraseColor(Color.WHITE)
                    val canvas = Canvas(bitmap)
                    canvas.save()
                    canvas.scale(metrics.scale, metrics.scale)
                    webView.draw(canvas)
                    canvas.restore()
                    true
                }.getOrDefault(false)
            }
            if (!drew) {
                bitmap.recycle()
                return null
            }
        }
        return Triple(bitmap, metrics.outW.toFloat(), metrics.outH.toFloat())
    }

    private suspend fun requestPixelCopy(
        window: android.view.Window,
        srcRect: Rect,
        dest: Bitmap
    ): Boolean = suspendCancellableCoroutine { cont ->
        runCatching {
            PixelCopy.request(
                window,
                srcRect,
                dest,
                { result ->
                    if (cont.isActive) {
                        cont.resume(result == PixelCopy.SUCCESS)
                    }
                },
                Handler(Looper.getMainLooper())
            )
        }.onFailure {
            if (cont.isActive) cont.resume(false)
        }
    }

    private suspend fun recognizeRawLines(
        bitmap: Bitmap,
        bmpW: Float,
        bmpH: Float
    ): List<RawOcrLine> = suspendCancellableCoroutine { cont ->
        val image = InputImage.fromBitmap(bitmap, 0)
        recognizer.process(image)
            .addOnSuccessListener { result ->
                if (!cont.isActive) return@addOnSuccessListener
                val lines = ArrayList<RawOcrLine>()
                for (block in result.textBlocks) {
                    for (line in block.lines) {
                        val box = line.boundingBox ?: continue
                        val confidence = runCatching { line.confidence }.getOrDefault(-1f)
                        lines.add(
                            RawOcrLine(
                                text = line.text,
                                left = box.left.toFloat() / bmpW,
                                top = box.top.toFloat() / bmpH,
                                right = box.right.toFloat() / bmpW,
                                bottom = box.bottom.toFloat() / bmpH,
                                confidence = confidence
                            )
                        )
                    }
                }
                cont.resume(lines)
            }
            .addOnFailureListener {
                if (cont.isActive) cont.resume(emptyList())
            }
    }

    private fun createContrastEnhancedBitmap(
        source: Bitmap,
        invertForDarkMode: Boolean
    ): Bitmap? {
        return runCatching {
            val out = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            val grayscale = ColorMatrix().apply { setSaturation(0f) }

            val contrast = 1.45f
            val brightness = -24f
            val contrastMatrix = if (invertForDarkMode) {
                ColorMatrix(
                    floatArrayOf(
                        -contrast, 0f, 0f, 0f, 255f + brightness,
                        0f, -contrast, 0f, 0f, 255f + brightness,
                        0f, 0f, -contrast, 0f, 255f + brightness,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
            } else {
                ColorMatrix(
                    floatArrayOf(
                        contrast, 0f, 0f, 0f, brightness,
                        0f, contrast, 0f, 0f, brightness,
                        0f, 0f, contrast, 0f, brightness,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
            }
            grayscale.postConcat(contrastMatrix)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                colorFilter = ColorMatrixColorFilter(grayscale)
            }
            canvas.drawBitmap(source, 0f, 0f, paint)
            out
        }.getOrNull()
    }

    private fun isLikelyBlankBitmap(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 4 || h <= 4) return true
        val sampleCols = 6
        val sampleRows = 8
        var firstColor: Int? = null
        var differentCount = 0
        for (r in 1..sampleRows) {
            val y = (h * r / (sampleRows + 1)).coerceIn(0, h - 1)
            for (c in 1..sampleCols) {
                val x = (w * c / (sampleCols + 1)).coerceIn(0, w - 1)
                val px = bitmap.getPixel(x, y)
                if (firstColor == null) {
                    firstColor = px
                } else if (px != firstColor) {
                    differentCount++
                    if (differentCount >= 3) return false
                }
            }
        }
        return true
    }

    private fun isLikelyDarkBackground(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 4 || h <= 4) return false
        var sum = 0.0
        var samples = 0
        val cols = 5
        val rows = 7
        for (r in 1..rows) {
            val y = (h * r / (rows + 1)).coerceIn(0, h - 1)
            for (c in 1..cols) {
                val x = (w * c / (cols + 1)).coerceIn(0, w - 1)
                val px = bitmap.getPixel(x, y)
                val lum = 0.299 * Color.red(px) + 0.587 * Color.green(px) + 0.114 * Color.blue(px)
                sum += lum
                samples++
            }
        }
        return samples > 0 && (sum / samples) < 92.0
    }

    private fun findActivity(context: Context?): Activity? {
        var ctx = context
        var depth = 0
        while (ctx is ContextWrapper && depth < 10) {
            if (ctx is Activity) return ctx
            ctx = ctx.baseContext
            depth++
        }
        return null
    }

    private data class CaptureTarget(
        val viewW: Int,
        val viewH: Int,
        val outW: Int,
        val outH: Int,
        val scale: Float,
        val windowRect: Rect,
        val activity: Activity?
    )
}
