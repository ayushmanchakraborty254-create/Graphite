package com.graphite.app.core.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.graphite.app.GraphiteApplication
import com.graphite.app.data.repository.GraphiteRepository
import java.util.concurrent.TimeUnit

/**
 * Background delta synchronization worker powered by Android WorkManager.
 *
 * Lifecycle behavior:
 * 1. Triggered once on app launch and whenever local changes/additions/deletions are recorded.
 * 2. Runs to completion in the background even if the user switches apps or closes Graphite.
 * 3. Only syncs changed/added/deleted items (Notes, Folders, Subfolders, Bookshelf) via Supabase delta watermark.
 * 4. Terminates cleanly once synced, consuming zero background resources until the next edit or app open.
 */
class GraphiteSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = try {
            GraphiteApplication.instance
        } catch (_: Throwable) {
            return Result.success()
        }

        if (app.safeWorkspaceMode) {
            return Result.success()
        }

        try {
            GraphiteRepository.initStorage(applicationContext)
        } catch (_: Throwable) {}

        try {
            if (app.isGoogleAccountManagerInitialized) {
                app.googleAccountManager.ensureAuthenticatedWithSupabase(applicationContext)
            }
        } catch (_: Throwable) {}

        if (!app.supabaseAuthManager.isAuthenticated()) {
            // Do not keep retrying in background when user is signed out or in guest mode
            return Result.success()
        }

        val syncResult = app.supabaseSyncManager.syncNotes()
        return if (syncResult.isSuccess) {
            Result.success()
        } else {
            val err = syncResult.exceptionOrNull()
            if (err is SecurityException || runAttemptCount >= 4) {
                Result.failure()
            } else {
                Result.retry()
            }
        }
    }
}

object GraphiteSyncScheduler {
    const val UNIQUE_SYNC_WORK_NAME = "graphite_delta_background_sync"

    fun scheduleStartupSync(context: Context) {
        scheduleDeltaSync(context, delayMs = 0L, requirePendingChanges = false)
    }

    fun scheduleDeltaSync(
        context: Context,
        delayMs: Long = 500L,
        requirePendingChanges: Boolean = true
    ) {
        try {
            val app = GraphiteApplication.instance
            if (app.safeWorkspaceMode) return
            if (!app.supabaseAuthManager.isAuthenticated()) return
            if (requirePendingChanges && !GraphiteRepository.hasPendingDirtyChanges()) return

            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = OneTimeWorkRequestBuilder<GraphiteSyncWorker>()
                .setConstraints(constraints)
                .apply {
                    if (delayMs > 0L) {
                        setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                    }
                }
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15L, TimeUnit.SECONDS)
                .build()

            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(
                    UNIQUE_SYNC_WORK_NAME,
                    ExistingWorkPolicy.REPLACE,
                    request
                )
        } catch (_: Throwable) {
            // Safe no-op in plain JVM unit test environments without WorkManager initialized
        }
    }
}
