package dev.defter.app.ink

import android.graphics.*
import dev.defter.app.model.StrokeElement
import kotlin.math.ceil
import kotlin.math.sqrt

/** Only stable quadratics enter the transparent overlay. The moving end is drawn separately. */
internal class LiveStrokeRaster(private val maxPixels: Double = 4_000_000.0) {
    private var bitmap: Bitmap? = null
    private var targetCanvas: Canvas? = null
    private val region = Rect()
    private val scratchClip = Rect()
    private val scratchRectF = RectF()
    private var factor = 0f
    private var strokeId: String? = null
    private var rendered = 0
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    internal var segmentsRendered = 0; private set

    fun draw(canvas: Canvas, stroke: StrokeElement, scale: Float) {
        if (!canvas.getClipBounds(scratchClip)) return
        val pixels = scratchClip.width().toDouble() * scratchClip.height() * scale * scale
        val nextFactor = scale * if (pixels > maxPixels) sqrt(maxPixels / pixels).toFloat() else 1f
        val changedRegion = bitmap == null || scratchClip != region || nextFactor != factor
        if (changedRegion) {
            region.set(scratchClip); factor = nextFactor
            val created = Bitmap.createBitmap(ceil(region.width() * factor).toInt().coerceAtLeast(1),
                ceil(region.height() * factor).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            bitmap = created
            targetCanvas = Canvas(created)
        }
        val target = bitmap ?: return
        val drawCanvas = targetCanvas ?: Canvas(target).also { targetCanvas = it }
        if (changedRegion || stroke.id != strokeId || stroke.points.size - 1 < rendered) {
            target.eraseColor(Color.TRANSPARENT); rendered = 0; strokeId = stroke.id
        }
        val saved = drawCanvas.save()
        drawCanvas.scale(factor, factor); drawCanvas.translate(-region.left.toFloat(), -region.top.toFloat())
        PageRenderer.drawPenRange(drawCanvas, stroke, rendered + 1, stroke.points.size, false)
        drawCanvas.restoreToCount(saved)
        segmentsRendered += (stroke.points.size - 1 - rendered).coerceAtLeast(0)
        rendered = (stroke.points.size - 1).coerceAtLeast(0)
        scratchRectF.set(region)
        canvas.drawBitmap(target, null, scratchRectF, paint)
        if (stroke.points.size == 1) PageRenderer.drawElement(canvas, stroke, emptyMap())
        else PageRenderer.drawPenRange(canvas, stroke, stroke.points.size, stroke.points.size, true)
    }

    fun clear() { bitmap = null; targetCanvas = null; strokeId = null; rendered = 0 }
}
