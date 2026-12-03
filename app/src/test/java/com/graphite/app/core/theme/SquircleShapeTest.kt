package com.graphite.app.core.theme

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SquircleShapeTest {

    @Test
    fun createOutline_handlesZeroSmallAndNonFiniteSizesWithoutThrowing() {
        val shapes = listOf(
            G2SquircleCornerShape(16.dp),
            G2SquircleCornerShape(18.dp),
            G2SquircleCornerShape(10.dp),
            G2SquircleCornerShape(0.dp),
            G2SquircleShape(16.dp)
        )
        val densities = listOf(1f, 1.5f, 2f, 2.5f, 3f)
        val sizes = listOf(
            Size.Zero,
            Size(0f, 100f),
            Size(100f, 0f),
            Size(0.25f, 100f),
            Size(0.5f, 0.5f),
            Size(Float.NaN, 100f),
            Size(100f, Float.POSITIVE_INFINITY),
            Size(1f, 1f),
            Size(56f, 44f),
            Size(112f, 88f),
            Size(168f, 132f),
            Size(500f, 200f)
        )

        for (shape in shapes) {
            for (d in densities) {
                val density = Density(d)
                for (size in sizes) {
                    val outline = shape.createOutline(size, LayoutDirection.Ltr, density)
                    assertNotNull(outline)
                    if (outline is Outline.Rounded) {
                        assertTrue(outline.roundRect.width >= 0f)
                        assertTrue(outline.roundRect.height >= 0f)
                    }
                }
            }
        }
    }

    @Test
    fun createOutline_returnsRectangleForDegenerateZeroSizes() {
        val shape = G2SquircleCornerShape(16.dp)
        val density = Density(2f)

        val zeroOutline = shape.createOutline(Size.Zero, LayoutDirection.Ltr, density)
        assertTrue(zeroOutline is Outline.Rectangle)

        val zeroRadiusOutline = G2SquircleCornerShape(0.dp).createOutline(Size(120f, 80f), LayoutDirection.Ltr, density)
        assertTrue(zeroRadiusOutline is Outline.Rectangle)
    }

    @Test
    fun g2SquircleCornerShape_implementsValueEquality() {
        val a = G2SquircleCornerShape(16.dp, 0.6f)
        val b = G2SquircleCornerShape(16.dp, 0.6f)
        val c = G2SquircleCornerShape(18.dp, 0.6f)

        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertNotEquals(a, c)
    }
}
