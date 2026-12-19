package com.graphite.app.data.repository

import android.content.Context
import com.graphite.app.core.importer.DocumentContentParser
import com.graphite.app.core.supabase.InkSerialization
import com.graphite.app.data.model.*
import com.graphite.app.feature.workspace.model.InkPoint
import com.graphite.app.feature.workspace.model.InkStroke
import com.graphite.app.feature.workspace.model.InkToolType
import com.graphite.app.feature.workspace.model.PaperStyle
import com.graphite.app.feature.workspace.model.WorkspaceColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

object GraphiteRepository {

    private fun isSafeWorkspaceMode(): Boolean {
        return try {
            com.graphite.app.GraphiteApplication.instance.safeWorkspaceMode
        } catch (_: Throwable) {
            false
        }
    }

    private val sampleTreasureIslandContent = """
        TREASURE ISLAND
        By Robert Louis Stevenson

        PART ONE—THE OLD BUCCANEER

        CHAPTER I: THE OLD SEA-DOG AT THE "ADMIRAL BENBOW"

        SQUIRE TRELAWNEY, Dr. Livesey, and the rest of these gentlemen having asked me to write down the whole particulars about Treasure Island, to the finish, keeping nothing back but the bearings of the island, and that only because there is still treasure not yet lifted, I take up my pen in the year of grace 17__ and go back to the time when my father kept the Admiral Benbow inn and the brown old seaman with the sabre cut first took up his lodging under our roof.

        I remember him as if it were yesterday, as he came plodding to the inn door, his sea-chest following behind him in a hand-barrow—a tall, strong, heavy, nut-brown man, his pig-tail falling over the shoulder of his soiled blue coat, his hands ragged and scarred, with black, broken nails, and the sabre cut across one cheek, a dirty, livid white. I remember him looking round the cove and whistling to himself as he did so, and then breaking out in that old sea-song that he sang so often afterwards:

        "Fifteen men on the dead man's chest—
        Yo-ho-ho, and a bottle of rum!"

        in the high, old tottering voice that seemed to have been tuned and broken at the capstan bars. Then he rapped on the door with a bit of stick like a handspike that he carried, and when my father appeared, called roughly for a glass of rum.
    """.trimIndent()

    private val sampleCePptContent = """
        CIVIL ENGINEERING & INFRASTRUCTURE
        Presentation Slides
        Author: Ayushman Chakraborty

        Slide 1: High-Performance Composite Materials in Modern Bridge Design
        • Carbon-fiber reinforced polymers (CFRP) vs Structural Steel.
        • Tensile strength to weight ratio considerations.
        • Dynamic load distribution under seismic excitation.

        Slide 2: Soil Mechanics & Deep Foundation Analysis
        • Non-linear strain degradation curves for cohesive clays.
        • Pile group efficiency factors and settlement predictions.
        • Lateral resistance modeling in saturated alluvial deposits.

        Slide 3: Environmental Impact & Sustainable Concrete
        • Geopolymer concrete utilizing industrial slag and fly ash.
        • Life-cycle carbon abatement strategies in megaprojects.
    """.trimIndent()

    private val _books = MutableStateFlow<List<Book>>(emptyList())
    val books: StateFlow<List<Book>> = _books.asStateFlow()

    private val repoLock = Any()

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val storageScope = CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.IO.limitedParallelism(1)
    )
    private val saveGeneration = java.util.concurrent.atomic.AtomicLong(0L)

    // Isolated notebook, book, and folder collections partitioned by user ID to guarantee strict multi-user privacy
    private val userNotebooksMap = mutableMapOf<String, MutableList<NotebookItem>>()
    private val userBooksMap = mutableMapOf<String, MutableList<Book>>()
    private val userFoldersMap = mutableMapOf<String, MutableList<FolderItem>>()
    private val dirtyNoteIdsMap = mutableMapOf<String, MutableSet<String>>()
    private val dirtyBookIdsMap = mutableMapOf<String, MutableSet<String>>()
    private val dirtyFoldersFlagMap = mutableMapOf<String, Boolean>()
    @Volatile
    private var activeUserId: String? = null

    private fun markNoteDirtyLocked(userId: String, noteId: String) {
        dirtyNoteIdsMap.getOrPut(userId) { mutableSetOf() }.add(noteId)
    }

    private fun markBookDirtyLocked(userId: String, bookId: String) {
        dirtyBookIdsMap.getOrPut(userId) { mutableSetOf() }.add(bookId)
    }

    private fun markFoldersDirtyLocked(userId: String) {
        dirtyFoldersFlagMap[userId] = true
    }

    fun getDirtyNoteIds(userId: String? = activeUserId): Set<String> = synchronized(repoLock) {
        val uid = userId ?: return@synchronized emptySet()
        dirtyNoteIdsMap[uid]?.toSet() ?: emptySet()
    }

    fun getDirtyBookIds(userId: String? = activeUserId): Set<String> = synchronized(repoLock) {
        val uid = userId ?: return@synchronized emptySet()
        dirtyBookIdsMap[uid]?.toSet() ?: emptySet()
    }

    fun isFoldersDirty(userId: String? = activeUserId): Boolean = synchronized(repoLock) {
        val uid = userId ?: return@synchronized false
        dirtyFoldersFlagMap[uid] == true
    }

    fun clearDirtyState(
        userId: String? = activeUserId,
        syncedNoteIds: Set<String> = emptySet(),
        syncedBookIds: Set<String> = emptySet(),
        syncedFolders: Boolean = false
    ) {
        val uid = userId ?: return
        var changed = false
        synchronized(repoLock) {
            if (syncedNoteIds.isNotEmpty()) {
                val noteSet = dirtyNoteIdsMap[uid]
                if (noteSet != null && noteSet.removeAll(syncedNoteIds)) {
                    changed = true
                }
            }
            if (syncedBookIds.isNotEmpty()) {
                val bookSet = dirtyBookIdsMap[uid]
                if (bookSet != null && bookSet.removeAll(syncedBookIds)) {
                    changed = true
                }
            }
            if (syncedFolders && dirtyFoldersFlagMap[uid] == true) {
                dirtyFoldersFlagMap[uid] = false
                changed = true
            }
        }
        if (changed) saveToDisk()
    }

    fun hasPendingDirtyChanges(userId: String? = activeUserId): Boolean = synchronized(repoLock) {
        val uid = userId ?: return@synchronized false
        (dirtyNoteIdsMap[uid]?.isNotEmpty() == true) ||
            (dirtyBookIdsMap[uid]?.isNotEmpty() == true) ||
            (dirtyFoldersFlagMap[uid] == true)
    }

    private val _notebooks = MutableStateFlow<List<NotebookItem>>(emptyList())
    val notebooks: StateFlow<List<NotebookItem>> = _notebooks.asStateFlow()

    private val _folders = MutableStateFlow<List<FolderItem>>(emptyList())
    val folders: StateFlow<List<FolderItem>> = _folders.asStateFlow()

    private val _stats = MutableStateFlow(ReadingStats(totalHoursRead = 0.0f, totalBooks = 0, notesCount = 0))
    val stats: StateFlow<ReadingStats> = _stats.asStateFlow()

    fun getActiveUserId(): String? = activeUserId

    /**
     * Switches the active authenticated user, strictly isolating the visible workspace.
     * When signing out (userId == null), switches to the unauthenticated workspace:
     * clears notebooks, books, and folders completely.
     */
    fun setActiveUser(userId: String?) {
        var didChangeOnSwitch = false
        synchronized(repoLock) {
            activeUserId = userId

            if (userId == null) {
                // Unauthenticated state: completely clear visible notebooks, books, and folders!
                _notebooks.value = emptyList()
                _books.value = emptyList()
                _folders.value = emptyList()
                _stats.update {
                    it.copy(notesCount = 0, totalBooks = 0)
                }
            } else {
                val currentUid = userId

                // 1. Partitioned Notes: Load notes strictly for currentUid (NEVER migrate notes across accounts)
                val userNotes = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }
                for (i in userNotes.indices) {
                    if (userNotes[i].folderId == "my_notes") {
                        userNotes[i] = userNotes[i].copy(folderId = "unfiled")
                        didChangeOnSwitch = true
                    }
                }
                if (cleanNotebookDuplicatesAndGhostsLocked(currentUid)) {
                    didChangeOnSwitch = true
                }
                _notebooks.value = userNotes.filter { !it.isDeleted }

                // 2. Partitioned Books: Load books strictly for currentUid (NEVER migrate books across accounts)
                val userBooks = userBooksMap.getOrPut(currentUid) { mutableListOf() }
                _books.value = userBooks.filter { !it.isDeleted }
                if (cleanBookDuplicatesAndGhostsLocked()) {
                    didChangeOnSwitch = true
                }

                // 3. Partitioned Folders: Strictly isolate folders per account (no mock folders bleeding across accounts)
                val userFolders = userFoldersMap.getOrPut(currentUid) { mutableListOf() }
                if (userFolders.removeAll { it.id == "my_notes" || it.id == "lectures" || it.id == "projects" }) {
                    didChangeOnSwitch = true
                }
                if (userFoldersMap["default"]?.removeAll { it.id == "my_notes" || it.id == "lectures" || it.id == "projects" } == true) {
                    didChangeOnSwitch = true
                }
                _folders.value = userFolders.filter { !it.isDeleted }

                _stats.update {
                    it.copy(
                        notesCount = _notebooks.value.size,
                        totalBooks = _books.value.size
                    )
                }
            }
        }

        if (userId == null) {
            try {
                com.graphite.app.GraphiteApplication.instance.googleDriveManager.clearAccountFolderState()
            } catch (_: Throwable) {}
            return
        }
        if (didChangeOnSwitch) {
            saveToDisk()
        }
    }

    /**
     * Clears cached private data and reverts to the "guest" workspace on sign out.
     */
    fun clearActiveUserWorkspace() {
        setActiveUser(null)
    }

    /**
     * Completely resets all in-memory repository state for testing.
     */
    fun clearAllDataForTesting() {
        synchronized(repoLock) {
            userNotebooksMap.clear()
            userBooksMap.clear()
            userFoldersMap.clear()
            dirtyNoteIdsMap.clear()
            dirtyBookIdsMap.clear()
            dirtyFoldersFlagMap.clear()
            _notebooks.value = emptyList()
            _books.value = emptyList()
            _folders.value = emptyList()
            activeUserId = null
            _stats.value = ReadingStats(totalHoursRead = 0.0f, totalBooks = 0, notesCount = 0)
        }
    }

    fun updateNotebookDriveStatus(notebookId: String, driveFileId: String?, isUploaded: Boolean = true) {
        var changed = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "guest"
            val userList = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }
            val idx = userList.indexOfFirst { it.id == notebookId }
            if (idx != -1) {
                val updated = userList[idx].copy(
                    driveFileId = driveFileId,
                    isUploadedToDrive = isUploaded,
                    updatedAtMillis = System.currentTimeMillis()
                )
                userList[idx] = updated
                _notebooks.value = userList.filter { !it.isDeleted }
                changed = true
            }
        }
        if (changed) saveToDisk()
    }

    fun getBook(id: String): Book? = _books.value.find { it.id == id }

    fun getNotebookAsBook(id: String): Book? {
        val directBook = _books.value.find { it.id == id }
        if (directBook != null) return directBook

        val note = getNotebook(id) ?: return null
        val ext = note.filePath?.substringAfterLast('.', "")?.lowercase() ?: ""
        val coverType = when {
            ext in listOf("pptx", "ppt") -> BookCoverType.CE_PPT
            else -> BookCoverType.CUSTOM
        }

        var parsedContent: String? = null
        var totalPages = maxOf(1, note.pageCount)

        if (!note.filePath.isNullOrBlank()) {
            val file = File(note.filePath)
            if (file.exists()) {
                try {
                    val bytes = file.readBytes()
                    val parsed = DocumentContentParser.parse(bytes, file.name, note.mimeType)
                    if (parsed.extractedText.isNotBlank()) {
                        parsedContent = parsed.extractedText
                    }
                    if (parsed.pageOrSlideCount > 0) {
                        totalPages = parsed.pageOrSlideCount
                    }
                } catch (_: Exception) {
                    // Fall back to note.previewLines
                }
            }
        }

        val resolvedContent = parsedContent ?: note.previewLines.joinToString("\n\n")

        return Book(
            id = note.id,
            title = note.title,
            author = if (note.mimeType == "application/pdf" || ext == "pdf") "PDF Document" else "Imported Document",
            progressPercent = 0,
            coverType = coverType,
            totalChapters = totalPages,
            currentChapter = 1,
            content = resolvedContent,
            filePath = note.filePath,
            mimeType = note.mimeType ?: if (ext == "pdf") "application/pdf" else "text/plain",
            isBookmarked = note.isBookmarked
        )
    }

    fun toggleBookmarkBook(id: String) {
        val now = System.currentTimeMillis()
        var changed = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "guest"
            val userBookList = userBooksMap.getOrPut(currentUid) { mutableListOf() }
            for (i in userBookList.indices) {
                if (userBookList[i].id == id) {
                    userBookList[i] = userBookList[i].copy(isBookmarked = !userBookList[i].isBookmarked, updatedAtMillis = now)
                    markBookDirtyLocked(currentUid, id)
                    changed = true
                }
            }
            _books.value = userBookList.filter { !it.isDeleted }
        }
        if (changed) {
            saveToDisk()
            triggerSupabaseAutoSync(debounceMs = 400L)
        }
    }

    fun toggleFavoriteBook(id: String) {
        val now = System.currentTimeMillis()
        var changed = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "guest"
            val userBookList = userBooksMap.getOrPut(currentUid) { mutableListOf() }
            for (i in userBookList.indices) {
                if (userBookList[i].id == id) {
                    userBookList[i] = userBookList[i].copy(isFavorite = !userBookList[i].isFavorite, updatedAtMillis = now)
                    markBookDirtyLocked(currentUid, id)
                    changed = true
                }
            }
            _books.value = userBookList.filter { !it.isDeleted }
        }
        if (changed) {
            saveToDisk()
            triggerSupabaseAutoSync(debounceMs = 400L)
        }
    }

    fun deleteBook(id: String) {
        val now = System.currentTimeMillis()
        var filePathToDelete: String? = null
        var changed = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "guest"
            val userBookList = userBooksMap.getOrPut(currentUid) { mutableListOf() }
            val idx = userBookList.indexOfFirst { it.id == id }
            if (idx != -1) {
                val currentBook = userBookList[idx]
                filePathToDelete = currentBook.filePath
                userBookList[idx] = currentBook.copy(isDeleted = true, filePath = null, updatedAtMillis = now)
                markBookDirtyLocked(currentUid, id)
                _books.value = userBookList.filter { !it.isDeleted }
                _stats.update { it.copy(totalBooks = _books.value.size) }
                changed = true
            }
        }
        filePathToDelete?.let { path ->
            try {
                val f = File(path)
                if (f.exists()) f.delete()
            } catch (_: Throwable) {}
        }
        if (changed) {
            saveToDisk()
            triggerSupabaseAutoSync(debounceMs = 300L)
        }
    }

    fun updateBookProgress(id: String, progress: Int) {
        val now = System.currentTimeMillis()
        var changed = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "guest"
            val userBookList = userBooksMap.getOrPut(currentUid) { mutableListOf() }
            for (i in userBookList.indices) {
                if (userBookList[i].id == id) {
                    val clamped = progress.coerceIn(0, 100)
                    if (userBookList[i].progressPercent != clamped || !userBookList[i].hasBeenRead) {
                        userBookList[i] = userBookList[i].copy(
                            progressPercent = clamped,
                            lastReadTimeMillis = now,
                            hasBeenRead = true,
                            updatedAtMillis = now
                        )
                        markBookDirtyLocked(currentUid, id)
                        changed = true
                    }
                }
            }
            _books.value = userBookList.filter { !it.isDeleted }
        }
        if (changed) {
            saveToDisk()
            triggerSupabaseAutoSync(debounceMs = 1000L)
        }
    }

    fun markBookAsRead(id: String) {
        val now = System.currentTimeMillis()
        var changed = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "guest"
            val userBookList = userBooksMap.getOrPut(currentUid) { mutableListOf() }
            for (i in userBookList.indices) {
                if (userBookList[i].id == id) {
                    userBookList[i] = userBookList[i].copy(
                        hasBeenRead = true,
                        lastReadTimeMillis = now,
                        updatedAtMillis = now
                    )
                    markBookDirtyLocked(currentUid, id)
                    changed = true
                }
            }
            _books.value = userBookList.filter { !it.isDeleted }
        }
        if (changed) {
            saveToDisk()
            triggerSupabaseAutoSync(debounceMs = 800L)
        }
    }

    fun removeBookFromRecents(id: String) {
        val now = System.currentTimeMillis()
        var changed = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "guest"
            val userBookList = userBooksMap.getOrPut(currentUid) { mutableListOf() }
            for (i in userBookList.indices) {
                if (userBookList[i].id == id) {
                    userBookList[i] = userBookList[i].copy(
                        hasBeenRead = false,
                        lastReadTimeMillis = 0L,
                        updatedAtMillis = now
                    )
                    markBookDirtyLocked(currentUid, id)
                    changed = true
                }
            }
            _books.value = userBookList.filter { !it.isDeleted }
        }
        if (changed) {
            saveToDisk()
            triggerSupabaseAutoSync(debounceMs = 500L)
        }
    }

    fun addBook(title: String, author: String, content: String): Book {
        val now = System.currentTimeMillis()
        val newBook = Book(
            title = disambiguateBookTitle(title),
            author = author,
            progressPercent = 0,
            coverType = BookCoverType.CUSTOM,
            content = content,
            userId = activeUserId ?: "guest",
            updatedAtMillis = now
        )
        return addBook(newBook)
    }

    fun addBook(book: Book): Book {
        val now = System.currentTimeMillis()
        val resultingBook: Book
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "guest"
            val userBookList = userBooksMap.getOrPut(currentUid) { mutableListOf() }
            val scopedBook = (if (book.userId.isNullOrBlank()) book.copy(userId = currentUid) else book)
                .copy(updatedAtMillis = maxOf(book.updatedAtMillis, now), isDeleted = false)
            val normalized = normalizeBookTitle(scopedBook.title)
            val existingIndex = userBookList.indexOfFirst {
                !it.isDeleted && (
                    it.id == scopedBook.id ||
                    (scopedBook.driveFileId != null && it.driveFileId == scopedBook.driveFileId) ||
                    normalizeBookTitle(it.title) == normalized
                )
            }
            if (existingIndex >= 0) {
                val existing = userBookList[existingIndex]
                val updated = existing.copy(
                    filePath = scopedBook.filePath ?: existing.filePath,
                    driveFileId = scopedBook.driveFileId ?: existing.driveFileId,
                    driveFolderId = scopedBook.driveFolderId ?: existing.driveFolderId,
                    driveFolderName = scopedBook.driveFolderName ?: existing.driveFolderName,
                    mimeType = if (scopedBook.mimeType.isNotBlank()) scopedBook.mimeType else existing.mimeType,
                    content = if (scopedBook.content.isNotBlank()) scopedBook.content else existing.content,
                    totalChapters = if (scopedBook.totalChapters > 1) scopedBook.totalChapters else existing.totalChapters,
                    coverImagePath = scopedBook.coverImagePath ?: existing.coverImagePath,
                    rootDriveFolderId = scopedBook.rootDriveFolderId ?: existing.rootDriveFolderId,
                    hasBeenRead = scopedBook.hasBeenRead || existing.hasBeenRead,
                    updatedAtMillis = now,
                    isDeleted = false
                )
                userBookList[existingIndex] = updated
                markBookDirtyLocked(currentUid, updated.id)
                resultingBook = updated
            } else {
                userBookList.add(0, scopedBook)
                markBookDirtyLocked(currentUid, scopedBook.id)
                resultingBook = scopedBook
            }
            _books.value = userBookList.filter { !it.isDeleted }
            _stats.update { it.copy(totalBooks = _books.value.size) }
        }
        saveToDisk()
        triggerSupabaseAutoSync(debounceMs = 500L)
        return resultingBook
    }

    fun disambiguateNoteTitle(baseTitle: String): String {
        val existingTitles = synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            (userNotebooksMap[currentUid] ?: emptyList())
                .filter { !it.isDeleted }
                .map { it.title }
                .toSet()
        }
        if (!existingTitles.contains(baseTitle)) return baseTitle

        var counter = 1
        var candidate = "$baseTitle ($counter)"
        while (existingTitles.contains(candidate)) {
            counter++
            candidate = "$baseTitle ($counter)"
        }
        return candidate
    }

    fun disambiguateBookTitle(baseTitle: String): String {
        val existingTitles = _books.value.map { it.title }.toSet()
        if (!existingTitles.contains(baseTitle)) return baseTitle

        var counter = 1
        var candidate = "$baseTitle ($counter)"
        while (existingTitles.contains(candidate)) {
            counter++
            candidate = "$baseTitle ($counter)"
        }
        return candidate
    }

    fun disambiguateCopyNoteTitle(baseTitle: String): String {
        val existingTitles = synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            (userNotebooksMap[currentUid] ?: emptyList())
                .filter { !it.isDeleted }
                .map { it.title }
                .toSet()
        }
        var counter = 1
        var candidate = "$baseTitle($counter)"
        while (existingTitles.contains(candidate)) {
            counter++
            candidate = "$baseTitle($counter)"
        }
        return candidate
    }

    fun disambiguateCopyBookTitle(baseTitle: String): String {
        val existingTitles = _books.value.map { it.title }.toSet()
        var counter = 1
        var candidate = "$baseTitle($counter)"
        while (existingTitles.contains(candidate)) {
            counter++
            candidate = "$baseTitle($counter)"
        }
        return candidate
    }

    fun addImportedNotebook(notebook: NotebookItem, autoDisambiguate: Boolean = true): NotebookItem {
        val finalNote: NotebookItem
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            val userList = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }
            val resolvedTitle = if (autoDisambiguate) disambiguateNoteTitle(notebook.title) else notebook.title
            finalNote = notebook.copy(
                id = UUID.randomUUID().toString(),
                userId = currentUid,
                title = resolvedTitle,
                createdAtMillis = System.currentTimeMillis(),
                updatedAtMillis = System.currentTimeMillis()
            )
            userList.add(0, finalNote)
            markNoteDirtyLocked(currentUid, finalNote.id)
            _notebooks.value = userList.filter { !it.isDeleted }
            _stats.update { it.copy(notesCount = _notebooks.value.size) }
        }
        saveToDisk()
        triggerSupabaseAutoSync(debounceMs = 500L)
        return finalNote
    }

    fun getNotebook(id: String): NotebookItem? = _notebooks.value.find { it.id == id }

    fun createNotebook(
        title: String,
        paperStyle: PaperStyle = PaperStyle.RULED,
        folderId: String = "unfiled",
        customId: String = UUID.randomUUID().toString(),
        mimeType: String? = null,
        initialPreviewLines: List<String>? = null,
        cover: NotebookCover = NotebookCover(),
        password: String? = null
    ): NotebookItem {
        val now = System.currentTimeMillis()
        val formatter = SimpleDateFormat("dd/MM/yy hh:mm a", Locale.getDefault())
        val newNotebook: NotebookItem
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            newNotebook = NotebookItem(
                id = customId,
                userId = currentUid,
                title = title,
                folderId = folderId,
                paperStyle = paperStyle,
                mimeType = mimeType,
                createdAtMillis = now,
                updatedAtMillis = now,
                updatedAtFormatted = formatter.format(Date(now)),
                previewLines = initialPreviewLines ?: emptyList(),
                cover = cover,
                isLocked = !password.isNullOrBlank(),
                password = password
            )

            val userList = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }
            userList.add(0, newNotebook)
            markNoteDirtyLocked(currentUid, newNotebook.id)
            _notebooks.value = userList.filter { !it.isDeleted }
            _stats.update { it.copy(notesCount = _notebooks.value.size) }
        }
        saveToDisk()
        triggerSupabaseAutoSync(debounceMs = 500L)
        return newNotebook
    }

    fun updateNotebookId(oldId: String, newId: String) {
        var changed = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            val userList = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }
            val idx = userList.indexOfFirst { it.id == oldId }
            if (idx != -1) {
                val existing = userList[idx]
                userList[idx] = existing.copy(id = newId)
                _notebooks.value = userList.filter { !it.isDeleted }
                changed = true
            }
        }
        if (changed) saveToDisk()
    }

    fun setNotebookPassword(id: String, password: String?) {
        var changed = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            val userList = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }
            val idx = userList.indexOfFirst { it.id == id }
            if (idx != -1) {
                val existing = userList[idx]
                userList[idx] = existing.copy(
                    isLocked = !password.isNullOrBlank(),
                    password = password,
                    updatedAtMillis = System.currentTimeMillis()
                )
                markNoteDirtyLocked(currentUid, id)
                _notebooks.value = userList.filter { !it.isDeleted }
                changed = true
            }
        }
        if (changed) {
            saveToDisk()
            if (!isSafeWorkspaceMode()) {
                triggerSupabaseAutoSync(debounceMs = 500L)
            }
        }
    }

    fun updateTextNotebook(id: String, title: String, lines: List<String>) {
        val now = System.currentTimeMillis()
        val formatter = SimpleDateFormat("dd/MM/yy hh:mm a", Locale.getDefault())
        var changed = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            val userList = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }
            val index = userList.indexOfFirst { it.id == id }
            if (index != -1) {
                val existing = userList[index]
                val updated = existing.copy(
                    title = title,
                    previewLines = lines,
                    updatedAtMillis = now,
                    updatedAtFormatted = formatter.format(Date(now)),
                    version = existing.version + 1
                )
                userList[index] = updated
                markNoteDirtyLocked(currentUid, id)
                _notebooks.value = userList.filter { !it.isDeleted }
                changed = true
            }
        }
        if (changed) {
            saveToDisk()
            triggerSupabaseAutoSync(debounceMs = 500L)
        }
    }

    fun updateNotebookStrokes(id: String, strokes: List<InkStroke>) {
        val now = System.currentTimeMillis()
        val formatter = SimpleDateFormat("dd/MM/yy hh:mm a", Locale.getDefault())
        var changed = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            val userList = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }

            val index = userList.indexOfFirst { it.id == id }
            if (index != -1) {
                val existing = userList[index]
                val updated = existing.copy(
                    initialStrokes = strokes,
                    updatedAtMillis = now,
                    updatedAtFormatted = formatter.format(Date(now)),
                    version = existing.version + 1
                )
                userList[index] = updated
                markNoteDirtyLocked(currentUid, id)
                _notebooks.value = userList.filter { !it.isDeleted }
                changed = true
            }
        }
        if (changed) {
            saveToDisk()
            triggerSupabaseAutoSync(debounceMs = 1200L)
        }
    }

    fun updateNotebookLines(id: String, lines: List<String>) {
        val now = System.currentTimeMillis()
        val formatter = SimpleDateFormat("dd/MM/yy hh:mm a", Locale.getDefault())
        var changed = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            val userList = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }

            val index = userList.indexOfFirst { it.id == id }
            if (index != -1) {
                val existing = userList[index]
                val updated = existing.copy(
                    previewLines = lines,
                    updatedAtMillis = now,
                    updatedAtFormatted = formatter.format(Date(now)),
                    version = existing.version + 1
                )
                userList[index] = updated
                markNoteDirtyLocked(currentUid, id)
                _notebooks.value = userList.filter { !it.isDeleted }
                changed = true
            }
        }
        if (changed) {
            saveToDisk()
            triggerSupabaseAutoSync(debounceMs = 600L)
        }
    }

    fun updateNotebookCover(id: String, cover: NotebookCover) {
        val now = System.currentTimeMillis()
        val formatter = SimpleDateFormat("dd/MM/yy hh:mm a", Locale.getDefault())
        var changed = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            val userList = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }
            val index = userList.indexOfFirst { it.id == id }
            if (index != -1) {
                val existing = userList[index]
                val updated = existing.copy(
                    cover = cover,
                    updatedAtMillis = now,
                    updatedAtFormatted = formatter.format(Date(now)),
                    version = existing.version + 1
                )
                userList[index] = updated
                markNoteDirtyLocked(currentUid, id)
                _notebooks.value = userList.filter { !it.isDeleted }
                changed = true
            }
        }
        if (changed) {
            saveToDisk()
            triggerSupabaseAutoSync(debounceMs = 500L)
        }
    }

    fun updateNotebookFilePath(id: String, filePath: String, mimeType: String? = null) {
        var changed = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            val userList = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }
            val index = userList.indexOfFirst { it.id == id }
            if (index != -1) {
                val existing = userList[index]
                val updated = existing.copy(
                    filePath = filePath,
                    mimeType = mimeType ?: existing.mimeType,
                    updatedAtMillis = System.currentTimeMillis()
                )
                userList[index] = updated
                _notebooks.value = userList.filter { !it.isDeleted }
                changed = true
            }
        }
        if (changed) saveToDisk()
    }

    fun updateNotebookLastOpenedPage(id: String, page: Int) {
        var changed = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            val userList = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }
            val index = userList.indexOfFirst { it.id == id }
            if (index != -1) {
                val existing = userList[index]
                if (existing.lastOpenedPage != page) {
                    userList[index] = existing.copy(lastOpenedPage = page)
                    _notebooks.value = userList.filter { !it.isDeleted }
                    changed = true
                }
            }
        }
        if (changed) saveToDisk()
    }

    fun updateNotebookPageCount(id: String, newPageCount: Int) {
        val safeCount = newPageCount.coerceAtLeast(1)
        val now = System.currentTimeMillis()
        var changed = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            val userList = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }
            val index = userList.indexOfFirst { it.id == id }
            if (index != -1) {
                val existing = userList[index]
                if (existing.pageCount != safeCount) {
                    userList[index] = existing.copy(pageCount = safeCount, updatedAtMillis = now)
                    markNoteDirtyLocked(currentUid, id)
                    _notebooks.value = userList.filter { !it.isDeleted }
                    changed = true
                }
            }
        }
        if (changed) {
            saveToDisk()
            if (!isSafeWorkspaceMode()) {
                triggerSupabaseAutoSync()
            }
        }
    }

    fun deleteNotebook(id: String) {
        val now = System.currentTimeMillis()
        var changed = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            val userList = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }

            val index = userList.indexOfFirst { it.id == id }
            if (index != -1) {
                val existing = userList[index]
                // Tombstone marking for safe cross-device sync
                userList[index] = existing.copy(
                    isDeleted = true,
                    updatedAtMillis = now,
                    version = existing.version + 1
                )
                markNoteDirtyLocked(currentUid, id)
                _notebooks.value = userList.filter { !it.isDeleted }
                _stats.update { it.copy(notesCount = _notebooks.value.size) }
                changed = true
            }
        }
        if (changed) {
            saveToDisk()
            triggerSupabaseAutoSync(debounceMs = 300L)
        }
    }

    fun toggleStarNotebook(id: String) {
        var changed = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            val userList = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }
            val idx = userList.indexOfFirst { it.id == id }
            if (idx != -1) {
                val existing = userList[idx]
                userList[idx] = existing.copy(isStarred = !existing.isStarred, updatedAtMillis = System.currentTimeMillis())
                markNoteDirtyLocked(currentUid, id)
                _notebooks.value = userList.filter { !it.isDeleted }
                changed = true
            }
        }
        if (changed) {
            saveToDisk()
            triggerSupabaseAutoSync(debounceMs = 400L)
        }
    }

    fun toggleBookmarkNotebook(id: String) {
        var changed = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            val userList = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }
            val idx = userList.indexOfFirst { it.id == id }
            if (idx != -1) {
                val existing = userList[idx]
                userList[idx] = existing.copy(isBookmarked = !existing.isBookmarked, updatedAtMillis = System.currentTimeMillis())
                markNoteDirtyLocked(currentUid, id)
                _notebooks.value = userList.filter { !it.isDeleted }
                changed = true
            }
        }
        if (changed) {
            saveToDisk()
            triggerSupabaseAutoSync(debounceMs = 400L)
        }
    }

    fun renameNotebook(id: String, newTitle: String) {
        if (newTitle.isBlank()) return
        var changed = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            val userList = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }
            val idx = userList.indexOfFirst { it.id == id }
            if (idx != -1) {
                val existing = userList[idx]
                userList[idx] = existing.copy(title = newTitle.trim(), updatedAtMillis = System.currentTimeMillis())
                markNoteDirtyLocked(currentUid, id)
                _notebooks.value = userList.filter { !it.isDeleted }
                changed = true
            }
        }
        if (changed) {
            saveToDisk()
            triggerSupabaseAutoSync(debounceMs = 400L)
        }
    }

    fun moveNotebookToFolder(id: String, targetFolderId: String) {
        var changed = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            val userList = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }
            val idx = userList.indexOfFirst { it.id == id }
            if (idx != -1) {
                val existing = userList[idx]
                userList[idx] = existing.copy(folderId = targetFolderId, updatedAtMillis = System.currentTimeMillis())
                markNoteDirtyLocked(currentUid, id)
                _notebooks.value = userList.filter { !it.isDeleted }
                changed = true
            }
        }
        if (changed) {
            saveToDisk()
            triggerSupabaseAutoSync(debounceMs = 300L)
        }
    }

    fun restoreNotebook(id: String) {
        var changed = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            val userList = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }
            val idx = userList.indexOfFirst { it.id == id }
            if (idx != -1) {
                val existing = userList[idx]
                userList[idx] = existing.copy(isDeleted = false, updatedAtMillis = System.currentTimeMillis())
                markNoteDirtyLocked(currentUid, id)
                _notebooks.value = userList.filter { !it.isDeleted }
                _stats.update { it.copy(notesCount = _notebooks.value.size) }
                changed = true
            }
        }
        if (changed) {
            saveToDisk()
            triggerSupabaseAutoSync(debounceMs = 300L)
        }
    }

    fun permanentlyDeleteNotebook(id: String) {
        var filePathToDelete: String? = null
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            val userList = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }
            val toDelete = userList.find { it.id == id }
            filePathToDelete = toDelete?.filePath
            userList.removeAll { it.id == id }
            _notebooks.value = userList.filter { !it.isDeleted }
            _stats.update { it.copy(notesCount = _notebooks.value.size) }
        }
        filePathToDelete?.let { path ->
            try {
                val f = File(path)
                if (f.exists()) f.delete()
            } catch (_: Throwable) {}
        }
        saveToDisk()
        triggerSupabaseCloudDelete(listOf(id))
    }

    fun emptyTrash() {
        val trashedIds = mutableListOf<String>()
        val filesToDelete = mutableListOf<String>()
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            val userList = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }
            userList.filter { it.isDeleted }.forEach {
                trashedIds.add(it.id)
                it.filePath?.let { path -> filesToDelete.add(path) }
            }
            if (userList.removeAll { it.isDeleted }) {
                _notebooks.value = userList.filter { !it.isDeleted }
                _stats.update { it.copy(notesCount = _notebooks.value.size) }
            }
        }
        filesToDelete.forEach { path ->
            try {
                val f = File(path)
                if (f.exists()) f.delete()
            } catch (_: Throwable) {}
        }
        if (trashedIds.isNotEmpty()) {
            saveToDisk()
            triggerSupabaseCloudDelete(trashedIds)
        }
    }

    private fun triggerSupabaseAutoSync(debounceMs: Long = 500L) {
        try {
            val app = com.graphite.app.GraphiteApplication.instance
            if (app.safeWorkspaceMode) return
            app.supabaseSyncManager.triggerAutoSync(debounceMs = debounceMs)
            com.graphite.app.core.sync.GraphiteSyncScheduler.scheduleDeltaSync(app, delayMs = debounceMs)
        } catch (_: Throwable) {}
    }

    private fun triggerSupabaseCloudDelete(ids: List<String>) {
        if (ids.isEmpty()) return
        try {
            val app = com.graphite.app.GraphiteApplication.instance
            if (app.safeWorkspaceMode) return
            storageScope.launch {
                try {
                    app.supabaseSyncManager.deleteNotesFromCloud(ids)
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    fun getAllNotesIncludingDeleted(): List<NotebookItem> = synchronized(repoLock) {
        val currentUid = activeUserId ?: "default"
        userNotebooksMap[currentUid]?.toList() ?: emptyList()
    }

    /**
     * Returns all local notes for the active user (including tombstones) to synchronize to Supabase.
     */
    fun getAllNotesForActiveUser(): List<NotebookItem> = synchronized(repoLock) {
        val currentUid = activeUserId ?: return@synchronized emptyList()
        userNotebooksMap[currentUid]?.toList() ?: emptyList()
    }

    /**
     * Returns all local Bookshelf books for the active user (optionally including deleted tombstones) for Supabase sync.
     */
    fun getAllBooksForActiveUser(includeDeleted: Boolean = false): List<Book> = synchronized(repoLock) {
        val currentUid = activeUserId ?: return@synchronized emptyList()
        val list = userBooksMap[currentUid]?.toList() ?: emptyList()
        if (includeDeleted) list else list.filter { !it.isDeleted }
    }

    /**
     * Deterministic reconciliation of remote Bookshelf books (Last-Write-Wins on updatedAtMillis + tombstones).
     */
    fun reconcileRemoteBooks(remoteBooks: List<Book>, targetUserId: String? = null) {
        val currentUid: String
        val filesToDelete = mutableListOf<String>()
        synchronized(repoLock) {
            currentUid = targetUserId ?: activeUserId ?: return
            val userBookList = userBooksMap.getOrPut(currentUid) { mutableListOf() }
            val localMap = userBookList.associateBy { it.id }.toMutableMap()

            for (remote in remoteBooks) {
                val local = localMap[remote.id]
                if (remote.isDeleted) {
                    if (local == null || remote.updatedAtMillis >= local.updatedAtMillis) {
                        local?.filePath?.let { filesToDelete.add(it) }
                        localMap[remote.id] = remote.copy(userId = currentUid, filePath = null)
                    }
                    continue
                }
                if (local == null) {
                    localMap[remote.id] = remote.copy(userId = currentUid)
                } else {
                    val useRemote = remote.updatedAtMillis > local.updatedAtMillis ||
                        (remote.updatedAtMillis == local.updatedAtMillis && local.filePath == null && remote.filePath != null)
                    if (useRemote) {
                        localMap[remote.id] = remote.copy(
                            userId = currentUid,
                            filePath = remote.filePath ?: local.filePath,
                            content = remote.content.ifBlank { local.content },
                            totalChapters = maxOf(remote.totalChapters, local.totalChapters),
                            coverImagePath = remote.coverImagePath ?: local.coverImagePath
                        )
                    } else if (local.filePath == null && remote.filePath != null) {
                        localMap[remote.id] = local.copy(filePath = remote.filePath)
                    }
                }
            }

            userBookList.clear()
            userBookList.addAll(localMap.values)
            if (currentUid == activeUserId) {
                _books.value = userBookList.filter { !it.isDeleted }
                _stats.update { it.copy(totalBooks = _books.value.size) }
            }
        }
        filesToDelete.forEach { path ->
            try { File(path).takeIf { it.exists() }?.delete() } catch (_: Throwable) {}
        }
        saveToDisk()
    }

    /**
     * Deterministic reconciliation of remote notes with local notes (Last-Write-Wins based on updatedAtMillis).
     * Handles new notes, edits, and tombstone deletions across devices.
     */
    fun reconcileRemoteNotes(remoteNotes: List<NotebookItem>, targetUserId: String? = null) {
        val currentUid: String
        val filesToDelete = mutableListOf<String>()
        synchronized(repoLock) {
            currentUid = targetUserId ?: activeUserId ?: return
            val userList = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }
            val localMap = userList.associateBy { it.id }.toMutableMap()

            val currentSupabaseId = try {
                com.graphite.app.GraphiteApplication.instance.supabaseAuthManager.currentUserId
            } catch (_: Throwable) { null }
            val deterministicId = try {
                java.util.UUID.nameUUIDFromBytes(currentUid.toByteArray()).toString()
            } catch (_: Throwable) { null }

            for (remote in remoteNotes) {
                // Account isolation: Verify note belongs to current user (or is blank/default/supabase UUID)
                val belongsToUser = remote.userId.isNullOrBlank() ||
                    remote.userId.equals(currentUid, ignoreCase = true) ||
                    remote.userId == "default" ||
                    remote.userId == "guest" ||
                    (currentSupabaseId != null && remote.userId.equals(currentSupabaseId, ignoreCase = true)) ||
                    (deterministicId != null && remote.userId.equals(deterministicId, ignoreCase = true))

                if (!belongsToUser) {
                    continue
                }

                val local = localMap[remote.id]
                if (remote.isDeleted) {
                    if (local != null) {
                        local.filePath?.let { filesToDelete.add(it) }
                        localMap.remove(remote.id)
                    }
                } else if (local == null) {
                    var initialFilePath = remote.filePath
                    if (initialFilePath == null || !File(initialFilePath).exists()) {
                        try {
                            val app = com.graphite.app.GraphiteApplication.instance
                            val notesDir = File(app.filesDir, "imported_notes")
                            if (notesDir.exists()) {
                                val allFiles = notesDir.listFiles() ?: emptyArray()
                                val origClean = remote.originalFileName?.replace("[^a-zA-Z0-9._-]".toRegex(), "_")
                                val titleClean = remote.title.replace("[^a-zA-Z0-9._-]".toRegex(), "_")
                                val candidate = allFiles.firstOrNull { f ->
                                    f.length() > 0 && (
                                        (origClean != null && (f.name.endsWith("_$origClean", ignoreCase = true) || f.name.equals(origClean, ignoreCase = true) || f.name.contains(origClean, ignoreCase = true))) ||
                                        f.name.endsWith("_$titleClean.pdf", ignoreCase = true) ||
                                        f.name.contains(titleClean, ignoreCase = true)
                                    )
                                }
                                if (candidate != null) {
                                    initialFilePath = candidate.absolutePath
                                }
                            }
                        } catch (_: Throwable) {}
                    }
                    val normalizedFolderId = if (remote.folderId.isBlank() || remote.folderId.equals("my_notes", ignoreCase = true)) "unfiled" else remote.folderId
                    localMap[remote.id] = remote.copy(userId = currentUid, filePath = initialFilePath, folderId = normalizedFolderId)
                } else {
                    val hasLocalFile = !local.filePath.isNullOrBlank() && File(local.filePath).exists()
                    var resolvedFilePath = if (hasLocalFile) local.filePath else (remote.filePath ?: local.filePath)
                    if (resolvedFilePath == null || !File(resolvedFilePath).exists()) {
                        try {
                            val app = com.graphite.app.GraphiteApplication.instance
                            val notesDir = File(app.filesDir, "imported_notes")
                            if (notesDir.exists()) {
                                val allFiles = notesDir.listFiles() ?: emptyArray()
                                val origClean = (remote.originalFileName ?: local.originalFileName)?.replace("[^a-zA-Z0-9._-]".toRegex(), "_")
                                val titleClean = remote.title.replace("[^a-zA-Z0-9._-]".toRegex(), "_")
                                val candidate = allFiles.firstOrNull { f ->
                                    f.length() > 0 && (
                                        (origClean != null && (f.name.endsWith("_$origClean", ignoreCase = true) || f.name.equals(origClean, ignoreCase = true) || f.name.contains(origClean, ignoreCase = true))) ||
                                        f.name.endsWith("_$titleClean.pdf", ignoreCase = true) ||
                                        f.name.contains(titleClean, ignoreCase = true)
                                    )
                                }
                                if (candidate != null) {
                                    resolvedFilePath = candidate.absolutePath
                                }
                            }
                        } catch (_: Throwable) {}
                    }
                    val resolvedMimeType = if (hasLocalFile) local.mimeType else (remote.mimeType ?: local.mimeType)
                    val resolvedFileName = if (hasLocalFile) local.originalFileName else (remote.originalFileName ?: local.originalFileName)
                    val resolvedPageCount = maxOf(local.pageCount, remote.pageCount)

                    if (remote.updatedAtMillis > local.updatedAtMillis) {
                        val normalizedFolderId = if (remote.folderId.isBlank() || remote.folderId.equals("my_notes", ignoreCase = true)) "unfiled" else remote.folderId
                        localMap[remote.id] = remote.copy(
                            userId = currentUid,
                            filePath = resolvedFilePath,
                            mimeType = resolvedMimeType,
                            originalFileName = resolvedFileName,
                            pageCount = resolvedPageCount,
                            folderId = normalizedFolderId,
                            lastOpenedPage = local.lastOpenedPage,
                            driveFileId = remote.driveFileId ?: local.driveFileId,
                            isUploadedToDrive = remote.isUploadedToDrive || local.isUploadedToDrive,
                            hasPhotos = remote.hasPhotos || local.hasPhotos
                        )
                    } else if (!hasLocalFile && resolvedFilePath != null) {
                        localMap[remote.id] = local.copy(
                            filePath = resolvedFilePath,
                            mimeType = remote.mimeType ?: local.mimeType,
                            originalFileName = remote.originalFileName ?: local.originalFileName,
                            pageCount = resolvedPageCount
                        )
                    }
                }
            }

            userList.clear()
            userList.addAll(localMap.values.sortedByDescending { it.updatedAtMillis })
            cleanNotebookDuplicatesAndGhostsLocked(currentUid)
            _notebooks.value = userList.filter { !it.isDeleted }
            _stats.update { it.copy(notesCount = _notebooks.value.size) }
        }

        for (path in filesToDelete) {
            try {
                val f = File(path)
                if (f.exists()) f.delete()
            } catch (_: Throwable) {}
        }
        saveToDisk()
    }

    fun addFolder(name: String, parentId: String? = null, colorHex: Long? = 0xFFFFD54FL) {
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            val userList = userFoldersMap.getOrPut(currentUid) { mutableListOf() }
            val resolvedColorHex = colorHex ?: 0xFFFFD54FL
            val now = System.currentTimeMillis()
            val newFolder = FolderItem(
                id = UUID.randomUUID().toString(),
                name = name.trim(),
                noteCount = 0,
                parentId = parentId,
                colorHex = resolvedColorHex,
                userId = currentUid,
                isStarred = false,
                isUploadedToDrive = false,
                driveFolderId = null,
                isDeleted = false,
                updatedAtMillis = now
            )
            userList.add(newFolder)
            markFoldersDirtyLocked(currentUid)
            _folders.value = userList.filter { !it.isDeleted }
        }
        saveToDisk()
        triggerSupabaseAutoSync(debounceMs = 500L)
    }

    fun toggleStarFolder(folderId: String) {
        var changed = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            val userList = userFoldersMap.getOrPut(currentUid) { mutableListOf() }
            val idx = userList.indexOfFirst { it.id == folderId }
            if (idx != -1) {
                val f = userList[idx]
                userList[idx] = f.copy(isStarred = !f.isStarred, updatedAtMillis = System.currentTimeMillis())
                markFoldersDirtyLocked(currentUid)
                _folders.value = userList.filter { !it.isDeleted }
                changed = true
            }
        }
        if (changed) {
            saveToDisk()
            triggerSupabaseAutoSync(debounceMs = 500L)
        }
    }

    fun updateFolderDriveStatus(folderId: String, driveFolderId: String?, isUploaded: Boolean) {
        var changed = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            val userList = userFoldersMap.getOrPut(currentUid) { mutableListOf() }
            val idx = userList.indexOfFirst { it.id == folderId }
            if (idx != -1) {
                val f = userList[idx]
                userList[idx] = f.copy(
                    isUploadedToDrive = isUploaded,
                    driveFolderId = driveFolderId ?: f.driveFolderId,
                    updatedAtMillis = System.currentTimeMillis()
                )
                _folders.value = userList.filter { !it.isDeleted }
                changed = true
            }
        }
        if (changed) saveToDisk()
    }

    fun getAllFoldersForActiveUser(includeDeleted: Boolean = false): List<FolderItem> = synchronized(repoLock) {
        val currentUid = activeUserId ?: "default"
        val list = userFoldersMap[currentUid]?.toList() ?: emptyList()
        if (includeDeleted) list else list.filter { !it.isDeleted }
    }

    fun reconcileRemoteFolders(remoteFolders: List<FolderItem>, targetUserId: String? = null) {
        synchronized(repoLock) {
            val currentUid = targetUserId ?: activeUserId ?: "default"
            val userList = userFoldersMap.getOrPut(currentUid) { mutableListOf() }
            val localMap = userList.associateBy { it.id }.toMutableMap()
            val remappedFolderIds = mutableMapOf<String, String>()

            for (remote in remoteFolders) {
                val localById = localMap[remote.id]
                val localByName = if (localById == null) {
                    localMap.values.find {
                        it.name.trim().equals(remote.name.trim(), ignoreCase = true) &&
                        it.parentId == remote.parentId
                    }
                } else null

                val local = localById ?: localByName

                if (local == null) {
                    localMap[remote.id] = remote.copy(userId = currentUid)
                } else {
                    val effectiveId = remote.id
                    if (local.id != remote.id) {
                        localMap.remove(local.id)
                        remappedFolderIds[local.id] = remote.id
                    }

                    val merged = if (remote.updatedAtMillis >= local.updatedAtMillis) {
                        remote.copy(
                            id = effectiveId,
                            userId = currentUid,
                            isDeleted = remote.isDeleted,
                            driveFolderId = remote.driveFolderId ?: local.driveFolderId,
                            isUploadedToDrive = remote.isUploadedToDrive || local.isUploadedToDrive
                        )
                    } else {
                        local.copy(
                            id = effectiveId,
                            userId = currentUid,
                            driveFolderId = local.driveFolderId ?: remote.driveFolderId,
                            isUploadedToDrive = local.isUploadedToDrive || remote.isUploadedToDrive
                        )
                    }
                    localMap[effectiveId] = merged
                }
            }

            if (remappedFolderIds.isNotEmpty()) {
                val userNotes = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }
                var notesModified = false
                for (i in userNotes.indices) {
                    val n = userNotes[i]
                    val newFid = remappedFolderIds[n.folderId]
                    if (newFid != null) {
                        userNotes[i] = n.copy(folderId = newFid)
                        notesModified = true
                    }
                }
                if (notesModified) {
                    _notebooks.value = userNotes.filter { !it.isDeleted }
                }
            }

            val deletedFolderIds = localMap.values.filter { it.isDeleted }.map { it.id }.toSet()
            if (deletedFolderIds.isNotEmpty()) {
                val userNotes = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }
                var notesModified = false
                for (i in userNotes.indices) {
                    val n = userNotes[i]
                    if (n.folderId in deletedFolderIds) {
                        userNotes[i] = n.copy(folderId = "unfiled", updatedAtMillis = System.currentTimeMillis())
                        notesModified = true
                    }
                }
                if (notesModified) {
                    _notebooks.value = userNotes.filter { !it.isDeleted }
                }
            }

            userList.clear()
            userList.addAll(localMap.values)
            _folders.value = userList.filter { !it.isDeleted }
        }
        saveToDisk()
    }

    fun replaceNoteInFolder(folderId: String, noteToMoveId: String, existingNoteTitle: String) {
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            val userList = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }
            val existingIdx = userList.indexOfFirst { it.folderId == folderId && !it.isDeleted && it.title.trim().equals(existingNoteTitle.trim(), ignoreCase = true) }
            if (existingIdx != -1) {
                userList[existingIdx] = userList[existingIdx].copy(isDeleted = true, updatedAtMillis = System.currentTimeMillis())
                markNoteDirtyLocked(currentUid, userList[existingIdx].id)
            }
            val moveIdx = userList.indexOfFirst { it.id == noteToMoveId }
            if (moveIdx != -1) {
                userList[moveIdx] = userList[moveIdx].copy(folderId = folderId, updatedAtMillis = System.currentTimeMillis())
                markNoteDirtyLocked(currentUid, noteToMoveId)
            }
            _notebooks.value = userList.filter { !it.isDeleted }
        }
        saveToDisk()
        triggerSupabaseAutoSync(debounceMs = 300L)
    }

    fun moveAndRenameNoteToFolder(folderId: String, noteToMoveId: String, newTitle: String) {
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            val userList = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }
            val moveIdx = userList.indexOfFirst { it.id == noteToMoveId }
            if (moveIdx != -1) {
                userList[moveIdx] = userList[moveIdx].copy(folderId = folderId, title = newTitle, updatedAtMillis = System.currentTimeMillis())
                markNoteDirtyLocked(currentUid, noteToMoveId)
            }
            _notebooks.value = userList.filter { !it.isDeleted }
        }
        saveToDisk()
        triggerSupabaseAutoSync(debounceMs = 300L)
    }

    fun updateFolder(folderId: String, newName: String? = null, newColorHex: Long? = null, newParentId: String? = null) {
        var changed = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            val userList = userFoldersMap.getOrPut(currentUid) { mutableListOf() }
            val idx = userList.indexOfFirst { it.id == folderId }
            if (idx != -1) {
                val f = userList[idx]
                val resolvedParent = if (newParentId == "__ROOT__") null else (newParentId ?: f.parentId)
                userList[idx] = f.copy(
                    name = newName?.trim() ?: f.name,
                    colorHex = newColorHex ?: f.colorHex,
                    parentId = resolvedParent,
                    updatedAtMillis = System.currentTimeMillis()
                )
                markFoldersDirtyLocked(currentUid)
                _folders.value = userList.filter { !it.isDeleted }
                changed = true
            }
        }
        if (changed) {
            saveToDisk()
            triggerSupabaseAutoSync(debounceMs = 500L)
        }
    }

    fun deleteFolder(folderId: String) {
        var folderModified = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            val folderList = userFoldersMap.getOrPut(currentUid) { mutableListOf() }
            val now = System.currentTimeMillis()
            // Recursively collect the folder and all nested subfolders
            val toDeleteIds = mutableSetOf(folderId)
            var expanded = true
            while (expanded) {
                expanded = false
                for (f in folderList) {
                    if (!f.isDeleted && f.parentId != null && f.parentId in toDeleteIds && toDeleteIds.add(f.id)) {
                        expanded = true
                    }
                }
            }
            for (i in folderList.indices) {
                val f = folderList[i]
                if (f.id in toDeleteIds && !f.isDeleted) {
                    folderList[i] = f.copy(isDeleted = true, updatedAtMillis = now)
                    folderModified = true
                }
            }
            if (folderModified) {
                markFoldersDirtyLocked(currentUid)
                _folders.value = folderList.filter { !it.isDeleted }
            }

            val userList = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }
            var modified = false
            for (i in userList.indices) {
                val note = userList[i]
                if (note.folderId in toDeleteIds) {
                    userList[i] = note.copy(folderId = "unfiled", updatedAtMillis = now)
                    markNoteDirtyLocked(currentUid, note.id)
                    modified = true
                }
            }
            if (modified) {
                _notebooks.value = userList.filter { !it.isDeleted }
            }
        }
        if (folderModified) {
            saveToDisk()
            triggerSupabaseAutoSync(debounceMs = 500L)
        }
    }

    fun moveNotebooksToFolder(notebookIds: Set<String>, folderId: String) {
        var modified = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            val userList = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }
            val now = System.currentTimeMillis()
            for (i in userList.indices) {
                val note = userList[i]
                if (note.id in notebookIds) {
                    userList[i] = note.copy(folderId = folderId, updatedAtMillis = now)
                    markNoteDirtyLocked(currentUid, note.id)
                    modified = true
                }
            }
            if (modified) {
                _notebooks.value = userList.filter { !it.isDeleted }
            }
        }
        if (modified) {
            saveToDisk()
            triggerSupabaseAutoSync(debounceMs = 500L)
        }
    }

    fun addVoiceClipToNotebook(notebookId: String, clip: com.graphite.app.core.voice.VoiceClip) {
        var changed = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            val userList = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }
            val idx = userList.indexOfFirst { it.id == notebookId }
            if (idx != -1) {
                val note = userList[idx]
                val updatedClips = note.voiceNotes + clip
                userList[idx] = note.copy(
                    voiceNotes = updatedClips,
                    hasRecordings = true,
                    updatedAtMillis = System.currentTimeMillis()
                )
                markNoteDirtyLocked(currentUid, notebookId)
                _notebooks.value = userList.filter { !it.isDeleted }
                changed = true
            }
        }
        if (changed) {
            saveToDisk()
            if (!isSafeWorkspaceMode()) {
                triggerSupabaseAutoSync(debounceMs = 500L)
            }
        }
    }

    fun updateVoiceClipTranscription(notebookId: String, clipId: String, transcriptionText: String) {
        var changed = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            val userList = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }
            val idx = userList.indexOfFirst { it.id == notebookId }
            if (idx != -1) {
                val note = userList[idx]
                val updatedClips = note.voiceNotes.map { clip ->
                    if (clip.id == clipId) clip.copy(transcription = transcriptionText) else clip
                }
                if (updatedClips != note.voiceNotes) {
                    userList[idx] = note.copy(
                        voiceNotes = updatedClips,
                        updatedAtMillis = System.currentTimeMillis()
                    )
                    markNoteDirtyLocked(currentUid, notebookId)
                    _notebooks.value = userList.filter { !it.isDeleted }
                    changed = true
                }
            }
        }
        if (changed) {
            saveToDisk()
            if (!isSafeWorkspaceMode()) {
                triggerSupabaseAutoSync(debounceMs = 500L)
            }
        }
    }


    fun normalizeBookTitle(raw: String): String {
        var t = raw.trim()
        if (t.contains('.')) {
            t = t.substringBeforeLast('.')
        }
        // Replace underscores and hyphens with spaces
        t = t.replace('_', ' ').replace('-', ' ')
        // Remove extra spaces and lowercase (preserve explicit "(1)" / "(2)" copies)
        return t.replace("\\s+".toRegex(), " ").trim().lowercase()
    }

    fun cleanBookDuplicatesAndGhosts() {
        val didModify = synchronized(repoLock) {
            cleanBookDuplicatesAndGhostsLocked()
        }
        if (didModify) {
            saveToDisk()
        }
    }

    private fun cleanBookDuplicatesAndGhostsLocked(): Boolean {
        val currentList = _books.value
        val cleaned = mutableListOf<Book>()
        for (book in currentList) {
            // Filter out legacy mock books
            if (book.id == "book_treasure_island" || book.id == "book_ce_ppt") continue

            // Prune orphaned cloud books whose linked folders were unlinked
            val isCloudBook = book.isCloudOnly || (book.filePath == null && book.id.startsWith("drive_"))
            if (isCloudBook) {
                val driveManager = try { com.graphite.app.GraphiteApplication.instance.googleDriveManager } catch (_: Throwable) { null }
                if (driveManager != null && driveManager.getAuthorizedAccountEmail() != null) {
                    val linkedFolders = driveManager.linkedCloudFolders.value
                    val activeTwoWayId = driveManager.activeBookshelfFolder.value?.id ?: driveManager.getBookshelfSyncedFolder()?.id
                    val isTwoWay = activeTwoWayId != null && (book.driveFolderId == activeTwoWayId || book.rootDriveFolderId == activeTwoWayId)
                    val isLinked = linkedFolders.any { lf ->
                        lf.id == book.rootDriveFolderId || lf.id == book.driveFolderId ||
                            lf.name.equals(book.driveFolderName, ignoreCase = true) ||
                            lf.name.equals(book.author, ignoreCase = true)
                    }
                    if (!isTwoWay && !isLinked) {
                        book.driveFileId?.let { fid ->
                            try {
                                val app = com.graphite.app.GraphiteApplication.instance
                                java.io.File(app.cacheDir, "stream_${fid}.pdf").delete()
                                java.io.File(java.io.File(app.filesDir, "covers"), "drive_${fid}.jpg").delete()
                            } catch (_: Throwable) {}
                        }
                        continue
                    }
                }
            }

            // Filter out non-PDF files if user requested PDF only (allow Drive-streamed books where filePath is null)
            val isNonPdf = (book.filePath != null && !book.filePath.endsWith(".pdf", ignoreCase = true)) ||
                    (book.mimeType.isNotBlank() && book.mimeType != "application/pdf" && !book.mimeType.contains("pdf", ignoreCase = true))
            if (isNonPdf) continue

            // Filter out raw UUID / random Drive ID books from earlier erroneous sync (never delete normal hyphenated titles)
            val isRawIdTitle = book.title.matches(Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")) ||
                    (book.title.length in 28..45 && book.title.matches(Regex("^[a-zA-Z0-9_]{28,}$")) && !book.title.contains(" ") && !book.title.contains("-"))
            if (isRawIdTitle) continue

            val normalized = normalizeBookTitle(book.title)
            val existing = cleaned.find { normalizeBookTitle(it.title) == normalized }
            if (existing == null) {
                cleaned.add(book)
            } else {
                if (existing.filePath.isNullOrBlank() && !book.filePath.isNullOrBlank()) {
                    cleaned.remove(existing)
                    cleaned.add(book)
                }
            }
        }

        val didModify = cleaned.size != currentList.size || cleaned != currentList
        if (didModify) {
            activeUserId?.let { uid ->
                val tombstones = (userBooksMap[uid] ?: emptyList()).filter { it.isDeleted }
                userBooksMap[uid] = (cleaned + tombstones).toMutableList()
            }
            _books.value = cleaned.filter { !it.isDeleted }
            _stats.update { it.copy(totalBooks = _books.value.size) }
        }
        return didModify
    }

    fun cleanNotebookDuplicatesAndGhosts(targetUid: String? = null) {
        val didModify = synchronized(repoLock) {
            cleanNotebookDuplicatesAndGhostsLocked(targetUid)
        }
        if (didModify) {
            saveToDisk()
        }
    }

    private fun cleanNotebookDuplicatesAndGhostsLocked(targetUid: String? = null): Boolean {
        val currentUid = targetUid ?: activeUserId ?: return false
        val userList = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }
        val removedGhosts = userList.removeAll { it.id == "graphite_folders_registry" || it.title == "__GRAPHITE_FOLDERS__" }

        // Only deduplicate identical IDs (never purge distinct user notes in different folders by title alone)
        val seenIds = HashSet<String>()
        val deduped = ArrayList<NotebookItem>(userList.size)
        var removedDupIds = false
        for (note in userList.sortedByDescending { it.updatedAtMillis }) {
            if (seenIds.add(note.id)) {
                deduped.add(note)
            } else {
                removedDupIds = true
            }
        }

        if (removedDupIds || removedGhosts) {
            userList.clear()
            userList.addAll(deduped)
            _notebooks.value = userList.filter { !it.isDeleted }
            _stats.update { it.copy(notesCount = _notebooks.value.size) }
            return true
        }
        return false
    }

    private var appContext: Context? = null

    fun initStorage(context: Context) {
        appContext = context.applicationContext
        loadFromDisk(context)
    }

    private fun readStorageWithBackup(primaryFile: File, parser: (String) -> Unit) {
        val backupFile = File(primaryFile.parentFile, "${primaryFile.name}.bak")
        val candidates = listOf(primaryFile, backupFile).filter { it.exists() && it.length() > 0L }
        for (candidate in candidates) {
            try {
                val raw = candidate.readText(Charsets.UTF_8).trim()
                if (raw.isNotEmpty()) {
                    parser(raw)
                    return
                }
            } catch (t: Throwable) {
                android.util.Log.e("GraphiteRepository", "Failed reading ${candidate.name}: ${t.message}", t)
            }
        }
    }

    private fun writeTextAtomic(targetFile: File, content: String) {
        val parent = targetFile.parentFile ?: return
        if (!parent.exists()) parent.mkdirs()
        val tempFile = File(parent, "${targetFile.name}.tmp")
        val backupFile = File(parent, "${targetFile.name}.bak")
        tempFile.writeText(content, Charsets.UTF_8)
        if (targetFile.exists() && targetFile.length() > 0L) {
            try {
                targetFile.copyTo(backupFile, overwrite = true)
            } catch (_: Throwable) {}
        }
        if (!tempFile.renameTo(targetFile)) {
            tempFile.copyTo(targetFile, overwrite = true)
            tempFile.delete()
        }
    }

    private fun loadFromDisk(context: Context) {
        val loadedNotes = mutableMapOf<String, MutableList<NotebookItem>>()
        val loadedBooks = mutableMapOf<String, MutableList<Book>>()
        val loadedFolders = mutableMapOf<String, MutableList<FolderItem>>()

        // 1. Notes (isolated try/catch + .bak fallback)
        try {
            val notesFile = File(context.filesDir, "graphite_notes_storage.json")
            readStorageWithBackup(notesFile) { jsonStr ->
                val rootObj = JSONObject(jsonStr)
                val keys = rootObj.keys()
                while (keys.hasNext()) {
                    val uid = keys.next()
                    val arr = rootObj.getJSONArray(uid)
                    val list = mutableListOf<NotebookItem>()
                    for (i in 0 until arr.length()) {
                        try {
                            val nb = notebookFromJson(arr.getJSONObject(i))
                            if (!nb.id.startsWith("note_")) {
                                list.add(nb)
                            }
                        } catch (_: Throwable) {}
                    }
                    if (list.isNotEmpty()) {
                        loadedNotes[uid] = list
                    }
                }
            }
        } catch (t: Throwable) {
            android.util.Log.e("GraphiteRepository", "Failed to load notes storage", t)
        }

        // 2. Books (isolated try/catch + .bak fallback)
        try {
            val booksFile = File(context.filesDir, "graphite_books_storage.json")
            readStorageWithBackup(booksFile) { jsonStr ->
                if (jsonStr.startsWith("{")) {
                    val rootObj = JSONObject(jsonStr)
                    val keys = rootObj.keys()
                    while (keys.hasNext()) {
                        val uid = keys.next()
                        val arr = rootObj.getJSONArray(uid)
                        val list = mutableListOf<Book>()
                        for (i in 0 until arr.length()) {
                            try {
                                val b = bookFromJson(arr.getJSONObject(i))
                                if (b.id != "book_treasure_island" && b.id != "book_ce_ppt") {
                                    list.add(b)
                                }
                            } catch (_: Throwable) {}
                        }
                        if (list.isNotEmpty()) {
                            loadedBooks[uid] = list
                        }
                    }
                } else if (jsonStr.startsWith("[")) {
                    val arr = JSONArray(jsonStr)
                    val list = mutableListOf<Book>()
                    for (i in 0 until arr.length()) {
                        try {
                            val b = bookFromJson(arr.getJSONObject(i))
                            if (b.id != "book_treasure_island" && b.id != "book_ce_ppt") {
                                list.add(b)
                            }
                        } catch (_: Throwable) {}
                    }
                    loadedBooks["guest"] = list
                    val currentUid = activeUserId ?: "guest"
                    if (currentUid != "guest") {
                        loadedBooks[currentUid] = list.toMutableList()
                    }
                }
            }
        } catch (t: Throwable) {
            android.util.Log.e("GraphiteRepository", "Failed to load books storage", t)
        }

        // 3. Folders (isolated try/catch + .bak fallback)
        try {
            val foldersFile = File(context.filesDir, "graphite_folders_storage.json")
            readStorageWithBackup(foldersFile) { rawText ->
                if (rawText.startsWith("{")) {
                    val rootObj = JSONObject(rawText)
                    for (uid in rootObj.keys()) {
                        val arr = rootObj.getJSONArray(uid)
                        val list = mutableListOf<FolderItem>()
                        for (i in 0 until arr.length()) {
                            try {
                                val obj = arr.getJSONObject(i)
                                val item = folderFromJson(obj)
                                if (item.id == "my_notes" || item.id == "lectures" || item.id == "projects") continue
                                list.add(item.copy(userId = item.userId ?: uid))
                            } catch (_: Throwable) {}
                        }
                        loadedFolders[uid] = list
                    }
                } else if (rawText.startsWith("[")) {
                    val arr = JSONArray(rawText)
                    val loaded = mutableListOf<FolderItem>()
                    for (i in 0 until arr.length()) {
                        try {
                            val obj = arr.getJSONObject(i)
                            val item = folderFromJson(obj)
                            if (item.id == "my_notes" || item.id == "lectures" || item.id == "projects") continue
                            loaded.add(item.copy(userId = item.userId ?: "default"))
                        } catch (_: Throwable) {}
                    }
                    loadedFolders["default"] = loaded
                }
            }
        } catch (t: Throwable) {
            android.util.Log.e("GraphiteRepository", "Failed to load folders storage", t)
        }

        // 4. Dirty sync markers
        val loadedDirtyNotes = mutableMapOf<String, MutableSet<String>>()
        val loadedDirtyBooks = mutableMapOf<String, MutableSet<String>>()
        val loadedDirtyFolders = mutableMapOf<String, Boolean>()
        try {
            val dirtyFile = File(context.filesDir, "graphite_sync_dirty.json")
            readStorageWithBackup(dirtyFile) { rawText ->
                if (rawText.startsWith("{")) {
                    val obj = JSONObject(rawText)
                    obj.optJSONObject("notes")?.let { notesObj ->
                        for (uid in notesObj.keys()) {
                            val arr = notesObj.getJSONArray(uid)
                            val set = mutableSetOf<String>()
                            for (i in 0 until arr.length()) set.add(arr.getString(i))
                            loadedDirtyNotes[uid] = set
                        }
                    }
                    obj.optJSONObject("books")?.let { booksObj ->
                        for (uid in booksObj.keys()) {
                            val arr = booksObj.getJSONArray(uid)
                            val set = mutableSetOf<String>()
                            for (i in 0 until arr.length()) set.add(arr.getString(i))
                            loadedDirtyBooks[uid] = set
                        }
                    }
                    obj.optJSONObject("folders")?.let { fldObj ->
                        for (uid in fldObj.keys()) {
                            loadedDirtyFolders[uid] = fldObj.optBoolean(uid, false)
                        }
                    }
                }
            }
        } catch (_: Throwable) {}

        val shouldPersistCleaned = synchronized(repoLock) {
            for ((uid, notes) in loadedNotes) {
                val existing = userNotebooksMap.getOrPut(uid) { mutableListOf() }
                val existingIds = existing.mapTo(HashSet()) { it.id }
                for (n in notes) {
                    if (existingIds.add(n.id)) existing.add(n)
                }
            }
            for ((uid, bks) in loadedBooks) {
                val existing = userBooksMap.getOrPut(uid) { mutableListOf() }
                val existingIds = existing.mapTo(HashSet()) { it.id }
                for (b in bks) {
                    if (existingIds.add(b.id)) existing.add(b)
                }
            }
            for ((uid, flds) in loadedFolders) {
                val existing = userFoldersMap.getOrPut(uid) { mutableListOf() }
                val existingIds = existing.mapTo(HashSet()) { it.id }
                for (f in flds) {
                    if (existingIds.add(f.id)) existing.add(f)
                }
            }
            for ((uid, set) in loadedDirtyNotes) {
                dirtyNoteIdsMap.getOrPut(uid) { mutableSetOf() }.addAll(set)
            }
            for ((uid, set) in loadedDirtyBooks) {
                dirtyBookIdsMap.getOrPut(uid) { mutableSetOf() }.addAll(set)
            }
            for ((uid, flag) in loadedDirtyFolders) {
                if (flag) dirtyFoldersFlagMap[uid] = true
            }

            val currentUid = activeUserId
            if (currentUid == null) {
                _notebooks.value = emptyList()
                _books.value = emptyList()
                _folders.value = emptyList()
                _stats.update { it.copy(notesCount = 0, totalBooks = 0) }
                false
            } else {
                _notebooks.value = (userNotebooksMap[currentUid] ?: emptyList()).filter { !it.isDeleted }
                _books.value = (userBooksMap[currentUid] ?: emptyList()).filter { !it.isDeleted }
                _folders.value = (userFoldersMap[currentUid] ?: emptyList()).filter { !it.isDeleted }
                _stats.update {
                    it.copy(
                        notesCount = _notebooks.value.size,
                        totalBooks = _books.value.size
                    )
                }
                cleanBookDuplicatesAndGhostsLocked()
            }
        }
        if (shouldPersistCleaned) {
            saveToDisk()
        }
    }

    fun saveToDisk() {
        val context = appContext ?: return
        val gen = saveGeneration.incrementAndGet()
        val notesSnap: Map<String, List<NotebookItem>>
        val booksSnap: Map<String, List<Book>>
        val foldersSnap: Map<String, List<FolderItem>>
        val dirtyNotesSnap: Map<String, Set<String>>
        val dirtyBooksSnap: Map<String, Set<String>>
        val dirtyFoldersSnap: Map<String, Boolean>
        synchronized(repoLock) {
            notesSnap = userNotebooksMap.mapValues { it.value.toList() }
            booksSnap = userBooksMap.mapValues { it.value.toList() }
            foldersSnap = userFoldersMap.mapValues { it.value.toList() }
            dirtyNotesSnap = dirtyNoteIdsMap.mapValues { it.value.toSet() }
            dirtyBooksSnap = dirtyBookIdsMap.mapValues { it.value.toSet() }
            dirtyFoldersSnap = dirtyFoldersFlagMap.toMap()
        }

        storageScope.launch {
            if (gen < saveGeneration.get()) return@launch
            persistSnapshotsAtomic(context, notesSnap, booksSnap, foldersSnap, dirtyNotesSnap, dirtyBooksSnap, dirtyFoldersSnap)
        }
    }

    private fun persistSnapshotsAtomic(
        context: Context,
        notesSnap: Map<String, List<NotebookItem>>,
        booksSnap: Map<String, List<Book>>,
        foldersSnap: Map<String, List<FolderItem>>,
        dirtyNotesSnap: Map<String, Set<String>> = emptyMap(),
        dirtyBooksSnap: Map<String, Set<String>> = emptyMap(),
        dirtyFoldersSnap: Map<String, Boolean> = emptyMap()
    ) {
        try {
            val notesFile = File(context.filesDir, "graphite_notes_storage.json")
            val rootObj = JSONObject()
            for ((uid, list) in notesSnap) {
                val arr = JSONArray()
                for (item in list) {
                    arr.put(notebookToJson(item))
                }
                rootObj.put(uid, arr)
            }
            writeTextAtomic(notesFile, rootObj.toString())

            val booksFile = File(context.filesDir, "graphite_books_storage.json")
            val booksRootObj = JSONObject()
            for ((uid, list) in booksSnap) {
                val arr = JSONArray()
                for (b in list) {
                    arr.put(bookToJson(b))
                }
                booksRootObj.put(uid, arr)
            }
            writeTextAtomic(booksFile, booksRootObj.toString())

            val foldersFile = File(context.filesDir, "graphite_folders_storage.json")
            val foldersRootObj = JSONObject()
            for ((uid, list) in foldersSnap) {
                val arr = JSONArray()
                for (f in list) {
                    arr.put(folderToJson(f))
                }
                foldersRootObj.put(uid, arr)
            }
            writeTextAtomic(foldersFile, foldersRootObj.toString())

            val dirtyFile = File(context.filesDir, "graphite_sync_dirty.json")
            val dirtyObj = JSONObject().apply {
                put("notes", JSONObject().apply {
                    for ((uid, set) in dirtyNotesSnap) {
                        if (set.isNotEmpty()) put(uid, JSONArray(set.toList()))
                    }
                })
                put("books", JSONObject().apply {
                    for ((uid, set) in dirtyBooksSnap) {
                        if (set.isNotEmpty()) put(uid, JSONArray(set.toList()))
                    }
                })
                put("folders", JSONObject().apply {
                    for ((uid, flag) in dirtyFoldersSnap) {
                        if (flag) put(uid, true)
                    }
                })
            }
            writeTextAtomic(dirtyFile, dirtyObj.toString())
        } catch (t: Throwable) {
            android.util.Log.e("GraphiteRepository", "Failed to save storage to disk", t)
        }
    }

    fun getNotesForUser(userId: String): List<NotebookItem> {
        return userNotebooksMap[userId]?.filter { !it.isDeleted } ?: emptyList()
    }

    fun folderToJson(folder: FolderItem): JSONObject {
        return JSONObject().apply {
            put("id", folder.id)
            put("name", folder.name)
            put("noteCount", folder.noteCount)
            if (folder.parentId != null) put("parentId", folder.parentId)
            put("colorHex", folder.colorHex ?: 0xFFFFD54FL)
            if (folder.userId != null) put("userId", folder.userId)
            put("isStarred", folder.isStarred)
            put("isUploadedToDrive", folder.isUploadedToDrive)
            if (folder.driveFolderId != null) put("driveFolderId", folder.driveFolderId)
            put("isDeleted", folder.isDeleted)
            put("updatedAtMillis", folder.updatedAtMillis)
        }
    }

    fun folderFromJson(obj: JSONObject): FolderItem {
        return FolderItem(
            id = obj.optString("id", UUID.randomUUID().toString()),
            name = obj.optString("name", "Folder"),
            noteCount = obj.optInt("noteCount", 0),
            parentId = if (obj.has("parentId")) obj.optString("parentId").takeIf { it.isNotBlank() && it != "null" } else null,
            colorHex = if (obj.has("colorHex")) obj.optLong("colorHex", 0xFFFFD54FL) else 0xFFFFD54FL,
            userId = if (obj.has("userId")) obj.optString("userId").takeIf { it.isNotBlank() && it != "null" } else null,
            isStarred = obj.optBoolean("isStarred", false),
            isUploadedToDrive = obj.optBoolean("isUploadedToDrive", false),
            driveFolderId = if (obj.has("driveFolderId")) obj.optString("driveFolderId").takeIf { it.isNotBlank() && it != "null" } else null,
            isDeleted = obj.optBoolean("isDeleted", false),
            updatedAtMillis = obj.optLong("updatedAtMillis", 0L)
        )
    }

    fun exportNotesAsJson(userId: String? = null): String {
        val uid: String
        val userNotes: List<NotebookItem>
        val userFolders: List<FolderItem>
        synchronized(repoLock) {
            uid = userId ?: activeUserId ?: return "{}"
            userNotes = userNotebooksMap[uid]?.toList() ?: emptyList()
            userFolders = userFoldersMap[uid]?.toList() ?: emptyList()
        }

        val root = JSONObject().apply {
            put("version", 2)
            val fArr = JSONArray()
            for (f in userFolders) {
                fArr.put(folderToJson(f))
            }
            put("folders", fArr)

            val nArr = JSONArray()
            for (item in userNotes) {
                nArr.put(notebookToJson(item))
            }
            put("notes", nArr)
        }
        return try {
            root.toString(2) ?: root.toString() ?: "{}"
        } catch (_: Throwable) {
            "{}"
        }
    }

    fun importNotesFromJson(jsonString: String, userId: String? = null): Int {
        val uid = userId ?: activeUserId ?: return 0
        val trimmed = jsonString.trim()
        val importedList = mutableListOf<NotebookItem>()
        if (trimmed.startsWith("{")) {
            val root = JSONObject(trimmed)
            if (root.has("folders")) {
                val fArr = root.getJSONArray("folders")
                val importedFolders = mutableListOf<FolderItem>()
                for (i in 0 until fArr.length()) {
                    importedFolders.add(folderFromJson(fArr.getJSONObject(i)))
                }
                reconcileRemoteFolders(importedFolders, targetUserId = uid)
            }
            if (root.has("notes")) {
                val nArr = root.getJSONArray("notes")
                for (i in 0 until nArr.length()) {
                    importedList.add(notebookFromJson(nArr.getJSONObject(i)))
                }
            }
        } else if (trimmed.startsWith("[")) {
            val arr = JSONArray(trimmed)
            for (i in 0 until arr.length()) {
                importedList.add(notebookFromJson(arr.getJSONObject(i)))
            }
        }
        reconcileRemoteNotes(importedList, targetUserId = uid)
        saveToDisk()
        return importedList.size
    }

    fun notebookToJson(item: NotebookItem): JSONObject {
        return JSONObject().apply {
            put("id", item.id)
            put("title", item.title)
            put("folderId", item.folderId)
            put("pageCount", item.pageCount)
            put("createdAtMillis", item.createdAtMillis)
            put("updatedAtMillis", item.updatedAtMillis)
            put("updatedAtFormatted", item.updatedAtFormatted)
            put("paperStyle", item.paperStyle.name)
            put("isStarred", item.isStarred)
            put("isDeleted", item.isDeleted)
            put("isBookmarked", item.isBookmarked)
            put("hasPhotos", item.hasPhotos)
            put("hasRecordings", item.hasRecordings)
            put("isLocked", item.isLocked)
            put("version", item.version)
            put("userId", item.userId)
            val arr = JSONArray()
            item.previewLines.forEach { arr.put(it) }
            put("previewLines", arr)
            put("filePath", item.filePath)
            put("mimeType", item.mimeType)
            put("originalFileName", item.originalFileName)
            put("password", item.password)
            put("driveFileId", item.driveFileId)
            put("isUploadedToDrive", item.isUploadedToDrive)
            put("lastOpenedPage", item.lastOpenedPage)
            if (item.initialStrokes.isNotEmpty()) {
                put("strokesJson", InkSerialization.serializeStrokes(item.initialStrokes))
            }

            // Cover
            val coverObj = JSONObject().apply {
                put("category", item.cover.category)
                put("colorHex", item.cover.colorHex)
                put("name", item.cover.name)
                item.cover.bandColorHex?.let { put("bandColorHex", it) }
                item.cover.patternType?.let { put("patternType", it) }
                item.cover.customImageUri?.let { put("customImageUri", it) }
            }
            put("cover", coverObj)

            // Voice notes
            val voiceArr = JSONArray()
            item.voiceNotes.forEach { clip ->
                val cObj = JSONObject().apply {
                    put("id", clip.id)
                    put("filePath", clip.filePath)
                    put("title", clip.title)
                    put("durationSeconds", clip.durationSeconds)
                    put("createdAtFormatted", clip.createdAtFormatted)
                    put("transcription", clip.transcription)
                    put("pageIndex", clip.pageIndex)
                }
                voiceArr.put(cObj)
            }
            put("voiceNotes", voiceArr)
        }
    }

    fun notebookFromJson(json: JSONObject): NotebookItem {
        val previewArr = json.optJSONArray("previewLines")
        val preview = mutableListOf<String>()
        if (previewArr != null) {
            for (i in 0 until previewArr.length()) {
                preview.add(previewArr.optString(i))
            }
        }
        val pwd = if (json.has("password") && !json.isNull("password")) json.getString("password") else null

        val coverObj = json.optJSONObject("cover")
        val cover = if (coverObj != null) {
            NotebookCover(
                category = coverObj.optString("category", "PLAIN"),
                colorHex = coverObj.optLong("colorHex", 0xFF45A5B5),
                name = coverObj.optString("name", "Teal"),
                bandColorHex = if (coverObj.has("bandColorHex") && !coverObj.isNull("bandColorHex")) coverObj.optLong("bandColorHex") else null,
                patternType = if (coverObj.has("patternType") && !coverObj.isNull("patternType")) coverObj.optString("patternType") else null,
                customImageUri = if (coverObj.has("customImageUri") && !coverObj.isNull("customImageUri")) coverObj.optString("customImageUri") else null
            )
        } else NotebookCover()

        val voiceNotes = mutableListOf<com.graphite.app.core.voice.VoiceClip>()
        val voiceArr = json.optJSONArray("voiceNotes")
        if (voiceArr != null) {
            for (i in 0 until voiceArr.length()) {
                val cObj = voiceArr.optJSONObject(i) ?: continue
                voiceNotes.add(
                    com.graphite.app.core.voice.VoiceClip(
                        id = cObj.optString("id", UUID.randomUUID().toString()),
                        filePath = cObj.optString("filePath", ""),
                        title = cObj.optString("title", "Voice Note"),
                        durationSeconds = cObj.optInt("durationSeconds", 1),
                        createdAtFormatted = cObj.optString("createdAtFormatted", ""),
                        transcription = if (cObj.has("transcription") && !cObj.isNull("transcription")) cObj.getString("transcription") else null,
                        pageIndex = cObj.optInt("pageIndex", 0)
                    )
                )
            }
        }

        return NotebookItem(
            id = json.optString("id", UUID.randomUUID().toString()),
            title = json.optString("title", "Untitled Note"),
            folderId = json.optString("folderId", "unfiled").let { if (it == "my_notes") "unfiled" else it },
            pageCount = json.optInt("pageCount", 1),
            createdAtMillis = json.optLong("createdAtMillis", System.currentTimeMillis()),
            updatedAtMillis = json.optLong("updatedAtMillis", System.currentTimeMillis()),
            updatedAtFormatted = json.optString("updatedAtFormatted", "12/10/26 12:35 pm"),
            paperStyle = try { PaperStyle.valueOf(json.optString("paperStyle", "RULED")) } catch (_: Exception) { PaperStyle.RULED },
            isStarred = json.optBoolean("isStarred", false),
            isDeleted = json.optBoolean("isDeleted", false),
            isBookmarked = json.optBoolean("isBookmarked", false),
            hasPhotos = json.optBoolean("hasPhotos", false),
            hasRecordings = json.optBoolean("hasRecordings", false) || voiceNotes.isNotEmpty(),
            isLocked = json.optBoolean("isLocked", false) || !pwd.isNullOrBlank(),
            version = json.optLong("version", 1L),
            userId = if (json.has("userId") && !json.isNull("userId")) json.getString("userId") else null,
            previewLines = preview,
            initialStrokes = if (json.has("strokesJson") && !json.isNull("strokesJson")) {
                InkSerialization.deserializeStrokes(json.getString("strokesJson"))
            } else emptyList(),
            filePath = if (json.has("filePath") && !json.isNull("filePath")) json.getString("filePath") else null,
            mimeType = if (json.has("mimeType") && !json.isNull("mimeType")) json.getString("mimeType") else null,
            originalFileName = if (json.has("originalFileName") && !json.isNull("originalFileName")) json.getString("originalFileName") else null,
            cover = cover,
            voiceNotes = voiceNotes,
            password = pwd,
            driveFileId = if (json.has("driveFileId") && !json.isNull("driveFileId")) json.getString("driveFileId") else null,
            isUploadedToDrive = json.optBoolean("isUploadedToDrive", false),
            lastOpenedPage = json.optInt("lastOpenedPage", 0)
        )
    }

    fun deleteVoiceClipFromNotebook(notebookId: String, clipId: String) {
        var changed = false
        synchronized(repoLock) {
            val currentUid = activeUserId ?: "default"
            val userList = userNotebooksMap.getOrPut(currentUid) { mutableListOf() }
            val idx = userList.indexOfFirst { it.id == notebookId }
            if (idx != -1) {
                val note = userList[idx]
                val updatedClips = note.voiceNotes.filter { it.id != clipId }
                userList[idx] = note.copy(
                    voiceNotes = updatedClips,
                    hasRecordings = updatedClips.isNotEmpty(),
                    updatedAtMillis = System.currentTimeMillis()
                )
                _notebooks.value = userList.filter { !it.isDeleted }
                changed = true
            }
        }
        if (changed) {
            saveToDisk()
            if (!isSafeWorkspaceMode()) {
                triggerSupabaseAutoSync(debounceMs = 500L)
            }
        }
    }

    fun bookToJson(book: Book): JSONObject {
        return JSONObject().apply {
            put("id", book.id)
            put("title", book.title)
            put("author", book.author)
            put("progressPercent", book.progressPercent)
            put("coverType", book.coverType.name)
            put("lastReadTimeMillis", book.lastReadTimeMillis)
            put("totalChapters", book.totalChapters)
            put("currentChapter", book.currentChapter)
            put("content", book.content)
            put("filePath", book.filePath)
            put("mimeType", book.mimeType)
            put("isBookmarked", book.isBookmarked)
            put("isFavorite", book.isFavorite)
            put("driveFileId", book.driveFileId)
            put("userId", book.userId)
            book.driveFolderId?.let { put("driveFolderId", it) }
            book.driveFolderName?.let { put("driveFolderName", it) }
            book.coverImagePath?.let { put("coverImagePath", it) }
            book.rootDriveFolderId?.let { put("rootDriveFolderId", it) }
            put("hasBeenRead", book.hasBeenRead)
            put("updatedAtMillis", book.updatedAtMillis)
            put("isDeleted", book.isDeleted)
        }
    }

    fun bookFromJson(json: JSONObject): Book {
        return Book(
            id = json.optString("id", UUID.randomUUID().toString()),
            title = json.optString("title", "Untitled Book"),
            author = json.optString("author", "Unknown Author"),
            progressPercent = json.optInt("progressPercent", 0),
            coverType = try { BookCoverType.valueOf(json.optString("coverType", "TREASURE_ISLAND")) } catch (_: Exception) { BookCoverType.CUSTOM },
            lastReadTimeMillis = json.optLong("lastReadTimeMillis", 0L),
            totalChapters = json.optInt("totalChapters", 1),
            currentChapter = json.optInt("currentChapter", 1),
            content = json.optString("content", ""),
            filePath = if (json.has("filePath") && !json.isNull("filePath")) json.getString("filePath") else null,
            mimeType = json.optString("mimeType", "application/pdf"),
            isBookmarked = json.optBoolean("isBookmarked", false),
            isFavorite = json.optBoolean("isFavorite", false),
            driveFileId = if (json.has("driveFileId") && !json.isNull("driveFileId")) json.getString("driveFileId") else null,
            userId = if (json.has("userId") && !json.isNull("userId")) json.getString("userId") else null,
            driveFolderId = if (json.has("driveFolderId") && !json.isNull("driveFolderId")) json.getString("driveFolderId") else null,
            driveFolderName = if (json.has("driveFolderName") && !json.isNull("driveFolderName")) json.getString("driveFolderName") else null,
            coverImagePath = if (json.has("coverImagePath") && !json.isNull("coverImagePath")) json.getString("coverImagePath") else null,
            rootDriveFolderId = if (json.has("rootDriveFolderId") && !json.isNull("rootDriveFolderId")) json.getString("rootDriveFolderId") else null,
            hasBeenRead = if (json.has("hasBeenRead")) json.optBoolean("hasBeenRead", false) else (json.optInt("progressPercent", 0) > 0),
            updatedAtMillis = json.optLong("updatedAtMillis", json.optLong("lastReadTimeMillis", 0L)),
            isDeleted = json.optBoolean("isDeleted", false)
        )
    }
}
