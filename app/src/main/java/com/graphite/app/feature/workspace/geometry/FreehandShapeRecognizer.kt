package com.graphite.app.feature.workspace.geometry

import androidx.compose.ui.geometry.Offset
import com.graphite.app.feature.workspace.model.InkPoint
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

enum class RecognizedShapeKind(val displayName: String) {
    LINE("Line"),
    ARROW("Arrow"),
    CIRCLE("Circle"),
    OVAL("Oval"),
    SQUARE("Square"),
    RECTANGLE("Rectangle"),
    TRIANGLE("Triangle"),
    STAR("Star"),
    POLYGON("Polygon")
}

/**
 * Active snapped-shape preview that supports live interactive rotation and scaling while
 * the user keeps holding the stylus down before lifting.
 */
data class SnappedShapeSession(
    val kind: RecognizedShapeKind,
    val vertices: List<Offset>,
    val label: String,
    private val anchorCenter: Offset,
    private val baseVertices: List<Offset>,
    private val initialHandle: Offset,
    private val lineStart: Offset? = null,
    private val hasArrowHead: Boolean = false,
    private val arrowHeadSize: Float = 26f
) {
    fun adjustWithPointer(pointer: Offset): SnappedShapeSession {
        if ((kind == RecognizedShapeKind.LINE || kind == RecognizedShapeKind.ARROW) && lineStart != null) {
            val snappedEnd = snapCardinalIfClose(lineStart, pointer)
            val dx = snappedEnd.x - lineStart.x
            val dy = snappedEnd.y - lineStart.y
            val deg = normalizeAngleDegrees(atan2(dy, dx) * 180f / PI.toFloat())
            val outVertices = if (kind == RecognizedShapeKind.ARROW && hasArrowHead) {
                buildArrowVertices(lineStart, snappedEnd, arrowHeadSize)
            } else {
                listOf(lineStart, snappedEnd)
            }
            return copy(
                vertices = outVertices,
                label = "${kind.displayName} • ${deg}°"
            )
        }

        val initDx = initialHandle.x - anchorCenter.x
        val initDy = initialHandle.y - anchorCenter.y
        val initRadius = hypot(initDx, initDy).coerceAtLeast(18f)

        val curDx = pointer.x - anchorCenter.x
        val curDy = pointer.y - anchorCenter.y
        val curRadius = hypot(curDx, curDy).coerceAtLeast(10f)

        val scale = (curRadius / initRadius).coerceIn(0.25f, 4.5f)
        val baseAngle = atan2(initDy, initDx)
        val curAngle = atan2(curDy, curDx)
        val deltaAngle = if (kind == RecognizedShapeKind.CIRCLE) 0f else (curAngle - baseAngle)

        val cosA = cos(deltaAngle)
        val sinA = sin(deltaAngle)
        val transformed = baseVertices.map { v ->
            val rx = (v.x - anchorCenter.x) * scale
            val ry = (v.y - anchorCenter.y) * scale
            Offset(
                x = anchorCenter.x + rx * cosA - ry * sinA,
                y = anchorCenter.y + rx * sinA + ry * cosA
            )
        }

        return copy(
            vertices = transformed,
            label = kind.displayName
        )
    }

    companion object {
        fun snapCardinalIfClose(start: Offset, end: Offset, snapThresholdDeg: Float = 2.5f): Offset {
            val dx = end.x - start.x
            val dy = end.y - start.y
            val len = hypot(dx, dy)
            if (len < 12f) return end
            val angleDeg = atan2(dy, dx) * 180f / PI.toFloat()
            val nearestCardinal = (angleDeg / 45f).roundToInt() * 45f
            return if (abs(angleDeg - nearestCardinal) <= snapThresholdDeg) {
                val rad = nearestCardinal * PI.toFloat() / 180f
                Offset(start.x + len * cos(rad), start.y + len * sin(rad))
            } else {
                end
            }
        }

        fun normalizeAngleDegrees(rawDeg: Float): Int {
            var d = rawDeg.roundToInt() % 360
            if (d < 0) d += 360
            return d
        }

        fun buildArrowVertices(start: Offset, end: Offset, headSize: Float): List<Offset> {
            val angle = atan2(end.y - start.y, end.x - start.x)
            val barb = (PI / 6.0).toFloat()
            val p1 = Offset(
                end.x - headSize * cos(angle - barb),
                end.y - headSize * sin(angle - barb)
            )
            val p2 = Offset(
                end.x - headSize * cos(angle + barb),
                end.y - headSize * sin(angle + barb)
            )
            return listOf(start, end, p1, end, p2)
        }
    }
}

/**
 * Geometric freehand shape recognizer supporting hold-to-snap for:
 * lines, arrows, circles, ovals, squares, rectangles, triangles, stars, and polygons.
 */
object FreehandShapeRecognizer {

    fun recognize(rawPoints: List<InkPoint>): SnappedShapeSession? {
        if (rawPoints.size < 4) return null
        val offsets = deduplicateSequential(rawPoints.map { Offset(it.x, it.y) }, minDist = 1.5f)
        if (offsets.size < 3) return null

        val minX = offsets.minOf { it.x }
        val maxX = offsets.maxOf { it.x }
        val minY = offsets.minOf { it.y }
        val maxY = offsets.maxOf { it.y }
        val width = maxX - minX
        val height = maxY - minY
        val diag = hypot(width, height)
        if (diag < 28f) return null

        val pathLen = polylineLength(offsets)
        if (pathLen < 28f) return null

        val first = offsets.first()
        val last = offsets.last()
        val closureDist = hypot(last.x - first.x, last.y - first.y)
        val chordDist = closureDist

        // 1. Check open stroke: Arrow vs Straight Line
        if (closureDist > diag * 0.28f || pathLen < diag * 1.4f) {
            if (isStraightLine(offsets)) {
                val snappedEnd = SnappedShapeSession.snapCardinalIfClose(first, last)
                val deg = SnappedShapeSession.normalizeAngleDegrees(
                    atan2(snappedEnd.y - first.y, snappedEnd.x - first.x) * 180f / PI.toFloat()
                )
                return SnappedShapeSession(
                    kind = RecognizedShapeKind.LINE,
                    vertices = listOf(first, snappedEnd),
                    label = "Line • ${deg}°",
                    anchorCenter = first,
                    baseVertices = listOf(first, snappedEnd),
                    initialHandle = last,
                    lineStart = first
                )
            }

            detectArrow(offsets, diag)?.let { arrowEnd ->
                val headLen = (diag * 0.14f).coerceIn(18f, 38f)
                val snappedEnd = SnappedShapeSession.snapCardinalIfClose(first, arrowEnd)
                val verts = SnappedShapeSession.buildArrowVertices(first, snappedEnd, headLen)
                val deg = SnappedShapeSession.normalizeAngleDegrees(
                    atan2(snappedEnd.y - first.y, snappedEnd.x - first.x) * 180f / PI.toFloat()
                )
                return SnappedShapeSession(
                    kind = RecognizedShapeKind.ARROW,
                    vertices = verts,
                    label = "Arrow • ${deg}°",
                    anchorCenter = first,
                    baseVertices = verts,
                    initialHandle = last,
                    lineStart = first,
                    hasArrowHead = true,
                    arrowHeadSize = headLen
                )
            }
        }

        // 2. Closed / semi-closed shape recognition (auto-close slightly open drawings)
        val isNearlyClosed = closureDist <= max(diag * 0.42f, 45f) && pathLen >= diag * 1.65f
        if (!isNearlyClosed) {
            // Long gentle arc or slightly crooked line fallback
            return if (chordDist > diag * 0.65f && pathLen / chordDist.coerceAtLeast(1f) < 1.32f) {
                val snappedEnd = SnappedShapeSession.snapCardinalIfClose(first, last)
                val deg = SnappedShapeSession.normalizeAngleDegrees(
                    atan2(snappedEnd.y - first.y, snappedEnd.x - first.x) * 180f / PI.toFloat()
                )
                SnappedShapeSession(
                    kind = RecognizedShapeKind.LINE,
                    vertices = listOf(first, snappedEnd),
                    label = "Line • ${deg}°",
                    anchorCenter = first,
                    baseVertices = listOf(first, snappedEnd),
                    initialHandle = last,
                    lineStart = first
                )
            } else null
        }

        val resampled = resampleUniform(offsets, count = 72)
        val centroid = computeCentroid(resampled)

        // Check Star (5-pointed star outlined OR drawn as 5-stroke pentagram)
        detectStar(resampled, centroid, diag)?.let { starVerts ->
            return SnappedShapeSession(
                kind = RecognizedShapeKind.STAR,
                vertices = starVerts,
                label = "Star",
                anchorCenter = centroid,
                baseVertices = starVerts,
                initialHandle = last
            )
        }

        // Simplify closed loop with Ramer-Douglas-Peucker to count clean corners
        val closedLoop = resampled + resampled.first()
        val simplifiedRaw = rdpSimplify(closedLoop, epsilon = diag * 0.068f)
        val corners = cleanPolygonCorners(simplifiedRaw, minEdgeDist = diag * 0.11f, collinearCosThreshold = -0.90f)

        // Check Circle / Oval when corner structure is smooth or aspect/radial fit is strongly elliptical
        val ellipseFit = evaluateEllipseFit(resampled, centroid)
        val stronglyRound = ellipseFit.radialError < 0.145f &&
            (corners.size >= 5 || corners.size < 3 || ellipseFit.radialError < 0.085f)
        if (stronglyRound) {
            val isCircle = ellipseFit.aspectRatio >= 0.78f
            val rX = ellipseFit.rx
            val rY = if (isCircle) (ellipseFit.rx + ellipseFit.ry) * 0.5f else ellipseFit.ry
            val cosT = if (isCircle) 1f else cos(ellipseFit.angleRad)
            val sinT = if (isCircle) 0f else sin(ellipseFit.angleRad)
            val ellipseVerts = (0..60).map { step ->
                val rad = (step * 6.0 * PI / 180.0).toFloat()
                val lx = rX * cos(rad)
                val ly = rY * sin(rad)
                Offset(
                    centroid.x + lx * cosT - ly * sinT,
                    centroid.y + lx * sinT + ly * cosT
                )
            }
            val kind = if (isCircle) RecognizedShapeKind.CIRCLE else RecognizedShapeKind.OVAL
            return SnappedShapeSession(
                kind = kind,
                vertices = ellipseVerts,
                label = kind.displayName,
                anchorCenter = centroid,
                baseVertices = ellipseVerts,
                initialHandle = last
            )
        }

        return when (corners.size) {
            3 -> {
                val triVerts = listOf(corners[0], corners[1], corners[2], corners[0])
                SnappedShapeSession(
                    kind = RecognizedShapeKind.TRIANGLE,
                    vertices = triVerts,
                    label = "Triangle",
                    anchorCenter = computeCentroid(corners),
                    baseVertices = triVerts,
                    initialHandle = last
                )
            }
            4 -> {
                val (kind, rectVerts, center) = snapQuadOrRectangle(corners, resampled)
                SnappedShapeSession(
                    kind = kind,
                    vertices = rectVerts,
                    label = kind.displayName,
                    anchorCenter = center,
                    baseVertices = rectVerts,
                    initialHandle = last
                )
            }
            in 5..8 -> {
                val polyVerts = corners + corners.first()
                SnappedShapeSession(
                    kind = RecognizedShapeKind.POLYGON,
                    vertices = polyVerts,
                    label = "Polygon",
                    anchorCenter = computeCentroid(corners),
                    baseVertices = polyVerts,
                    initialHandle = last
                )
            }
            else -> {
                // Fallback circle/oval if smooth closed curve didn't hit exact polygon corner counts
                if (ellipseFit.radialError < 0.24f) {
                    val isCircle = ellipseFit.aspectRatio >= 0.78f
                    val rX = ellipseFit.rx
                    val rY = if (isCircle) (ellipseFit.rx + ellipseFit.ry) * 0.5f else ellipseFit.ry
                    val cosT = if (isCircle) 1f else cos(ellipseFit.angleRad)
                    val sinT = if (isCircle) 0f else sin(ellipseFit.angleRad)
                    val verts = (0..60).map { step ->
                        val rad = (step * 6.0 * PI / 180.0).toFloat()
                        val lx = rX * cos(rad)
                        val ly = rY * sin(rad)
                        Offset(centroid.x + lx * cosT - ly * sinT, centroid.y + lx * sinT + ly * cosT)
                    }
                    val kind = if (isCircle) RecognizedShapeKind.CIRCLE else RecognizedShapeKind.OVAL
                    SnappedShapeSession(
                        kind = kind,
                        vertices = verts,
                        label = kind.displayName,
                        anchorCenter = centroid,
                        baseVertices = verts,
                        initialHandle = last
                    )
                } else null
            }
        }
    }

    private fun isStraightLine(pts: List<Offset>): Boolean {
        val start = pts.first()
        val end = pts.last()
        val chord = hypot(end.x - start.x, end.y - start.y)
        if (chord < 24f) return false
        val len = polylineLength(pts)
        if (len / chord > 1.16f) return false

        var maxDev = 0f
        for (p in pts) {
            val d = pointToSegmentDistance(p, start, end)
            if (d > maxDev) maxDev = d
        }
        return (maxDev / chord) <= 0.11f
    }

    private fun detectArrow(pts: List<Offset>, diag: Float): Offset? {
        if (pts.size < 6) return null
        // Look at the dominant shaft first ~68-82% of points ending at tip apex
        val splitIdx = (pts.size * 0.65f).toInt().coerceIn(2, pts.size - 3)
        var maxTipDist = 0f
        var tipIdx = pts.size - 1
        val start = pts.first()
        for (i in splitIdx until pts.size) {
            val d = hypot(pts[i].x - start.x, pts[i].y - start.y)
            if (d > maxTipDist) {
                maxTipDist = d
                tipIdx = i
            }
        }
        if (maxTipDist < diag * 0.55f || tipIdx >= pts.size - 1) return null
        val shaft = pts.subList(0, tipIdx + 1)
        val tail = pts.subList(tipIdx, pts.size)
        val tip = pts[tipIdx]
        val tailLen = polylineLength(tail)
        if (tailLen < maxTipDist * 0.10f || tailLen > maxTipDist * 0.85f) return null
        if (!isStraightLine(shaft)) return null
        // Tail ends closer back toward start/side than tip
        val tailEndDist = hypot(pts.last().x - start.x, pts.last().y - start.y)
        if (tailEndDist < maxTipDist - diag * 0.05f) {
            return tip
        }
        return null
    }

    private fun detectStar(resampled: List<Offset>, centroid: Offset, diag: Float): List<Offset>? {
        val radii = resampled.map { hypot(it.x - centroid.x, it.y - centroid.y) }
        val meanR = radii.average().toFloat().coerceAtLeast(1f)

        // Smooth circularly by 3-tap window to ignore tiny stylus jitter
        val n = radii.size
        val smoothed = FloatArray(n) { i ->
            (radii[(i - 1 + n) % n] + radii[i] + radii[(i + 1) % n]) / 3f
        }

        val peaks = mutableListOf<Int>()
        val valleys = mutableListOf<Int>()
        for (i in 0 until n) {
            val prev = smoothed[(i - 1 + n) % n]
            val cur = smoothed[i]
            val next = smoothed[(i + 1) % n]
            if (cur > prev && cur >= next && cur > meanR * 1.06f) {
                if (peaks.isEmpty() || (i - peaks.last()) >= 5) {
                    peaks.add(i)
                }
            } else if (cur < prev && cur <= next && cur < meanR * 0.92f) {
                if (valleys.isEmpty() || (i - valleys.last()) >= 5) {
                    valleys.add(i)
                }
            }
        }
        // Check wraparound duplicate between last and first peak
        if (peaks.size >= 2 && (n - peaks.last() + peaks.first()) < 5) {
            peaks.removeAt(peaks.lastIndex)
        }

        // Standard 5-pt star outline has 5 peaks & 5 valleys; pentagram also typically shows 5 sharp outer peaks
        val rMin = smoothed.minOrNull() ?: meanR
        val rMax = smoothed.maxOrNull() ?: meanR
        val radialModulation = (rMax - rMin) / meanR

        val isOutlineStar = peaks.size == 5 && valleys.size in 4..6 && radialModulation >= 0.38f
        val isPentagram = peaks.size == 5 && radialModulation >= 0.35f &&
            (polylineLength(resampled) / diag) > 2.8f

        if (!isOutlineStar && !isPentagram) return null

        val outerR = rMax.coerceAtLeast(18f)
        val innerR = outerR * 0.40f
        // Align first star point angle to the highest peak's angle (usually top vertex)
        val topPeakIdx = peaks.minByOrNull { resampled[it].y } ?: peaks.first()
        val topAngleRad = atan2(
            resampled[topPeakIdx].y - centroid.y,
            resampled[topPeakIdx].x - centroid.x
        )

        return (0..10).map { i ->
            val rad = topAngleRad + i * (PI.toFloat() / 5f)
            val r = if (i % 2 == 0) outerR else innerR
            Offset(centroid.x + r * cos(rad), centroid.y + r * sin(rad))
        }
    }

    private fun snapQuadOrRectangle(
        corners: List<Offset>,
        allPts: List<Offset>
    ): Triple<RecognizedShapeKind, List<Offset>, Offset> {
        val center = computeCentroid(corners)
        // Check if corner angles are roughly right angles (~90 +/- 24 degrees)
        var rightAngleCount = 0
        for (i in 0 until 4) {
            val prev = corners[(i + 3) % 4]
            val cur = corners[i]
            val next = corners[(i + 1) % 4]
            val v1x = prev.x - cur.x
            val v1y = prev.y - cur.y
            val v2x = next.x - cur.x
            val v2y = next.y - cur.y
            val mag = (hypot(v1x, v1y) * hypot(v2x, v2y)).coerceAtLeast(1e-3f)
            val cosA = (v1x * v2x + v1y * v2y) / mag
            if (abs(cosA) <= 0.40f) rightAngleCount++
        }

        if (rightAngleCount >= 3) {
            // Compute dominant edge orientation of the first long edge and snap to 0/90 if within 10 degrees
            val edgeDx = corners[1].x - corners[0].x
            val edgeDy = corners[1].y - corners[0].y
            var angleRad = atan2(edgeDy, edgeDx)
            // Normalize into -PI/4..PI/4 range around nearest axis
            val deg = angleRad * 180f / PI.toFloat()
            val nearestRight = (deg / 90f).roundToInt() * 90f
            if (abs(deg - nearestRight) <= 10f) {
                angleRad = nearestRight * PI.toFloat() / 180f
            }

            val cosT = cos(-angleRad)
            val sinT = sin(-angleRad)
            val rotPts = allPts.map { p ->
                val dx = p.x - center.x
                val dy = p.y - center.y
                Offset(dx * cosT - dy * sinT, dx * sinT + dy * cosT)
            }
            val minX = rotPts.minOf { it.x }
            val maxX = rotPts.maxOf { it.x }
            val minY = rotPts.minOf { it.y }
            val maxY = rotPts.maxOf { it.y }
            val w = (maxX - minX).coerceAtLeast(12f)
            val h = (maxY - minY).coerceAtLeast(12f)
            val aspect = min(w, h) / max(w, h)
            val isSquare = aspect >= 0.84f
            val finalW = if (isSquare) (w + h) * 0.5f else w
            val finalH = if (isSquare) finalW else h
            val boxCx = (minX + maxX) * 0.5f
            val boxCy = (minY + maxY) * 0.5f
            val hw = finalW * 0.5f
            val hh = finalH * 0.5f

            val cosB = cos(angleRad)
            val sinB = sin(angleRad)
            val localCorners = listOf(
                Offset(boxCx - hw, boxCy - hh),
                Offset(boxCx + hw, boxCy - hh),
                Offset(boxCx + hw, boxCy + hh),
                Offset(boxCx - hw, boxCy + hh)
            )
            val worldCorners = localCorners.map { p ->
                Offset(
                    center.x + p.x * cosB - p.y * sinB,
                    center.y + p.x * sinB + p.y * cosB
                )
            }
            val closed = worldCorners + worldCorners.first()
            val kind = if (isSquare) RecognizedShapeKind.SQUARE else RecognizedShapeKind.RECTANGLE
            return Triple(kind, closed, computeCentroid(worldCorners))
        }

        val quad = corners + corners.first()
        return Triple(RecognizedShapeKind.POLYGON, quad, center)
    }

    private data class EllipseFit(
        val rx: Float,
        val ry: Float,
        val angleRad: Float,
        val aspectRatio: Float,
        val radialError: Float
    )

    private fun evaluateEllipseFit(pts: List<Offset>, centroid: Offset): EllipseFit {
        var sxx = 0.0
        var syy = 0.0
        var sxy = 0.0
        for (p in pts) {
            val dx = (p.x - centroid.x).toDouble()
            val dy = (p.y - centroid.y).toDouble()
            sxx += dx * dx
            syy += dy * dy
            sxy += dx * dy
        }
        val n = pts.size.coerceAtLeast(1)
        sxx /= n
        syy /= n
        sxy /= n

        val angleRad = (0.5 * atan2(2.0 * sxy, sxx - syy)).toFloat()
        val cosA = cos(-angleRad)
        val sinA = sin(-angleRad)

        var maxAbsX = 1f
        var maxAbsY = 1f
        val localPts = pts.map { p ->
            val dx = p.x - centroid.x
            val dy = p.y - centroid.y
            val lx = dx * cosA - dy * sinA
            val ly = dx * sinA + dy * cosA
            if (abs(lx) > maxAbsX) maxAbsX = abs(lx)
            if (abs(ly) > maxAbsY) maxAbsY = abs(ly)
            Offset(lx, ly)
        }

        val rx = maxAbsX.coerceAtLeast(6f)
        val ry = maxAbsY.coerceAtLeast(6f)
        val errors = localPts.map { p ->
            val normR = sqrt((p.x / rx) * (p.x / rx) + (p.y / ry) * (p.y / ry))
            abs(normR - 1f)
        }
        val meanErr = errors.average().toFloat()
        val aspect = min(rx, ry) / max(rx, ry)
        return EllipseFit(
            rx = rx,
            ry = ry,
            angleRad = angleRad,
            aspectRatio = aspect,
            radialError = meanErr
        )
    }

    private fun rdpSimplify(points: List<Offset>, epsilon: Float): List<Offset> {
        if (points.size < 3) return points
        var maxDist = 0f
        var index = 0
        val start = points.first()
        val end = points.last()
        for (i in 1 until points.lastIndex) {
            val d = pointToSegmentDistance(points[i], start, end)
            if (d > maxDist) {
                maxDist = d
                index = i
            }
        }
        return if (maxDist > epsilon) {
            val left = rdpSimplify(points.subList(0, index + 1), epsilon)
            val right = rdpSimplify(points.subList(index, points.size), epsilon)
            left.dropLast(1) + right
        } else {
            listOf(start, end)
        }
    }

    private fun cleanPolygonCorners(
        simplified: List<Offset>,
        minEdgeDist: Float,
        collinearCosThreshold: Float
    ): List<Offset> {
        val pts = simplified.dropLast(1).toMutableList()
        if (pts.size < 3) return pts

        // Remove very close consecutive vertices
        var i = 0
        while (i < pts.size && pts.size > 3) {
            val next = (i + 1) % pts.size
            if (hypot(pts[next].x - pts[i].x, pts[next].y - pts[i].y) < minEdgeDist) {
                pts.removeAt(next)
            } else {
                i++
            }
        }

        // Remove near-collinear midpoint vertices
        var removed = true
        while (removed && pts.size > 3) {
            removed = false
            for (k in pts.indices) {
                val prev = pts[(k - 1 + pts.size) % pts.size]
                val cur = pts[k]
                val next = pts[(k + 1) % pts.size]
                val v1x = prev.x - cur.x
                val v1y = prev.y - cur.y
                val v2x = next.x - cur.x
                val v2y = next.y - cur.y
                val mag = (hypot(v1x, v1y) * hypot(v2x, v2y)).coerceAtLeast(1e-3f)
                val cosTheta = (v1x * v2x + v1y * v2y) / mag
                if (cosTheta <= collinearCosThreshold) {
                    pts.removeAt(k)
                    removed = true
                    break
                }
            }
        }
        return pts
    }

    private fun deduplicateSequential(pts: List<Offset>, minDist: Float): List<Offset> {
        if (pts.isEmpty()) return emptyList()
        val out = ArrayList<Offset>(pts.size)
        out.add(pts.first())
        for (i in 1 until pts.size) {
            val p = pts[i]
            val prev = out.last()
            if (hypot(p.x - prev.x, p.y - prev.y) >= minDist || i == pts.lastIndex) {
                out.add(p)
            }
        }
        return out
    }

    private fun resampleUniform(pts: List<Offset>, count: Int): List<Offset> {
        if (pts.size < 2 || count < 2) return pts
        val totalLen = polylineLength(pts).coerceAtLeast(1f)
        val step = totalLen / (count - 1)
        val out = ArrayList<Offset>(count)
        out.add(pts.first())
        var accumulated = 0f
        var i = 1
        var prev = pts.first()
        while (i < pts.size && out.size < count) {
            val cur = pts[i]
            val d = hypot(cur.x - prev.x, cur.y - prev.y)
            if (accumulated + d >= step) {
                val t = ((step - accumulated) / d.coerceAtLeast(1e-4f)).coerceIn(0f, 1f)
                val nx = prev.x + t * (cur.x - prev.x)
                val ny = prev.y + t * (cur.y - prev.y)
                val interpolated = Offset(nx, ny)
                out.add(interpolated)
                prev = interpolated
                accumulated = 0f
            } else {
                accumulated += d
                prev = cur
                i++
            }
        }
        while (out.size < count) {
            out.add(pts.last())
        }
        return out
    }

    private fun polylineLength(pts: List<Offset>): Float {
        var total = 0f
        for (i in 1 until pts.size) {
            total += hypot(pts[i].x - pts[i - 1].x, pts[i].y - pts[i - 1].y)
        }
        return total
    }

    private fun computeCentroid(pts: List<Offset>): Offset {
        if (pts.isEmpty()) return Offset.Zero
        var sx = 0f
        var sy = 0f
        for (p in pts) {
            sx += p.x
            sy += p.y
        }
        return Offset(sx / pts.size, sy / pts.size)
    }

    private fun pointToSegmentDistance(p: Offset, a: Offset, b: Offset): Float {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val lenSq = dx * dx + dy * dy
        if (lenSq < 1e-4f) return hypot(p.x - a.x, p.y - a.y)
        val t = (((p.x - a.x) * dx + (p.y - a.y) * dy) / lenSq).coerceIn(0f, 1f)
        val projX = a.x + t * dx
        val projY = a.y + t * dy
        return hypot(p.x - projX, p.y - projY)
    }
}
