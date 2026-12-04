package com.graphite.app.core.crash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashGuardTrackerTest {

    @Test
    fun healthyCleanBootDoesNotEnterSafeMode() {
        val result = CrashGuardTracker.assessPreviousLaunch(
            recordedCrashCount = 0,
            previousStartupInProgress = false,
            previousBreadcrumb = "ui_tab_recent",
            recordedCrashReport = null,
            deviceSummary = "Motorola Moto Pad 60 Pro",
            versionSummary = "1.0.0"
        )

        assertEquals(0, result.consecutiveCrashCount)
        assertFalse(result.shouldEnterSafeMode)
        assertFalse(result.detectedSilentTermination)
        assertNull(result.lastCrashReport)
    }

    @Test
    fun silentNativeOrRenderThreadCrashEntersSafeModeOnSingleOccurrence() {
        val result = CrashGuardTracker.assessPreviousLaunch(
            recordedCrashCount = 0,
            previousStartupInProgress = true,
            previousBreadcrumb = "ui_tab_recent",
            recordedCrashReport = null,
            deviceSummary = "Motorola Moto Pad 60 Pro",
            versionSummary = "1.0.0 (abc)"
        )

        assertEquals(1, result.consecutiveCrashCount)
        assertTrue(result.shouldEnterSafeMode)
        assertTrue(result.detectedSilentTermination)
        assertTrue(result.lastCrashReport!!.contains("Last reached step: ui_tab_recent"))
        assertTrue(result.lastCrashReport!!.contains("Unexpected / Native termination"))
    }

    @Test
    fun capturedJvmCrashEntersSafeModeImmediately() {
        val result = CrashGuardTracker.assessPreviousLaunch(
            recordedCrashCount = 1,
            previousStartupInProgress = false,
            previousBreadcrumb = "init_repository_storage",
            recordedCrashReport = "Exception: java.lang.IllegalStateException: Boom",
            deviceSummary = "Motorola Moto Pad 60 Pro",
            versionSummary = "1.0.0"
        )

        assertEquals(1, result.consecutiveCrashCount)
        assertTrue(result.shouldEnterSafeMode)
        assertFalse(result.detectedSilentTermination)
        assertEquals("Exception: java.lang.IllegalStateException: Boom", result.lastCrashReport)
    }

    @Test
    fun orphanCrashReportWithoutCounterStillTriggersSafeMode() {
        val result = CrashGuardTracker.assessPreviousLaunch(
            recordedCrashCount = 0,
            previousStartupInProgress = false,
            previousBreadcrumb = null,
            recordedCrashReport = "Fatal trace saved",
            deviceSummary = "Device",
            versionSummary = "1.0.0"
        )

        assertEquals(1, result.consecutiveCrashCount)
        assertTrue(result.shouldEnterSafeMode)
    }
}
