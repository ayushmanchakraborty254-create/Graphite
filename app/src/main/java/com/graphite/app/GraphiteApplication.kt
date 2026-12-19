package com.graphite.app

import android.app.Application
import com.graphite.app.core.drive.GoogleDriveManager
import com.graphite.app.core.security.SecureStorage
import com.graphite.app.core.supabase.SupabaseAuthManager
import com.graphite.app.core.supabase.SupabaseNotesRepository
import com.graphite.app.core.supabase.SupabaseSyncManager

class GraphiteApplication : Application() {

    lateinit var secureStorage: SecureStorage
        private set

    lateinit var supabaseAuthManager: SupabaseAuthManager
        private set

    lateinit var supabaseNotesRepository: SupabaseNotesRepository
        private set

    lateinit var supabaseSyncManager: SupabaseSyncManager
        private set

    lateinit var googleDriveManager: GoogleDriveManager
        private set

    lateinit var googleAccountManager: com.graphite.app.core.auth.GoogleAccountManager
        private set

    val isGoogleAccountManagerInitialized: Boolean
        get() = ::googleAccountManager.isInitialized

    lateinit var fileImportManager: com.graphite.app.core.importer.FileImportManager
        private set

    lateinit var voiceRecorderManager: com.graphite.app.core.voice.VoiceRecorderManager
        private set

    lateinit var appUpdateManager: com.graphite.app.core.updater.AppUpdateManager
        private set

    @Volatile
    var consecutiveCrashCount: Int = 0
        private set

    @Volatile
    var lastCrashReport: String? = null
        private set

    @Volatile
    var shouldStartInSafeMode: Boolean = false
        private set

    @Volatile
    var safeWorkspaceMode: Boolean = false

    @Volatile
    private var launchHealthyMarked: Boolean = false

    @Volatile
    private var currentBreadcrumb: String = "app_boot"

    override fun onCreate() {
        super.onCreate()
        instance = this

        try {
            val crashPrefs = getSharedPreferences("graphite_crash_guard", MODE_PRIVATE)
            val recordedCount = crashPrefs.getInt("consecutive_crashes", 0)
            val previousInProgress = crashPrefs.getBoolean("startup_in_progress", false)
            val previousBreadcrumb = crashPrefs.getString("last_breadcrumb", null)
            val recordedReport = crashPrefs.getString("last_crash_report", null)

            val assessment = com.graphite.app.core.crash.CrashGuardTracker.assessPreviousLaunch(
                recordedCrashCount = recordedCount,
                previousStartupInProgress = previousInProgress,
                previousBreadcrumb = previousBreadcrumb,
                recordedCrashReport = recordedReport,
                deviceSummary = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} (Android ${android.os.Build.VERSION.RELEASE} / API ${android.os.Build.VERSION.SDK_INT})",
                versionSummary = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}, ${BuildConfig.GIT_COMMIT_SHA})"
            )

            consecutiveCrashCount = assessment.consecutiveCrashCount
            shouldStartInSafeMode = assessment.shouldEnterSafeMode
            lastCrashReport = assessment.lastCrashReport

            val editor = crashPrefs.edit()
                .putBoolean("startup_in_progress", true)
                .putInt("consecutive_crashes", consecutiveCrashCount)
                .putString("last_breadcrumb", "app_onCreate_start")
            if (assessment.detectedSilentTermination && !assessment.lastCrashReport.isNullOrBlank()) {
                editor.putString("last_crash_report", assessment.lastCrashReport)
            }
            editor.commit()
        } catch (_: Throwable) {}

        setupGlobalCrashHandler()

        runInitStep("init_secure_storage") {
            secureStorage = SecureStorage.create(this)
        }
        runInitStep("init_supabase_auth") {
            supabaseAuthManager = SupabaseAuthManager(secureStorage)
        }
        runInitStep("init_supabase_repo") {
            supabaseNotesRepository = SupabaseNotesRepository(supabaseAuthManager)
        }
        runInitStep("init_supabase_sync") {
            supabaseSyncManager = SupabaseSyncManager(supabaseAuthManager, supabaseNotesRepository)
        }
        runInitStep("init_google_drive") {
            googleDriveManager = GoogleDriveManager(secureStorage)
        }
        runInitStep("init_google_account") {
            // Initialize googleAccountManager AFTER googleDriveManager so startup account hooks never race
            googleAccountManager = com.graphite.app.core.auth.GoogleAccountManager(
                secureStorage = secureStorage,
                supabaseAuthManager = supabaseAuthManager,
                context = this
            )
        }
        runInitStep("init_file_import") {
            fileImportManager = com.graphite.app.core.importer.FileImportManager(
                supabaseAuthManager = supabaseAuthManager,
                supabaseSyncManager = supabaseSyncManager
            )
        }
        runInitStep("init_voice_recorder") {
            voiceRecorderManager = com.graphite.app.core.voice.VoiceRecorderManager(this)
        }
        runInitStep("init_app_updater") {
            appUpdateManager = com.graphite.app.core.updater.AppUpdateManager()
        }
        runInitStep("init_repository_storage") {
            com.graphite.app.data.repository.GraphiteRepository.initStorage(this)
        }
        runInitStep("schedule_startup_delta_sync") {
            if (!safeWorkspaceMode && !shouldStartInSafeMode) {
                com.graphite.app.core.sync.GraphiteSyncScheduler.scheduleStartupSync(this)
            }
        }
        recordBreadcrumb("app_onCreate_done")
    }

    private inline fun runInitStep(step: String, block: () -> Unit) {
        recordBreadcrumb(step)
        try {
            block()
        } catch (e: Throwable) {
            android.util.Log.e("GraphiteApplication", "Startup step '$step' failed: ${e.message}", e)
            appendStartupErrorReport(step, e)
        }
    }

    private fun appendStartupErrorReport(step: String, throwable: Throwable) {
        val snippet = buildString {
            appendLine("Startup non-fatal error at '$step': ${throwable.javaClass.name}: ${throwable.message}")
            appendLine(android.util.Log.getStackTraceString(throwable).take(1500))
        }
        val combined = listOfNotNull(lastCrashReport, snippet).joinToString("\n---\n").take(6000)
        lastCrashReport = combined
        shouldStartInSafeMode = true
        consecutiveCrashCount = maxOf(consecutiveCrashCount, 1)
        try {
            getSharedPreferences("graphite_crash_guard", MODE_PRIVATE)
                .edit()
                .putInt("consecutive_crashes", consecutiveCrashCount)
                .putString("last_crash_report", combined)
                .commit()
        } catch (_: Throwable) {}
    }

    fun recordBreadcrumb(step: String) {
        currentBreadcrumb = step
        if (launchHealthyMarked) return
        try {
            getSharedPreferences("graphite_crash_guard", MODE_PRIVATE)
                .edit()
                .putString("last_breadcrumb", step)
                .commit()
        } catch (_: Throwable) {}
    }

    fun markLaunchHealthy() {
        launchHealthyMarked = true
        consecutiveCrashCount = 0
        shouldStartInSafeMode = false
        try {
            getSharedPreferences("graphite_crash_guard", MODE_PRIVATE)
                .edit()
                .putBoolean("startup_in_progress", false)
                .putInt("consecutive_crashes", 0)
                .apply()
        } catch (_: Throwable) {}
    }

    fun clearLastCrashReport() {
        lastCrashReport = null
        shouldStartInSafeMode = false
        consecutiveCrashCount = 0
        try {
            getSharedPreferences("graphite_crash_guard", MODE_PRIVATE)
                .edit()
                .remove("last_crash_report")
                .putInt("consecutive_crashes", 0)
                .apply()
        } catch (_: Throwable) {}
    }

    fun clearTemporaryCachesSafely() {
        try {
            cacheDir.listFiles()?.forEach { child ->
                try {
                    child.deleteRecursively()
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    private fun setupGlobalCrashHandler() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            android.util.Log.e("GraphiteFatal", "FATAL CRASH on thread ${thread.name}: ${throwable.message}", throwable)
            val report = buildString {
                appendLine("Device: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} (Android ${android.os.Build.VERSION.RELEASE} / API ${android.os.Build.VERSION.SDK_INT})")
                appendLine("Version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}, ${BuildConfig.GIT_COMMIT_SHA})")
                appendLine("Time: ${java.util.Date()}")
                appendLine("Last Step: $currentBreadcrumb")
                appendLine("Thread: ${thread.name}")
                appendLine("Exception: ${throwable.javaClass.name}: ${throwable.message}")
                appendLine("StackTrace:")
                append(android.util.Log.getStackTraceString(throwable))
            }.take(6000)

            try {
                getSharedPreferences("graphite_crash_guard", MODE_PRIVATE)
                    .edit()
                    .putBoolean("startup_in_progress", false)
                    .putInt("consecutive_crashes", (consecutiveCrashCount + 1).coerceAtMost(10))
                    .putString("last_crash_report", report)
                    .commit()
            } catch (_: Throwable) {}

            try {
                val crashFile = java.io.File(filesDir, "graphite_fatal_crash.txt")
                crashFile.writeText(report)
            } catch (_: Throwable) {}
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }


    companion object {
        lateinit var instance: GraphiteApplication
            private set
    }
}
