package com.graphite.app.feature.workspace.geometry

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import com.graphite.app.feature.workspace.model.InkPoint
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sqrt

data class CubicBezierSegment(
    val startX: Float,
    val startY: Float,
    val cp1X: Float,
    val cp1Y: Float,
    val cp2X: Float,
    val cp2Y: Float,
    val endX: Float,
    val endY: Float
)

object BezierSplineInterpolator {

    /**
     * Computes the Catmull-Rom cubic Bezier segments for a sequence of points.
     */
    fun computeSplineSegments(points: List<InkPoint>): List<CubicBezierSegment> {
        if (points.size < 2) return emptyList()

        if (points.size == 2) {
            val p0 = points[0]
            val p1 = points[1]
            return listOf(
                CubicBezierSegment(
                    startX = p0.x,
                    startY = p0.y,
                    cp1X = p0.x + (p1.x - p0.x) / 3f,
                    cp1Y = p0.y + (p1.y - p0.y) / 3f,
                    cp2X = p0.x + 2f * (p1.x - p0.x) / 3f,
                    cp2Y = p0.y + 2f * (p1.y - p0.y) / 3f,
                    endX = p1.x,
                    endY = p1.y
                )
            )
        }

        val segments = mutableListOf<CubicBezierSegment>()
        val n = points.size
        for (i in 0 until n - 1) {
            val p0 = if (i > 0) points[i - 1] else points[i]
            val p1 = points[i]
            val p2 = points[i + 1]
            val p3 = if (i + 2 < n) points[i + 2] else points[i + 1]

            // Catmull-Rom to Cubic Bezier control points conversion
            val cp1X = p1.x + (p2.x - p0.x) / 6f
            val cp1Y = p1.y + (p2.y - p0.y) / 6f

            val cp2X = p2.x - (p3.x - p1.x) / 6f
            val cp2Y = p2.y - (p3.y - p1.y) / 6f

            segments.add(
                CubicBezierSegment(
                    startX = p1.x,
                    startY = p1.y,
                    cp1X = cp1X,
                    cp1Y = cp1Y,
                    cp2X = cp2X,
                    cp2Y = cp2Y,
                    endX = p2.x,
                    endY = p2.y
                )
            )
        }
        return segments
    }

    /**
     * Converts a sequence of discrete ink points into a smooth Catmull-Rom cubic Bezier path.
     */
    fun createSplinePath(points: List<InkPoint>): Path {
        val path = Path()
        if (points.isEmpty()) return path

        if (points.size == 1) {
            val p = points[0]
            path.addOval(
                androidx.compose.ui.geometry.Rect(
                    p.x - 1f, p.y - 1f, p.x + 1f, p.y + 1f
                )
            )
            return path
        }

        val segments = computeSplineSegments(points)
        if (segments.isEmpty()) return path

        path.moveTo(segments[0].startX, segments[0].startY)
        for (segment in segments) {
            path.cubicTo(
                x1 = segment.cp1X,
                y1 = segment.cp1Y,
                x2 = segment.cp2X,
                y2 = segment.cp2Y,
                x3 = segment.endX,
                y3 = segment.endY
            )
        }

        return path
    }

    /**
     * Calculates the effective stroke width. Returns uniform stable width for standard Pen strokes.
     */
    fun calculateEffectiveWidth(baseWidth: Float, pressure: Float): Float {
        return baseWidth
    }

    /**
     * Computes sharp, S-Pen paper-like Fountain Pen nib radius for a given pressure and stroke speed
     * (canonical units/ms). Higher stylus pressure widens slightly; faster strokes & lift-off taper crisp.
     */
    fun calculateFountainNibRadius(
        baseWidthPx: Float,
        pressure: Float,
        velocityPxPerMs: Float,
        edgeTaperFactor: Float = 1f
    ): Float {
        val normP = pressure.coerceIn(0.05f, 1.0f)
        // Curved pressure sensitivity like Samsung S-Pen fountain nib (hairline touch -> crisp bold)
        val pressureFactor = 0.36f + 0.92f * normP.pow(0.85f)
        // Faster movement naturally thins ink flow slightly for razor-sharp cursive loops & tails
        val speedFactor = (1.0f - (velocityPxPerMs * 0.14f)).coerceIn(0.62f, 1.04f)
        val rawDiameter = baseWidthPx * pressureFactor * speedFactor * edgeTaperFactor.coerceIn(0.22f, 1.0f)
        return (rawDiameter * 0.5f).coerceAtLeast(0.45f)
    }

    /**
     * Builds a crisp filled variable-width ribbon Path using centripetal Catmull-Rom interpolation
     * (eliminating corner overshoot/loops) with S-Pen pressure modulation and sharp nib entry/exit taper.
     */
    fun createFountainPenRibbonPath(
        points: List<InkPoint>,
        baseWidthPx: Float
    ): Path {
        val path = Path()
        if (points.isEmpty()) return path
        val safeBase = baseWidthPx.coerceAtLeast(0.9f)

        if (points.size == 1) {
            val p = points[0]
            val r = calculateFountainNibRadius(safeBase, p.pressure, velocityPxPerMs = 0f, edgeTaperFactor = 0.85f)
            path.addOval(androidx.compose.ui.geometry.Rect(p.x - r, p.y - r, p.x + r, p.y + r))
            return path
        }

        // 1. Sample smooth centerline points using centripetal Catmull-Rom splines
        val densePts = ArrayList<Triple<Offset, Float, Float>>() // (pos, pressure, velocity)
        var prevPressure = points.first().pressure.coerceIn(0.08f, 1.0f)
        var prevVel = 0f

        for (i in 0 until points.size - 1) {
            val p0 = if (i > 0) points[i - 1] else points[i]
            val p1 = points[i]
            val p2 = points[i + 1]
            val p3 = if (i + 2 < points.size) points[i + 2] else points[i + 1]

            val segDist = hypot(p2.x - p1.x, p2.y - p1.y)
            val dt = (p2.timestamp - p1.timestamp).coerceAtLeast(1L).toFloat()
            val instVel = (segDist / dt).coerceIn(0f, 3.5f)
            val smoothVel = prevVel * 0.6f + instVel * 0.4f
            prevVel = smoothVel

            val subSteps = (segDist / 6f).toInt().coerceIn(2, 6)
            val stepLimit = if (i == points.size - 2) subSteps else subSteps - 1
            for (step in 0..stepLimit) {
                val t = step.toFloat() / subSteps.toFloat()
                val pos = evalCentripetalCatmullRom(p0, p1, p2, p3, t)
                val targetP = (p1.pressure + (p2.pressure - p1.pressure) * t).coerceIn(0.08f, 1.0f)
                prevPressure = prevPressure * 0.45f + targetP * 0.55f
                densePts.add(Triple(pos, prevPressure, smoothVel))
            }
        }

        if (densePts.size < 2) {
            val p = points.first()
            val r = calculateFountainNibRadius(safeBase, p.pressure, 0f)
            path.addOval(androidx.compose.ui.geometry.Rect(p.x - r, p.y - r, p.x + r, p.y + r))
            return path
        }

        // 2. Build left & right variable-width contour edges with subtle entry/exit nib taper
        val n = densePts.size
        val leftPts = ArrayList<Offset>(n)
        val rightPts = ArrayList<Offset>(n)
        val taperLen = minOf(4, n / 3)

        var lastNormal = Offset(0f, 1f)
        for (i in 0 until n) {
            val (cur, pres, vel) = densePts[i]
            val prevPos = if (i > 0) densePts[i - 1].first else cur
            val nextPos = if (i < n - 1) densePts[i + 1].first else cur
            val tx = nextPos.x - prevPos.x
            val ty = nextPos.y - prevPos.y
            val tMag = hypot(tx, ty)
            val normal = if (tMag > 0.001f) {
                val norm = Offset(-ty / tMag, tx / tMag)
                lastNormal = norm
                norm
            } else {
                lastNormal
            }

            val taper = when {
                taperLen > 0 && i < taperLen -> 0.42f + 0.58f * ((i + 1).toFloat() / (taperLen + 1))
                taperLen > 0 && i >= n - taperLen -> 0.30f + 0.70f * ((n - i).toFloat() / (taperLen + 1))
                else -> 1f
            }
            val radius = calculateFountainNibRadius(safeBase, pres, vel, taper)
            leftPts.add(Offset(cur.x + normal.x * radius, cur.y + normal.y * radius))
            rightPts.add(Offset(cur.x - normal.x * radius, cur.y - normal.y * radius))
        }

        // 3. Construct closed crisp polygon with tapered tip caps
        val startCenter = densePts.first().first
        val endCenter = densePts.last().first
        val endTipTangent = if (n >= 2) {
            val dx = endCenter.x - densePts[n - 2].first.x
            val dy = endCenter.y - densePts[n - 2].first.y
            val m = hypot(dx, dy).coerceAtLeast(0.001f)
            val rEnd = calculateFountainNibRadius(safeBase, densePts.last().second, densePts.last().third, 0.30f)
            Offset(endCenter.x + (dx / m) * rEnd * 0.65f, endCenter.y + (dy / m) * rEnd * 0.65f)
        } else endCenter

        val startTipTangent = if (n >= 2) {
            val dx = startCenter.x - densePts[1].first.x
            val dy = startCenter.y - densePts[1].first.y
            val m = hypot(dx, dy).coerceAtLeast(0.001f)
            val rStart = calculateFountainNibRadius(safeBase, densePts.first().second, densePts.first().third, 0.42f)
            Offset(startCenter.x + (dx / m) * rStart * 0.65f, startCenter.y + (dy / m) * rStart * 0.65f)
        } else startCenter

        path.moveTo(startTipTangent.x, startTipTangent.y)
        for (i in 0 until n) {
            path.lineTo(leftPts[i].x, leftPts[i].y)
        }
        path.lineTo(endTipTangent.x, endTipTangent.y)
        for (i in n - 1 downTo 0) {
            path.lineTo(rightPts[i].x, rightPts[i].y)
        }
        path.close()
        return path
    }

    private fun evalCentripetalCatmullRom(
        p0: InkPoint,
        p1: InkPoint,
        p2: InkPoint,
        p3: InkPoint,
        tNorm: Float
    ): Offset {
        val d01 = sqrt(hypot(p1.x - p0.x, p1.y - p0.y).coerceAtLeast(0.01f))
        val d12 = sqrt(hypot(p2.x - p1.x, p2.y - p1.y).coerceAtLeast(0.01f))
        val d23 = sqrt(hypot(p3.x - p2.x, p3.y - p2.y).coerceAtLeast(0.01f))

        val t0 = 0f
        val t1 = t0 + d01
        val t2 = t1 + d12
        val t3 = t2 + d23
        val t = t1 + tNorm * (t2 - t1)

        fun lerpPoint(ax: Float, ay: Float, bx: Float, by: Float, ta: Float, tb: Float): Pair<Float, Float> {
            val denom = (tb - ta).coerceAtLeast(0.0001f)
            val w1 = (tb - t) / denom
            val w2 = (t - ta) / denom
            return (w1 * ax + w2 * bx) to (w1 * ay + w2 * by)
        }

        val (a1x, a1y) = lerpPoint(p0.x, p0.y, p1.x, p1.y, t0, t1)
        val (a2x, a2y) = lerpPoint(p1.x, p1.y, p2.x, p2.y, t1, t2)
        val (a3x, a3y) = lerpPoint(p2.x, p2.y, p3.x, p3.y, t2, t3)

        val (b1x, b1y) = lerpPoint(a1x, a1y, a2x, a2y, t0, t2)
        val (b2x, b2y) = lerpPoint(a2x, a2y, a3x, a3y, t1, t3)

        val (cx, cy) = lerpPoint(b1x, b1y, b2x, b2y, t1, t2)
        return Offset(cx, cy)
    }
}
