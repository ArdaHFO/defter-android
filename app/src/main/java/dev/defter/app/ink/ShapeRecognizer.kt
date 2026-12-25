package dev.defter.app.ink

import dev.defter.app.model.InkPoint
import dev.defter.app.model.ShapeElement
import dev.defter.app.model.ShapeKind
import dev.defter.app.model.StrokeElement
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure Kotlin geometric recognizer that converts a single high-confidence freehand stroke
 * into a clean [ShapeElement] ([ShapeKind.LINE], [ShapeKind.ARROW], [ShapeKind.RECTANGLE],
 * or [ShapeKind.ELLIPSE]). Returns null for ordinary handwriting, cursive, or short strokes.
 */
object ShapeRecognizer {
    fun recognize(stroke: StrokeElement): ShapeElement? {
        val points = stroke.points
        if (points.size < 2) return null

        var minX = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var pathLength = 0f

        for (i in points.indices) {
            val p = points[i]
            if (!p.x.isFinite() || !p.y.isFinite()) return null
            if (p.x < minX) minX = p.x
            if (p.x > maxX) maxX = p.x
            if (p.y < minY) minY = p.y
            if (p.y > maxY) maxY = p.y
            if (i > 0) {
                val prev = points[i - 1]
                pathLength += hypot(p.x - prev.x, p.y - prev.y)
            }
        }

        val boxW = maxX - minX
        val boxH = maxY - minY
        val maxDim = max(boxW, boxH)
        if (pathLength < 24f || maxDim < 20f) return null

        val first = points.first()
        val last = points.last()
        val startToEnd = hypot(last.x - first.x, last.y - first.y)
        val closed = startToEnd <= maxDim * 0.28f + stroke.width * 2f ||
            (pathLength > 0f && startToEnd / pathLength < 0.22f)

        // 1. Line detection
        if (!closed && startToEnd >= 24f) {
            val straightness = startToEnd / pathLength
            if (straightness >= 0.92f) {
                val maxPerp = maxPerpendicularDistance(points, 0, points.lastIndex)
                if (maxPerp <= max(6f, startToEnd * 0.06f)) {
                    return ShapeElement(
                        shape = ShapeKind.LINE,
                        startX = first.x,
                        startY = first.y,
                        endX = last.x,
                        endY = last.y,
                        color = stroke.color,
                        width = stroke.width
                    )
                }
            }

            // 2. Single-stroke arrow detection (shaft + angled barb/return head)
            recognizeArrow(stroke, points, pathLength)?.let { return it }
            return null
        }

        // 3. Closed shapes (rectangle vs ellipse)
        if (!closed || boxW < 20f || boxH < 20f || pathLength < 60f) return null
        val aspect = min(boxW, boxH) / max(boxW, boxH)
        if (aspect < 0.15f) return null

        val cx = (minX + maxX) * 0.5f
        val cy = (minY + maxY) * 0.5f
        val rx = boxW * 0.5f
        val ry = boxH * 0.5f

        // Reject multi-loop scribbles / cursive words by checking total angular sweep around centroid.
        var totalAbsAngle = 0.0
        var prevAngle = atan2((points[0].y - cy).toDouble(), (points[0].x - cx).toDouble())
        for (i in 1 until points.size) {
            val angle = atan2((points[i].y - cy).toDouble(), (points[i].x - cx).toDouble())
            var delta = angle - prevAngle
            while (delta > PI) delta -= 2.0 * PI
            while (delta < -PI) delta += 2.0 * PI
            totalAbsAngle += abs(delta)
            prevAngle = angle
        }
        val expectedSweep = 2.0 * PI
        if (totalAbsAngle < expectedSweep * 0.78 || totalAbsAngle > expectedSweep * 1.45) return null

        var ellipseErrSum = 0f
        var ellipseMaxErr = 0f
        var rectErrSum = 0f
        var rectMaxErr = 0f
        val minHalf = min(rx, ry)
        val cornerFlags = BooleanArray(4)

        for (p in points) {
            val nx = (p.x - cx) / rx
            val ny = (p.y - cy) / ry
            val r = hypot(nx, ny)
            val eErr = abs(r - 1f)
            ellipseErrSum += eErr
            if (eErr > ellipseMaxErr) ellipseMaxErr = eErr

            val edgeDist = min(
                min(abs(p.x - minX), abs(p.x - maxX)),
                min(abs(p.y - minY), abs(p.y - maxY))
            )
            val rErr = edgeDist / minHalf
            rectErrSum += rErr
            if (rErr > rectMaxErr) rectMaxErr = rErr

            if (abs(nx) >= 0.72f && abs(ny) >= 0.72f && r >= 1.12f) {
                val quadrant = (if (nx > 0f) 1 else 0) + (if (ny > 0f) 2 else 0)
                cornerFlags[quadrant] = true
            }
        }

        val count = points.size.toFloat()
        val ellipseMae = ellipseErrSum / count
        val rectMae = rectErrSum / count
        val cornersHit = cornerFlags.count { it }

        val rectPerimeter = 2f * (boxW + boxH)
        val hTerm = sqrt(((3f * rx + ry) * (rx + 3f * ry)).toDouble()).toFloat()
        val ellipsePerimeter = (PI * (3f * (rx + ry) - hTerm)).toFloat()

        val looksLikeRect = cornersHit >= 3 &&
            rectMae <= 0.16f &&
            rectMaxErr <= 0.36f &&
            pathLength in (rectPerimeter * 0.75f)..(rectPerimeter * 1.28f) &&
            rectMae <= ellipseMae * 0.95f

        val looksLikeEllipse = ellipseMae <= 0.18f &&
            ellipseMaxErr <= 0.36f &&
            pathLength in (ellipsePerimeter * 0.75f)..(ellipsePerimeter * 1.28f)

        return when {
            looksLikeRect -> ShapeElement(
                shape = ShapeKind.RECTANGLE,
                startX = minX,
                startY = minY,
                endX = maxX,
                endY = maxY,
                color = stroke.color,
                width = stroke.width
            )
            looksLikeEllipse -> ShapeElement(
                shape = ShapeKind.ELLIPSE,
                startX = minX,
                startY = minY,
                endX = maxX,
                endY = maxY,
                color = stroke.color,
                width = stroke.width
            )
            else -> null
        }
    }

    private fun recognizeArrow(
        stroke: StrokeElement,
        points: List<InkPoint>,
        totalLength: Float
    ): ShapeElement? {
        if (points.size < 4 || totalLength < 42f) return null
        val first = points.first()
        var tipIndex = 0
        var maxDist = 0f
        for (i in 1 until points.size) {
            val d = hypot(points[i].x - first.x, points[i].y - first.y)
            if (d > maxDist) {
                maxDist = d
                tipIndex = i
            }
        }
        // Tip cannot be at the very start or the very end (there must be a barb after the tip).
        if (tipIndex < 1 || tipIndex >= points.lastIndex || maxDist < 30f) return null

        val tip = points[tipIndex]
        val shaftLen = segmentPathLength(points, 0, tipIndex)
        if (shaftLen <= 0f || maxDist / shaftLen < 0.90f) return null
        if (maxPerpendicularDistance(points, 0, tipIndex) > max(7f, maxDist * 0.08f)) return null

        val tailPathLen = segmentPathLength(points, tipIndex, points.lastIndex)
        if (tailPathLen < maxDist * 0.12f || tailPathLen > maxDist * 1.15f) return null

        var maxTailDist = 0f
        val shaftUx = (tip.x - first.x) / maxDist
        val shaftUy = (tip.y - first.y) / maxDist
        var sawBackwardBarb = false

        for (i in tipIndex + 1 until points.size) {
            val dx = points[i].x - tip.x
            val dy = points[i].y - tip.y
            val dist = hypot(dx, dy)
            if (dist > maxTailDist) maxTailDist = dist
            if (dist >= maxDist * 0.08f) {
                val cosAngle = (dx * shaftUx + dy * shaftUy) / dist
                if (cosAngle < -0.15f) sawBackwardBarb = true
            }
        }

        if (!sawBackwardBarb || maxTailDist < maxDist * 0.10f || maxTailDist > maxDist * 0.55f) return null

        return ShapeElement(
            shape = ShapeKind.ARROW,
            startX = first.x,
            startY = first.y,
            endX = tip.x,
            endY = tip.y,
            color = stroke.color,
            width = stroke.width
        )
    }

    private fun segmentPathLength(points: List<InkPoint>, start: Int, end: Int): Float {
        var sum = 0f
        for (i in start + 1..end) {
            sum += hypot(points[i].x - points[i - 1].x, points[i].y - points[i - 1].y)
        }
        return sum
    }

    private fun maxPerpendicularDistance(points: List<InkPoint>, start: Int, end: Int): Float {
        val a = points[start]
        val b = points[end]
        val dx = b.x - a.x
        val dy = b.y - a.y
        val len = hypot(dx, dy)
        if (len <= 0.0001f) return 0f
        var maxDist = 0f
        for (i in start + 1 until end) {
            val p = points[i]
            val dist = abs((p.x - a.x) * dy - (p.y - a.y) * dx) / len
            if (dist > maxDist) maxDist = dist
        }
        return maxDist
    }
}
