package com.graphite.app.feature.workspace

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Custom sharp Fountain Pen nib icon with center slit and breather hole,
 * visually representing paper-like S-Pen pressure & tapered ink strokes.
 */
val GraphiteFountainPenIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "GraphiteFountainPen",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f
    ).apply {
        // Classic angled fountain nib diamond silhouette pointing bottom-left
        path(
            fill = null,
            stroke = SolidColor(Color.White),
            strokeLineWidth = 1.7f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(3.5f, 20.5f)
            lineTo(6.2f, 11.2f)
            lineTo(13.8f, 6.2f)
            lineTo(17.8f, 10.2f)
            lineTo(12.8f, 17.8f)
            close()
        }
        // Nib collar / hilt ring at top-right
        path(
            fill = null,
            stroke = SolidColor(Color.White),
            strokeLineWidth = 1.7f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(14.0f, 6.0f)
            lineTo(16.8f, 3.2f)
            lineTo(20.8f, 7.2f)
            lineTo(18.0f, 10.0f)
        }
        // Nib ink slit from sharp tip up to breather hole
        path(
            fill = null,
            stroke = SolidColor(Color.White),
            strokeLineWidth = 1.4f,
            strokeLineCap = StrokeCap.Round
        ) {
            moveTo(3.8f, 20.2f)
            lineTo(11.3f, 12.7f)
        }
        // Breather hole dot
        path(
            fill = SolidColor(Color.White)
        ) {
            moveTo(12.0f, 10.7f)
            arcToRelative(
                a = 1.3f,
                b = 1.3f,
                theta = 0f,
                isMoreThanHalf = true,
                isPositiveArc = true,
                dx1 = 0f,
                dy1 = 2.6f
            )
            arcToRelative(
                a = 1.3f,
                b = 1.3f,
                theta = 0f,
                isMoreThanHalf = true,
                isPositiveArc = true,
                dx1 = 0f,
                dy1 = -2.6f
            )
        }
    }.build()
}
