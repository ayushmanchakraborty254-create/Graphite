package com.graphite.app.core.importer

import android.content.Context
import android.content.Intent
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import com.graphite.app.core.drive.ExportedNotebookPayload
import com.graphite.app.core.supabase.InkSerialization
import com.graphite.app.core.supabase.SupabaseAuthManager
import com.graphite.app.core.supabase.SupabaseSyncManager
import com.graphite.app.data.model.Book
import com.graphite.app.data.model.BookCoverType
import com.graphite.app.data.model.NotebookCover
import com.graphite.app.data.model.NotebookItem
import com.graphite.app.feature.workspace.model.PaperStyle
import com.graphite.app.data.repository.GraphiteRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.io.InputStream
import java.util.UUID

enum class ImportDestination {
    AUTO,
    NOTES,
    BOOKSHELF
}

enum class DuplicateImportPolicy {
    AUTO_DISAMBIGUATE,
    PROMPT,
    OPEN_EXISTING,
    SAVE_COPY
}

sealed interface ImportResult {
    data class SuccessNotebook(
        val notebook: NotebookItem,
        val syncedToCloud: Boolean,
        val message: String = "Note imported successfully"
    ) : ImportResult

    data class SuccessBook(
        val book: Book,
        val pageCount: Int,
        val isExistingOpened: Boolean = false,
        val message: String = "PDF document imported to Bookshelf ($pageCount pages)"
    ) : ImportResult

    data class DuplicateFound(
        val fileName: String,
        val existingId: String,
        val existingTitle: String,
        val suggestedCopyTitle: String,
        val destination: ImportDestination
    ) : ImportResult

    data class Error(
        val message: String
    ) : ImportResult
}

/**
 * Handles importing existing PDFs and Graphite note files from tablet storage
 * via Android's Storage Access Framework (SAF).
 *
 * CRITICAL ARCHITECTURAL CONSTRAINTS:
 * 1. Requires no broad storage permissions (no MANAGE_EXTERNAL_STORAGE).
 * 2. Reads via ContentResolver and handles content URIs correctly.
 * 3. Validates file signatures (%PDF- header) and deserializes genuine note formats.
 * 4. Never falsely converts PDF pages into handwriting strokes.
 * 5. Disambiguates duplicate file names to avoid overwriting existing items.
 * 6. Synchronizes imported notes to Supabase when authenticated; PDFs are stored locally.
 * 7. NEVER automatically uploads imported files to Google Drive.
 * 8. Strictly separates Notes imports (notebooks only) from Bookshelf imports (books only).
 */
class FileImportManager(
    private val graphiteRepository: GraphiteRepository = GraphiteRepository,
    private val supabaseAuthManager: SupabaseAuthManager? = null,
    private val supabaseSyncManager: SupabaseSyncManager? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Strictly imports a document (PDF, Image, or .graphite) into Noteshelf (notebooks).
     * NEVER adds to Bookshelf or Recents.
     */
    suspend fun importToNotes(
        context: Context,
        uri: Uri,
        folderId: String = "unfiled",
        duplicatePolicy: DuplicateImportPolicy = DuplicateImportPolicy.PROMPT
    ): ImportResult = importFromUri(
        context = context,
        uri = uri,
        target = ImportDestination.NOTES,
        folderId = folderId,
        duplicatePolicy = duplicatePolicy
    )

    /**
     * Strictly imports a document (PDF) into Bookshelf (books).
     * NEVER adds to Noteshelf.
     */
    suspend fun importToBookshelf(
        context: Context,
        uri: Uri,
        duplicatePolicy: DuplicateImportPolicy = DuplicateImportPolicy.PROMPT
    ): ImportResult = importFromUri(
        context = context,
        uri = uri,
        target = ImportDestination.BOOKSHELF,
        duplicatePolicy = duplicatePolicy
    )

    /**
     * Imports a document selected by the user via ActivityResultContracts.OpenDocument.
     */
    suspend fun importFromUri(
        context: Context,
        uri: Uri,
        target: ImportDestination = ImportDestination.AUTO,
        folderId: String = "unfiled",
        duplicatePolicy: DuplicateImportPolicy = DuplicateImportPolicy.AUTO_DISAMBIGUATE
    ): ImportResult = withContext(ioDispatcher) {
        try {
            // Persist URI read permission if supported by the provider
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {
                // Some providers (e.g. virtual or temporary) do not support persistable permissions
            }

            var displayName = "Imported_Document"
            var fileSize = 0L

            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (cursor.moveToFirst()) {
                    if (nameIndex != -1) {
                        cursor.getString(nameIndex)?.let { displayName = it }
                    }
                    if (sizeIndex != -1) {
                        fileSize = cursor.getLong(sizeIndex)
                    }
                }
            }

            // Reject files larger than 50MB to prevent memory exhaustion
            if (fileSize > 50 * 1024 * 1024) {
                return@withContext ImportResult.Error("File is too large (${fileSize / (1024 * 1024)}MB). Maximum import size is 50MB.")
            }

            val inputStream = context.contentResolver.openInputStream(uri)
                ?: return@withContext ImportResult.Error("Unable to open input stream for selected file.")

            val bytes = inputStream.use { it.readBytes() }
            if (bytes.isEmpty()) {
                return@withContext ImportResult.Error("The selected file is empty (0 bytes).")
            }

            val mimeType = context.contentResolver.getType(uri)
            importFromBytes(
                context = context,
                displayName = displayName,
                mimeType = mimeType,
                bytes = bytes,
                target = target,
                folderId = folderId,
                duplicatePolicy = duplicatePolicy
            )
        } catch (e: Exception) {
            ImportResult.Error("Failed to import file: ${e.message ?: "Unknown error"}")
        }
    }

    /**
     * Inspects byte content and MIME type, routes to PDF or Graphite Note deserializer,
     * and persists into local library according to the designated target.
     */
    suspend fun importFromBytes(
        context: Context,
        displayName: String,
        mimeType: String?,
        bytes: ByteArray,
        target: ImportDestination = ImportDestination.AUTO,
        folderId: String = "unfiled",
        duplicatePolicy: DuplicateImportPolicy = DuplicateImportPolicy.AUTO_DISAMBIGUATE
    ): ImportResult = withContext(ioDispatcher) {
        val isPdfByMime = mimeType?.equals("application/pdf", ignoreCase = true) == true
        val isPdfByExtension = displayName.endsWith(".pdf", ignoreCase = true)
        val isPdfByHeader = isPdfHeader(bytes)
        val isPdf = isPdfByMime || isPdfByExtension || isPdfByHeader
        val isImage = mimeType?.startsWith("image/") == true ||
                displayName.substringAfterLast('.', "").lowercase() in listOf("png", "jpg", "jpeg", "webp", "gif", "bmp")

        when (target) {
            ImportDestination.NOTES -> {
                // Strictly importing into Noteshelf
                val noteResult = tryImportGraphiteNote(displayName, bytes, folderId, duplicatePolicy)
                if (noteResult != null) {
                    return@withContext noteResult
                }
                // Import any document (PDF, Image, DOCX, PPTX, XLSX, etc.) into notes with format intact
                return@withContext importDocumentAsNotebook(
                    context = context,
                    displayName = displayName,
                    mimeType = mimeType,
                    bytes = bytes,
                    isPdf = isPdf,
                    isImage = isImage,
                    folderId = folderId,
                    duplicatePolicy = duplicatePolicy
                )
            }

            ImportDestination.BOOKSHELF -> {
                // Strictly importing into Bookshelf (PDF only)
                if (!isPdf) {
                    return@withContext ImportResult.Error("Only PDF documents (.pdf) are supported in Bookshelf.")
                }
                return@withContext importDocumentToBookshelf(context, displayName, mimeType, bytes, true, duplicatePolicy)
            }

            ImportDestination.AUTO -> {
                if (isPdf) {
                    return@withContext importDocumentToBookshelf(context, displayName, mimeType, bytes, true, duplicatePolicy)
                }
                val noteResult = tryImportGraphiteNote(displayName, bytes, folderId, duplicatePolicy)
                if (noteResult != null) {
                    return@withContext noteResult
                }
                val ext = displayName.substringAfterLast('.', "").lowercase()
                if (isImage || ext in listOf("docx", "doc", "pptx", "ppt", "xlsx", "xls", "rtf", "csv")) {
                    return@withContext importDocumentAsNotebook(
                        context = context,
                        displayName = displayName,
                        mimeType = mimeType,
                        bytes = bytes,
                        isPdf = false,
                        isImage = isImage,
                        folderId = folderId,
                        duplicatePolicy = duplicatePolicy
                    )
                }
                ImportResult.Error(
                    "Unsupported file format: \"$displayName\". Graphite supports PDF documents (.pdf) in Bookshelf, and office documents (.docx, .pptx, .xlsx) in Noteshelf."
                )
            }
        }
    }

    /**
     * Imports a document (PDF, DOCX, PPTX, XLSX, Image, etc.) as a Note in Noteshelf (notebooks),
     * keeping the original file format intact in app storage and avoiding adding it to Bookshelf or Recents.
     */
    private suspend fun importDocumentAsNotebook(
        context: Context,
        displayName: String,
        mimeType: String?,
        bytes: ByteArray,
        isPdf: Boolean,
        isImage: Boolean = false,
        folderId: String = "unfiled",
        duplicatePolicy: DuplicateImportPolicy = DuplicateImportPolicy.AUTO_DISAMBIGUATE
    ): ImportResult {
        if (isPdf && !isPdfHeader(bytes)) {
            return ImportResult.Error("Invalid or corrupted PDF file: missing \"%PDF-\" signature header.")
        }

        val rawTitle = if (displayName.contains('.')) displayName.substringBeforeLast('.') else displayName

        val existingNote = graphiteRepository.notebooks.value.firstOrNull {
            !it.isDeleted && (
                it.originalFileName.equals(displayName, ignoreCase = true) ||
                it.title.equals(rawTitle, ignoreCase = true)
            )
        }
        if (existingNote != null) {
            when (duplicatePolicy) {
                DuplicateImportPolicy.PROMPT -> {
                    val suggested = graphiteRepository.disambiguateCopyNoteTitle(rawTitle)
                    return ImportResult.DuplicateFound(
                        fileName = displayName,
                        existingId = existingNote.id,
                        existingTitle = existingNote.title,
                        suggestedCopyTitle = suggested,
                        destination = ImportDestination.NOTES
                    )
                }
                DuplicateImportPolicy.OPEN_EXISTING -> {
                    return ImportResult.SuccessNotebook(
                        notebook = existingNote,
                        syncedToCloud = false,
                        message = "Opened existing note \"${existingNote.title}\""
                    )
                }
                DuplicateImportPolicy.AUTO_DISAMBIGUATE -> {
                    if (!existingNote.filePath.isNullOrBlank()) {
                        val existingFile = File(existingNote.filePath)
                        if (existingFile.exists() && existingFile.length() == bytes.size.toLong()) {
                            return ImportResult.SuccessNotebook(
                                notebook = existingNote,
                                syncedToCloud = false,
                                message = "Opened existing note \"${existingNote.title}\""
                            )
                        }
                    }
                }
                DuplicateImportPolicy.SAVE_COPY -> {
                    // Explicitly fall through and save copy as "<name>(1)"
                }
            }
        }

        val notesDir = File(context.filesDir, "imported_notes").apply { mkdirs() }
        val ext = displayName.substringAfterLast('.', "")
        val safeFileName = "${UUID.randomUUID()}_${displayName.replace("[^a-zA-Z0-9._-]".toRegex(), "_")}"
        val targetFile = File(notesDir, safeFileName)

        try {
            targetFile.writeBytes(bytes)

            val resolvedMimeType = mimeType ?: resolveMimeType(displayName)
            val parsedOnce = if (!isPdf && !isImage) {
                DocumentContentParser.parse(bytes, displayName, resolvedMimeType)
            } else null

            val pageCount = if (isPdf) {
                var count = 1
                try {
                    ParcelFileDescriptor.open(targetFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                        PdfRenderer(pfd).use { renderer ->
                            count = renderer.pageCount
                        }
                    }
                } catch (_: Throwable) {
                    try {
                        count = DocumentContentParser.parse(bytes, displayName, resolvedMimeType).pageOrSlideCount
                    } catch (_: Throwable) {}
                }
                count
            } else if (isImage) {
                1
            } else {
                parsedOnce?.pageOrSlideCount ?: 1
            }

            val disambiguatedTitle = if (duplicatePolicy == DuplicateImportPolicy.SAVE_COPY) {
                graphiteRepository.disambiguateCopyNoteTitle(rawTitle)
            } else {
                graphiteRepository.disambiguateNoteTitle(rawTitle)
            }

            val previewLines = when {
                isPdf -> emptyList() // PDFs render natively via PdfRenderer; do not inject title/page count overlays
                isImage -> emptyList()
                ext.lowercase() in listOf("docx", "doc") -> {
                    val parsed = parsedOnce!!
                    listOf(displayName, "DOCX • $pageCount pages") + (if (parsed.paragraphs.isNotEmpty()) parsed.paragraphs.take(15) else emptyList())
                }
                ext.lowercase() in listOf("pptx", "ppt") -> {
                    val parsed = parsedOnce!!
                    listOf(displayName, "PPTX • $pageCount slides") + (if (parsed.slides.isNotEmpty()) parsed.slides.take(15).map { "Slide ${it.slideNumber}: ${it.title}" } else emptyList())
                }
                else -> {
                    val parsed = parsedOnce!!
                    listOf(displayName, "${ext.uppercase()} • $pageCount pages") + (if (parsed.paragraphs.isNotEmpty()) parsed.paragraphs.take(15) else emptyList())
                }
            }

            val importedNote = NotebookItem(
                id = UUID.randomUUID().toString(),
                title = disambiguatedTitle,
                folderId = folderId,
                paperStyle = PaperStyle.RULED,
                previewLines = previewLines,
                initialStrokes = emptyList(),
                pageCount = pageCount,
                createdAtMillis = System.currentTimeMillis(),
                updatedAtMillis = System.currentTimeMillis(),
                filePath = targetFile.absolutePath,
                mimeType = resolvedMimeType,
                originalFileName = displayName,
                hasPhotos = isImage,
                cover = if (isImage || isPdf) NotebookCover(category = "NONE") else NotebookCover()
            )

            val savedNote = graphiteRepository.addImportedNotebook(
                importedNote,
                autoDisambiguate = duplicatePolicy != DuplicateImportPolicy.SAVE_COPY
            )

            var syncedToCloud = false
            if (supabaseAuthManager?.isAuthenticated() == true && supabaseSyncManager != null) {
                try {
                    supabaseSyncManager.triggerAutoSync(debounceMs = 1000L)
                    syncedToCloud = true
                } catch (_: Exception) {
                    // Fallback
                }
            }

            val message = when {
                isPdf -> "Imported PDF \"${savedNote.title}\" ($pageCount pages)"
                isImage -> "Imported Image \"${savedNote.title}\""
                else -> "Imported document \"${savedNote.title}\" ($pageCount pages)"
            }

            return ImportResult.SuccessNotebook(
                notebook = savedNote,
                syncedToCloud = syncedToCloud,
                message = message
            )
        } catch (e: Exception) {
            if (targetFile.exists()) targetFile.delete()
            return ImportResult.Error("Error saving note file to app storage: ${e.message}")
        }
    }

    /**
     * Imports a PDF document into Bookshelf,
     * keeping the original PDF file intact in app storage.
     */
    private fun importDocumentToBookshelf(
        context: Context,
        displayName: String,
        mimeType: String?,
        bytes: ByteArray,
        isPdf: Boolean,
        duplicatePolicy: DuplicateImportPolicy = DuplicateImportPolicy.AUTO_DISAMBIGUATE
    ): ImportResult {
        if (isPdf && !isPdfHeader(bytes)) {
            return ImportResult.Error("Invalid or corrupted PDF file: missing \"%PDF-\" signature header.")
        }
        if (!isPdf) {
            return ImportResult.Error("Only valid PDF documents (.pdf) are supported in Bookshelf.")
        }

        val rawTitle = if (displayName.contains('.')) displayName.substringBeforeLast('.') else displayName

        val existingBook = graphiteRepository.books.value.firstOrNull {
            it.title.equals(rawTitle, ignoreCase = true)
        }
        if (existingBook != null) {
            when (duplicatePolicy) {
                DuplicateImportPolicy.PROMPT -> {
                    val suggested = graphiteRepository.disambiguateCopyBookTitle(rawTitle)
                    return ImportResult.DuplicateFound(
                        fileName = displayName,
                        existingId = existingBook.id,
                        existingTitle = existingBook.title,
                        suggestedCopyTitle = suggested,
                        destination = ImportDestination.BOOKSHELF
                    )
                }
                DuplicateImportPolicy.OPEN_EXISTING -> {
                    return ImportResult.SuccessBook(
                        book = existingBook,
                        pageCount = existingBook.totalChapters,
                        isExistingOpened = true,
                        message = "Opened existing book \"${existingBook.title}\""
                    )
                }
                DuplicateImportPolicy.AUTO_DISAMBIGUATE -> {
                    if (!existingBook.filePath.isNullOrBlank()) {
                        val existingFile = File(existingBook.filePath)
                        if (existingFile.exists() && existingFile.length() == bytes.size.toLong()) {
                            return ImportResult.SuccessBook(
                                book = existingBook,
                                pageCount = existingBook.totalChapters,
                                isExistingOpened = true,
                                message = "Opened existing book \"${existingBook.title}\""
                            )
                        }
                    }
                }
                DuplicateImportPolicy.SAVE_COPY -> {
                    // Explicitly fall through and save copy as "<name>(1)"
                }
            }
        }

        val docsDir = File(context.filesDir, "imported_documents").apply { mkdirs() }
        val safeFileName = "${UUID.randomUUID()}_${displayName.replace("[^a-zA-Z0-9._-]".toRegex(), "_")}"
        val targetFile = File(docsDir, safeFileName)

        try {
            targetFile.writeBytes(bytes)

            val resolvedMimeType = "application/pdf"
            val parsed = DocumentContentParser.parse(bytes, displayName, resolvedMimeType)
            val pageCount = parsed.pageOrSlideCount

            val disambiguatedTitle = if (duplicatePolicy == DuplicateImportPolicy.SAVE_COPY) {
                graphiteRepository.disambiguateCopyBookTitle(rawTitle)
            } else {
                graphiteRepository.disambiguateBookTitle(rawTitle)
            }

            val importedBook = Book(
                id = UUID.randomUUID().toString(),
                title = disambiguatedTitle,
                author = "PDF Document",
                progressPercent = 0,
                coverType = BookCoverType.CUSTOM,
                totalChapters = pageCount,
                currentChapter = 1,
                content = parsed.extractedText,
                filePath = targetFile.absolutePath,
                mimeType = resolvedMimeType
            )

            val savedBook = graphiteRepository.addBook(importedBook)

            return ImportResult.SuccessBook(
                book = savedBook,
                pageCount = pageCount,
                message = "Imported PDF \"$disambiguatedTitle\" ($pageCount pages) to Bookshelf"
            )
        } catch (e: Exception) {
            if (targetFile.exists()) targetFile.delete()
            return ImportResult.Error("Error saving PDF document to app storage: ${e.message}")
        }
    }

    private fun resolveMimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "pdf" -> "application/pdf"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "bmp" -> "image/bmp"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "doc" -> "application/msword"
            "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            "ppt" -> "application/vnd.ms-powerpoint"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "xls" -> "application/vnd.ms-excel"
            "txt" -> "text/plain"
            "csv" -> "text/csv"
            "graphite" -> "application/json"
            else -> "application/octet-stream"
        }
    }

    /**
     * Deserializes a genuine Graphite notebook payload, preserving handwriting strokes,
     * paper styles, and metadata.
     */
    private suspend fun tryImportGraphiteNote(
        displayName: String,
        bytes: ByteArray,
        folderId: String = "unfiled",
        duplicatePolicy: DuplicateImportPolicy = DuplicateImportPolicy.AUTO_DISAMBIGUATE
    ): ImportResult? {
        val text = try {
            bytes.toString(Charsets.UTF_8).trim()
        } catch (_: Exception) {
            return null
        }

        if (!text.startsWith("{") || !text.endsWith("}")) {
            return null
        }

        return try {
            val payload = json.decodeFromString<ExportedNotebookPayload>(text)
            val strokes = InkSerialization.deserializeStrokes(payload.strokesJson)

            val paperStyle = PaperStyle.entries.find {
                it.name.equals(payload.paperStyle, ignoreCase = true)
            } ?: PaperStyle.RULED

            val baseTitle = payload.title.ifBlank {
                displayName.removeSuffix(".graphite").removeSuffix(".json")
            }

            val existing = graphiteRepository.notebooks.value.firstOrNull {
                !it.isDeleted && it.title.equals(baseTitle, ignoreCase = true)
            }
            if (existing != null) {
                when (duplicatePolicy) {
                    DuplicateImportPolicy.PROMPT -> {
                        return ImportResult.DuplicateFound(
                            fileName = displayName,
                            existingId = existing.id,
                            existingTitle = existing.title,
                            suggestedCopyTitle = graphiteRepository.disambiguateCopyNoteTitle(baseTitle),
                            destination = ImportDestination.NOTES
                        )
                    }
                    DuplicateImportPolicy.OPEN_EXISTING -> {
                        return ImportResult.SuccessNotebook(notebook = existing, syncedToCloud = false, message = "Opened existing note \"${existing.title}\"")
                    }
                    DuplicateImportPolicy.AUTO_DISAMBIGUATE, DuplicateImportPolicy.SAVE_COPY -> {}
                }
            }

            val resolvedCopyTitle = if (duplicatePolicy == DuplicateImportPolicy.SAVE_COPY) {
                graphiteRepository.disambiguateCopyNoteTitle(baseTitle)
            } else {
                baseTitle
            }

            val targetFolder = if (payload.folderId.isNotBlank() && payload.folderId != "unfiled") {
                payload.folderId
            } else {
                folderId
            }

            val importedNote = NotebookItem(
                id = UUID.randomUUID().toString(),
                title = resolvedCopyTitle,
                folderId = targetFolder,
                paperStyle = paperStyle,
                previewLines = payload.previewLines.ifEmpty { listOf("Imported Note") },
                initialStrokes = strokes,
                pageCount = 1,
                createdAtMillis = System.currentTimeMillis(),
                updatedAtMillis = System.currentTimeMillis()
            )

            val savedNote = graphiteRepository.addImportedNotebook(
                importedNote,
                autoDisambiguate = duplicatePolicy != DuplicateImportPolicy.SAVE_COPY
            )

            // Sync with Supabase if online and authenticated
            var syncedToCloud = false
            if (supabaseAuthManager?.isAuthenticated() == true && supabaseSyncManager != null) {
                val syncResult = supabaseSyncManager.syncNotes()
                syncedToCloud = syncResult.isSuccess
            }

            ImportResult.SuccessNotebook(
                notebook = savedNote,
                syncedToCloud = syncedToCloud
            )
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Checks if byte array starts with "%PDF-" signature (0x25 0x50 0x44 0x46 0x2D).
     */
    private fun isPdfHeader(bytes: ByteArray): Boolean {
        if (bytes.size < 5) return false
        return bytes[0] == 0x25.toByte() && // %
                bytes[1] == 0x50.toByte() && // P
                bytes[2] == 0x44.toByte() && // D
                bytes[3] == 0x46.toByte() && // F
                bytes[4] == 0x2D.toByte()    // -
    }
}
