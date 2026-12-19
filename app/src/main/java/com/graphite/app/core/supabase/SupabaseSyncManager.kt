package com.graphite.app.core.supabase

import com.graphite.app.data.model.FolderItem
import com.graphite.app.data.model.NotebookItem
import com.graphite.app.data.repository.GraphiteRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray

sealed interface SupabaseSyncStatus {
    data object Idle : SupabaseSyncStatus
    data object Syncing : SupabaseSyncStatus
    data class Success(val syncedCount: Int, val timestampMillis: Long = System.currentTimeMillis()) : SupabaseSyncStatus
    data class Error(val message: String) : SupabaseSyncStatus
    data object Unauthenticated : SupabaseSyncStatus
}

class SupabaseSyncManager(
    private val authManager: SupabaseAuthManager,
    private val notesRepository: SupabaseNotesRepository,
    private val graphiteRepository: GraphiteRepository = GraphiteRepository,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {

    private val syncScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + ioDispatcher)
    private val syncMutex = Mutex()
    private var autoSyncJob: kotlinx.coroutines.Job? = null

    private val _syncStatus = MutableStateFlow<SupabaseSyncStatus>(SupabaseSyncStatus.Idle)
    val syncStatus: StateFlow<SupabaseSyncStatus> = _syncStatus.asStateFlow()

    private fun getFolderRegistryId(userId: String): String {
        return java.util.UUID.nameUUIDFromBytes("graphite_folders_registry_$userId".toByteArray()).toString()
    }

    /**
     * Silently triggers automatic background synchronization for notes with debouncing.
     * Safe to call on note edits, app startup, tab navigation, or note deletions.
     */
    fun triggerAutoSync(debounceMs: Long = 300L) {
        if (!authManager.isAuthenticated()) return
        autoSyncJob?.cancel()
        autoSyncJob = syncScope.launch {
            if (debounceMs > 0) {
                kotlinx.coroutines.delay(debounceMs)
            }
            try {
                syncNotes()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                // Background auto-sync is silent and non-blocking
            }
        }
    }

    /**
     * Executes two-way cross-device synchronization between local repository and Supabase.
     *
     * SECURITY INVARIANTS & POLICIES:
     * 1. Requires active authentication under Postgres Row Level Security (RLS).
     * 2. Notes are strictly partitioned by authenticated Supabase user ID.
     * 3. Deterministic conflict handling (Last-Write-Wins based on updatedAtMillis).
     * 4. Deletions are propagated safely across devices using tombstone reconciliation.
     * 5. Offline-first: works offline and reconciles when connectivity resumes.
     * 6. Completely isolated from Google Drive: NEVER invokes Google Drive API or creates Drive files.
     */
    suspend fun syncNotes(): Result<Int> = withContext(ioDispatcher) {
        syncMutex.withLock {
        if (!authManager.hasVerifiedGoTrueSession()) {
            try {
                val app = com.graphite.app.GraphiteApplication.instance
                if (app.isGoogleAccountManagerInitialized) {
                    app.googleAccountManager.ensureAuthenticatedWithSupabase(app)
                }
            } catch (_: Throwable) {}
        }

        val freshSessionResult = authManager.getFreshSession()
        if (freshSessionResult.isFailure && !authManager.isAuthenticated()) {
            _syncStatus.value = SupabaseSyncStatus.Unauthenticated
            return@withLock Result.failure(
                SecurityException("Authentication required: Please sign in to sync notes with Supabase.")
            )
        }

        val session = freshSessionResult.getOrNull() ?: authManager.currentSession
        val activeUid = authManager.currentUserId ?: session?.user?.id ?: graphiteRepository.getActiveUserId() ?: "user"
        val foldersRegistryId = getFolderRegistryId(activeUid)

        _syncStatus.value = SupabaseSyncStatus.Syncing

        try {
            // 1. Fetch remote notes from Supabase for this user first
            val remoteNotesResult = notesRepository.fetchNotes()
            if (remoteNotesResult.isFailure) {
                val ex = remoteNotesResult.exceptionOrNull()
                _syncStatus.value = SupabaseSyncStatus.Error(ex?.message ?: "Failed to fetch remote notes")
                return@withLock Result.failure(ex ?: Exception("Fetch failed"))
            }

            val rawRemoteNotes = remoteNotesResult.getOrThrow()

            // 1A. Reconcile folders from Supabase registry note
            val foldersRegistryCandidates = rawRemoteNotes.filter {
                !it.isDeleted && (
                    it.id == foldersRegistryId ||
                    it.id == "graphite_folders_registry" ||
                    it.title == "__GRAPHITE_FOLDERS__"
                )
            }
            var folderRegistryParsedCleanly = true
            val targetSyncUserId = graphiteRepository.getActiveUserId() ?: activeUid
            for (foldersRegistryNote in foldersRegistryCandidates.sortedBy { it.updatedAtMillis }) {
                try {
                    val line = foldersRegistryNote.previewLines.find { it.contains("[GRAPHITE_FOLDERS_START]") }
                    val rawJson = line?.substringAfter("[GRAPHITE_FOLDERS_START]")?.substringBefore("[GRAPHITE_FOLDERS_END]")
                        ?: ""
                    if (rawJson.isNotBlank()) {
                        val arr = JSONArray(rawJson)
                        val remoteFolders = mutableListOf<FolderItem>()
                        for (i in 0 until arr.length()) {
                            remoteFolders.add(graphiteRepository.folderFromJson(arr.getJSONObject(i)))
                        }
                        graphiteRepository.reconcileRemoteFolders(remoteFolders, targetUserId = targetSyncUserId)
                    }
                } catch (e: Exception) {
                    folderRegistryParsedCleanly = false
                    android.util.Log.e("SupabaseSyncManager", "Failed to deserialize folders registry: ${e.message}", e)
                }
            }

            // Clean up any legacy non-UUID or duplicate registry notes from Supabase only after merging them cleanly
            if (folderRegistryParsedCleanly) {
                for (dup in foldersRegistryCandidates) {
                    if (dup.id != foldersRegistryId) {
                        try {
                            notesRepository.deleteNote(dup.id)
                        } catch (_: Exception) {}
                    }
                }
            }

            val remoteNotes = rawRemoteNotes.filter {
                it.id != foldersRegistryId &&
                it.id != "graphite_folders_registry" &&
                it.title != "__GRAPHITE_FOLDERS__"
            }

            val cleanRemoteNotes = remoteNotes
            val remoteMap = cleanRemoteNotes.associateBy { it.id }

            // 2. Identify local notes that are genuinely newer than remote or local-only (prevent resurrecting cloud tombstones)
            val localNotes = graphiteRepository.getAllNotesForActiveUser()
            val pendingLocalNotesToUpload = localNotes.filter { local ->
                val remote = remoteMap[local.id]
                if (remote == null) {
                    !local.isDeleted
                } else if (remote.isDeleted) {
                    false // Never re-upload if cloud already has a deletion tombstone
                } else {
                    local.updatedAtMillis > remote.updatedAtMillis ||
                    (local.updatedAtMillis >= remote.updatedAtMillis && local.mimeType != null && remote.mimeType == null) ||
                    (local.folderId != remote.folderId && local.updatedAtMillis >= remote.updatedAtMillis)
                }
            }

            // 3. Upload only newer/dirty local notes to Supabase via idempotent upsert
            // (Avoids blindly overwriting newer remote edits with stale local versions)
            if (pendingLocalNotesToUpload.isNotEmpty()) {
                notesRepository.upsertNotes(pendingLocalNotesToUpload).getOrThrow()
            }

            // 3A. Upload latest local folders registry note to Supabase only when needed and safe
            val localFolders = graphiteRepository.getAllFoldersForActiveUser(includeDeleted = true)
            if (folderRegistryParsedCleanly && localFolders.isNotEmpty()) {
                val maxLocalFolderUpdate = localFolders.maxOfOrNull { it.updatedAtMillis } ?: 0L
                val existingCloudRegistry = foldersRegistryCandidates.firstOrNull { it.id == foldersRegistryId }
                val needsFolderUpload = existingCloudRegistry == null || maxLocalFolderUpdate > existingCloudRegistry.updatedAtMillis
                if (needsFolderUpload) {
                    val fArr = JSONArray()
                    for (f in localFolders) {
                        fArr.put(graphiteRepository.folderToJson(f))
                    }
                    val registryNote = NotebookItem(
                        id = foldersRegistryId,
                        userId = activeUid,
                        title = "__GRAPHITE_FOLDERS__",
                        folderId = "system",
                        previewLines = listOf("[GRAPHITE_FOLDERS_START]$fArr[GRAPHITE_FOLDERS_END]"),
                        updatedAtMillis = maxOf(maxLocalFolderUpdate, System.currentTimeMillis())
                    )
                    val upsertResult = notesRepository.upsertNotes(listOf(registryNote))
                    if (upsertResult.isFailure) {
                        val err = upsertResult.exceptionOrNull()
                        android.util.Log.e("SupabaseSyncManager", "Failed to upsert folder registry note: ${err?.message}", err)
                    }
                }
            }

            // 4. Reconcile remote changes into local workspace (Last-Write-Wins and Tombstones)
            graphiteRepository.reconcileRemoteNotes(cleanRemoteNotes)

            val activeNotesCount = graphiteRepository.getAllNotesForActiveUser().count { !it.isDeleted }
            _syncStatus.value = SupabaseSyncStatus.Success(activeNotesCount)
            Result.success(activeNotesCount)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            val msg = t.message ?: "Failed to sync notes with Supabase"
            _syncStatus.value = SupabaseSyncStatus.Error(msg)
            Result.failure(if (t is Exception) t else RuntimeException(msg, t))
        }
        }
    }

    suspend fun deleteNoteFromCloud(notebookId: String): Result<Unit> = withContext(ioDispatcher) {
        notesRepository.deleteNote(notebookId)
    }

    suspend fun deleteNotesFromCloud(notebookIds: List<String>): Result<Unit> = withContext(ioDispatcher) {
        notesRepository.deleteNotes(notebookIds)
    }

    fun cancelSync() {
        autoSyncJob?.cancel()
        _syncStatus.value = SupabaseSyncStatus.Idle
    }

    fun resetStatus() {
        _syncStatus.value = SupabaseSyncStatus.Idle
    }
}
