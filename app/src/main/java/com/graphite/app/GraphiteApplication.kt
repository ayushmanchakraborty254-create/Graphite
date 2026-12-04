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

    override fun onCreate() {
        super.onCreate()
        instance = this

        try {
            val crashPrefs = getSharedPreferences("graphite_crash_guard", MODE_PRIVATE)
            consecutiveCrashCount = crashPrefs.getInt("consecutive_crashes", 0)
            lastCrashReport = crashPrefs.getString("last_crash_report", null)
        } catch (_: Throwable) {}

        setupGlobalCrashHandler()

        secureStorage = SecureStorage.create(this)
        supabaseAuthManager = SupabaseAuthManager(secureStorage)
        supabaseNotesRepository = SupabaseNotesRepository(supabaseAuthManager)
        supabaseSyncManager = SupabaseSyncManager(supabaseAuthManager, supabaseNotesRepository)
        googleDriveManager = GoogleDriveManager(secureStorage)

        // Initialize googleAccountManager AFTER googleDriveManager so startup account hooks never race
        googleAccountManager = com.graphite.app.core.auth.GoogleAccountManager(
            secureStorage = secureStorage,
            supabaseAuthManager = supabaseAuthManager,
            context = this
        )

        fileImportManager = com.graphite.app.core.importer.FileImportManager(
            supabaseAuthManager = supabaseAuthManager,
            supabaseSyncManager = supabaseSyncManager
        )
        voiceRecorderManager = com.graphite.app.core.voice.VoiceRecorderManager(this)
        appUpdateManager = com.graphite.app.core.updater.AppUpdateManager()

        try {
            com.graphite.app.data.repository.GraphiteRepository.initStorage(this)
        } catch (e: Throwable) {
            android.util.Log.e("GraphiteApplication", "Failed to initialize storage on startup: ${e.message}", e)
        }
    }

    fun markLaunchHealthy() {
        consecutiveCrashCount = 0
        try {
            getSharedPreferences("graphite_crash_guard", MODE_PRIVATE)
                .edit()
                .putInt("consecutive_crashes", 0)
                .apply()
        } catch (_: Throwable) {}
    }

    fun clearLastCrashReport() {
        lastCrashReport = null
        try {
            getSharedPreferences("graphite_crash_guard", MODE_PRIVATE)
                .edit()
                .remove("last_crash_report")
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
                appendLine("Thread: ${thread.name}")
                appendLine("Exception: ${throwable.javaClass.name}: ${throwable.message}")
                appendLine("StackTrace:")
                append(android.util.Log.getStackTraceString(throwable))
            }.take(6000)

            try {
                getSharedPreferences("graphite_crash_guard", MODE_PRIVATE)
                    .edit()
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
