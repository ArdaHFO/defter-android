package dev.defter.app.ink

import dev.defter.app.model.InkPoint
import dev.defter.app.model.ShapeKind
import dev.defter.app.model.StrokeElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class ShapeRecognizerTest {
    @Test
    fun recognizesLineStroke() {
        val points = (0..12).map { i ->
            val t = i / 12f
            InkPoint(20f + t * 200f, 50f + t * 60f + (if (i % 2 == 0) 1.5f else -1.5f))
        }
        val shape = ShapeRecognizer.recognize(StrokeElement(points = points))
        assertNotNull(shape)
        assertEquals(ShapeKind.LINE, shape!!.shape)
        assertEquals(20f, shape.startX, 0.01f)
        assertEquals(220f, shape.endX, 0.01f)
    }

    @Test
    fun recognizesArrowStroke() {
        val points = mutableListOf<InkPoint>()
        // Shaft from (20, 100) to (220, 100)
        for (i in 0..10) points.add(InkPoint(20f + i * 20f, 100f))
        // Upper barb back to (185, 72)
        points.add(InkPoint(202f, 86f))
        points.add(InkPoint(185f, 72f))
        // Return to tip and lower barb
        points.add(InkPoint(202f, 86f))
        points.add(InkPoint(220f, 100f))
        points.add(InkPoint(202f, 114f))
        points.add(InkPoint(185f, 128f))

        val shape = ShapeRecognizer.recognize(StrokeElement(points = points))
        assertNotNull(shape)
        assertEquals(ShapeKind.ARROW, shape!!.shape)
        assertEquals(20f, shape.startX, 0.01f)
        assertEquals(220f, shape.endX, 0.01f)
    }

    @Test
    fun recognizesRectangleStroke() {
        val points = mutableListOf<InkPoint>()
        fun addEdge(x0: Float, y0: Float, x1: Float, y1: Float) {
            for (i in 0 until 8) {
                val t = i / 8f
                points.add(InkPoint(x0 + (x1 - x0) * t, y0 + (y1 - y0) * t))
            }
        }
        addEdge(40f, 40f, 240f, 40f)
        addEdge(240f, 40f, 240f, 180f)
        addEdge(240f, 180f, 40f, 180f)
        addEdge(40f, 180f, 40f, 40f)
        points.add(InkPoint(42f, 42f))

        val shape = ShapeRecognizer.recognize(StrokeElement(points = points))
        assertNotNull(shape)
        assertEquals(ShapeKind.RECTANGLE, shape!!.shape)
        assertEquals(40f, shape.startX, 2f)
        assertEquals(240f, shape.endX, 2f)
    }

    @Test
    fun recognizesEllipseStroke() {
        val steps = 36
        val points = (0..steps).map { i ->
            val angle = 2.0 * PI * i / steps
            InkPoint(
                150f + (cos(angle) * 80.0).toFloat(),
                120f + (sin(angle) * 55.0).toFloat()
            )
        }
        val shape = ShapeRecognizer.recognize(StrokeElement(points = points))
        assertNotNull(shape)
        assertEquals(ShapeKind.ELLIPSE, shape!!.shape)
    }

    @Test
    fun rejectsShortStrokeAndCursiveHandwriting() {
        val shortStroke = StrokeElement(points = listOf(InkPoint(10f, 10f), InkPoint(18f, 12f)))
        assertNull(ShapeRecognizer.recognize(shortStroke))

        val cursive = (0..40).map { i ->
            val x = 20f + i * 6f
            val y = 100f + (sin(i * 0.9) * 28.0).toFloat()
            InkPoint(x, y)
        }
        assertNull(ShapeRecognizer.recognize(StrokeElement(points = cursive)))
    }
}
