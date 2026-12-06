package com.graphite.app.feature.workspace.gesture

import kotlin.math.abs

/**
 * Coordinates touch-vs-stylus separation for canvas pan/pinch gestures so palm placement
 * never causes unwanted pinch-zoom jumps or stray scroll jerks while writing.
 */
class PalmPinchGuard(
    private val stylusLockoutMs: Long = 850L,
    private val pinchSlopPx: Float = 28f,
    private val minPinchSpanPx: Float = 56f,
    private val singleFingerStylusDragSlopPx: Float = 16f
) {
    private var lastStylusSeenMs: Long = 0L
    private var pinchAnchorSpan: Float? = null
    private var pinchArmed: Boolean = false

    fun onStylusSignal(nowMs: Long) {
        lastStylusSeenMs = nowMs
        resetPinch()
    }

    fun isWithinStylusLockout(nowMs: Long): Boolean {
        if (lastStylusSeenMs == 0L) return false
        return (nowMs - lastStylusSeenMs) in 0L..stylusLockoutMs
    }

    fun effectiveSingleFingerDragSlop(nowMs: Long): Float {
        return if (isWithinStylusLockout(nowMs)) singleFingerStylusDragSlopPx else 2.5f
    }

    /**
     * Evaluates a 2-finger pinch update. Only allows pinching when:
     * - exactly 2 real touch pointers are down,
     * - no stylus signal was active within [stylusLockoutMs] (unless already latched cleanly),
     * - span exceeds [minPinchSpanPx],
     * - cumulative span delta exceeds [pinchSlopPx] before arming,
     * - per-frame zoom ratio is physically plausible (rejecting split-palm contact jumps).
     */
    fun evaluatePinchStep(
        touchCount: Int,
        hasStylusOrUnknown: Boolean,
        previousSpan: Float?,
        currentSpan: Float,
        nowMs: Long,
        penModeActive: Boolean
    ): PinchStepResult {
        if (touchCount != 2 || hasStylusOrUnknown) {
            resetPinch()
            return PinchStepResult(shouldZoom = false, factor = 1f, isPinching = false)
        }

        if (penModeActive && !pinchArmed && isWithinStylusLockout(nowMs)) {
            resetPinch()
            return PinchStepResult(shouldZoom = false, factor = 1f, isPinching = false)
        }

        if (currentSpan < minPinchSpanPx) {
            return PinchStepResult(shouldZoom = false, factor = 1f, isPinching = pinchArmed)
        }

        val anchor = pinchAnchorSpan
        if (anchor == null) {
            pinchAnchorSpan = currentSpan
            return PinchStepResult(shouldZoom = false, factor = 1f, isPinching = false)
        }

        if (!pinchArmed) {
            if (abs(currentSpan - anchor) < pinchSlopPx) {
                return PinchStepResult(shouldZoom = false, factor = 1f, isPinching = false)
            }
            pinchArmed = true
        }

        val prev = previousSpan ?: currentSpan
        if (prev < minPinchSpanPx) {
            return PinchStepResult(shouldZoom = false, factor = 1f, isPinching = pinchArmed)
        }

        val rawFactor = currentSpan / prev
        // Reject sudden multi-blob palm contact shifts that jump > 18% in a single frame
        if (rawFactor !in 0.84f..1.19f) {
            return PinchStepResult(shouldZoom = false, factor = 1f, isPinching = pinchArmed)
        }

        return PinchStepResult(shouldZoom = true, factor = rawFactor, isPinching = true)
    }

    fun resetPinch() {
        pinchAnchorSpan = null
        pinchArmed = false
    }

    data class PinchStepResult(
        val shouldZoom: Boolean,
        val factor: Float,
        val isPinching: Boolean
    )
}
