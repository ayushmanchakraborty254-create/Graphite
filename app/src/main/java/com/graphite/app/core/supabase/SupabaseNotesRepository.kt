package com.graphite.app.core.supabase

import com.graphite.app.core.config.GraphiteConfig
import com.graphite.app.data.model.NotebookItem
import com.graphite.app.feature.workspace.model.PaperStyle
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException

class SupabaseNotesRepository(
    private val authManager: SupabaseAuthManager,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(45, java.util.concurrent.TimeUnit.SECONDS)
        .writeTimeout(45, java.util.concurrent.TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val baseUrl: String = GraphiteConfig.supabaseUrl,
    private val publishableKey: String = GraphiteConfig.supabasePublishableKey
) {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true; encodeDefaults = true }

    /**
     * Validates that the user is authenticated before executing any operations under RLS.
     */
    private fun requireAuthenticatedSession(): SupabaseSession {
        val session = authManager.currentSession
        if (session == null || !authManager.isAuthenticated()) {
            throw SecurityException(
                "Row Level Security Policy Violation: User must be authenticated before accessing notes."
            )
        }
        return session
    }

    /**
     * Validates that the user is authenticated and retrieves a fresh, unexpired session.
     */
    private suspend fun getAuthenticatedSession(): SupabaseSession {
        val freshResult = authManager.getFreshSession()
        val session = freshResult.getOrNull() ?: authManager.currentSession
        if (session == null || !authManager.isAuthenticated()) {
            throw SecurityException(
                "Row Level Security Policy Violation: User must be authenticated before accessing notes."
            )
        }
        return session
    }

    /**
     * Executes an authenticated HTTP request with automatic retries on transient network failures,
     * gateway/cold-start delays (HTTP 502-504), or token expiration (HTTP 401).
     */
    private suspend fun executeWithRetry(
        maxAttempts: Int = 3,
        buildRequest: (token: String) -> Request
    ): okhttp3.Response {
        var currentToken = getAuthenticatedSession().accessToken
        var lastException: IOException? = null

        for (attempt in 1..maxAttempts) {
            try {
                val response = httpClient.newCall(buildRequest(currentToken)).execute()
                if (response.code == 401) {
                    response.close()
                    val refreshResult = authManager.refreshSession(force = true)
                    val refreshedSession = refreshResult.getOrNull()
                    if (refreshedSession != null) {
                        currentToken = refreshedSession.accessToken
                        continue
                    } else {
                        throw IOException("Session expired (HTTP 401) and token refresh failed: ${refreshResult.exceptionOrNull()?.message ?: "Unknown error"}")
                    }
                }

                // If transient server error (502, 503, 504), retry after short backoff
                if (response.code in 502..504 && attempt < maxAttempts) {
                    response.close()
                    kotlinx.coroutines.delay(attempt * 600L)
                    continue
                }

                return response
            } catch (e: IOException) {
                lastException = e
                if (attempt < maxAttempts) {
                    kotlinx.coroutines.delay(attempt * 500L)
                }
            }
        }

        throw lastException ?: IOException("Failed after $maxAttempts attempts")
    }

    private fun escapeTagField(raw: String): String {
        return raw.replace("%", "%25").replace(";", "%3B").replace("]", "%5D")
    }

    private fun unescapeTagField(encoded: String): String {
        return encoded.replace("%5D", "]").replace("%3B", ";").replace("%25", "%")
    }

    fun computeFileSha256(file: File): String? {
        if (!file.exists() || !file.isFile || file.length() <= 0L) return null
        return try {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(8192)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    md.update(buf, 0, read)
                }
            }
            md.digest().joinToString("") { "%02x".format(it) }
        } catch (_: Throwable) {
            "${file.length()}_${file.lastModified()}"
        }
    }

    fun getBookCloudRowId(userId: String, bookId: String): String {
        return java.util.UUID.nameUUIDFromBytes("graphite_book_${userId}_$bookId".toByteArray()).toString()
    }

    fun serializeBookAsNote(
        book: com.graphite.app.data.model.Book,
        userId: String
    ): NotebookItem {
        val encodedMeta = listOf(
            "id=${escapeTagField(book.id)}",
            "title=${escapeTagField(book.title)}",
            "author=${escapeTagField(book.author)}",
            "prog=${book.progressPercent}",
            "totalCh=${book.totalChapters}",
            "curCh=${book.currentChapter}",
            "lastRead=${book.lastReadTimeMillis}",
            "hasRead=${book.hasBeenRead}",
            "bm=${book.isBookmarked}",
            "fav=${book.isFavorite}",
            "cov=${escapeTagField(book.coverType.name)}",
            "mime=${escapeTagField(book.mimeType)}",
            "driveId=${escapeTagField(book.driveFileId ?: "")}",
            "driveFolderId=${escapeTagField(book.driveFolderId ?: "")}",
            "driveFolderName=${escapeTagField(book.driveFolderName ?: "")}",
            "rootDriveFolderId=${escapeTagField(book.rootDriveFolderId ?: "")}",
            "updated=${book.updatedAtMillis}",
            "del=${book.isDeleted}"
        ).joinToString(";")

        return NotebookItem(
            id = getBookCloudRowId(userId, book.id),
            userId = userId,
            title = "__GRAPHITE_BOOK__:${book.title}",
            folderId = "__GRAPHITE_BOOK__",
            paperStyle = PaperStyle.BLANK,
            pageCount = book.totalChapters.coerceAtLeast(1),
            createdAtMillis = book.updatedAtMillis,
            updatedAtMillis = book.updatedAtMillis,
            updatedAtFormatted = "Synced",
            previewLines = listOf("[GRAPHITE_BOOK:$encodedMeta]"),
            filePath = if (book.isDeleted) null else book.filePath,
            mimeType = if (book.isDeleted) null else book.mimeType.ifBlank { "application/pdf" },
            originalFileName = book.filePath?.let { File(it).name } ?: "${book.title}.pdf",
            isDeleted = book.isDeleted
        )
    }

    fun parseBookFromNote(note: NotebookItem): com.graphite.app.data.model.Book? {
        val tagLine = note.previewLines.firstOrNull { it.startsWith("[GRAPHITE_BOOK:") } ?: return null
        val content = tagLine.removePrefix("[GRAPHITE_BOOK:").removeSuffix("]")
        val parts = content.split(';')
        var id = note.id
        var title = note.title.removePrefix("__GRAPHITE_BOOK__:")
        var author = "Unknown Author"
        var prog = 0
        var totalCh = 1
        var curCh = 1
        var lastRead = 0L
        var hasRead = false
        var bm = false
        var fav = false
        var cov = com.graphite.app.data.model.BookCoverType.CUSTOM
        var mime = "application/pdf"
        var driveId: String? = null
        var driveFolderId: String? = null
        var driveFolderName: String? = null
        var rootDriveFolderId: String? = null
        var updated = note.updatedAtMillis
        var del = note.isDeleted

        for (p in parts) {
            when {
                p.startsWith("id=") -> id = unescapeTagField(p.removePrefix("id="))
                p.startsWith("title=") -> title = unescapeTagField(p.removePrefix("title="))
                p.startsWith("author=") -> author = unescapeTagField(p.removePrefix("author="))
                p.startsWith("prog=") -> prog = p.removePrefix("prog=").toIntOrNull() ?: 0
                p.startsWith("totalCh=") -> totalCh = p.removePrefix("totalCh=").toIntOrNull() ?: 1
                p.startsWith("curCh=") -> curCh = p.removePrefix("curCh=").toIntOrNull() ?: 1
                p.startsWith("lastRead=") -> lastRead = p.removePrefix("lastRead=").toLongOrNull() ?: 0L
                p.startsWith("hasRead=") -> hasRead = p.removePrefix("hasRead=").toBoolean()
                p.startsWith("bm=") -> bm = p.removePrefix("bm=").toBoolean()
                p.startsWith("fav=") -> fav = p.removePrefix("fav=").toBoolean()
                p.startsWith("cov=") -> cov = try {
                    com.graphite.app.data.model.BookCoverType.valueOf(unescapeTagField(p.removePrefix("cov=")))
                } catch (_: Exception) { com.graphite.app.data.model.BookCoverType.CUSTOM }
                p.startsWith("mime=") -> mime = unescapeTagField(p.removePrefix("mime="))
                p.startsWith("driveId=") -> driveId = unescapeTagField(p.removePrefix("driveId=")).takeIf { it.isNotBlank() }
                p.startsWith("driveFolderId=") -> driveFolderId = unescapeTagField(p.removePrefix("driveFolderId=")).takeIf { it.isNotBlank() }
                p.startsWith("driveFolderName=") -> driveFolderName = unescapeTagField(p.removePrefix("driveFolderName=")).takeIf { it.isNotBlank() }
                p.startsWith("rootDriveFolderId=") -> rootDriveFolderId = unescapeTagField(p.removePrefix("rootDriveFolderId=")).takeIf { it.isNotBlank() }
                p.startsWith("updated=") -> updated = p.removePrefix("updated=").toLongOrNull() ?: updated
                p.startsWith("del=") -> del = p.removePrefix("del=").toBoolean()
            }
        }

        // Move materialized attachment from imported_notes into books folder if needed
        var resolvedPath = note.filePath
        if (resolvedPath != null && resolvedPath.contains("imported_notes")) {
            try {
                val src = File(resolvedPath)
                if (src.exists()) {
                    val context = try { com.graphite.app.GraphiteApplication.instance } catch (_: Throwable) { null }
                    if (context != null) {
                        val booksDir = File(context.filesDir, "books").apply { mkdirs() }
                        val safeName = "sup_${id}_${src.name.replace("[^a-zA-Z0-9._-]".toRegex(), "_")}"
                        val dest = File(booksDir, safeName)
                        if (!dest.exists() || dest.length() != src.length()) {
                            src.copyTo(dest, overwrite = true)
                        }
                        resolvedPath = dest.absolutePath
                    }
                }
            } catch (_: Throwable) {}
        }

        return com.graphite.app.data.model.Book(
            id = id,
            title = title,
            author = author,
            progressPercent = prog,
            coverType = cov,
            lastReadTimeMillis = lastRead,
            totalChapters = totalCh,
            currentChapter = curCh,
            filePath = if (del) null else resolvedPath,
            mimeType = mime,
            isBookmarked = bm,
            isFavorite = fav,
            driveFileId = driveId,
            userId = note.userId,
            driveFolderId = driveFolderId,
            driveFolderName = driveFolderName,
            rootDriveFolderId = rootDriveFolderId,
            hasBeenRead = hasRead,
            updatedAtMillis = updated,
            isDeleted = del
        )
    }

    suspend fun fetchNotes(sinceUpdatedAtMillis: Long = 0L): Result<List<NotebookItem>> = withContext(ioDispatcher) {
        try {
            val session = getAuthenticatedSession()
            val userId = authManager.currentUserId ?: session.user.id
            if (userId.isBlank()) {
                return@withContext Result.success(emptyList())
            }

            val queryUrl = if (sinceUpdatedAtMillis > 0L) {
                "$baseUrl/rest/v1/notebooks?user_id=eq.$userId&updated_at_millis=gt.$sinceUpdatedAtMillis&order=updated_at_millis.asc&select=*"
            } else {
                "$baseUrl/rest/v1/notebooks?user_id=eq.$userId&select=*"
            }

            executeWithRetry { token ->
                Request.Builder()
                    .url(queryUrl)
                    .header("apikey", publishableKey)
                    .header("Authorization", "Bearer $token")
                    .header("Accept", "application/json")
                    .get()
                    .build()
            }.use { response ->
                val body = response.body?.string() ?: ""
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        IOException("HTTP ${response.code} fetching notes: $body")
                    )
                }

                val dtoList = json.decodeFromString<List<SupabaseNotebookDto>>(body)
                val context = try { com.graphite.app.GraphiteApplication.instance } catch (_: Throwable) { null }

                val notebooks = dtoList.map { dto ->
                    var resolvedMimeType: String? = null
                    var resolvedFileName: String? = null
                    var resolvedPageCount = 1
                    var resolvedFilePath: String? = null
                    var resolvedIsStarred = false
                    var resolvedIsBookmarked = false
                    var resolvedIsLocked = false
                    var resolvedPassword: String? = null
                    var resolvedUpdatedAtMillis: Long? = null
                    var resolvedCreatedAtMillis: Long? = null
                    var resolvedFolderId: String? = null
                    var resolvedCover = com.graphite.app.data.model.NotebookCover()
                    val resolvedVoiceNotes = mutableListOf<com.graphite.app.core.voice.VoiceClip>()
                    val cleanPreviewLines = mutableListOf<String>()

                    for (line in dto.previewLines) {
                        if (line.startsWith("[GRAPHITE_META:")) {
                            val content = line.removePrefix("[GRAPHITE_META:").removeSuffix("]")
                            val parts = content.split(';')
                            var covCat = "PLAIN"
                            var covCol = 0xFF45A5B5
                            var covName = "Teal"
                            var covBand: Long? = null
                            var covPat: String? = null
                            var covImg: String? = null

                            for (p in parts) {
                                if (p.startsWith("starred=")) resolvedIsStarred = p.removePrefix("starred=").toBoolean()
                                if (p.startsWith("bookmark=")) resolvedIsBookmarked = p.removePrefix("bookmark=").toBoolean()
                                if (p.startsWith("locked=")) resolvedIsLocked = p.removePrefix("locked=").toBoolean()
                                if (p.startsWith("pwd=")) resolvedPassword = unescapeTagField(p.removePrefix("pwd="))
                                if (p.startsWith("updated_millis=")) resolvedUpdatedAtMillis = p.removePrefix("updated_millis=").toLongOrNull()
                                if (p.startsWith("created_millis=")) resolvedCreatedAtMillis = p.removePrefix("created_millis=").toLongOrNull()
                                if (p.startsWith("folder_id=")) resolvedFolderId = unescapeTagField(p.removePrefix("folder_id="))
                                if (p.startsWith("cov_cat=")) covCat = unescapeTagField(p.removePrefix("cov_cat="))
                                if (p.startsWith("cov_col=")) covCol = p.removePrefix("cov_col=").toLongOrNull() ?: 0xFF45A5B5
                                if (p.startsWith("cov_name=")) covName = unescapeTagField(p.removePrefix("cov_name="))
                                if (p.startsWith("cov_band=")) covBand = p.removePrefix("cov_band=").toLongOrNull()
                                if (p.startsWith("cov_pat=")) covPat = unescapeTagField(p.removePrefix("cov_pat="))
                                if (p.startsWith("cov_img=")) covImg = unescapeTagField(p.removePrefix("cov_img="))
                            }
                            resolvedCover = com.graphite.app.data.model.NotebookCover(
                                category = covCat,
                                colorHex = covCol,
                                name = covName,
                                bandColorHex = covBand,
                                patternType = covPat,
                                customImageUri = covImg
                            )
                        } else if (line.startsWith("[GRAPHITE_VOICE:")) {
                            val content = line.removePrefix("[GRAPHITE_VOICE:").removeSuffix("]")
                            val parts = content.split(';')
                            var vId = java.util.UUID.randomUUID().toString()
                            var vPage = 0
                            var vTitle = "Voice Note"
                            var vDur = 1
                            var vCreated = ""
                            var vTrans: String? = null
                            var vData = ""
                            for (p in parts) {
                                if (p.startsWith("id=")) vId = unescapeTagField(p.removePrefix("id="))
                                if (p.startsWith("page=")) vPage = p.removePrefix("page=").toIntOrNull() ?: 0
                                if (p.startsWith("title=")) vTitle = unescapeTagField(p.removePrefix("title="))
                                if (p.startsWith("dur=")) vDur = p.removePrefix("dur=").toIntOrNull() ?: 1
                                if (p.startsWith("created=")) vCreated = unescapeTagField(p.removePrefix("created="))
                                if (p.startsWith("trans=")) {
                                    val t = unescapeTagField(p.removePrefix("trans="))
                                    if (t.isNotBlank()) vTrans = t
                                }
                                if (p.startsWith("data=")) vData = p.removePrefix("data=")
                            }
                            var localAudioPath = ""
                            if (context != null) {
                                val voiceDir = File(context.filesDir, "voice_notes").apply { mkdirs() }
                                val targetFile = File(voiceDir, "voice_${dto.id}_$vId.m4a")
                                if (vData.isNotBlank() && (!targetFile.exists() || targetFile.length() == 0L)) {
                                    try {
                                        val bytes = android.util.Base64.decode(vData, android.util.Base64.NO_WRAP)
                                        targetFile.writeBytes(bytes)
                                    } catch (_: Exception) {}
                                }
                                if (targetFile.exists()) {
                                    localAudioPath = targetFile.absolutePath
                                }
                            }
                            resolvedVoiceNotes.add(
                                com.graphite.app.core.voice.VoiceClip(
                                    id = vId,
                                    filePath = localAudioPath,
                                    title = vTitle,
                                    durationSeconds = vDur,
                                    createdAtFormatted = vCreated,
                                    transcription = vTrans,
                                    pageIndex = vPage
                                )
                            )
                        } else if (line.startsWith("[GRAPHITE_DOC:")) {
                            val content = line.removePrefix("[GRAPHITE_DOC:").removeSuffix("]")
                            val parts = content.split(';')
                            for (p in parts) {
                                if (p.startsWith("mime=")) resolvedMimeType = unescapeTagField(p.removePrefix("mime="))
                                if (p.startsWith("name=")) resolvedFileName = unescapeTagField(p.removePrefix("name="))
                                if (p.startsWith("pages=")) resolvedPageCount = p.removePrefix("pages=").toIntOrNull() ?: 1
                            }
                        } else if (line.startsWith("[GRAPHITE_DATA:") && context != null) {
                            val b64 = line.removePrefix("[GRAPHITE_DATA:").removeSuffix("]")
                            try {
                                val bytes = android.util.Base64.decode(b64, android.util.Base64.NO_WRAP)
                                val notesDir = File(context.filesDir, "imported_notes").apply { mkdirs() }
                                val safeName = "${dto.id}_${(resolvedFileName ?: "document.pdf").replace("[^a-zA-Z0-9._-]".toRegex(), "_")}"
                                val targetFile = File(notesDir, safeName)
                                if (!targetFile.exists() || targetFile.length() != bytes.size.toLong()) {
                                    targetFile.writeBytes(bytes)
                                }
                                resolvedFilePath = targetFile.absolutePath
                            } catch (_: Exception) {}
                        } else {
                            cleanPreviewLines.add(line)
                        }
                    }

                    // Check if matching local file already exists in imported_notes
                    if (resolvedFilePath == null && context != null) {
                        try {
                            val notesDir = File(context.filesDir, "imported_notes")
                            if (notesDir.exists()) {
                                val allFiles = notesDir.listFiles() ?: emptyArray()
                                val origClean = resolvedFileName?.replace("[^a-zA-Z0-9._-]".toRegex(), "_")
                                val titleClean = dto.title.replace("[^a-zA-Z0-9._-]".toRegex(), "_")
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
                        } catch (_: Exception) {}
                    }

                    val finalUpdatedAtMillis = if (dto.updatedAtMillis > 0) {
                        dto.updatedAtMillis
                    } else if (resolvedUpdatedAtMillis != null && resolvedUpdatedAtMillis > 0) {
                        resolvedUpdatedAtMillis
                    } else {
                        try {
                            val sdf = java.text.SimpleDateFormat("dd/MM/yy hh:mm a", java.util.Locale.US)
                            sdf.parse(dto.updatedAt ?: "")?.time ?: 0L
                        } catch (_: Exception) {
                            0L
                        }
                    }
                    val finalCreatedAtMillis = resolvedCreatedAtMillis ?: finalUpdatedAtMillis.takeIf { it > 0 } ?: System.currentTimeMillis()

                    NotebookItem(
                        id = dto.id,
                        userId = dto.userId,
                        title = dto.title,
                        folderId = (resolvedFolderId ?: dto.folderId).let { if (it.isBlank() || it.equals("my_notes", ignoreCase = true)) "unfiled" else it },
                        updatedAtFormatted = dto.updatedAt ?: "Synced",
                        updatedAtMillis = finalUpdatedAtMillis,
                        createdAtMillis = finalCreatedAtMillis,
                        paperStyle = try {
                            PaperStyle.valueOf(dto.paperStyle)
                        } catch (_: Exception) {
                            PaperStyle.RULED
                        },
                        previewLines = cleanPreviewLines,
                        initialStrokes = InkSerialization.deserializeStrokes(dto.strokesJson),
                        isDeleted = dto.isDeleted,
                        isStarred = resolvedIsStarred,
                        isBookmarked = resolvedIsBookmarked,
                        isLocked = resolvedIsLocked,
                        password = resolvedPassword,
                        cover = resolvedCover,
                        voiceNotes = resolvedVoiceNotes,
                        hasRecordings = resolvedVoiceNotes.isNotEmpty(),
                        version = dto.version,
                        filePath = resolvedFilePath,
                        mimeType = resolvedMimeType,
                        originalFileName = resolvedFileName,
                        pageCount = resolvedPageCount
                    )
                }
                Result.success(notebooks)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun upsertNote(notebook: NotebookItem): Result<NotebookItem> = withContext(ioDispatcher) {
        val result = upsertNotes(listOf(notebook))
        if (result.isSuccess) {
            Result.success(notebook)
        } else {
            Result.failure(result.exceptionOrNull() ?: IOException("Failed to upsert note"))
        }
    }

    suspend fun upsertNotes(
        notebooks: List<NotebookItem>,
        skipAttachmentIds: Set<String> = emptySet()
    ): Result<List<NotebookItem>> = withContext(ioDispatcher) {
        if (notebooks.isEmpty()) return@withContext Result.success(emptyList())

        try {
            val session = getAuthenticatedSession()
            val userId = authManager.currentUserId ?: session.user.id

            val dtoList = notebooks.map { notebook ->
                val metaParts = mutableListOf<String>()
                metaParts.add("starred=${notebook.isStarred}")
                metaParts.add("bookmark=${notebook.isBookmarked}")
                metaParts.add("locked=${notebook.isLocked}")
                metaParts.add("updated_millis=${notebook.updatedAtMillis}")
                metaParts.add("created_millis=${notebook.createdAtMillis}")
                metaParts.add("folder_id=${escapeTagField(notebook.folderId)}")
                if (!notebook.password.isNullOrBlank()) metaParts.add("pwd=${escapeTagField(notebook.password)}")
                metaParts.add("cov_cat=${escapeTagField(notebook.cover.category)}")
                metaParts.add("cov_col=${notebook.cover.colorHex}")
                metaParts.add("cov_name=${escapeTagField(notebook.cover.name)}")
                notebook.cover.bandColorHex?.let { metaParts.add("cov_band=$it") }
                notebook.cover.patternType?.let { metaParts.add("cov_pat=${escapeTagField(it)}") }
                notebook.cover.customImageUri?.let { metaParts.add("cov_img=${escapeTagField(it)}") }
                val metaHeader = "[GRAPHITE_META:${metaParts.joinToString(";")}]"

                val existingCleanPreview = notebook.previewLines.filter {
                    !it.startsWith("[GRAPHITE_META:") && !it.startsWith("[GRAPHITE_VOICE:") && !it.startsWith("[GRAPHITE_DOC:") && !it.startsWith("[GRAPHITE_DATA:")
                }

                val effectivePreviewLines = mutableListOf(metaHeader)
                val skipBinary = notebook.id in skipAttachmentIds

                // Embed voice notes & attachments (skip heavy binaries for deleted tombstones or unchanged file hashes)
                if (!notebook.isDeleted) {
                    notebook.voiceNotes.forEach { clip ->
                        val f = File(clip.filePath)
                        val base64 = if (!skipBinary && f.exists() && f.length() in 1..(6 * 1024 * 1024)) {
                            try {
                                android.util.Base64.encodeToString(f.readBytes(), android.util.Base64.NO_WRAP)
                            } catch (_: Exception) { "" }
                        } else ""
                        val vLine = "[GRAPHITE_VOICE:id=${escapeTagField(clip.id)};page=${clip.pageIndex};title=${escapeTagField(clip.title)};dur=${clip.durationSeconds};created=${escapeTagField(clip.createdAtFormatted)};trans=${escapeTagField(clip.transcription ?: "")};data=$base64]"
                        effectivePreviewLines.add(vLine)
                    }

                    if (notebook.mimeType != null) {
                        val f = notebook.filePath?.let { File(it) }
                        val namePart = if (f != null) ";name=${escapeTagField(notebook.originalFileName ?: f.name)}" else ""
                        val fileHashPart = f?.let { computeFileSha256(it) }?.let { ";hash=${escapeTagField(it)}" } ?: ""
                        val fileMetaHeader = "[GRAPHITE_DOC:mime=${escapeTagField(notebook.mimeType)}$namePart;pages=${notebook.pageCount}$fileHashPart]"
                        effectivePreviewLines.add(fileMetaHeader)
                        // Upload Base64 file bytes ONLY when the binary changed or hasn't been uploaded yet
                        if (!skipBinary && f != null && f.exists() && f.length() in 1..(8 * 1024 * 1024)) {
                            try {
                                val b64 = android.util.Base64.encodeToString(f.readBytes(), android.util.Base64.NO_WRAP)
                                effectivePreviewLines.add("[GRAPHITE_DATA:$b64]")
                            } catch (_: Exception) {}
                        }
                    }
                }

                effectivePreviewLines.addAll(existingCleanPreview)

                SupabaseNotebookDto(
                    id = notebook.id,
                    userId = userId,
                    title = notebook.title,
                    folderId = notebook.folderId,
                    paperStyle = notebook.paperStyle.name,
                    previewLines = effectivePreviewLines,
                    strokesJson = if (notebook.isDeleted) "[]" else InkSerialization.serializeStrokes(notebook.initialStrokes),
                    updatedAt = notebook.updatedAtFormatted,
                    updatedAtMillis = notebook.updatedAtMillis,
                    isDeleted = notebook.isDeleted,
                    version = notebook.version
                )
            }

            // Use small chunks (5 notes) to avoid HTTP 413 / OOM when embedding Base64 PDFs or voice notes
            val chunks = dtoList.chunked(5)
            for (chunk in chunks) {
                val payload = json.encodeToString(chunk)
                executeWithRetry { token ->
                    Request.Builder()
                        .url("$baseUrl/rest/v1/notebooks?on_conflict=id")
                        .header("apikey", publishableKey)
                        .header("Authorization", "Bearer $token")
                        .header("Content-Type", "application/json")
                        .header("Prefer", "resolution=merge-duplicates,return=representation")
                        .post(payload.toRequestBody("application/json".toMediaType()))
                        .build()
                }.use { response ->
                    val body = response.body?.string() ?: ""
                    if (!response.isSuccessful) {
                        return@withContext Result.failure(
                            IOException("HTTP ${response.code} upserting notes: $body")
                        )
                    }
                }
            }
            Result.success(notebooks)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun deleteNote(notebookId: String): Result<Unit> = withContext(ioDispatcher) {
        try {
            val session = getAuthenticatedSession()
            val userId = authManager.currentUserId ?: session.user.id
            val now = System.currentTimeMillis()
            val patchBody = buildJsonObject {
                put("is_deleted", true)
                put("updated_at_millis", now)
                put("updated_at", "Deleted")
            }.toString()

            // Strict cross-device sync requirement: Always store tombstone (is_deleted = true) in Supabase.
            // Never execute a raw HTTP DELETE that purges the row, because other offline/paired devices
            // would see a missing remote row and mistakenly re-upload their local copy back to the cloud.
            var patched = false
            executeWithRetry { token ->
                Request.Builder()
                    .url("$baseUrl/rest/v1/notebooks?id=eq.$notebookId")
                    .header("apikey", publishableKey)
                    .header("Authorization", "Bearer $token")
                    .header("Content-Type", "application/json")
                    .header("Prefer", "return=representation")
                    .patch(patchBody.toRequestBody("application/json".toMediaType()))
                    .build()
            }.use { response ->
                val body = response.body?.string()?.trim() ?: ""
                if (response.isSuccessful && body.isNotBlank() && body != "[]") {
                    patched = true
                }
            }

            if (!patched) {
                // If row did not exist on Supabase yet, upsert a tombstone record so other devices observe deletion
                val tombstoneDto = SupabaseNotebookDto(
                    id = notebookId,
                    userId = userId,
                    title = "Deleted",
                    isDeleted = true,
                    updatedAtMillis = now,
                    updatedAt = "Deleted"
                )
                val payload = json.encodeToString(listOf(tombstoneDto))
                executeWithRetry { token ->
                    Request.Builder()
                        .url("$baseUrl/rest/v1/notebooks?on_conflict=id")
                        .header("apikey", publishableKey)
                        .header("Authorization", "Bearer $token")
                        .header("Content-Type", "application/json")
                        .header("Prefer", "resolution=merge-duplicates,return=minimal")
                        .post(payload.toRequestBody("application/json".toMediaType()))
                        .build()
                }.use { response ->
                    if (!response.isSuccessful && response.code != 404) {
                        val body = response.body?.string() ?: ""
                        android.util.Log.e("SupabaseNotesRepository", "HTTP ${response.code} upserting delete tombstone: $body")
                        return@withContext Result.failure(IOException("HTTP ${response.code} upserting delete tombstone: $body"))
                    }
                }
            }

            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun deleteNotes(notebookIds: List<String>): Result<Unit> = withContext(ioDispatcher) {
        if (notebookIds.isEmpty()) return@withContext Result.success(Unit)
        try {
            val session = getAuthenticatedSession()
            val userId = authManager.currentUserId ?: session.user.id
            val now = System.currentTimeMillis()
            val tombstones = notebookIds.map { id ->
                SupabaseNotebookDto(
                    id = id,
                    userId = userId,
                    title = "Deleted",
                    isDeleted = true,
                    updatedAtMillis = now,
                    updatedAt = "Deleted"
                )
            }
            val payload = json.encodeToString(tombstones)
            executeWithRetry { token ->
                Request.Builder()
                    .url("$baseUrl/rest/v1/notebooks?on_conflict=id")
                    .header("apikey", publishableKey)
                    .header("Authorization", "Bearer $token")
                    .header("Content-Type", "application/json")
                    .header("Prefer", "resolution=merge-duplicates,return=minimal")
                    .post(payload.toRequestBody("application/json".toMediaType()))
                    .build()
            }.use { response ->
                if (!response.isSuccessful && response.code != 404) {
                    val body = response.body?.string() ?: ""
                    android.util.Log.e("SupabaseNotesRepository", "HTTP ${response.code} upserting delete tombstones: $body")
                    return@withContext Result.failure(IOException("HTTP ${response.code} upserting delete tombstones: $body"))
                }
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
