package com.lumen.app.ui.library

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.lumen.app.data.db.dao.FolderStatsRow
import com.lumen.app.data.db.entity.BookmarkEntity
import com.lumen.app.data.db.entity.DocumentEntity
import com.lumen.app.data.db.entity.ExternalOpenEntity
import com.lumen.app.domain.model.DocumentTitles
import com.lumen.app.domain.model.LibraryCounts
import com.lumen.app.domain.model.indexWarningLine
import com.lumen.app.ui.common.FolderQuickPickRow
import com.lumen.app.ui.common.PdfThumbnail
import com.lumen.app.ui.common.PickFolder
import com.lumen.app.ui.common.folderDisplayName
import com.lumen.app.ui.common.lastPageFor
import com.lumen.app.ui.common.quantity
import com.lumen.app.ui.common.readingProgressLabel
import com.lumen.app.ui.common.rememberTextFieldValue
import com.lumen.app.ui.search.ExternalRecentRow
import com.lumen.app.ui.search.IndexStatusSheet
import com.lumen.app.ui.search.indexingText
import com.lumen.app.data.fs.renameTargetFilename
import com.lumen.app.domain.usecase.RenameDocumentFileUseCase
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.text.DecimalFormat
import java.util.Date
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    viewModel: LibraryViewModel = hiltViewModel(),
    onOpenDocument: (uri: String, filename: String, page: Int) -> Unit = { _, _, _ -> },
) {
    val documentsOrNull by viewModel.documents.collectAsState()
    val foldersOrNull by viewModel.folders.collectAsState()
    val documents = documentsOrNull.orEmpty()
    val folders = foldersOrNull.orEmpty()
    val isReading by viewModel.isReading.collectAsState()
    val isPaused by viewModel.readingPaused.collectAsState()
    val lostPermissionFolders by viewModel.lostPermissionFolders.collectAsState()
    val sortOrder by viewModel.sortOrder.collectAsState()
    val bookmarkCounts by viewModel.bookmarkCounts.collectAsState()
    val customTitles by viewModel.customTitles.collectAsState()
    val lastPages by viewModel.lastPages.collectAsState()
    // URI, not entity: survives rotation (rememberSaveable) and re-resolves
    // against the live list so a vanished document simply closes the dialog.
    // @spec LIB-TTL-010
    var renameTargetUri by rememberSaveable { mutableStateOf<String?>(null) }

    // @spec LIB-CNT-007
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.recheckFolderAccess() }

    val snackbarHostState = remember { SnackbarHostState() }
    val gridMode by viewModel.gridMode.collectAsState()
    val otherAppPdfs by viewModel.otherAppPdfs.collectAsState()
    val isContentLoaded =
        documentsOrNull != null && foldersOrNull != null && gridMode != null && otherAppPdfs != null
    val gridColumns = libraryGridColumns(LocalConfiguration.current.screenWidthDp)
    var bookmarkedOnly by rememberSaveable { mutableStateOf(false) }
    var otherAppsChosen by rememberSaveable { mutableStateOf<Boolean?>(null) }

    val folderPickerLauncher = rememberLauncherForActivityResult(
        PickFolder()
    ) { uri: Uri? ->
        uri?.let { viewModel.addFolder(it) }
    }

    var showStatus by rememberSaveable { mutableStateOf(false) }
    if (showStatus) {
        IndexStatusSheet(
            viewModel = viewModel,
            onAddFolder = { folderPickerLauncher.launch(null) },
            onOpenDocument = { doc -> onOpenDocument(doc.uri, doc.filename, savedPageOf(doc, lastPages)) },
            onDismiss = { showStatus = false },
        )
    }

    LibraryDocumentSheetHost(
        viewModel = viewModel,
        onOpenDocument = onOpenDocument,
        // The status sheet lies over the message bar.
        snackbarHostState = snackbarHostState.takeUnless { showStatus },
        onRenameSucceeded = { renameTargetUri = null },
    )

    // Loaded-list resolution: a target that vanished from the list (deleted,
    // or re-keyed by a completed rename) closes the dialog and clears the
    // saved state; a still-loading list (null) decides nothing yet.
    LaunchedEffect(documentsOrNull, renameTargetUri) {
        val loaded = documentsOrNull ?: return@LaunchedEffect
        if (renameTargetUri != null && loaded.none { it.uri == renameTargetUri }) {
            renameTargetUri = null
        }
    }

    renameTargetUri?.let { uri -> documents.firstOrNull { it.uri == uri } }?.let { doc ->
        RenameDocumentDialogHost(
            doc = doc,
            viewModel = viewModel,
            onDismiss = { renameTargetUri = null },
        )
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
        ) {
            // Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Library",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Surface(
                    onClick = { folderPickerLauncher.launch(null) },
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.primary,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Add Folder", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onPrimary)
                    }
                }
            }

            // Above the list: a list keeps its place, so a warning that joins it later is out of sight.
            // @spec LIB-CNT-007
            if (lostPermissionFolders.isNotEmpty()) {
                LostAccessBanner(folderCount = lostPermissionFolders.size)
            }

            if (!isContentLoaded) {
                // First load still in flight — render nothing rather than flashing
                // the "No folders added yet" state at a populated library.
            } else if (folders.isEmpty() && documents.isEmpty() && otherAppPdfs.isNullOrEmpty()) {
                // A phone on its side is too low for it.
                Column(
                    modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                        .padding(bottom = if (isReading || isPaused) 72.dp else 0.dp),
                    verticalArrangement = Arrangement.Center,
                ) {
                    LibraryEmptyState(onPick = { folderPickerLauncher.launch(it) })
                }
            } else {
                val noFolders = folders.isEmpty() && documents.isEmpty()
                // The last row can be scrolled clear of the "Indexing…" bar, which lies over the list.
                LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 72.dp)) {
                    val showsOtherApps = otherAppsItems(
                        pdfs = otherAppPdfs.orEmpty(),
                        selected = otherAppsChosen ?: noFolders,
                        customTitles = customTitles,
                        onSelect = { otherAppsChosen = it },
                        onOpen = { onOpenDocument(it.docUri, it.displayName, lastPageFor(lastPages, it.docUri) ?: 0) },
                        onRemove = { viewModel.removeExternal(it.docUri) },
                    )
                    if (showsOtherApps) {
                        // Nothing of the library folders.
                    } else if (noFolders) {
                        item { LibraryEmptyState(onPick = { folderPickerLauncher.launch(it) }) }
                    } else if (documents.isEmpty()) {
                        item { NothingIndexedState(isIndexing = isReading, onIndexNow = { viewModel.indexNow() }) }
                    } else {
                        // Part of the list: with many failed files it is taller than the screen.
                        // @spec LIB-HLTH-001
                        item(key = "index-health") {
                            IndexHealthCard(
                                documents = documents,
                                folderStats = viewModel.folderStats,
                                onReindexFolder = { viewModel.reindexFolder(it) },
                                onOpenDocument = { doc -> onOpenDocument(doc.uri, doc.filename, savedPageOf(doc, lastPages)) },
                                onRetryDocument = { viewModel.retryDocument(it) },
                            )
                        }
                        // @spec LIB-SORT-001
                        val visibleDocuments = sortLibrary(
                            if (bookmarkedOnly) {
                                documents.filter { (bookmarkCounts[it.uri] ?: 0) > 0 }
                            } else {
                                documents
                            },
                            sortOrder,
                        )
                        libraryDocumentsItems(
                            visibleDocuments = visibleDocuments,
                            bookmarkCounts = bookmarkCounts,
                            customTitles = customTitles,
                            lastPages = lastPages,
                            bookmarkedOnly = bookmarkedOnly,
                            gridColumns = if (gridMode == true) gridColumns else 0,
                            sortOrder = sortOrder,
                            onToggleBookmarkedOnly = { bookmarkedOnly = !bookmarkedOnly },
                            onToggleGrid = { viewModel.setGridMode(gridMode != true) },
                            onSetSortOrder = { viewModel.setSortOrder(it) },
                            onTapDocument = { viewModel.showDocumentDetail(it) },
                            onLongPressDocument = { renameTargetUri = it.uri },
                            onRetryDocument = { viewModel.retryDocument(it) },
                        )
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = isReading || isPaused,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = 12.dp, vertical = 12.dp),
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            val progress by viewModel.indexingProgress.collectAsState()
            // @spec SEARCH-STAT-004, SEARCH-STAT-007
            val showsPause = isPaused && !isReading
            ReadingBottomBar(
                label = if (showsPause) "Reading is paused" else indexingText(progress),
                isReading = !showsPause,
                onClick = { showStatus = true },
            )
        }
        SnackbarHost(hostState = snackbarHostState, modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = if (isReading || isPaused) 70.dp else 0.dp))
    }
}

@Composable
private fun ReadingBottomBar(label: String, isReading: Boolean, onClick: () -> Unit) {
    val pulse = rememberInfiniteTransition(label = "indexing-pulse")
    val alpha by pulse.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(animation = tween(800), repeatMode = RepeatMode.Reverse),
        label = "alpha",
    )
    Surface(
        onClick = onClick,
        modifier = Modifier.semantics { role = Role.Button },
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
        tonalElevation = 4.dp,
        shadowElevation = 6.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (isReading) Box(
                modifier = Modifier
                    .size(9.dp)
                    .background(MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = alpha), RoundedCornerShape(20.dp))
            )
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
        }
    }
}

// Collapsed one-line summary that expands into the index-health detail. The
// first screenful of the Library shows documents, not statistics; problem
// files are actionable here, beside the counts that reference them (this card
// replaces the former Error Center and Words tile).
// @spec LIB-CNT-001, LIB-CNT-002, LIB-CNT-006, LIB-HLTH-001, LIB-HLTH-005
@Composable
internal fun IndexHealthCard(
    documents: List<DocumentEntity>,
    folderStats: StateFlow<List<FolderStatsRow>>,
    onReindexFolder: (String) -> Unit,
    onOpenDocument: (DocumentEntity) -> Unit,
    onRetryDocument: (DocumentEntity) -> Unit,
) {
    val counts = LibraryCounts(
        total = documents.size,
        indexed = documents.count { it.status == DocumentEntity.STATUS_INDEXED },
        locked = documents.count { it.status == DocumentEntity.STATUS_ENCRYPTED },
        failed = documents.count { it.status == DocumentEntity.STATUS_ERROR },
        pending = documents.count {
            it.status == DocumentEntity.STATUS_PENDING || it.status == DocumentEntity.STATUS_INDEXING
        },
    )
    // @spec LIB-CNT-004 — the empty-library state replaces the card entirely.
    val sentence = counts.summarySentence() ?: return
    val encrypted = documents.filter { it.status == DocumentEntity.STATUS_ENCRYPTED }
    val errored = documents.filter { it.status == DocumentEntity.STATUS_ERROR }
    var expanded by rememberSaveable { mutableStateOf(false) }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        shape = RoundedCornerShape(12.dp),
        tonalElevation = 1.dp,
    ) {
        // Only the summary opens and closes the card: a card that is one big button is
        // read out as one, with everything in it.
        // @spec LIB-HLTH-007
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = sentence,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    // @spec LIB-HLTH-002
                    indexWarningLine(encrypted.size, errored.size)?.let { warning ->
                        // Nothing is wrong with a PDF that needs a password.
                        val color = if (errored.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.secondary
                        Spacer(Modifier.height(2.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                if (errored.isEmpty()) Icons.Default.Lock else Icons.Default.Warning,
                                contentDescription = null,
                                tint = color,
                                modifier = Modifier.size(14.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = warning,
                                style = MaterialTheme.typography.bodySmall,
                                color = color,
                            )
                        }
                    }
                }
                Icon(
                    imageVector = if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                    contentDescription = if (expanded) "Collapse index details" else "Expand index details",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (expanded) Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp)) {
                // Collected only here: the query reads every page row again on each
                // write while PDFs are being indexed.
                // @spec LIB-HLTH-003
                val stats by folderStats.collectAsState()
                stats.forEach { stat ->
                    val folder = stat.treeUri.takeIf { it.isNotBlank() }
                        ?.let { folderDisplayName(Uri.parse(it)) } ?: "Documents"
                    Spacer(Modifier.height(10.dp))
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            Icons.Default.Folder,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = folder,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "${quantity(stat.files, "file")} · ${quantity(stat.pages, "page")} · " +
                                    "${stat.ocrPages} read via OCR",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(
                            onClick = { onReindexFolder(stat.treeUri) },
                            modifier = Modifier.semantics { contentDescription = "Re-index $folder" },
                        ) {
                            Text("Re-index", fontWeight = FontWeight.SemiBold)
                        }
                    }
                }

                ProblemRows(encrypted + errored, onOpenDocument, onRetryDocument)
            }
        }
    }
}

/** One row with its action for each PDF that needs a password or failed. */
// @spec LIB-HLTH-004, SEARCH-STAT-010
@Composable
internal fun ProblemRows(
    problems: List<DocumentEntity>,
    onOpenDocument: (DocumentEntity) -> Unit,
    onRetryDocument: (DocumentEntity) -> Unit,
) {
    // With large text the button beside a file name would leave it no room.
    val largeText = LocalDensity.current.fontScale >= 1.3f
    // They are all built at once: hundreds would stop the app for a moment.
    var shownProblems by rememberSaveable { mutableIntStateOf(20) }
    problems.take(shownProblems).forEach { doc ->
        val locked = doc.status == DocumentEntity.STATUS_ENCRYPTED
        val action = @Composable {
            TextButton(
                onClick = { if (locked) onOpenDocument(doc) else onRetryDocument(doc) },
                modifier = Modifier.semantics {
                    contentDescription = if (locked) "Enter password for ${doc.filename}" else "Retry ${doc.filename}"
                },
            ) {
                Text(
                    if (locked) "Enter password" else "Retry",
                    color = if (locked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondary,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = if (locked) Icons.Default.Lock else Icons.Default.Warning,
                contentDescription = null,
                tint = if (locked) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.secondary,
                modifier = Modifier.size(18.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = doc.filename,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (locked) {
                        "Password-protected. You can open it, but not search inside it."
                    } else {
                        "Indexing failed"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (!largeText) action()
        }
        if (largeText) action()
    }
    if (problems.size > shownProblems) {
        TextButton(onClick = { shownProblems += 50 }) {
            Text("Show more (${problems.size - shownProblems} left)", fontWeight = FontWeight.SemiBold)
        }
    }
}

private fun formatCount(n: Int): String = when {
    n >= 1_000_000 -> DecimalFormat("0.0M").format(n / 1_000_000.0)
    n >= 1_000 -> DecimalFormat("0.0k").format(n / 1_000.0)
    else -> n.toString()
}

// Primary line = display title; the raw filename survives as a middle-ellipsized
// caption (the suffix is the distinguishing part of generated names). Long-press
// renames.
// @spec LIB-TTL-001, LIB-TTL-003, LIB-TTL-004
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DocumentRow(
    doc: DocumentEntity,
    displayTitle: String,
    bookmarkCount: Int,
    progressLabel: String?,
    onRetry: (() -> Unit)?,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 3.dp)
            .combinedClickable(onClick = onTap, onLongClickLabel = "Rename", onLongClick = onLongPress),
        shape = RoundedCornerShape(12.dp),
        tonalElevation = 1.dp,
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    if (doc.status == DocumentEntity.STATUS_ENCRYPTED) Icons.Default.Lock else Icons.Default.PictureAsPdf,
                    contentDescription = null,
                    tint = when (doc.status) {
                        DocumentEntity.STATUS_INDEXED -> MaterialTheme.colorScheme.primary
                        DocumentEntity.STATUS_ERROR -> MaterialTheme.colorScheme.error
                        DocumentEntity.STATUS_ENCRYPTED -> MaterialTheme.colorScheme.onSurfaceVariant
                        else -> MaterialTheme.colorScheme.outline
                    },
                    modifier = Modifier.size(22.dp),
                )
                Column(modifier = Modifier.weight(1f).padding(start = 10.dp)) {
                    Text(text = displayTitle, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (displayTitle != doc.filename) {
                        Text(
                            text = doc.filename,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.MiddleEllipsis,
                        )
                    }
                    Text(
                        text = statusLabel(doc),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (doc.status == DocumentEntity.STATUS_ERROR)
                            MaterialTheme.colorScheme.error
                        else
                            MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    // Only opened documents carry a position — unopened rows
                    // stay quiet.
                    // @spec LIB-PRG-001
                    if (progressLabel != null) {
                        Text(
                            text = progressLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                if (bookmarkCount > 0) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        modifier = Modifier.padding(start = 6.dp),
                    ) {
                        Icon(
                            Icons.Default.Bookmark,
                            contentDescription = quantity(bookmarkCount, "bookmark"),
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            "$bookmarkCount",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.primary,
                            // The icon says it already.
                            modifier = Modifier.clearAndSetSemantics { },
                        )
                    }
                }
                if (onRetry != null) {
                    IconButton(onClick = onRetry) {
                        Icon(Icons.Default.Refresh, contentDescription = "Retry indexing", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                    }
                }
            }
            if (doc.status == DocumentEntity.STATUS_INDEXING) {
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

// @spec LIB-TTL-001, LIB-TTL-003, LIB-TTL-004
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DocumentGridCard(
    doc: DocumentEntity,
    displayTitle: String,
    bookmarkCount: Int,
    progressLabel: String?,
    modifier: Modifier = Modifier,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
) {
    Surface(
        modifier = modifier.combinedClickable(onClick = onTap, onLongClickLabel = "Rename", onLongClick = onLongPress),
        shape = RoundedCornerShape(12.dp),
        tonalElevation = 1.dp,
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(88.dp)
                    .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp)),
                contentAlignment = Alignment.Center,
            ) {
                PdfThumbnail(
                    uriString = doc.uri,
                    pageIndex = 0,
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(RoundedCornerShape(8.dp)),
                )
                // Only a document that is not indexed carries a mark.
                // @spec LIB-HLTH-006
                if (doc.status != DocumentEntity.STATUS_INDEXED) {
                    val (icon, label, color) = when (doc.status) {
                        DocumentEntity.STATUS_ENCRYPTED ->
                            Triple(Icons.Default.Lock, "Needs a password", MaterialTheme.colorScheme.onSurfaceVariant)
                        DocumentEntity.STATUS_ERROR ->
                            Triple(Icons.Default.Warning, "Indexing failed", MaterialTheme.colorScheme.error)
                        else ->
                            Triple(Icons.Default.Schedule, "Not indexed yet", MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(
                        icon,
                        contentDescription = label,
                        tint = color,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(6.dp)
                            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.85f), RoundedCornerShape(4.dp))
                            .padding(2.dp)
                            .size(16.dp),
                    )
                }
                if (bookmarkCount > 0) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(6.dp)
                            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.85f), RoundedCornerShape(4.dp))
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                    ) {
                        Icon(
                            Icons.Default.Bookmark,
                            contentDescription = quantity(bookmarkCount, "bookmark"),
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(11.dp),
                        )
                        Text(
                            "$bookmarkCount",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.primary,
                            // The icon says it already.
                            modifier = Modifier.clearAndSetSemantics { },
                        )
                    }
                }
                if (doc.pageCount > 0) {
                    Text(
                        text = "${doc.pageCount}",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .semantics { contentDescription = quantity(doc.pageCount, "page") }
                            .padding(6.dp)
                            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.85f), RoundedCornerShape(4.dp))
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = displayTitle,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (displayTitle != doc.filename) {
                Text(
                    text = doc.filename,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                )
            }
            // @spec LIB-PRG-001
            if (progressLabel != null) {
                Text(
                    text = progressLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private fun statusLabel(doc: DocumentEntity): String {
    val base = when (doc.status) {
        DocumentEntity.STATUS_INDEXED -> quantity(doc.pageCount, "page")
        DocumentEntity.STATUS_INDEXING -> "Indexing…"
        DocumentEntity.STATUS_ENCRYPTED -> "Needs a password"
        DocumentEntity.STATUS_ERROR -> "Indexing failed"
        else -> "Pending"
    }
    val indexedAgo = if (doc.status == DocumentEntity.STATUS_INDEXED && doc.indexedAt != null) {
        val days = TimeUnit.MILLISECONDS.toDays(System.currentTimeMillis() - doc.indexedAt).toInt()
            // The phone's clock was ahead when it was read.
            .coerceAtLeast(0)
        when {
            days == 0 -> " · indexed today"
            days == 1 -> " · indexed yesterday"
            days < 30 -> " · indexed $days days ago"
            else -> " · indexed ${days / 30}mo ago"
        }
    } else ""
    return base + indexedAgo
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DocumentDetailSheet(
    doc: DocumentEntity,
    displayTitle: String,
    ocrPageCount: Int,
    unreadPageCount: Int,
    bookmarks: List<BookmarkEntity>,
    onReindex: () -> Unit,
    onOpenPdf: () -> Unit,
    onOpenAtPage: (Int) -> Unit,
    onRename: () -> Unit,
    onRemove: () -> Unit,
    onDismiss: () -> Unit,
    // Hidden when the sheet is opened from inside the viewer (LIB-REN-007).
    showOpenAction: Boolean = true,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(bottom = 32.dp),
    ) {
        Text(
            text = displayTitle,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (displayTitle != doc.filename) {
            Text(
                text = doc.filename,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = when (doc.status) {
                DocumentEntity.STATUS_INDEXED -> "Indexed"
                DocumentEntity.STATUS_INDEXING -> "Indexing…"
                DocumentEntity.STATUS_ENCRYPTED -> "Needs a password"
                DocumentEntity.STATUS_ERROR -> "Error"
                else -> "Pending"
            },
            style = MaterialTheme.typography.labelMedium,
            color = when (doc.status) {
                DocumentEntity.STATUS_INDEXED -> MaterialTheme.colorScheme.primary
                DocumentEntity.STATUS_ERROR -> MaterialTheme.colorScheme.error
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        Spacer(Modifier.height(16.dp))
        HorizontalDivider()
        Spacer(Modifier.height(16.dp))

        // Not known until the document has been read.
        if (doc.pageCount > 0) {
            DetailRow("Pages", doc.pageCount.toString())
            DetailRow("OCR pages", "$ocrPageCount of ${doc.pageCount}")
            // @spec LIB-DET-001
            if (unreadPageCount > 0) DetailRow("Couldn't be read", quantity(unreadPageCount, "page"))
        }
        DetailRow("File size", formatBytes(doc.sizeBytes))
        // Embedded PDF metadata, labeled as such — an ugly-but-real value
        // ("Microsoft Office User") is honest information here.
        // @spec LIB-TTL-014
        doc.author?.takeIf { it.isNotBlank() }?.let { DetailRow("Author", it) }
        // @spec LIB-EXT-024
        doc.ephemeralExpiresAt?.let { expiresAt ->
            DetailRow("Location", "From another app")
            if (doc.status == DocumentEntity.STATUS_INDEXED) {
                DetailRow("Searchable until", java.text.SimpleDateFormat("MMM d, yyyy", java.util.Locale.getDefault()).format(java.util.Date(expiresAt)))
            }
        }
        // Where the file lives, with a best-effort jump to that folder in the
        // system Files app — library documents always have a real containing
        // folder, so the row only hides on an underivable (malformed) URI.
        // @spec LIB-LOC-001, LIB-LOC-002
        val folderPath = remember(doc.uri) {
            if (doc.ephemeralExpiresAt != null) null
            else com.lumen.app.data.fs.DocumentLocations.folderDisplayPath(doc.uri)
        }
        if (folderPath != null) {
            val context = LocalContext.current
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { openContainingFolder(context, doc.uri) }
                    .padding(vertical = 5.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Location",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(start = 16.dp),
                ) {
                    Text(
                        folderPath,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.MiddleEllipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Spacer(Modifier.width(6.dp))
                    Icon(
                        Icons.AutoMirrored.Filled.OpenInNew,
                        contentDescription = "Open folder",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
        if (doc.indexedAt != null) {
            DetailRow("Indexed", java.text.SimpleDateFormat("MMM d, yyyy", java.util.Locale.getDefault()).format(java.util.Date(doc.indexedAt)))
        }
        DetailRow("Added", java.text.SimpleDateFormat("MMM d, yyyy", java.util.Locale.getDefault()).format(java.util.Date(doc.addedAt)))

        if (bookmarks.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            HorizontalDivider()
            Spacer(Modifier.height(12.dp))
            Text(
                "Bookmarks (${bookmarks.size})",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            val dateFormat = java.text.SimpleDateFormat("MMM d, yyyy", java.util.Locale.getDefault())
            bookmarks.forEach { bm ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onOpenAtPage(bm.pageNumber) }
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.10f),
                        shape = RoundedCornerShape(8.dp),
                    ) {
                        Text(
                            "p. ${bm.pageNumber + 1}",
                            style = MaterialTheme.typography.labelMedium,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        bm.note?.takeIf { it.isNotBlank() }?.let {
                            Text(
                                it,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            dateFormat.format(java.util.Date(bm.createdAt)),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(20.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (showOpenAction) {
                Surface(
                    onClick = onOpenPdf,
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.OpenInNew,
                            null,
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                        Text(
                            "Open PDF",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                }
            }
            Surface(
                onClick = onReindex,
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(Icons.Default.Refresh, null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
                    Text("Re-index", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
                }
            }
            // @spec LIB-REN-007
            Surface(
                onClick = onRename,
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(Icons.Default.Edit, null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurface)
                    Text("Rename", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
                }
            }
            // @spec LIB-EXT-023, LIB-EXT-024
            if (doc.ephemeralExpiresAt != null) {
                Surface(
                    onClick = onRemove,
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(Icons.Default.Delete, null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurface)
                        Text("Remove from Lumen", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f).padding(start = 16.dp),
        )
    }
}

/**
 * Best-effort jump to the document's containing folder in the system Files
 * app. Folder viewing has no universal Android intent — stock and near-stock
 * handle a directory-typed VIEW; where nothing does, the Location row's text
 * still tells the user where the file is.
 */
// @spec LIB-LOC-002
private fun openContainingFolder(context: android.content.Context, docUri: String) {
    val parentId = com.lumen.app.data.fs.DocumentLocations.parentDocumentId(docUri)
    val folderUri = parentId?.let {
        // The tree-form document URI carries its own tree segment, so it can
        // serve as the tree reference for building the folder's URI.
        runCatching { DocumentsContract.buildDocumentUriUsingTree(Uri.parse(docUri), it) }.getOrNull()
    }
    if (folderUri == null) {
        Toast.makeText(context, "Couldn't work out this file's folder", Toast.LENGTH_SHORT).show()
        return
    }
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(folderUri, DocumentsContract.Document.MIME_TYPE_DIR)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    runCatching { context.startActivity(intent) }.onFailure {
        Toast.makeText(context, "No app can open this folder", Toast.LENGTH_SHORT).show()
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes <= 0 -> "Unknown"
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> DecimalFormat("0.0").format(bytes / (1024.0 * 1024.0)) + " MB"
}

// The SAF picker opens on an empty tree and loses week-one users — the
// quick-pick chips land it at the folders PDFs actually live in. [onPick]
// launches the standard OpenDocumentTree flow with the chip's initial URI,
// or with null for the generic affordance.
// @spec LIB-QPK-001
@Composable
internal fun LibraryEmptyState(onPick: (Uri?) -> Unit) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 32.dp),
        ) {
            Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(72.dp), tint = MaterialTheme.colorScheme.outlineVariant)
            Spacer(Modifier.height(16.dp))
            Text("No folders added yet", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(8.dp))
            Text("Pick a folder full of PDFs to search them offline", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(16.dp))
            FolderQuickPickRow(onPick = onPick)
        }
    }
}

/** Folders are connected but the library holds no document: before the first pass, after
 *  the index was deleted, or when the folders hold no PDFs. */
// @spec LIB-CNT-004
@Composable
internal fun NothingIndexedState(isIndexing: Boolean, onIndexNow: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 48.dp),
    ) {
        Text(
            if (isIndexing) "Reading your PDFs…" else "Nothing indexed",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            if (isIndexing) {
                "They appear here as Lumen finds them."
            } else {
                "If your folders hold PDFs, tap Index now. If not, add another folder."
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (!isIndexing) {
            Spacer(Modifier.height(16.dp))
            Button(onClick = onIndexNow) { Text("Index now") }
        }
    }
}

// ── Shared with the merged Documents screen ─────────────────────────────────
// One definition per behavior: the LIB specs hold on every surface that shows
// library content because the surfaces render these, not copies of them.

@Composable
internal fun LostAccessBanner(folderCount: Int) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.secondary.copy(alpha = 0.15f))
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.secondary, modifier = Modifier.size(18.dp))
        // Lost-permission documents stay in the indexed bucket (still
        // searchable); this banner, not the count model, carries the condition.
        // @spec LIB-CNT-005
        Text(
            // Removing it would throw away its index.
            // @spec LIB-CNT-007
            text = "${quantity(folderCount, "folder")} lost access. " +
                "Add ${if (folderCount == 1) "it" else "them"} again in Settings › Data.",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.weight(1f),
        )
    }
}

/** The file-rename half of the rename dialog: availability gate + callbacks. */
internal data class FileRenameUi(
    val gate: LibraryViewModel.FileRenameGate?, // null while probing
    val inFlight: Boolean,
    val onRenameFile: (String) -> Unit,
    val onRequestWriteGrant: () -> Unit,
)

// Prefilled with the current display title; Save with blank input resets to
// automatic, as does the explicit reset action. With the toggle on, Save
// renames the actual file instead (gated on write access + provider support).
// @spec LIB-TTL-004, LIB-REN-001, LIB-REN-004, LIB-REN-009
@Composable
internal fun RenameDocumentDialog(
    currentTitle: String,
    hasCustomTitle: Boolean,
    onSave: (String?) -> Unit,
    onDismiss: () -> Unit,
    fileRename: FileRenameUi? = null,
) {
    // @spec LIB-TTL-010 — typed input and the toggle survive rotation.
    var input by rememberSaveable { mutableStateOf(currentTitle) }
    // A longer name stays whole, also when the PDF gets a shorter title meanwhile: Save can
    // give this text to the file itself.
    val limit = rememberSaveable { maxOf(120, currentTitle.length) }
    var renameFile by rememberSaveable { mutableStateOf(false) }
    val gate = fileRename?.gate
    val fileMode = renameFile && fileRename != null
    AlertDialog(
        onDismissRequest = { if (fileRename?.inFlight != true) onDismiss() },
        title = { Text("Rename document") },
        text = {
            // @spec LIB-REN-017
            Column(Modifier.verticalScroll(rememberScrollState())) {
                var fieldValue by rememberTextFieldValue(input)
                OutlinedTextField(
                    value = fieldValue,
                    onValueChange = {
                        fieldValue = it.copy(it.text.take(limit))
                        input = fieldValue.text
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (fileRename != null) {
                    // Always free to go back to the Lumen-only rename.
                    // @spec LIB-REN-016
                    val canToggle = !fileRename.inFlight && (
                        renameFile ||
                            gate !is LibraryViewModel.FileRenameGate.Unsupported &&
                            gate !is LibraryViewModel.FileRenameGate.IndexingRunning
                        )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp)
                            .toggleable(renameFile, enabled = canToggle, role = Role.Switch) { renameFile = it },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "Also rename the file on device",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(
                            checked = renameFile,
                            onCheckedChange = null,
                            enabled = canToggle,
                        )
                    }
                }
                val helper = when {
                    !fileMode -> when (gate) {
                        is LibraryViewModel.FileRenameGate.Unsupported ->
                            "Only the Lumen name can change — this storage location doesn't support renaming files."
                        is LibraryViewModel.FileRenameGate.IndexingRunning ->
                            "File rename is available after indexing finishes."
                        else -> "Only the name shown in Lumen changes — the file itself is untouched."
                    }
                    else -> when (gate) {
                        null -> "Checking folder access…"
                        // @spec LIB-REN-017
                        is LibraryViewModel.FileRenameGate.Ready ->
                            if (renameTargetFilename(input) == null) {
                                "A file name can't be empty or contain / or \\."
                            } else {
                                "Renames the actual PDF on your phone."
                            }
                        is LibraryViewModel.FileRenameGate.NeedsWriteGrant ->
                            "Lumen has read-only access to this folder — re-grant access to rename the file."
                        is LibraryViewModel.FileRenameGate.IndexingRunning ->
                            "Wait for indexing to finish."
                        is LibraryViewModel.FileRenameGate.Unsupported ->
                            "This storage location doesn't support renaming."
                    }
                }
                Text(
                    helper,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
                if (fileMode && gate is LibraryViewModel.FileRenameGate.NeedsWriteGrant) {
                    TextButton(onClick = fileRename!!.onRequestWriteGrant) {
                        Text("Re-grant folder access")
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (fileMode) fileRename!!.onRenameFile(input) else onSave(input)
                },
                enabled = fileRename?.inFlight != true && (
                    !fileMode ||
                        (gate is LibraryViewModel.FileRenameGate.Ready &&
                            renameTargetFilename(input) != null)
                    ),
            ) { Text(if (fileRename?.inFlight == true) "Renaming…" else "Save") }
        },
        dismissButton = {
            Row {
                if (hasCustomTitle && !fileMode) {
                    TextButton(onClick = { onSave(null) }) { Text("Reset to automatic") }
                }
                TextButton(
                    onClick = onDismiss,
                    enabled = fileRename?.inFlight != true,
                ) { Text("Cancel") }
            }
        },
    )
}

/**
 * One host for the rename dialog: probes the file-rename gate, owns the
 * re-grant launcher, routes Lumen-only vs on-device saves, and reports results.
 * Failure keeps the dialog open with the Lumen-only save still available.
 */
// @spec LIB-REN-004, LIB-REN-006
@Composable
internal fun RenameDocumentDialogHost(
    doc: DocumentEntity,
    viewModel: LibraryViewModel,
    onDismiss: () -> Unit,
) {
    val customTitles by viewModel.customTitles.collectAsState()
    val scope = rememberCoroutineScope()
    var gate by remember(doc.uri) {
        mutableStateOf<LibraryViewModel.FileRenameGate?>(null)
    }
    // In-flight and results live in the ViewModel: this host dies on rotation
    // (and on success, when the re-keyed URI stops resolving), so it only
    // starts renames — FileRenameResultEffect in the sheet host delivers.
    val delivery by viewModel.fileRename.collectAsState()
    val inFlight = delivery?.docUri == doc.uri && delivery?.result == null
    // Asked again when indexing starts or ends, which is what opens and closes the gate.
    // @spec LIB-REN-016
    val isIndexing by viewModel.isIndexing.collectAsState()
    LaunchedEffect(doc.uri, isIndexing) { gate = viewModel.fileRenameGate(doc) }
    val regrantLauncher = rememberLauncherForActivityResult(
        PickFolder()
    ) { uri: Uri? ->
        uri?.let {
            scope.launch {
                viewModel.regrantFolder(it)
                gate = viewModel.fileRenameGate(doc)
            }
        }
    }
    RenameDocumentDialog(
        currentTitle = DocumentTitles.displayTitle(customTitles[doc.uri], doc.derivedTitle, doc.filename),
        hasCustomTitle = customTitles.containsKey(doc.uri),
        onSave = { newTitle ->
            viewModel.renameDocument(doc.uri, newTitle)
            onDismiss()
        },
        onDismiss = onDismiss,
        fileRename = FileRenameUi(
            gate = gate,
            inFlight = inFlight,
            onRenameFile = { typed -> viewModel.startFileRename(doc, typed) },
            onRequestWriteGrant = {
                // Android's folder screen opens at a document address, not at a tree's.
                regrantLauncher.launch(
                    doc.treeUri.takeIf { it.isNotBlank() }?.let(Uri::parse)?.let {
                        DocumentsContract.buildDocumentUriUsingTree(it, DocumentsContract.getTreeDocumentId(it))
                    }
                )
            },
        ),
    )
}

/**
 * Single per-ViewModel consumer of on-device rename results. Lives in the
 * document-sheet host — present exactly once on every screen that can start a
 * rename and recreated after rotation — so the outcome (snackbar, dialog
 * dismissal, the viewer's LIB-REN-008 nav-entry swap) still lands when the
 * dialog that started the rename is gone. Failure keeps the dialog open
 * (LIB-REN-006): only success dismisses.
 */
// @spec LIB-REN-006, LIB-REN-008
@Composable
private fun FileRenameResultEffect(
    viewModel: LibraryViewModel,
    notify: (String) -> Unit,
    onFileRenamed: ((newUri: String, newFilename: String) -> Unit)?,
    onRenameSucceeded: () -> Unit,
) {
    val delivery by viewModel.fileRename.collectAsState()
    LaunchedEffect(delivery) {
        val res = delivery?.result ?: return@LaunchedEffect
        viewModel.consumeFileRename()
        when (res) {
            is RenameDocumentFileUseCase.Result.Renamed -> {
                notify("Renamed to ${res.newFilename}")
                viewModel.hideDocumentDetail()
                onRenameSucceeded()
                onFileRenamed?.invoke(res.newUri, res.newFilename)
            }
            is RenameDocumentFileUseCase.Result.Failed -> notify(res.message)
        }
    }
}

/** The document detail bottom sheet, hosted by any screen showing library rows.
 *  Also hosts the sheet's Rename action and its dialog (LIB-REN-007). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LibraryDocumentSheetHost(
    viewModel: LibraryViewModel,
    onOpenDocument: (uri: String, filename: String, page: Int) -> Unit,
    snackbarHostState: SnackbarHostState? = null,
    // false when hosted by the viewer: the document is already open.
    showOpenAction: Boolean = true,
    // Viewer hook: swap the open document to its post-rename URI (LIB-REN-008).
    onFileRenamed: ((newUri: String, newFilename: String) -> Unit)? = null,
    // Screens hosting their own long-press rename dialog clear it here on
    // success (an in-place rename keeps its URI, so resolution alone won't).
    onRenameSucceeded: (() -> Unit)? = null,
) {
    val selectedDocument by viewModel.selectedDocument.collectAsState()
    val selectedDocOcrPages by viewModel.selectedDocOcrPages.collectAsState()
    val selectedDocUnreadPages by viewModel.selectedDocUnreadPages.collectAsState()
    val selectedDocBookmarks by viewModel.selectedDocBookmarks.collectAsState()
    val customTitles by viewModel.customTitles.collectAsState()
    val lastPages by viewModel.lastPages.collectAsState()
    // This host outlives the dialog that starts a rename — its scope carries
    // the outcome snackbar past the dialog's unmount.
    val notifyScope = rememberCoroutineScope()
    val context = LocalContext.current
    // Hosts without a snackbar (search results, merged screen) still surface
    // outcomes — LIB-REN-006 requires a visible error.
    val notify: (String) -> Unit = { message ->
        if (snackbarHostState != null) {
            notifyScope.launch { snackbarHostState.showSnackbar(message) }
        } else {
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
    }
    val notice by viewModel.notice.collectAsState()
    LaunchedEffect(notice) {
        notice?.let {
            notify(it)
            viewModel.consumeNotice()
        }
    }
    // The sheet's selection survives rotation in the ViewModel; the dialog's
    // existence rides on it via a saveable URI.
    // @spec LIB-TTL-010
    var renameTargetUri by rememberSaveable { mutableStateOf<String?>(null) }

    // A saved target that no longer resolves (process death cleared the
    // selection, or the document vanished) is cleared rather than left to
    // resurrect the dialog when the same document is selected again later.
    LaunchedEffect(selectedDocument, renameTargetUri) {
        if (renameTargetUri != null && selectedDocument?.uri != renameTargetUri) {
            renameTargetUri = null
        }
    }

    FileRenameResultEffect(
        viewModel = viewModel,
        notify = notify,
        onFileRenamed = onFileRenamed,
        onRenameSucceeded = {
            renameTargetUri = null
            onRenameSucceeded?.invoke()
        },
    )

    if (selectedDocument != null) {
        ModalBottomSheet(onDismissRequest = { viewModel.hideDocumentDetail() }) {
            val doc = selectedDocument!!
            DocumentDetailSheet(
                doc = doc,
                displayTitle = DocumentTitles.displayTitle(customTitles[doc.uri], doc.derivedTitle, doc.filename),
                ocrPageCount = selectedDocOcrPages,
                unreadPageCount = selectedDocUnreadPages,
                bookmarks = selectedDocBookmarks,
                onReindex = {
                    // Re-index THIS document only; the pass skips unchanged neighbours.
                    selectedDocument?.let { viewModel.retryDocument(it) }
                    viewModel.hideDocumentDetail()
                },
                onOpenPdf = {
                    val doc = selectedDocument ?: return@DocumentDetailSheet
                    onOpenDocument(doc.uri, doc.filename, savedPageOf(doc, lastPages))
                    viewModel.hideDocumentDetail()
                },
                onOpenAtPage = { page ->
                    val doc = selectedDocument ?: return@DocumentDetailSheet
                    onOpenDocument(doc.uri, doc.filename, page)
                    viewModel.hideDocumentDetail()
                },
                onRename = { renameTargetUri = selectedDocument?.uri },
                onRemove = {
                    selectedDocument?.let { viewModel.removeExternal(it.uri) }
                    viewModel.hideDocumentDetail()
                },
                onDismiss = { viewModel.hideDocumentDetail() },
                showOpenAction = showOpenAction,
            )
        }
    }

    // After the sheet: a turned phone opens both again in this order, and the last is on top.
    // @spec LIB-TTL-010
    renameTargetUri?.let { uri -> selectedDocument?.takeIf { it.uri == uri } }?.let { doc ->
        RenameDocumentDialogHost(
            doc = doc,
            viewModel = viewModel,
            onDismiss = { renameTargetUri = null },
        )
    }
}

/** The page "Open PDF" starts at: the saved one, unless the document has become shorter. */
// @spec LIB-PRG-004
internal fun savedPageOf(doc: DocumentEntity, lastPages: Map<String, Int>): Int {
    val saved = (lastPageFor(lastPages, doc.uri) ?: 0).coerceAtLeast(0)
    return if (doc.pageCount > 0) saved.coerceAtMost(doc.pageCount - 1) else saved
}

/**
 * The PDFs from other apps: a switch above the library, shown once there is one, and
 * their list while it is [selected]. Returns whether that list takes the library's place.
 */
// @spec LIB-OTH-001, LIB-OTH-002, LIB-OTH-003
internal fun LazyListScope.otherAppsItems(
    pdfs: List<ExternalOpenEntity>,
    selected: Boolean,
    customTitles: Map<String, String>,
    onSelect: (Boolean) -> Unit,
    onOpen: (ExternalOpenEntity) -> Unit,
    onRemove: (ExternalOpenEntity) -> Unit,
): Boolean {
    if (pdfs.isEmpty()) return false
    item(key = "other-apps-switch") {
        SingleChoiceSegmentedButtonRow(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        ) {
            listOf("Your folders", "Other apps (${pdfs.size})").forEachIndexed { index, label ->
                SegmentedButton(
                    selected = selected == (index == 1),
                    onClick = { onSelect(index == 1) },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = 2),
                ) { Text(label) }
            }
        }
    }
    if (!selected) return false
    item(key = "other-apps-note") {
        Text(
            "PDFs you opened from other apps. Each one stays for 7 days after you last open it. " +
                "A phone restart or an app update can remove it sooner.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
    items(pdfs, key = { "other-app:${it.docUri}" }) { pdf ->
        ExternalRecentRow(
            docUri = pdf.docUri,
            displayName = customTitles[pdf.docUri] ?: pdf.displayName,
            caption = "Opened " + DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(pdf.lastOpenedAt)),
            onClick = { onOpen(pdf) },
            onRemove = { onRemove(pdf) },
        )
    }
    return true
}

/** How many cards fit side by side: two on a phone, more on a wide screen. */
// @spec LIB-GRID-002
internal fun libraryGridColumns(screenWidthDp: Int): Int = maxOf(2, screenWidthDp / 180)

/** The documents list: header with count + sort/bookmark/grid controls, then
 *  rows, or a grid when [gridColumns] is not 0. */
// @spec LIB-SORT-001, LIB-GRID-002
internal fun LazyListScope.libraryDocumentsItems(
    visibleDocuments: List<DocumentEntity>,
    bookmarkCounts: Map<String, Int>,
    customTitles: Map<String, String>,
    lastPages: Map<String, Int>,
    bookmarkedOnly: Boolean,
    gridColumns: Int,
    sortOrder: LibrarySortOrder,
    onToggleBookmarkedOnly: () -> Unit,
    onToggleGrid: () -> Unit,
    onSetSortOrder: (LibrarySortOrder) -> Unit,
    onTapDocument: (DocumentEntity) -> Unit,
    onLongPressDocument: (DocumentEntity) -> Unit,
    onRetryDocument: (DocumentEntity) -> Unit,
) {
    item(key = "documents-header") {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (bookmarkedOnly) {
                    "Bookmarked (${visibleDocuments.size})"
                } else {
                    "Documents (${visibleDocuments.size})"
                },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onBackground,
                // Large text wraps instead of pushing the buttons off the screen.
                modifier = Modifier.weight(1f),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box {
                    var showSortMenu by remember { mutableStateOf(false) }
                    IconButton(onClick = { showSortMenu = true }) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Sort,
                            contentDescription = "Sort documents",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    DropdownMenu(
                        expanded = showSortMenu,
                        onDismissRequest = { showSortMenu = false },
                    ) {
                        sortOptionLabels.forEach { (order, label) ->
                            DropdownMenuItem(
                                text = { Text(label) },
                                modifier = Modifier.semantics { selected = order == sortOrder },
                                leadingIcon = {
                                    if (order == sortOrder) {
                                        Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                                    } else {
                                        Spacer(Modifier.size(18.dp))
                                    }
                                },
                                onClick = {
                                    showSortMenu = false
                                    onSetSortOrder(order)
                                },
                            )
                        }
                    }
                }
                IconButton(
                    onClick = onToggleBookmarkedOnly,
                    // The same pale green as the chosen tab.
                    colors = IconButtonDefaults.iconButtonColors(
                        containerColor = if (bookmarkedOnly) {
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                        } else {
                            Color.Transparent
                        },
                    ),
                ) {
                    Icon(
                        imageVector = if (bookmarkedOnly) Icons.Default.Bookmark else Icons.Default.BookmarkBorder,
                        contentDescription = if (bookmarkedOnly) {
                            "Show all documents"
                        } else {
                            "Show only bookmarked documents"
                        },
                        tint = if (bookmarkedOnly) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
                IconButton(onClick = onToggleGrid) {
                    Icon(
                        imageVector = if (gridColumns > 0) Icons.AutoMirrored.Filled.ViewList else Icons.Default.GridView,
                        contentDescription = if (gridColumns > 0) "Switch to list view" else "Switch to grid view",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
    if (bookmarkedOnly && visibleDocuments.isEmpty()) {
        item {
            Text(
                "No bookmarked documents yet. Open a PDF and tap the bookmark icon in the top bar.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }
    }
    if (gridColumns == 0) {
        items(visibleDocuments, key = { it.id }) { doc ->
            DocumentRow(
                doc = doc,
                displayTitle = DocumentTitles.displayTitle(customTitles[doc.uri], doc.derivedTitle, doc.filename),
                bookmarkCount = bookmarkCounts[doc.uri] ?: 0,
                progressLabel = lastPageFor(lastPages, doc.uri)
                    ?.let { readingProgressLabel(it, doc.pageCount) },
                onRetry = if (doc.status == DocumentEntity.STATUS_ERROR) {
                    { onRetryDocument(doc) }
                } else null,
                onTap = { onTapDocument(doc) },
                onLongPress = { onLongPressDocument(doc) },
            )
        }
    } else {
        // One item per document, and the last of each row draws it: the list restores its place
        // by number, and a row number means other documents after the phone is turned.
        // @spec LIB-GRID-003
        items(visibleDocuments.size, key = { visibleDocuments[it].id }) { index ->
            val column = index % gridColumns
            if (column != gridColumns - 1 && index != visibleDocuments.lastIndex) return@items
            val chunk = visibleDocuments.subList(index - column, index + 1)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    // Cards side by side end level.
                    // @spec LIB-GRID-002
                    .height(IntrinsicSize.Max)
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                chunk.forEach { doc ->
                    DocumentGridCard(
                        doc = doc,
                        displayTitle = DocumentTitles.displayTitle(customTitles[doc.uri], doc.derivedTitle, doc.filename),
                        bookmarkCount = bookmarkCounts[doc.uri] ?: 0,
                        progressLabel = lastPageFor(lastPages, doc.uri)
                            ?.let { readingProgressLabel(it, doc.pageCount) },
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        onTap = { onTapDocument(doc) },
                        onLongPress = { onLongPressDocument(doc) },
                    )
                }
                repeat(gridColumns - chunk.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}
