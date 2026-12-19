package com.graphite.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import com.graphite.app.core.navigation.GraphiteFloatingNavDropdown
import com.graphite.app.core.navigation.NavigationTab
import com.graphite.app.core.theme.GraphiteBlack
import com.graphite.app.core.theme.GraphiteTheme
import com.graphite.app.feature.diagnostic.StylusDiagnosticScreen
import com.graphite.app.feature.noteshelf.NoteshelfScreen
import com.graphite.app.feature.reader.screens.BookshelfScreen
import com.graphite.app.feature.reader.screens.MeScreen
import com.graphite.app.feature.reader.screens.ReaderViewScreen
import com.graphite.app.feature.reader.screens.ReadingScreen
import com.graphite.app.feature.workspace.CanvasEditorScreen

import android.content.Intent
import com.graphite.app.core.drive.GoogleDriveUploadWorkflow
import com.graphite.app.data.repository.GraphiteRepository
import android.net.Uri
import android.widget.Toast
import kotlinx.coroutines.launch
import com.graphite.app.core.importer.ImportDestination
import com.graphite.app.core.importer.ImportDestinationDialog
import com.graphite.app.core.importer.ImportResult
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.CompareArrows
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.graphite.app.feature.workspace.QuickDocumentSwitcherDialog
import com.graphite.app.feature.workspace.VoiceNotebookScreen
import com.graphite.app.feature.workspace.model.SplitLayoutOrientation

sealed interface ActiveDestination {
    data class MainTab(val tab: NavigationTab) : ActiveDestination
    data class ReaderView(val bookId: String) : ActiveDestination
    data class CanvasEditor(val notebookId: String) : ActiveDestination
    data class SplitScreen(
        val docAId: String,
        val docBId: String,
        val orientation: SplitLayoutOrientation = SplitLayoutOrientation.VERTICAL_DIVIDER
    ) : ActiveDestination
    data object Diagnostics : ActiveDestination
}

class MainActivity : ComponentActivity() {

    private val sharedUriToOpen = mutableStateOf<Uri?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        GraphiteApplication.instance.recordBreadcrumb("activity_onCreate")
        try {
            enableEdgeToEdge()
        } catch (_: Throwable) {}
        try {
            if (GraphiteApplication.instance.isGoogleAccountManagerInitialized) {
                GraphiteApplication.instance.googleAccountManager.restoreSession(this)
            }
        } catch (e: Throwable) {
            android.util.Log.e("MainActivity", "Failed to restore session on create: ${e.message}", e)
        }
        try {
            handleDeepLinkIntent(intent)
        } catch (e: Throwable) {
            android.util.Log.e("MainActivity", "Failed to handle deep link on create: ${e.message}", e)
        }
        try {
            handleShareIntent(intent)
        } catch (e: Throwable) {
            android.util.Log.e("MainActivity", "Failed to handle share intent on create: ${e.message}", e)
        }
        GraphiteApplication.instance.recordBreadcrumb("activity_setContent")
        setContent {

            GraphiteTheme {
                var isSafeModeActive by remember {
                    mutableStateOf(
                        GraphiteApplication.instance.shouldStartInSafeMode ||
                            GraphiteApplication.instance.consecutiveCrashCount >= 1
                    )
                }
                var pendingCrashReport by remember {
                    mutableStateOf(GraphiteApplication.instance.lastCrashReport)
                }
                var initialSafeTab by remember {
                    mutableStateOf(NavigationTab.RECENT)
                }
                var isSafeWorkspaceSession by remember {
                    mutableStateOf(GraphiteApplication.instance.safeWorkspaceMode)
                }

                if (isSafeModeActive) {
                    SafeModeRecoveryScreen(
                        crashReport = pendingCrashReport ?: "No stack trace captured.",
                        onOpenSafeNotes = {
                            GraphiteApplication.instance.safeWorkspaceMode = true
                            isSafeWorkspaceSession = true
                            initialSafeTab = NavigationTab.NOTESHELF
                            pendingCrashReport = null
                            isSafeModeActive = false
                        },
                        onContinueNormally = {
                            GraphiteApplication.instance.safeWorkspaceMode = false
                            isSafeWorkspaceSession = false
                            pendingCrashReport = null
                            isSafeModeActive = false
                        },
                        onClearCacheAndContinue = {
                            GraphiteApplication.instance.safeWorkspaceMode = false
                            isSafeWorkspaceSession = false
                            GraphiteApplication.instance.clearTemporaryCachesSafely()
                            GraphiteApplication.instance.clearLastCrashReport()
                            pendingCrashReport = null
                            isSafeModeActive = false
                        }
                    )
                    return@GraphiteTheme
                }

                LaunchedEffect(Unit) {
                    kotlinx.coroutines.delay(12_000L)
                    GraphiteApplication.instance.markLaunchHealthy()
                }

                val capturedReport = pendingCrashReport
                if (!capturedReport.isNullOrBlank()) {
                    val clipboardManager = androidx.compose.ui.platform.LocalClipboardManager.current
                    val ctx = androidx.compose.ui.platform.LocalContext.current
                    androidx.compose.material3.AlertDialog(
                        onDismissRequest = {
                            GraphiteApplication.instance.clearLastCrashReport()
                            pendingCrashReport = null
                        },
                        containerColor = Color(0xFF1A1A20),
                        titleContentColor = Color.White,
                        textContentColor = Color(0xFFDDDDDD),
                        title = { androidx.compose.material3.Text("Previous Crash Log Saved") },
                        text = {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(200.dp)
                                    .verticalScroll(androidx.compose.foundation.rememberScrollState())
                            ) {
                                androidx.compose.material3.Text(
                                    text = capturedReport,
                                    fontSize = 11.sp,
                                    color = Color(0xFFFFB4AB)
                                )
                            }
                        },
                        confirmButton = {
                            androidx.compose.material3.TextButton(
                                onClick = {
                                    clipboardManager.setText(androidx.compose.ui.text.AnnotatedString(capturedReport))
                                    Toast.makeText(ctx, "Crash log copied", Toast.LENGTH_SHORT).show()
                                    GraphiteApplication.instance.clearLastCrashReport()
                                    pendingCrashReport = null
                                }
                            ) {
                                androidx.compose.material3.Text("Copy & Dismiss", color = Color(0xFFFF7A30))
                            }
                        },
                        dismissButton = {
                            androidx.compose.material3.TextButton(
                                onClick = {
                                    GraphiteApplication.instance.clearLastCrashReport()
                                    pendingCrashReport = null
                                }
                            ) {
                                androidx.compose.material3.Text("Dismiss", color = Color.LightGray)
                            }
                        }
                    )
                }

                var currentDestination by remember {
                    mutableStateOf<ActiveDestination>(ActiveDestination.MainTab(initialSafeTab))
                }
                var selectedTab by rememberSaveable { mutableStateOf(initialSafeTab) }

                LaunchedEffect(currentDestination) {
                    val step = when (val d = currentDestination) {
                        is ActiveDestination.MainTab -> "ui_tab_${d.tab.name.lowercase()}"
                        is ActiveDestination.ReaderView -> "ui_reader_${d.bookId}"
                        is ActiveDestination.CanvasEditor -> "ui_canvas_${d.notebookId}"
                        is ActiveDestination.SplitScreen -> "ui_split_${d.docAId}"
                        is ActiveDestination.Diagnostics -> "ui_diagnostics"
                    }
                    GraphiteApplication.instance.recordBreadcrumb(step)
                }

                val isRootTab = currentDestination is ActiveDestination.MainTab
                val context = androidx.compose.ui.platform.LocalContext.current
                val sharedUri by sharedUriToOpen
                val coroutineScope = rememberCoroutineScope()
                var isImportingFile by remember { mutableStateOf(false) }
                var pendingDuplicatePrompt by remember { mutableStateOf<Triple<Uri, ImportDestination, ImportResult.DuplicateFound>?>(null) }

                val activeSharedUri = sharedUri
                if (activeSharedUri != null && pendingDuplicatePrompt == null) {
                    ImportDestinationDialog(
                        uri = activeSharedUri,
                        isImporting = isImportingFile,
                        onSelectDestination = { dest ->
                            coroutineScope.launch {
                                isImportingFile = true
                                var keepUriForPrompt = false
                                try {
                                    val result = when (dest) {
                                        ImportDestination.BOOKSHELF -> {
                                            GraphiteApplication.instance.fileImportManager.importToBookshelf(
                                                context = context,
                                                uri = activeSharedUri,
                                                duplicatePolicy = com.graphite.app.core.importer.DuplicateImportPolicy.PROMPT
                                            )
                                        }
                                        else -> {
                                            GraphiteApplication.instance.fileImportManager.importToNotes(
                                                context = context,
                                                uri = activeSharedUri,
                                                duplicatePolicy = com.graphite.app.core.importer.DuplicateImportPolicy.PROMPT
                                            )
                                        }
                                    }
                                    when (result) {
                                        is ImportResult.SuccessNotebook -> {
                                            selectedTab = NavigationTab.NOTESHELF
                                            currentDestination = ActiveDestination.CanvasEditor(result.notebook.id)
                                            Toast.makeText(context, result.message, Toast.LENGTH_SHORT).show()
                                        }
                                        is ImportResult.SuccessBook -> {
                                            selectedTab = NavigationTab.BOOKSHELF
                                            currentDestination = ActiveDestination.ReaderView(result.book.id)
                                            Toast.makeText(context, result.message, Toast.LENGTH_SHORT).show()
                                        }
                                        is ImportResult.DuplicateFound -> {
                                            keepUriForPrompt = true
                                            pendingDuplicatePrompt = Triple(activeSharedUri, dest, result)
                                        }
                                        is ImportResult.Error -> {
                                            Toast.makeText(context, result.message, Toast.LENGTH_LONG).show()
                                        }
                                    }
                                } catch (e: Exception) {
                                    Toast.makeText(context, "Failed to open file: ${e.message}", Toast.LENGTH_LONG).show()
                                } finally {
                                    isImportingFile = false
                                    if (!keepUriForPrompt && sharedUriToOpen.value == activeSharedUri) {
                                        sharedUriToOpen.value = null
                                    }
                                }
                            }
                        },
                        onDismiss = {
                            sharedUriToOpen.value = null
                        }
                    )
                }

                val dupState = pendingDuplicatePrompt
                if (dupState != null) {
                    val (dupUri, dupDest, dupInfo) = dupState
                    com.graphite.app.core.importer.DuplicateFileWarningDialog(
                        duplicate = dupInfo,
                        isProcessing = isImportingFile,
                        onSaveAgain = {
                            coroutineScope.launch {
                                isImportingFile = true
                                try {
                                    val result = when (dupDest) {
                                        ImportDestination.BOOKSHELF -> {
                                            GraphiteApplication.instance.fileImportManager.importToBookshelf(
                                                context = context,
                                                uri = dupUri,
                                                duplicatePolicy = com.graphite.app.core.importer.DuplicateImportPolicy.SAVE_COPY
                                            )
                                        }
                                        else -> {
                                            GraphiteApplication.instance.fileImportManager.importToNotes(
                                                context = context,
                                                uri = dupUri,
                                                duplicatePolicy = com.graphite.app.core.importer.DuplicateImportPolicy.SAVE_COPY
                                            )
                                        }
                                    }
                                    when (result) {
                                        is ImportResult.SuccessNotebook -> {
                                            selectedTab = NavigationTab.NOTESHELF
                                            currentDestination = ActiveDestination.CanvasEditor(result.notebook.id)
                                            Toast.makeText(context, result.message, Toast.LENGTH_SHORT).show()
                                        }
                                        is ImportResult.SuccessBook -> {
                                            selectedTab = NavigationTab.BOOKSHELF
                                            currentDestination = ActiveDestination.ReaderView(result.book.id)
                                            Toast.makeText(context, result.message, Toast.LENGTH_SHORT).show()
                                        }
                                        is ImportResult.Error -> {
                                            Toast.makeText(context, result.message, Toast.LENGTH_LONG).show()
                                        }
                                        else -> {}
                                    }
                                } finally {
                                    isImportingFile = false
                                    pendingDuplicatePrompt = null
                                    sharedUriToOpen.value = null
                                }
                            }
                        },
                        onOpenExisting = {
                            if (dupDest == ImportDestination.BOOKSHELF) {
                                selectedTab = NavigationTab.BOOKSHELF
                                currentDestination = ActiveDestination.ReaderView(dupInfo.existingId)
                            } else {
                                selectedTab = NavigationTab.NOTESHELF
                                currentDestination = ActiveDestination.CanvasEditor(dupInfo.existingId)
                            }
                            pendingDuplicatePrompt = null
                            sharedUriToOpen.value = null
                        },
                        onCancel = {
                            pendingDuplicatePrompt = null
                            sharedUriToOpen.value = null
                        }
                    )
                }

                val appUpdateManager = remember { GraphiteApplication.instance.appUpdateManager }
                val notificationPermissionLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
                    contract = androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
                ) { /* Notification permission result handled */ }

                LaunchedEffect(Unit) {
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                        if (androidx.core.content.ContextCompat.checkSelfPermission(
                                context,
                                android.Manifest.permission.POST_NOTIFICATIONS
                            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
                        ) {
                            notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }
                }

                if (!isSafeWorkspaceSession) {
                    DisposableEffect(Unit) {
                        if (intent?.action == com.graphite.app.core.updater.AppUpdateManager.ACTION_SHOW_UPDATE) {
                            try {
                                appUpdateManager.checkForUpdates(context, isManualCheck = true)
                            } catch (_: Throwable) {}
                        }
                        onDispose {}
                    }

                    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
                    DisposableEffect(lifecycleOwner) {
                        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                                try {
                                    appUpdateManager.checkForUpdates(context)
                                } catch (_: Throwable) {}
                            }
                        }
                        lifecycleOwner.lifecycle.addObserver(observer)
                        onDispose {
                            lifecycleOwner.lifecycle.removeObserver(observer)
                        }
                    }
                    LaunchedEffect(Unit) {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            try {
                                val app = GraphiteApplication.instance
                                if (app.isGoogleAccountManagerInitialized) {
                                    app.googleAccountManager.ensureAuthenticatedWithSupabase(context)
                                }
                                com.graphite.app.core.sync.GraphiteSyncScheduler.scheduleStartupSync(context)
                            } catch (_: Throwable) {}
                        }
                        while (true) {
                            try {
                                appUpdateManager.checkForUpdates(context)
                            } catch (_: Throwable) {}
                            kotlinx.coroutines.delay(180_000L) // Auto re-check every 3 minutes while active
                        }
                    }
                    com.graphite.app.core.updater.AppUpdateModalDialog(updateManager = appUpdateManager, context = context)

                    GoogleDriveUploadWorkflow(GraphiteApplication.instance.googleDriveManager)
                }

                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    containerColor = GraphiteBlack,
                    contentWindowInsets = WindowInsets(0, 0, 0, 0)
                ) { innerPadding ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                    ) {
                        Crossfade(
                            targetState = currentDestination,
                            label = "destination_transition"
                        ) { destination ->
                            when (destination) {
                                is ActiveDestination.MainTab -> {
                                    if (destination.tab != NavigationTab.NOTESHELF) {
                                        BackHandler {
                                            selectedTab = NavigationTab.NOTESHELF
                                            currentDestination = ActiveDestination.MainTab(NavigationTab.NOTESHELF)
                                        }
                                    }
                                    when (destination.tab) {
                                        NavigationTab.RECENT -> {
                                            ReadingScreen(
                                                onOpenBook = { bookId ->
                                                    currentDestination = ActiveDestination.ReaderView(bookId)
                                                }
                                            )
                                        }
                                        NavigationTab.BOOKSHELF -> {
                                            BookshelfScreen(
                                                onOpenBook = { bookId ->
                                                    currentDestination = ActiveDestination.ReaderView(bookId)
                                                }
                                            )
                                        }
                                        NavigationTab.NOTESHELF -> {
                                            NoteshelfScreen(
                                                onOpenNotebook = { notebookId ->
                                                    currentDestination = ActiveDestination.CanvasEditor(notebookId)
                                                },
                                                onOpenSplitScreen = { docA, docB, orient ->
                                                    currentDestination = ActiveDestination.SplitScreen(docA, docB, orient)
                                                }
                                            )
                                        }
                                        NavigationTab.ME -> {
                                            MeScreen(
                                                onNavigateToNoteshelf = {
                                                    selectedTab = NavigationTab.NOTESHELF
                                                    currentDestination = ActiveDestination.MainTab(NavigationTab.NOTESHELF)
                                                }
                                            )
                                        }
                                    }
                                }
                                is ActiveDestination.ReaderView -> {
                                    BackHandler {
                                        currentDestination = ActiveDestination.MainTab(selectedTab)
                                    }
                                    ReaderViewScreen(
                                        bookId = destination.bookId,
                                        onNavigateBack = {
                                            currentDestination = ActiveDestination.MainTab(selectedTab)
                                        }
                                    )
                                }
                                is ActiveDestination.CanvasEditor -> {
                                    BackHandler {
                                        currentDestination = ActiveDestination.MainTab(selectedTab)
                                    }
                                    val openedNote = remember(destination.notebookId) {
                                        GraphiteRepository.getNotebook(destination.notebookId)
                                    }
                                    when (openedNote?.mimeType) {
                                        "text/keep" -> {
                                            com.graphite.app.feature.workspace.KeepTextEditorScreen(
                                                notebookId = destination.notebookId,
                                                onNavigateBack = {
                                                    currentDestination = ActiveDestination.MainTab(selectedTab)
                                                }
                                            )
                                        }
                                        "application/x-graphite-voice" -> {
                                            VoiceNotebookScreen(
                                                notebookId = destination.notebookId,
                                                onNavigateBack = {
                                                    currentDestination = ActiveDestination.MainTab(selectedTab)
                                                }
                                            )
                                        }
                                        else -> {
                                            CanvasEditorScreen(
                                                notebookId = destination.notebookId,
                                                onNavigateBack = {
                                                    currentDestination = ActiveDestination.MainTab(selectedTab)
                                                },
                                                onSplitScreen = { docA, docB, orient ->
                                                    currentDestination = ActiveDestination.SplitScreen(docA, docB, orient)
                                                },
                                                onSwitchDocument = { newDocId ->
                                                    currentDestination = ActiveDestination.CanvasEditor(newDocId)
                                                }
                                            )
                                        }
                                    }
                                }
                                is ActiveDestination.SplitScreen -> {
                                    var docAId by remember(destination) { mutableStateOf(destination.docAId) }
                                    var docBId by remember(destination) { mutableStateOf(destination.docBId) }

                                    BackHandler {
                                        // Pressing system back closes secondary document and restores doc A in normal single view
                                        currentDestination = ActiveDestination.CanvasEditor(docAId)
                                    }

                                    var currentOrientation by remember(destination) { mutableStateOf(destination.orientation) }
                                    var splitRatio by remember(destination) { mutableFloatStateOf(0.5f) }
                                    var isDraggingDivider by remember { mutableStateOf(false) }

                                    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                                        val totalWidth = constraints.maxWidth.toFloat().coerceAtLeast(1f)
                                        val totalHeight = constraints.maxHeight.toFloat().coerceAtLeast(1f)

                                        if (currentOrientation == SplitLayoutOrientation.VERTICAL_DIVIDER) {
                                            // Side-by-Side (Left & Right panes with draggable vertical divider)
                                            Row(modifier = Modifier.fillMaxSize()) {
                                                Box(
                                                    modifier = Modifier
                                                        .weight(splitRatio.coerceIn(0.15f, 0.85f))
                                                        .fillMaxHeight()
                                                ) {
                                                    SplitPaneDocScreen(
                                                        notebookId = docAId,
                                                        isInSplitScreen = true,
                                                        onNavigateBack = {
                                                            // Closing doc A opens doc B normally in single view!
                                                            currentDestination = ActiveDestination.CanvasEditor(docBId)
                                                        },
                                                        onSwitchDocument = { newId ->
                                                            docAId = newId
                                                        }
                                                    )
                                                }

                                                // Resizable Vertical Divider
                                                Box(
                                                    modifier = Modifier
                                                        .width(28.dp)
                                                        .fillMaxHeight()
                                                        .background(androidx.compose.ui.graphics.Color(0xFF141416))
                                                        .pointerInput(totalWidth) {
                                                            detectDragGestures(
                                                                onDragStart = { isDraggingDivider = true },
                                                                onDragEnd = { isDraggingDivider = false },
                                                                onDragCancel = { isDraggingDivider = false }
                                                            ) { change, dragAmount ->
                                                                change.consume()
                                                                val delta = dragAmount.x / totalWidth
                                                                splitRatio = (splitRatio + delta).coerceIn(0.15f, 0.85f)
                                                            }
                                                        },
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    Box(
                                                        modifier = Modifier
                                                            .width(2.dp)
                                                            .fillMaxHeight()
                                                            .background(if (isDraggingDivider) androidx.compose.ui.graphics.Color(0xFFFF7A30) else androidx.compose.ui.graphics.Color(0xFF44444C))
                                                    )
                                                    Column(
                                                        modifier = Modifier
                                                            .clip(RoundedCornerShape(10.dp))
                                                            .background(if (isDraggingDivider) androidx.compose.ui.graphics.Color(0xFF332218) else androidx.compose.ui.graphics.Color(0xFF222226))
                                                            .border(1.dp, if (isDraggingDivider) androidx.compose.ui.graphics.Color(0xFFFF7A30) else androidx.compose.ui.graphics.Color(0xFF44444C), RoundedCornerShape(10.dp))
                                                            .padding(horizontal = 2.dp, vertical = 6.dp),
                                                        horizontalAlignment = Alignment.CenterHorizontally,
                                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                                    ) {
                                                        Box(
                                                            modifier = Modifier
                                                                .width(4.dp)
                                                                .height(26.dp)
                                                                .clip(RoundedCornerShape(2.dp))
                                                                .background(if (isDraggingDivider) androidx.compose.ui.graphics.Color(0xFFFF7A30) else androidx.compose.ui.graphics.Color(0xFF888890))
                                                        )
                                                        IconButton(
                                                            onClick = {
                                                                val temp = docAId
                                                                docAId = docBId
                                                                docBId = temp
                                                            },
                                                            modifier = Modifier.size(22.dp)
                                                        ) {
                                                            Icon(
                                                                imageVector = Icons.AutoMirrored.Filled.CompareArrows,
                                                                contentDescription = "Swap Left and Right Panes",
                                                                tint = androidx.compose.ui.graphics.Color.LightGray,
                                                                modifier = Modifier.size(15.dp)
                                                            )
                                                        }
                                                        IconButton(
                                                            onClick = {
                                                                currentOrientation = SplitLayoutOrientation.HORIZONTAL_DIVIDER
                                                            },
                                                            modifier = Modifier.size(22.dp)
                                                        ) {
                                                            Icon(
                                                                imageVector = Icons.Default.SwapVert,
                                                                contentDescription = "Switch to Top-Bottom Split",
                                                                tint = androidx.compose.ui.graphics.Color.LightGray,
                                                                modifier = Modifier.size(14.dp)
                                                            )
                                                        }
                                                    }
                                                }

                                                Box(
                                                    modifier = Modifier
                                                        .weight((1f - splitRatio).coerceIn(0.15f, 0.85f))
                                                        .fillMaxHeight()
                                                ) {
                                                    SplitPaneDocScreen(
                                                        notebookId = docBId,
                                                        isInSplitScreen = true,
                                                        onNavigateBack = {
                                                            // Closing doc B opens doc A normally in single view!
                                                            currentDestination = ActiveDestination.CanvasEditor(docAId)
                                                        },
                                                        onSwitchDocument = { newId ->
                                                            docBId = newId
                                                        }
                                                    )
                                                }
                                            }
                                        } else {
                                            // Top & Bottom (Upper & Lower panes with draggable horizontal divider)
                                            Column(modifier = Modifier.fillMaxSize()) {
                                                Box(
                                                    modifier = Modifier
                                                        .weight(splitRatio.coerceIn(0.15f, 0.85f))
                                                        .fillMaxWidth()
                                                ) {
                                                    SplitPaneDocScreen(
                                                        notebookId = docAId,
                                                        isInSplitScreen = true,
                                                        onNavigateBack = {
                                                            // Closing doc A opens doc B normally in single view!
                                                            currentDestination = ActiveDestination.CanvasEditor(docBId)
                                                        },
                                                        onSwitchDocument = { newId ->
                                                            docAId = newId
                                                        }
                                                    )
                                                }

                                                // Resizable Horizontal Divider
                                                Box(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .height(28.dp)
                                                        .background(androidx.compose.ui.graphics.Color(0xFF141416))
                                                        .pointerInput(totalHeight) {
                                                            detectDragGestures(
                                                                onDragStart = { isDraggingDivider = true },
                                                                onDragEnd = { isDraggingDivider = false },
                                                                onDragCancel = { isDraggingDivider = false }
                                                            ) { change, dragAmount ->
                                                                change.consume()
                                                                val delta = dragAmount.y / totalHeight
                                                                splitRatio = (splitRatio + delta).coerceIn(0.15f, 0.85f)
                                                            }
                                                        },
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    Box(
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .height(2.dp)
                                                            .background(if (isDraggingDivider) androidx.compose.ui.graphics.Color(0xFFFF7A30) else androidx.compose.ui.graphics.Color(0xFF44444C))
                                                    )
                                                    Row(
                                                        modifier = Modifier
                                                            .clip(RoundedCornerShape(10.dp))
                                                            .background(if (isDraggingDivider) androidx.compose.ui.graphics.Color(0xFF332218) else androidx.compose.ui.graphics.Color(0xFF222226))
                                                            .border(1.dp, if (isDraggingDivider) androidx.compose.ui.graphics.Color(0xFFFF7A30) else androidx.compose.ui.graphics.Color(0xFF44444C), RoundedCornerShape(10.dp))
                                                            .padding(horizontal = 6.dp, vertical = 2.dp),
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                                    ) {
                                                        Box(
                                                            modifier = Modifier
                                                                .width(26.dp)
                                                                .height(4.dp)
                                                                .clip(RoundedCornerShape(2.dp))
                                                                .background(if (isDraggingDivider) androidx.compose.ui.graphics.Color(0xFFFF7A30) else androidx.compose.ui.graphics.Color(0xFF888890))
                                                        )
                                                        IconButton(
                                                            onClick = {
                                                                val temp = docAId
                                                                docAId = docBId
                                                                docBId = temp
                                                            },
                                                            modifier = Modifier.size(22.dp)
                                                        ) {
                                                            Icon(
                                                                imageVector = Icons.AutoMirrored.Filled.CompareArrows,
                                                                contentDescription = "Swap Top and Bottom Panes",
                                                                tint = androidx.compose.ui.graphics.Color.LightGray,
                                                                modifier = Modifier.size(15.dp)
                                                            )
                                                        }
                                                        IconButton(
                                                            onClick = {
                                                                currentOrientation = SplitLayoutOrientation.VERTICAL_DIVIDER
                                                            },
                                                            modifier = Modifier.size(22.dp)
                                                        ) {
                                                            Icon(
                                                                imageVector = Icons.Default.SwapHoriz,
                                                                contentDescription = "Switch to Side-by-Side Split",
                                                                tint = androidx.compose.ui.graphics.Color.LightGray,
                                                                modifier = Modifier.size(14.dp)
                                                            )
                                                        }
                                                    }
                                                }

                                                Box(
                                                    modifier = Modifier
                                                        .weight((1f - splitRatio).coerceIn(0.15f, 0.85f))
                                                        .fillMaxWidth()
                                                ) {
                                                    SplitPaneDocScreen(
                                                        notebookId = docBId,
                                                        isInSplitScreen = true,
                                                        onNavigateBack = {
                                                            // Closing doc B opens doc A normally in single view!
                                                            currentDestination = ActiveDestination.CanvasEditor(docAId)
                                                        },
                                                        onSwitchDocument = { newId ->
                                                            docBId = newId
                                                        }
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                                is ActiveDestination.Diagnostics -> {
                                    BackHandler {
                                        currentDestination = ActiveDestination.MainTab(selectedTab)
                                    }
                                    StylusDiagnosticScreen(
                                        onNavigateBack = {
                                            currentDestination = ActiveDestination.MainTab(selectedTab)
                                        }
                                    )
                                }
                            }
                        }

                        if (isRootTab) {
                            GraphiteFloatingNavDropdown(
                                selectedTab = selectedTab,
                                onTabSelected = { tab ->
                                    selectedTab = tab
                                    currentDestination = ActiveDestination.MainTab(tab)
                                },
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .navigationBarsPadding()
                                    .padding(end = 22.dp, bottom = 14.dp)
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!GraphiteApplication.instance.safeWorkspaceMode) {
            try {
                GraphiteApplication.instance.appUpdateManager.checkPendingInstall(this)
            } catch (_: Throwable) {}
        }
    }

    override fun onStop() {
        super.onStop()
        if (!GraphiteApplication.instance.safeWorkspaceMode) {
            try {
                if (com.graphite.app.data.repository.GraphiteRepository.hasPendingDirtyChanges()) {
                    com.graphite.app.core.sync.GraphiteSyncScheduler.scheduleDeltaSync(
                        applicationContext,
                        delayMs = 0L,
                        requirePendingChanges = true
                    )
                }
            } catch (_: Throwable) {}
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        try {
            handleDeepLinkIntent(intent)
        } catch (_: Throwable) {}
        try {
            handleShareIntent(intent)
        } catch (_: Throwable) {}
        if (!GraphiteApplication.instance.safeWorkspaceMode &&
            intent.action == com.graphite.app.core.updater.AppUpdateManager.ACTION_SHOW_UPDATE
        ) {
            try {
                GraphiteApplication.instance.appUpdateManager.checkForUpdates(this, isManualCheck = true)
            } catch (_: Throwable) {}
        }
    }

    private fun handleDeepLinkIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme == "graphite" && data.host == "oauth2callback") {
            GraphiteApplication.instance.googleDriveManager.handlePickerRedirect(data, null)
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action
        val uri: Uri? = when (action) {
            Intent.ACTION_SEND -> {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                } ?: intent.data
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val streams = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                }
                streams?.firstOrNull() ?: intent.data
            }
            Intent.ACTION_VIEW -> intent.data
            else -> null
        }
        if (uri != null) {
            sharedUriToOpen.value = uri
        }
    }
}

@Composable
private fun SplitPaneDocScreen(
    notebookId: String,
    isInSplitScreen: Boolean,
    onNavigateBack: () -> Unit,
    onSwitchDocument: ((String) -> Unit)? = null
) {
    key(notebookId) {
        val openedNote = remember(notebookId) {
            GraphiteRepository.getNotebook(notebookId)
        }
        when (openedNote?.mimeType) {
            "text/keep" -> {
                com.graphite.app.feature.workspace.KeepTextEditorScreen(
                    notebookId = notebookId,
                    onNavigateBack = onNavigateBack
                )
            }
            "application/x-graphite-voice" -> {
                VoiceNotebookScreen(
                    notebookId = notebookId,
                    onNavigateBack = onNavigateBack
                )
            }
            else -> {
                CanvasEditorScreen(
                    notebookId = notebookId,
                    isInSplitScreen = isInSplitScreen,
                    onNavigateBack = onNavigateBack,
                    onSwitchDocument = onSwitchDocument
                )
            }
        }
    }
}

@Composable
private fun SafeModeRecoveryScreen(
    crashReport: String,
    onOpenSafeNotes: () -> Unit,
    onContinueNormally: () -> Unit,
    onClearCacheAndContinue: () -> Unit
) {
    val clipboardManager = androidx.compose.ui.platform.LocalClipboardManager.current
    val context = androidx.compose.ui.platform.LocalContext.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(GraphiteBlack)
            .systemBarsPadding()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        androidx.compose.material3.Text(
            text = "Graphite Safe Mode",
            color = Color.White,
            fontSize = 22.sp
        )
        androidx.compose.material3.Text(
            text = "Graphite detected an unexpected stop on the last launch. Your notes and folders are safe on disk. Open Notes Safely to skip background sync/updates, or copy the diagnostic log below.",
            color = Color(0xFFCCCCCC),
            fontSize = 13.sp
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xFF141418))
                .border(1.dp, Color(0xFF2D2D35), RoundedCornerShape(12.dp))
                .padding(12.dp)
                .verticalScroll(rememberScrollState())
        ) {
            androidx.compose.material3.Text(
                text = crashReport,
                color = Color(0xFFFFB4AB),
                fontSize = 11.sp
            )
        }
        androidx.compose.material3.Button(
            onClick = onOpenSafeNotes,
            colors = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = Color(0xFFFF7A30)),
            modifier = Modifier.fillMaxWidth()
        ) {
            androidx.compose.material3.Text("Open Notes Safely (Skip Sync & Recents)", color = Color.White)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            androidx.compose.material3.OutlinedButton(
                onClick = {
                    clipboardManager.setText(androidx.compose.ui.text.AnnotatedString(crashReport))
                    Toast.makeText(context, "Crash log copied", Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier.weight(1f)
            ) {
                androidx.compose.material3.Text("Copy Crash Log", color = Color.White)
            }
            androidx.compose.material3.OutlinedButton(
                onClick = onClearCacheAndContinue,
                modifier = Modifier.weight(1f)
            ) {
                androidx.compose.material3.Text("Clear Cache & Open", color = Color.White)
            }
        }
        androidx.compose.material3.TextButton(
            onClick = onContinueNormally,
            modifier = Modifier.align(Alignment.CenterHorizontally)
        ) {
            androidx.compose.material3.Text("Open Normally", color = Color(0xFFAAAAAA))
        }
    }
}

