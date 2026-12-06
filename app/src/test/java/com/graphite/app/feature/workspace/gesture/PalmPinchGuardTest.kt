package com.graphite.app.feature.workspace.gesture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PalmPinchGuardTest {

    @Test
    fun blocksPinchWithinStylusHoverOrTouchLockout() {
        val guard = PalmPinchGuard(stylusLockoutMs = 850L, pinchSlopPx = 28f, minPinchSpanPx = 56f)
        guard.onStylusSignal(nowMs = 1000L)

        // Establish anchor while within lockout
        val r1 = guard.evaluatePinchStep(
            touchCount = 2,
            hasStylusOrUnknown = false,
            previousSpan = null,
            currentSpan = 120f,
            nowMs = 1200L,
            penModeActive = true
        )
        assertFalse(r1.shouldZoom)
        assertFalse(r1.isPinching)

        // Large span expansion still within 850ms lockout -> must NOT zoom!
        val r2 = guard.evaluatePinchStep(
            touchCount = 2,
            hasStylusOrUnknown = false,
            previousSpan = 120f,
            currentSpan = 180f,
            nowMs = 1500L,
            penModeActive = true
        )
        assertFalse(r2.shouldZoom)
        assertFalse(r2.isPinching)
        assertEquals(16f, guard.effectiveSingleFingerDragSlop(1500L), 0.01f)
    }

    @Test
    fun blocksThreeContactsAndPalmOrUnknownPointers() {
        val guard = PalmPinchGuard()

        val threeContacts = guard.evaluatePinchStep(
            touchCount = 3,
            hasStylusOrUnknown = false,
            previousSpan = 150f,
            currentSpan = 210f,
            nowMs = 5000L,
            penModeActive = true
        )
        assertFalse(threeContacts.shouldZoom)

        val palmPointer = guard.evaluatePinchStep(
            touchCount = 2,
            hasStylusOrUnknown = true,
            previousSpan = 150f,
            currentSpan = 210f,
            nowMs = 5000L,
            penModeActive = true
        )
        assertFalse(palmPointer.shouldZoom)
    }

    @Test
    fun engagesIntentionalTwoFingerPinchBeyondSlopAndRejectsFrameSpike() {
        val guard = PalmPinchGuard(stylusLockoutMs = 850L, pinchSlopPx = 28f, minPinchSpanPx = 56f)

        // First touch down sets anchor
        val init = guard.evaluatePinchStep(2, false, null, 200f, 3000L, true)
        assertFalse(init.isPinching)

        // Tiny palm tremor (< 28px slop) does not engage pinch
        val smallShift = guard.evaluatePinchStep(2, false, 200f, 214f, 3020L, true)
        assertFalse(smallShift.shouldZoom)
        assertFalse(smallShift.isPinching)

        // Coherent intentional expansion (> 28px from anchor and <= 1.19x per frame) engages pinch
        val engage = guard.evaluatePinchStep(2, false, 214f, 232f, 3040L, true)
        assertTrue(engage.isPinching)
        assertTrue(engage.shouldZoom)
        assertEquals(232f / 214f, engage.factor, 0.001f)

        // Extreme single-frame jump (> 1.19x) is dropped cleanly
        val spike = guard.evaluatePinchStep(2, false, 232f, 340f, 3060L, true)
        assertFalse(spike.shouldZoom)
    }
}
