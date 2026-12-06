package com.graphite.app.feature.workspace.geometry

import androidx.compose.ui.geometry.Offset
import com.graphite.app.feature.workspace.model.InkPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class FreehandShapeRecognizerTest {

    private fun pts(vararg pairs: Pair<Float, Float>): List<InkPoint> {
        return pairs.mapIndexed { idx, (x, y) ->
            InkPoint(x = x, y = y, pressure = 0.6f, timestamp = idx * 10L)
        }
    }

    @Test
    fun recognizesStraightLineAndSupportsAngleAdjustment() {
        val raw = (0..20).map { i ->
            val t = i / 20f
            val x = 100f + t * 300f
            val y = 200f + sin(t * PI.toFloat()) * 6f
            InkPoint(x, y, 0.5f, i * 10L)
        }
        val snapped = FreehandShapeRecognizer.recognize(raw)
        assertNotNull(snapped)
        assertEquals(RecognizedShapeKind.LINE, snapped!!.kind)
        assertEquals(2, snapped.vertices.size)
        assertTrue(snapped.label.contains("Line"))

        // Adjust endpoint vertically (angle ~90 deg while keeping start anchored)
        val rotated = snapped.adjustWithPointer(Offset(101f, 520f))
        assertEquals(100f, rotated.vertices.first().x, 1f)
        assertEquals(200f, rotated.vertices.first().y, 1f)
        assertEquals(100f, rotated.vertices.last().x, 1.5f) // snapped cleanly to 90 deg vertical!
        assertTrue(rotated.label.contains("90°"))
    }

    @Test
    fun recognizesCircleAndScalesCleanly() {
        val cx = 400f
        val cy = 400f
        val r = 120f
        val raw = (0..48).map { step ->
            val rad = step * (2.0 * PI / 48.0)
            val jitterR = r + (if (step % 2 == 0) 3f else -3f)
            InkPoint((cx + jitterR * cos(rad)).toFloat(), (cy + jitterR * sin(rad)).toFloat(), 0.5f, step * 10L)
        }
        val snapped = FreehandShapeRecognizer.recognize(raw)
        assertNotNull(snapped)
        assertEquals(RecognizedShapeKind.CIRCLE, snapped!!.kind)

        val resized = snapped.adjustWithPointer(Offset(cx + 240f, cy))
        val maxDist = resized.vertices.maxOf { hypot(it.x - cx, it.y - cy) }
        assertTrue("Expected scaled circle radius > 160, got $maxDist", maxDist > 160f)
    }

    @Test
    fun recognizesRectangleAndSquare() {
        val rectPts = mutableListOf<InkPoint>()
        // Trace clockwise rectangle (width 300, height 140)
        for (i in 0..10) rectPts.add(InkPoint(100f + i * 30f, 100f, 0.5f, i.toLong()))
        for (i in 1..10) rectPts.add(InkPoint(400f, 100f + i * 14f, 0.5f, (10 + i).toLong()))
        for (i in 1..10) rectPts.add(InkPoint(400f - i * 30f, 240f, 0.5f, (20 + i).toLong()))
        for (i in 1..10) rectPts.add(InkPoint(100f, 240f - i * 14f, 0.5f, (30 + i).toLong()))

        val snappedRect = FreehandShapeRecognizer.recognize(rectPts)
        assertNotNull(snappedRect)
        assertEquals(RecognizedShapeKind.RECTANGLE, snappedRect!!.kind)
        assertEquals(5, snappedRect.vertices.size)

        // Square trace (200 x 200)
        val sqPts = mutableListOf<InkPoint>()
        for (i in 0..10) sqPts.add(InkPoint(100f + i * 20f, 100f, 0.5f, i.toLong()))
        for (i in 1..10) sqPts.add(InkPoint(300f, 100f + i * 20f, 0.5f, (10 + i).toLong()))
        for (i in 1..10) sqPts.add(InkPoint(300f - i * 20f, 300f, 0.5f, (20 + i).toLong()))
        for (i in 1..10) sqPts.add(InkPoint(100f, 300f - i * 20f, 0.5f, (30 + i).toLong()))

        val snappedSq = FreehandShapeRecognizer.recognize(sqPts)
        assertNotNull(snappedSq)
        assertEquals(RecognizedShapeKind.SQUARE, snappedSq!!.kind)
    }

    @Test
    fun recognizesTriangle() {
        val triPts = mutableListOf<InkPoint>()
        val a = Offset(300f, 100f)
        val b = Offset(460f, 380f)
        val c = Offset(140f, 380f)
        for (i in 0..12) {
            val t = i / 12f
            triPts.add(InkPoint(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t, 0.5f, i.toLong()))
        }
        for (i in 1..12) {
            val t = i / 12f
            triPts.add(InkPoint(b.x + (c.x - b.x) * t, b.y + (c.y - b.y) * t, 0.5f, (12 + i).toLong()))
        }
        for (i in 1..12) {
            val t = i / 12f
            triPts.add(InkPoint(c.x + (a.x - c.x) * t, c.y + (a.y - c.y) * t, 0.5f, (24 + i).toLong()))
        }

        val snapped = FreehandShapeRecognizer.recognize(triPts)
        assertNotNull(snapped)
        assertEquals(RecognizedShapeKind.TRIANGLE, snapped!!.kind)
        assertEquals(4, snapped.vertices.size)
    }

    @Test
    fun recognizesStarOutline() {
        val cx = 400f
        val cy = 400f
        val outerR = 160f
        val innerR = 64f
        val vertices = (0..10).map { i ->
            val rad = (-90.0 + i * 36.0) * PI / 180.0
            val r = if (i % 2 == 0) outerR else innerR
            Offset((cx + r * cos(rad)).toFloat(), (cy + r * sin(rad)).toFloat())
        }
        val densePts = mutableListOf<InkPoint>()
        var ts = 0L
        for (seg in 0 until vertices.lastIndex) {
            val p0 = vertices[seg]
            val p1 = vertices[seg + 1]
            for (k in 0..4) {
                val t = k / 5f
                densePts.add(InkPoint(p0.x + (p1.x - p0.x) * t, p0.y + (p1.y - p0.y) * t, 0.5f, ts++))
            }
        }
        densePts.add(InkPoint(vertices.last().x, vertices.last().y, 0.5f, ts))

        val snapped = FreehandShapeRecognizer.recognize(densePts)
        assertNotNull(snapped)
        assertEquals(RecognizedShapeKind.STAR, snapped!!.kind)
        assertEquals(11, snapped.vertices.size)
    }
}
