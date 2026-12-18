package com.lumen.app.ui.documents

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.lumen.app.data.db.entity.DocumentEntity
import com.lumen.app.ui.common.PickFolder
import com.lumen.app.ui.common.lastPageFor
import com.lumen.app.ui.library.IndexHealthCard
import com.lumen.app.ui.library.RenameDocumentDialogHost
import com.lumen.app.ui.library.LibraryDocumentSheetHost
import com.lumen.app.ui.library.LibraryEmptyState
import com.lumen.app.ui.library.LibraryViewModel
import com.lumen.app.ui.library.libraryGridColumns
import com.lumen.app.ui.library.savedPageOf
import com.lumen.app.ui.library.LostAccessBanner
import com.lumen.app.ui.library.NothingIndexedState
import com.lumen.app.ui.library.libraryDocumentsItems
import com.lumen.app.ui.library.otherAppsItems
import com.lumen.app.ui.library.sortLibrary
import com.lumen.app.ui.search.SearchScreen
import com.lumen.app.ui.search.SearchViewModel

/**
 * The 2-tab layout's merged tab: the search experience and the library body on
 * one scrollable surface. Everything here is the same shared component the
 * dedicated Search and Library screens render — this screen owns only the
 * composition. In 2-tab mode this is the search home: the SEARCH-UI specs
 * apply to it.
 */
// @spec NAV-005, NAV-006, NAV-007
@Composable
fun DocumentsScreen(
    searchViewModel: SearchViewModel = hiltViewModel(),
    libraryViewModel: LibraryViewModel = hiltViewModel(),
    onResultClick: (uri: String, page: Int, filename: String, keyword: String, occurrence: Int) -> Unit,
    onOpenDocument: (uri: String, filename: String, page: Int) -> Unit,
) {
    val documentsOrNull by libraryViewModel.documents.collectAsState()
    val foldersOrNull by libraryViewModel.folders.collectAsState()
    val gridMode by libraryViewModel.gridMode.collectAsState()
    val otherAppPdfs by libraryViewModel.otherAppPdfs.collectAsState()
    val isContentLoaded =
        documentsOrNull != null && foldersOrNull != null && gridMode != null && otherAppPdfs != null
    val documents = documentsOrNull.orEmpty()
    val folders = foldersOrNull.orEmpty()
    val isReading by libraryViewModel.isReading.collectAsState()
    val sortOrder by libraryViewModel.sortOrder.collectAsState()
    val bookmarkCounts by libraryViewModel.bookmarkCounts.collectAsState()
    val customTitles by libraryViewModel.customTitles.collectAsState()
    val lastPages by libraryViewModel.lastPages.collectAsState()
    val lostPermissionFolders by libraryViewModel.lostPermissionFolders.collectAsState()
    // @spec LIB-CNT-007
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { libraryViewModel.recheckFolderAccess() }
    val gridColumns = libraryGridColumns(LocalConfiguration.current.screenWidthDp)
    var bookmarkedOnly by rememberSaveable { mutableStateOf(false) }
    var otherAppsChosen by rememberSaveable { mutableStateOf<Boolean?>(null) }
    // URI, not entity: survives rotation (rememberSaveable) and re-resolves
    // against the live list so a vanished document simply closes the dialog.
    // @spec LIB-TTL-010
    var renameTargetUri by rememberSaveable { mutableStateOf<String?>(null) }

    val folderPickerLauncher = rememberLauncherForActivityResult(
        PickFolder()
    ) { uri: Uri? ->
        uri?.let { libraryViewModel.addFolder(it) }
    }

    LibraryDocumentSheetHost(
        viewModel = libraryViewModel,
        onOpenDocument = onOpenDocument,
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
            viewModel = libraryViewModel,
            onDismiss = { renameTargetUri = null },
        )
    }

    val libraryIdleContent: LazyListScope.() -> Unit = {
        val noFolders = folders.isEmpty() && documents.isEmpty()
        // Always there and never without height: a list keeps its place, so an item that joins it
        // later, or that had no height, is out of sight.
        // @spec LIB-CNT-007
        item(key = "lost-access") {
            Box(Modifier.heightIn(min = 1.dp)) {
                if (lostPermissionFolders.isNotEmpty()) LostAccessBanner(folderCount = lostPermissionFolders.size)
            }
        }
        val showsOtherApps = otherAppsItems(
            pdfs = otherAppPdfs.orEmpty(),
            selected = otherAppsChosen ?: noFolders,
            customTitles = customTitles,
            onSelect = { otherAppsChosen = it },
            onOpen = { onOpenDocument(it.docUri, it.displayName, lastPageFor(lastPages, it.docUri) ?: 0) },
            onRemove = { libraryViewModel.removeExternal(it.docUri) },
        )
        if (showsOtherApps) {
            // Nothing of the library folders.
        } else if (noFolders) {
            item { LibraryEmptyState(onPick = { folderPickerLauncher.launch(it) }) }
        } else {
            if (documents.isEmpty()) {
                item { NothingIndexedState(isIndexing = isReading, onIndexNow = { libraryViewModel.indexNow() }) }
            } else {
                item(key = "index-health") {
                    IndexHealthCard(
                        documents = documents,
                        folderStats = libraryViewModel.folderStats,
                        onReindexFolder = { libraryViewModel.reindexFolder(it) },
                        onOpenDocument = { doc -> onOpenDocument(doc.uri, doc.filename, savedPageOf(doc, lastPages)) },
                        onRetryDocument = { libraryViewModel.retryDocument(it) },
                    )
                }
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
                    onToggleGrid = { libraryViewModel.setGridMode(gridMode != true) },
                    onSetSortOrder = { libraryViewModel.setSortOrder(it) },
                    onTapDocument = { doc: DocumentEntity -> libraryViewModel.showDocumentDetail(doc) },
                    onLongPressDocument = { renameTargetUri = it.uri },
                    onRetryDocument = { libraryViewModel.retryDocument(it) },
                )
            }
        }
    }

    SearchScreen(
        viewModel = searchViewModel,
        libraryViewModel = libraryViewModel,
        onResultClick = onResultClick,
        // The idle view IS the library here — clearing the query "opens" it.
        // @spec NAV-005
        onOpenLibrary = { searchViewModel.query.value = "" },
        // @spec SEARCH-STAT-003
        onAddFolder = { folderPickerLauncher.launch(null) },
        showNoIndexPrompt = false,
        // This screen already hosts the detail sheet for this nav entry.
        hostDocumentSheet = false,
        extraIdleContent = libraryIdleContent,
        isIdleContentLoaded = isContentLoaded,
    )
}
