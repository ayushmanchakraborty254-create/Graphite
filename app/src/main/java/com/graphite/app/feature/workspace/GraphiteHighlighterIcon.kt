package com.graphite.app.feature.workspace

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Custom chisel-tip highlighter icon with a subtle highlight stroke underneath so it is
 * immediately distinguishable from the Pen and Eraser tools in the floating toolbox.
 */
val GraphiteHighlighterIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "GraphiteHighlighter",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f
    ).apply {
        // Slanted broad highlighter marker barrel (outlined cleanly)
        path(
            fill = null,
            stroke = SolidColor(Color.White),
            strokeLineWidth = 1.75f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            // Barrel body rotated ~45 deg
            moveTo(9.2f, 15.8f)
            lineTo(17.8f, 7.2f)
            lineTo(14.8f, 4.2f)
            lineTo(6.2f, 12.8f)
            close()
        }
        // Chisel bevel collar & felt nib at bottom-left
        path(
            fill = SolidColor(Color.White),
            stroke = SolidColor(Color.White),
            strokeLineWidth = 1.2f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(6.2f, 12.8f)
            lineTo(9.2f, 15.8f)
            lineTo(6.6f, 17.6f)
            lineTo(3.8f, 17.6f)
            lineTo(5.0f, 14.6f)
            close()
        }
        // Broad highlighter swath bar at the bottom
        path(
            fill = null,
            stroke = SolidColor(Color.White),
            strokeLineWidth = 2.4f,
            strokeLineCap = StrokeCap.Round
        ) {
            moveTo(4.0f, 20.5f)
            lineTo(19.5f, 20.5f)
        }
    }.build()
}
