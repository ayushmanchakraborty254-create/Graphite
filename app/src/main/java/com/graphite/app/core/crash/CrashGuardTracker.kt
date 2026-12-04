package com.graphite.app.core.crash

/**
 * Pure state-transition logic for startup crash detection.
 *
 * Detects both JVM uncaught exceptions (recorded explicitly) and silent native/RenderThread/OOM
 * terminations via the [previousStartupInProgress] heartbeat flag.
 */
data class StartupCrashAssessment(
    val consecutiveCrashCount: Int,
    val shouldEnterSafeMode: Boolean,
    val lastCrashReport: String?,
    val detectedSilentTermination: Boolean
)

object CrashGuardTracker {

    fun assessPreviousLaunch(
        recordedCrashCount: Int,
        previousStartupInProgress: Boolean,
        previousBreadcrumb: String?,
        recordedCrashReport: String?,
        deviceSummary: String,
        versionSummary: String
    ): StartupCrashAssessment {
        val detectedSilent = previousStartupInProgress
        val effectiveCount = when {
            detectedSilent -> maxOf(recordedCrashCount, 1).coerceAtMost(10)
            !recordedCrashReport.isNullOrBlank() -> maxOf(recordedCrashCount, 1).coerceAtMost(10)
            else -> recordedCrashCount.coerceIn(0, 10)
        }

        val effectiveReport = when {
            !recordedCrashReport.isNullOrBlank() -> recordedCrashReport
            detectedSilent -> buildString {
                appendLine("Device: $deviceSummary")
                appendLine("Version: $versionSummary")
                appendLine("Reason: Unexpected / Native termination before startup settled")
                appendLine("Last reached step: ${previousBreadcrumb?.ifBlank { "unknown" } ?: "unknown"}")
            }
            else -> null
        }

        return StartupCrashAssessment(
            consecutiveCrashCount = effectiveCount,
            shouldEnterSafeMode = effectiveCount >= 1 || !effectiveReport.isNullOrBlank(),
            lastCrashReport = effectiveReport,
            detectedSilentTermination = detectedSilent
        )
    }
}
