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
        val targetSyncUserId = graphiteRepository.getActiveUserId() ?: activeUid
        val lastWatermark = authManager.getSyncString("watermark_$activeUid")?.toLongOrNull() ?: 0L
        val binHashJsonStr = authManager.getSyncString("bin_hashes_$activeUid")
        val uploadedBinHashes = try {
            if (!binHashJsonStr.isNullOrBlank()) {
                val obj = org.json.JSONObject(binHashJsonStr)
                val map = mutableMapOf<String, String>()
                for (k in obj.keys()) map[k] = obj.optString(k, "")
                map
            } else mutableMapOf()
        } catch (_: Throwable) {
            mutableMapOf()
        }

        _syncStatus.value = SupabaseSyncStatus.Syncing

        try {
            // 1. Fetch ONLY remote delta since last watermark (with small 2s clock-skew safety overlap for epoch millis)
            val fetchSince = if (lastWatermark > 1_000_000_000L) (lastWatermark - 2_000L) else lastWatermark
            val remoteNotesResult = notesRepository.fetchNotes(sinceUpdatedAtMillis = fetchSince)
            if (remoteNotesResult.isFailure) {
                val ex = remoteNotesResult.exceptionOrNull()
                _syncStatus.value = SupabaseSyncStatus.Error(ex?.message ?: "Failed to fetch remote notes")
                return@withLock Result.failure(ex ?: Exception("Fetch failed"))
            }

            val rawRemoteNotes = remoteNotesResult.getOrThrow()

            // 1A. Reconcile folders & nested subfolders from Supabase registry note (if present in delta)
            val foldersRegistryCandidates = rawRemoteNotes.filter {
                !it.isDeleted && (
                    it.id == foldersRegistryId ||
                    it.id == "graphite_folders_registry" ||
                    it.title == "__GRAPHITE_FOLDERS__"
                )
            }
            var folderRegistryParsedCleanly = true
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

            // 1B. Reconcile remote Bookshelf books from delta rows
            val remoteBookRows = rawRemoteNotes.filter {
                it.folderId == "__GRAPHITE_BOOK__" || it.previewLines.any { line -> line.startsWith("[GRAPHITE_BOOK:") }
            }
            val remoteBooks = remoteBookRows.mapNotNull { notesRepository.parseBookFromNote(it) }
            if (remoteBooks.isNotEmpty()) {
                graphiteRepository.reconcileRemoteBooks(remoteBooks, targetUserId = targetSyncUserId)
            }
            val remoteBookCloudMap = remoteBookRows.associateBy { it.id }

            // 1C. Remaining rows are Notes
            val cleanRemoteNotes = rawRemoteNotes.filter {
                it.id != foldersRegistryId &&
                it.id != "graphite_folders_registry" &&
                it.title != "__GRAPHITE_FOLDERS__" &&
                it.folderId != "__GRAPHITE_BOOK__" &&
                it.previewLines.none { line -> line.startsWith("[GRAPHITE_BOOK:") }
            }
            val remoteMap = cleanRemoteNotes.associateBy { it.id }

            // 2. Identify ONLY changed/added/deleted local notes (never re-upload untouched notes)
            val localNotes = graphiteRepository.getAllNotesForActiveUser()
            val dirtyNoteIds = graphiteRepository.getDirtyNoteIds(targetSyncUserId)
            val isFullBaseline = lastWatermark <= 0L

            val pendingLocalNotesToUpload = localNotes.filter { local ->
                val remote = remoteMap[local.id]
                if (remote != null && remote.isDeleted) {
                    false // Never resurrect cloud tombstones
                } else if (remote != null) {
                    local.updatedAtMillis > remote.updatedAtMillis ||
                        (local.updatedAtMillis >= remote.updatedAtMillis && local.mimeType != null && remote.mimeType == null) ||
                        (local.folderId != remote.folderId && local.updatedAtMillis >= remote.updatedAtMillis)
                } else if (isFullBaseline) {
                    !local.isDeleted
                } else {
                    local.id in dirtyNoteIds || (!local.isDeleted && local.updatedAtMillis > lastWatermark)
                }
            }

            // Compute attachment hashes so untouched PDFs/audio are NOT re-uploaded when only strokes/metadata changed
            val skipNoteAttachmentIds = mutableSetOf<String>()
            val computedNoteHashes = mutableMapOf<String, String>()
            for (note in pendingLocalNotesToUpload) {
                val f = note.filePath?.let { java.io.File(it) }
                if (f != null && f.exists()) {
                    val hash = notesRepository.computeFileSha256(f)
                    if (hash != null) {
                        computedNoteHashes[note.id] = hash
                        if (uploadedBinHashes[note.id] == hash) {
                            skipNoteAttachmentIds.add(note.id)
                        }
                    }
                }
            }

            // 3. Upload only dirty/new/updated local notes via idempotent upsert
            if (pendingLocalNotesToUpload.isNotEmpty()) {
                notesRepository.upsertNotes(pendingLocalNotesToUpload, skipAttachmentIds = skipNoteAttachmentIds).getOrThrow()
                computedNoteHashes.forEach { (id, hash) -> uploadedBinHashes[id] = hash }
            }

            // 3A. Upload local folders & nested subfolders registry ONLY when folders/subfolders actually changed
            val localFolders = graphiteRepository.getAllFoldersForActiveUser(includeDeleted = true)
            val foldersDirty = graphiteRepository.isFoldersDirty(targetSyncUserId)
            var uploadedFolders = false
            if (folderRegistryParsedCleanly && localFolders.isNotEmpty()) {
                val maxLocalFolderUpdate = localFolders.maxOfOrNull { it.updatedAtMillis } ?: 0L
                val existingCloudRegistry = foldersRegistryCandidates.firstOrNull { it.id == foldersRegistryId }
                val needsFolderUpload = foldersDirty ||
                    (isFullBaseline && (existingCloudRegistry == null || maxLocalFolderUpdate > existingCloudRegistry.updatedAtMillis)) ||
                    (!isFullBaseline && maxLocalFolderUpdate > lastWatermark)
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
                    } else {
                        uploadedFolders = true
                    }
                }
            }

            // 3B. Upload only dirty/new/updated Bookshelf books (metadata, reading progress, PDFs & tombstones)
            val localBooks = graphiteRepository.getAllBooksForActiveUser(includeDeleted = true)
            val dirtyBookIds = graphiteRepository.getDirtyBookIds(targetSyncUserId)
            val pendingLocalBooks = localBooks.filter { book ->
                val cloudRowId = notesRepository.getBookCloudRowId(userId = activeUid, bookId = book.id)
                val remoteRow = remoteBookCloudMap[cloudRowId]
                if (remoteRow != null && remoteRow.isDeleted) {
                    false
                } else if (remoteRow != null) {
                    book.updatedAtMillis > remoteRow.updatedAtMillis
                } else if (isFullBaseline) {
                    !book.isDeleted
                } else {
                    book.id in dirtyBookIds || (!book.isDeleted && book.updatedAtMillis > lastWatermark)
                }
            }

            if (pendingLocalBooks.isNotEmpty()) {
                val skipBookAttachmentIds = mutableSetOf<String>()
                val computedBookHashes = mutableMapOf<String, String>()
                val serializedBooks = pendingLocalBooks.map { book ->
                    val asNote = notesRepository.serializeBookAsNote(book, activeUid)
                    val f = book.filePath?.let { java.io.File(it) }
                    if (f != null && f.exists() && !book.isDeleted) {
                        val hash = notesRepository.computeFileSha256(f)
                        if (hash != null) {
                            computedBookHashes[asNote.id] = hash
                            if (uploadedBinHashes["book_${book.id}"] == hash) {
                                skipBookAttachmentIds.add(asNote.id)
                            }
                        }
                    }
                    asNote
                }
                notesRepository.upsertNotes(serializedBooks, skipAttachmentIds = skipBookAttachmentIds).getOrThrow()
                pendingLocalBooks.forEach { book ->
                    val rowId = notesRepository.getBookCloudRowId(activeUid, book.id)
                    computedBookHashes[rowId]?.let { hash ->
                        uploadedBinHashes["book_${book.id}"] = hash
                    }
                }
            }

            // 4. Reconcile remote note deltas into local workspace (Last-Write-Wins and Tombstones)
            if (cleanRemoteNotes.isNotEmpty()) {
                graphiteRepository.reconcileRemoteNotes(cleanRemoteNotes, targetUserId = targetSyncUserId)
            }

            // 5. Persist binary hashes, advance delta watermark, and clear synced dirty flags
            val hashObj = org.json.JSONObject()
            uploadedBinHashes.forEach { (k, v) -> hashObj.put(k, v) }
            authManager.putSyncString("bin_hashes_$activeUid", hashObj.toString())

            val maxRemoteMillis = rawRemoteNotes.maxOfOrNull { it.updatedAtMillis } ?: 0L
            val maxUploadedNoteMillis = pendingLocalNotesToUpload.maxOfOrNull { it.updatedAtMillis } ?: 0L
            val maxUploadedBookMillis = pendingLocalBooks.maxOfOrNull { it.updatedAtMillis } ?: 0L
            val nextWatermark = maxOf(lastWatermark, maxRemoteMillis, maxUploadedNoteMillis, maxUploadedBookMillis)
            if (nextWatermark > 0L) {
                authManager.putSyncString("watermark_$activeUid", nextWatermark.toString())
            }

            graphiteRepository.clearDirtyState(
                userId = targetSyncUserId,
                syncedNoteIds = pendingLocalNotesToUpload.mapTo(HashSet()) { it.id },
                syncedBookIds = pendingLocalBooks.mapTo(HashSet()) { it.id },
                syncedFolders = uploadedFolders || (isFullBaseline && localFolders.isEmpty())
            )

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
