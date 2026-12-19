package com.graphite.app.feature.workspace

import com.graphite.app.feature.workspace.geometry.BezierSplineInterpolator
import com.graphite.app.feature.workspace.model.InkPoint
import org.junit.Assert.*
import org.junit.Test

class BezierSplineTest {

    @Test
    fun testEmptyPointsProducesZeroSegments() {
        val segments = BezierSplineInterpolator.computeSplineSegments(emptyList())
        assertTrue(segments.isEmpty())
    }

    @Test
    fun testSinglePointProducesZeroSegments() {
        val points = listOf(InkPoint(100f, 100f, 0.5f))
        val segments = BezierSplineInterpolator.computeSplineSegments(points)
        assertTrue(segments.isEmpty())
    }

    @Test
    fun testTwoPointsProducesSingleSegment() {
        val points = listOf(
            InkPoint(100f, 100f, 0.5f),
            InkPoint(200f, 200f, 0.5f)
        )
        val segments = BezierSplineInterpolator.computeSplineSegments(points)
        assertEquals(1, segments.size)

        val seg = segments[0]
        assertEquals(100f, seg.startX, 0.001f)
        assertEquals(100f, seg.startY, 0.001f)
        assertEquals(200f, seg.endX, 0.001f)
        assertEquals(200f, seg.endY, 0.001f)
    }

    @Test
    fun testMultiPointCatmullRomSplineSegmentContinuity() {
        val points = listOf(
            InkPoint(10f, 10f, 0.2f),
            InkPoint(50f, 80f, 0.5f),
            InkPoint(100f, 40f, 0.8f),
            InkPoint(150f, 120f, 0.4f),
            InkPoint(200f, 90f, 0.6f)
        )
        val segments = BezierSplineInterpolator.computeSplineSegments(points)
        // 5 points should yield 4 connected cubic segments
        assertEquals(4, segments.size)

        // Verify C0 continuity (end of segment i matches start of segment i+1)
        for (i in 0 until segments.size - 1) {
            assertEquals(segments[i].endX, segments[i + 1].startX, 0.001f)
            assertEquals(segments[i].endY, segments[i + 1].startY, 0.001f)
        }

        // Verify first and last endpoints
        assertEquals(points[0].x, segments[0].startX, 0.001f)
        assertEquals(points[0].y, segments[0].startY, 0.001f)
        assertEquals(points.last().x, segments.last().endX, 0.001f)
        assertEquals(points.last().y, segments.last().endY, 0.001f)
    }

    @Test
    fun testStableStrokeWidthWithoutPressureFluctuations() {
        val baseWidth = 10f

        val minWidth = BezierSplineInterpolator.calculateEffectiveWidth(baseWidth, 0.05f)
        val midWidth = BezierSplineInterpolator.calculateEffectiveWidth(baseWidth, 0.5f)
        val maxWidth = BezierSplineInterpolator.calculateEffectiveWidth(baseWidth, 1.0f)

        // Effective width stays rock-solid to eliminate ink blinking and thin-fat swinging
        assertEquals(baseWidth, minWidth, 0.001f)
        assertEquals(baseWidth, midWidth, 0.001f)
        assertEquals(baseWidth, maxWidth, 0.001f)
    }

    @Test
    fun testFountainNibRadiusRespondsToPressureAndSpeed() {
        val baseWidthPx = 4f
        val lightFast = BezierSplineInterpolator.calculateFountainNibRadius(
            baseWidthPx = baseWidthPx,
            pressure = 0.1f,
            velocityPxPerMs = 3.5f,
            edgeTaperFactor = 1.0f
        )
        val heavySlow = BezierSplineInterpolator.calculateFountainNibRadius(
            baseWidthPx = baseWidthPx,
            pressure = 0.95f,
            velocityPxPerMs = 0.1f,
            edgeTaperFactor = 1.0f
        )
        val tipTaper = BezierSplineInterpolator.calculateFountainNibRadius(
            baseWidthPx = baseWidthPx,
            pressure = 0.8f,
            velocityPxPerMs = 0.2f,
            edgeTaperFactor = 0.25f
        )

        assertTrue("Heavy slow stroke should be wider than light fast stroke", heavySlow > lightFast)
        assertTrue("Entry/exit tip taper should be razor-sharp", tipTaper < heavySlow * 0.5f)
        assertTrue("Nib radius must stay positive", lightFast > 0f && tipTaper > 0f)
    }

    @Test
    fun testFountainPenRibbonPathHandlesEmptySingleAndMultiPointStrokes() {
        val emptyPath = BezierSplineInterpolator.createFountainPenRibbonPath(emptyList(), 2f)
        val singlePath = BezierSplineInterpolator.createFountainPenRibbonPath(
            listOf(InkPoint(10f, 10f, 0.5f, 100L)),
            2f
        )
        val identicalPairPath = BezierSplineInterpolator.createFountainPenRibbonPath(
            listOf(InkPoint(10f, 10f, 0.5f, 100L), InkPoint(10f, 10f, 0.6f, 110L)),
            2f
        )
        val multiPath = BezierSplineInterpolator.createFountainPenRibbonPath(
            listOf(
                InkPoint(0f, 0f, 0.3f, 10L),
                InkPoint(15f, 5f, 0.7f, 20L),
                InkPoint(35f, 12f, 0.9f, 35L),
                InkPoint(60f, 20f, 0.4f, 50L)
            ),
            2.5f
        )
        assertNotNull(emptyPath)
        assertNotNull(singlePath)
        assertNotNull(identicalPairPath)
        assertNotNull(multiPath)
    }
}
