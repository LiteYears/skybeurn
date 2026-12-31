package de.baumann.browser.ai.vision

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.Base64
import android.webkit.WebView
import de.baumann.browser.ai.model.DomElement
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/**
 * Captures viewport screenshots and overlays numbered Set-of-Mark (SoM) bounding
 * boxes to ground multimodal vision-language models against live DOM elements.
 */
class VisionEngine {

    data class CaptureResult(
        val dataUrl: String,
        val width: Int,
        val height: Int,
        val annotatedElementCount: Int
    )

    suspend fun captureAnnotatedScreenshot(
        webView: WebView?,
        elements: List<DomElement> = emptyList(),
        viewportWidth: Int = 0,
        viewportHeight: Int = 0,
        maxDimension: Int = 1024,
        jpegQuality: Int = 72
    ): CaptureResult? {
        if (webView == null) return null
        return withContext(Dispatchers.Main.immediate) {
            val viewW = webView.width
            val viewH = webView.height
            if (viewW <= 0 || viewH <= 0) return@withContext null

            val scale = minOf(1.0f, maxDimension.toFloat() / maxOf(viewW, viewH).toFloat())
            val outW = (viewW * scale).toInt().coerceAtLeast(1)
            val outH = (viewH * scale).toInt().coerceAtLeast(1)

            val bitmap = runCatching {
                Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            }.getOrNull() ?: return@withContext null

            val canvas = Canvas(bitmap)
            canvas.save()
            canvas.scale(scale, scale)
            webView.draw(canvas)
            canvas.restore()

            val annotated = if (elements.isNotEmpty() && viewportWidth > 0 && viewportHeight > 0) {
                drawElementMarks(canvas, elements, outW.toFloat() / viewportWidth, outH.toFloat() / viewportHeight)
            } else {
                0
            }

            val bytes = ByteArrayOutputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(30, 95), out)
                out.toByteArray()
            }
            bitmap.recycle()

            val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            CaptureResult(
                dataUrl = "data:image/jpeg;base64,$base64",
                width = outW,
                height = outH,
                annotatedElementCount = annotated
            )
        }
    }

    private fun drawElementMarks(
        canvas: Canvas,
        elements: List<DomElement>,
        scaleX: Float,
        scaleY: Float
    ): Int {
        val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.5f
            color = Color.parseColor("#0EA5E9")
        }
        val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#0284C7")
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 20f
            isFakeBoldText = true
        }

        var count = 0
        elements.take(50).forEach { el ->
            val rect = RectF(
                el.left * scaleX,
                el.top * scaleY,
                el.right * scaleX,
                el.bottom * scaleY
            )
            if (rect.width() < 4f || rect.height() < 4f) return@forEach
            canvas.drawRect(rect, boxPaint)
            val tag = el.id.toString()
            val textW = textPaint.measureText(tag)
            val badgeRect = RectF(
                rect.left.coerceAtLeast(0f),
                (rect.top - 24f).coerceAtLeast(0f),
                rect.left.coerceAtLeast(0f) + textW + 12f,
                (rect.top - 24f).coerceAtLeast(0f) + 24f
            )
            canvas.drawRoundRect(badgeRect, 6f, 6f, labelBgPaint)
            canvas.drawText(tag, badgeRect.left + 6f, badgeRect.bottom - 6f, textPaint)
            count++
        }
        return count
    }
}
