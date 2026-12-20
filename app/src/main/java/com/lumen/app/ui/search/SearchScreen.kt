package com.lumen.app.ui.search

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.fadeIn
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.Button
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.Lifecycle
import com.lumen.app.data.db.FtsQuerySanitizer
import com.lumen.app.data.db.entity.DocumentEntity
import com.lumen.app.data.fs.ExternalAccessPickerTargets
import com.lumen.app.domain.model.DocumentTitles
import com.lumen.app.domain.model.IndexedWithin
import com.lumen.app.domain.model.PendingSearch
import com.lumen.app.domain.model.RecentDocument
import com.lumen.app.domain.model.SearchFilters
import com.lumen.app.domain.model.SearchResult
import com.lumen.app.domain.model.SortOrder
import com.lumen.app.ui.common.PdfThumbnail
import com.lumen.app.ui.common.continueReadingLabel
import com.lumen.app.ui.common.folderDisplayName
import com.lumen.app.ui.common.lastPageFor
import com.lumen.app.ui.common.quantity
import com.lumen.app.ui.common.rememberTextFieldValue
import com.lumen.app.ui.library.LibraryDocumentSheetHost
import com.lumen.app.ui.library.LibraryViewModel
import com.lumen.app.ui.library.NothingIndexedState
import com.lumen.app.ui.library.savedPageOf
import com.lumen.app.ui.theme.AmberAccent
import kotlinx.coroutines.Dispatchers

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchScreen(
    viewModel: SearchViewModel = hiltViewModel(),
    libraryViewModel: LibraryViewModel = hiltViewModel(),
    onResultClick: (uri: String, page: Int, filename: String, keyword: String, occurrence: Int) -> Unit = { _, _, _, _, _ -> },
    onOpenLibrary: () -> Unit = {},
    onAddFolder: () -> Unit = onOpenLibrary,
    // The merged Documents screen appends the library body to the idle home and
    // suppresses the "Nothing indexed" prompt (its library empty state covers it).
    // @spec NAV-006
    showNoIndexPrompt: Boolean = true,
    // false when a parent screen (merged Documents) already hosts the document
    // detail sheet for the same nav entry — two hosts would show two sheets.
    hostDocumentSheet: Boolean = true,
    extraIdleContent: (LazyListScope.() -> Unit)? = null,
    // false while [extraIdleContent] still loads: a list that starts without it loses its place.
    isIdleContentLoaded: Boolean = true,
) {
    if (hostDocumentSheet) {
        // Details from a search result's context menu lands here (LIB-REN-007).
        LibraryDocumentSheetHost(
            viewModel = libraryViewModel,
            onOpenDocument = { uri, filename, page -> onResultClick(uri, page, filename, "", 0) },
        )
    }
    // At once, not with the next frame: a field that gets its text back late drops letters.
    // @spec SEARCH-UI-024
    val query by viewModel.query.collectAsState(Dispatchers.Main.immediate)
    val customTitles by viewModel.customTitles.collectAsState()
    val results by viewModel.results.collectAsState()
    val someWords by viewModel.someWords.collectAsState()
    val shownSearch by viewModel.shownSearch.collectAsState()
    val filters by viewModel.filters.collectAsState()
    // What the rows answer. While the next search runs, the field is ahead of them.
    // @spec SEARCH-UI-025
    val shownQuery = shownSearch?.first ?: query.trim()
    // A new search starts at the top; coming back from a PDF or turning the phone does not.
    // Here and not in the list: a list that appears later would take the place of an old one.
    // @spec SEARCH-UI-026
    // Keyed by what is asked, which is known before the first answer: after Android ended the
    // app, the place must outlast that answer.
    val listState = rememberSaveable(shownQuery, shownSearch?.second ?: filters, saver = LazyListState.Saver) { LazyListState() }
    // Here as well: the home leaves the screen while the recent searches or results show.
    // @spec SEARCH-UI-030
    val idleListState = rememberLazyListState()
    val isSearching by viewModel.isSearching.collectAsState()
    val isTruncated by viewModel.isTruncated.collectAsState()
    val searchFailed by viewModel.searchFailed.collectAsState()
    val indexedCount by viewModel.indexedCount.collectAsState()
    val isIndexing by viewModel.isIndexing.collectAsState()
    val isPaused by libraryViewModel.readingPaused.collectAsState()
    // The merged Documents screen hosts this one, so this covers both.
    // @spec LIB-CNT-007, SEARCH-STAT-009
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { libraryViewModel.recheckFolderAccess() }
    val lantern by libraryViewModel.lantern.collectAsState()
    // Read where it is shown only: it changes with every PDF.
    val progress = libraryViewModel.indexingProgress.collectAsState()
    val searchHistory by viewModel.searchHistory.collectAsState()
    val recentDocuments by viewModel.recentDocuments.collectAsState()
    val expiredKeepFile by viewModel.expiredKeepFile.collectAsState()
    val availableFolders by viewModel.availableFolders.collectAsState()
    val lastPages by libraryViewModel.lastPages.collectAsState()

    var isSearchFieldFocused by remember { mutableStateOf(false) }
    var showFilterSheet by rememberSaveable { mutableStateOf(false) }
    var showStatus by rememberSaveable { mutableStateOf(false) }
    if (showStatus) {
        IndexStatusSheet(
            viewModel = libraryViewModel,
            onAddFolder = onAddFolder,
            onOpenDocument = { doc -> onResultClick(doc.uri, savedPageOf(doc, lastPages), doc.filename, "", 0) },
            onDismiss = { showStatus = false },
        )
    }

    // Keep-access from an expired external recents row: single-file
    // ACTION_OPEN_DOCUMENT re-pick pre-aimed at the document's containing
    // folder; the result routes through KeepExternalAccessUseCase (in the
    // ViewModel) and a success opens the resulting URI. The target survives
    // process death under the picker via rememberSaveable.
    // @spec SEARCH-UI-012
    var keepAccessTarget by rememberSaveable { mutableStateOf<String?>(null) }
    val keepAccessLauncher = rememberLauncherForActivityResult(
        remember {
            object : ActivityResultContracts.OpenDocument() {
                override fun createIntent(context: Context, input: Array<String>): Intent =
                    super.createIntent(context, input).apply {
                        keepAccessTarget
                            ?.let { ExternalAccessPickerTargets.containingFolderInitialUri(it) }
                            ?.let { putExtra(DocumentsContract.EXTRA_INITIAL_URI, Uri.parse(it)) }
                    }
            }
        }
    ) { picked: Uri? ->
        val target = keepAccessTarget
        keepAccessTarget = null
        if (picked != null && target != null) viewModel.onKeepAccessPicked(target, picked)
    }

    val keepAccessContext = LocalContext.current
    LaunchedEffect(Unit) {
        viewModel.keepAccessOutcomes.collect { outcome ->
            when (outcome) {
                is SearchViewModel.KeepAccessOutcome.Open ->
                    onResultClick(outcome.uri, 0, outcome.displayName, "", 0)
                is SearchViewModel.KeepAccessOutcome.Failed ->
                    Toast.makeText(keepAccessContext, outcome.message, Toast.LENGTH_LONG).show()
            }
        }
    }

    // Live external-row taps after the readability probe: still readable opens
    // as before; a dead transient grant goes straight to the keep-file picker
    // (with one line of context) instead of a doomed viewer open.
    // @spec SEARCH-UI-014
    LaunchedEffect(Unit) {
        viewModel.externalTaps.collect { tap ->
            when (tap) {
                is SearchViewModel.ExternalTap.Open ->
                    onResultClick(tap.uri, 0, tap.displayName, "", 0)
                is SearchViewModel.ExternalTap.NeedsKeepAccess -> {
                    // With the keep-access surface switched off, the probe
                    // still saves the doomed open — the explanation is
                    // the whole outcome.
                    // @spec LIB-EXT-021
                    if (com.lumen.app.domain.model.ExternalAccessFeature.OFFERS_ENABLED) {
                        Toast.makeText(
                            keepAccessContext,
                            "Access expired — pick the file to restore it",
                            Toast.LENGTH_SHORT,
                        ).show()
                        keepAccessTarget = tap.uri
                        runCatching { keepAccessLauncher.launch(arrayOf("application/pdf")) }
                            .onFailure { keepAccessTarget = null }
                    } else {
                        Toast.makeText(
                            keepAccessContext,
                            "Access expired — reopen it from the app it came from",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            }
        }
    }

    // Launcher hand-off (shortcut, widget, "Search in Lumen"): applied by the screen that is
    // shown. A Lumen behind another app keeps its own search, because its screen does not
    // run and finds the request stale on return. The handled id survives turning the phone.
    // An empty query means "ready to type".
    // @spec SEARCH-UI-008
    val searchFieldFocusRequester = remember { FocusRequester() }
    val pendingSearch by PendingSearch.request.collectAsState()
    var handledSearchId by rememberSaveable { mutableStateOf(0L) }
    LaunchedEffect(pendingSearch?.id) {
        val request = pendingSearch ?: return@LaunchedEffect
        if (request.id == handledSearchId || !PendingSearch.isFresh(request)) return@LaunchedEffect
        handledSearchId = request.id
        showFilterSheet = false
        showStatus = false
        libraryViewModel.hideDocumentDetail()
        viewModel.query.value = request.query
        searchFieldFocusRequester.requestFocus()
    }

    val showHistory = isSearchFieldFocused && query.isBlank() && searchHistory.isNotEmpty()
    val activeFilterCount = (if (filters.folderIds.isNotEmpty()) 1 else 0) +
        (if (filters.ocrOnly) 1 else 0) +
        (if (filters.sortOrder != SortOrder.RELEVANCE) 1 else 0) +
        (if (filters.indexedWithin != IndexedWithin.ANY_TIME) 1 else 0)

    // Back leaves the search first, then the screen.
    // @spec SEARCH-UI-019
    val focusManager = LocalFocusManager.current
    BackHandler(enabled = query.isNotEmpty() || showHistory) {
        viewModel.query.value = ""
        focusManager.clearFocus()
    }

    if (showFilterSheet) {
        SearchFilterSheet(
            filters = filters,
            availableFolders = availableFolders,
            onFiltersChange = { viewModel.filters.value = it },
            onDismiss = { showFilterSheet = false },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            // The window is edge to edge, so the keyboard does not shrink it.
            // @spec SEARCH-UI-017
            .imePadding()
    ) {
        SearchHeader(
            query = query,
            indexedCount = indexedCount,
            activeFilterCount = activeFilterCount,
            lantern = lantern,
            progress = { progress.value },
            focusRequester = searchFieldFocusRequester,
            onQueryChange = { viewModel.query.value = it },
            onClearQuery = { viewModel.query.value = "" },
            onFocusChange = { isSearchFieldFocused = it },
            onFilterClick = { showFilterSheet = true },
            onLogoClick = { showStatus = true },
        )

        ActiveFiltersRow(
            filters = filters,
            availableFolders = availableFolders,
            onRemoveFolder = { folderId ->
                viewModel.filters.value = filters.copy(folderIds = filters.folderIds - folderId)
            },
            onToggleOcrOnly = {
                viewModel.filters.value = filters.copy(ocrOnly = !filters.ocrOnly)
            },
            onResetSort = {
                viewModel.filters.value = filters.copy(sortOrder = SortOrder.RELEVANCE)
            },
            onResetIndexedWithin = {
                viewModel.filters.value = filters.copy(indexedWithin = IndexedWithin.ANY_TIME)
            },
            onClearAll = { viewModel.filters.value = SearchFilters() },
        )

        if (isIndexing) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.primaryContainer)
                    // @spec SEARCH-STAT-007
                    .clickable(role = Role.Button) { showStatus = true }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // On a primaryContainer surface the bar must be onPrimaryContainer —
                // primary IS the container color in both schemes, so a primary-colored
                // bar renders invisible (green on green). Same pairing the label uses.
                LinearProgressIndicator(
                    modifier = Modifier.weight(1f),
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    trackColor = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.25f),
                )
                Text(indexingText(progress.value), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
            }
        } else if (isPaused) {
            // A forgotten pause would silently keep new PDFs out of the search.
            // @spec SEARCH-STAT-004
            Text(
                "Reading is paused",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.primaryContainer)
                    .clickable(role = Role.Button) { showStatus = true }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
            )
        }

        Box(modifier = Modifier.fillMaxSize()) {
            when {
                showHistory -> SearchHistoryList(
                    history = searchHistory,
                    onSelect = { viewModel.query.value = it },
                    onRemove = { viewModel.removeHistoryItem(it) },
                    onClearAll = { viewModel.clearHistory() },
                )
                // A query not worth searching (one letter, pure punctuation) is an
                // empty query from the index's point of view — idle home, not
                // stale results or a misleading "no results".
                // @spec SEARCH-QRY-003, SEARCH-QRY-005
                !FtsQuerySanitizer.canSearch(query) ->
                    SearchEmptyState(
                    indexedCount = indexedCount,
                    recentSearches = searchHistory,
                    recentDocuments = recentDocuments,
                    expiredKeepFile = expiredKeepFile,
                    onSelectRecentSearch = { viewModel.query.value = it },
                    // @spec SEARCH-UI-015
                    onOpenRecent = { uri, name, page -> onResultClick(uri, page, name, "", 0) },
                    // @spec SEARCH-UI-014
                    onOpenExternalRecent = { uri, name, persisted ->
                        viewModel.onExternalRecentTap(uri, name, persisted)
                    },
                    // @spec SEARCH-UI-012
                    onKeepAccessRequest = { docUri ->
                        keepAccessTarget = docUri
                        keepAccessLauncher.launch(arrayOf("application/pdf"))
                    },
                    // @spec SEARCH-UI-013
                    onRemoveExternalRecent = { viewModel.removeExternalRecent(it) },
                    onOpenLibrary = onOpenLibrary,
                    customTitles = customTitles,
                    lastPages = lastPages,
                    showNoIndexPrompt = showNoIndexPrompt,
                    hasFolders = availableFolders.isNotEmpty(),
                    isIndexing = isIndexing,
                    onIndexNow = { libraryViewModel.indexNow() },
                    extraContent = extraIdleContent,
                    listState = idleListState,
                    isReady = isIdleContentLoaded,
                )
                searchFailed -> SearchErrorState()
                // Keep stale results visible while a refinement is in flight; the
                // skeleton is only for searches with nothing to show yet.
                isSearching && results.isEmpty() && someWords.isEmpty() -> SkeletonResultList()
                results.isEmpty() && someWords.isEmpty() -> NoResultsState(
                    query = query,
                    // An order hides nothing.
                    hasActiveFilters = filters.copy(sortOrder = SortOrder.RELEVANCE) != SearchFilters(),
                    isIndexing = isIndexing,
                    // In the merged layout the library is this screen; the keyboard would keep
                    // the recent searches in front of it.
                    // @spec NAV-007
                    onOpenLibrary = { focusManager.clearFocus(); onOpenLibrary() },
                    onClearQuery = { viewModel.query.value = "" },
                    onClearFilters = { viewModel.filters.value = SearchFilters() },
                )
                else -> ResultList(
                    query = shownQuery,
                    listState = listState,
                    results = results,
                    someWords = someWords,
                    isTruncated = isTruncated,
                    isIndexing = isIndexing,
                    // @spec LIB-REN-007
                    onResultDetails = { result ->
                        libraryViewModel.showDocumentDetailByUri(result.uri)
                    },
                    onResultClick = { result ->
                        viewModel.onResultSelected(shownQuery)
                        // Filename and note matches have no in-text occurrence —
                        // opening with a keyword would make the viewer hunt for a
                        // phantom highlight (a note's words may not be on the page).
                        // A note row still opens at the bookmark's page.
                        // @spec SEARCH-NOTE-004
                        val inText = !result.isFilenameMatch && !result.isNoteMatch
                        // The words a page lacks would leave the search inside it empty.
                        // @spec SEARCH-SOME-005
                        val keyword = if (inText) result.someWords?.found ?: shownQuery else ""
                        val occurrence = if (inText) result.occurrenceOnPage else 0
                        onResultClick(result.uri, result.pageNumber, result.filename, keyword, occurrence)
                    },
                )
            }
        }
    }
}

@Composable
private fun SearchHeader(
    query: String,
    indexedCount: Int?,
    activeFilterCount: Int,
    lantern: LanternLook,
    progress: () -> Pair<Int, Int>?,
    focusRequester: FocusRequester,
    onQueryChange: (String) -> Unit,
    onClearQuery: () -> Unit,
    onFocusChange: (Boolean) -> Unit,
    onFilterClick: () -> Unit,
    onLogoClick: () -> Unit,
) {
    val focusManager = LocalFocusManager.current
    var fieldValue by rememberTextFieldValue(query)
    Column(modifier = Modifier.background(MaterialTheme.colorScheme.background)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 9.dp, top = 7.dp, bottom = 7.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Lumen",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground,
            )
            StatusLogo(lantern, progress, onClick = onLogoClick)
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .shadow(8.dp, RoundedCornerShape(28.dp)),
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 2.dp,
            ) {
                TextField(
                    value = fieldValue,
                    onValueChange = {
                        fieldValue = it
                        onQueryChange(it.text)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(28.dp))
                        .focusRequester(focusRequester)
                        .onFocusChanged { onFocusChange(it.isFocused) },
                    placeholder = { Text("Search your PDFs…") },
                    leadingIcon = {
                        Icon(
                            Icons.Default.Search,
                            contentDescription = null,
                            tint = if (query.isNotEmpty()) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    trailingIcon = if (query.isNotEmpty()) {
                        {
                            IconButton(onClick = onClearQuery) {
                                Icon(Icons.Default.Clear, contentDescription = "Clear search", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    } else null,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent,
                        disabledIndicatorColor = Color.Transparent,
                    ),
                )
            }
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .border(
                        width = if (activeFilterCount > 0) 1.dp else 0.dp,
                        color = if (activeFilterCount > 0) MaterialTheme.colorScheme.secondary.copy(alpha = 0.55f) else Color.Transparent,
                        shape = RoundedCornerShape(12.dp),
                    )
                    .clickable(onClick = onFilterClick),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Default.FilterList,
                    contentDescription = "Filters",
                    tint = if (activeFilterCount > 0) MaterialTheme.colorScheme.secondary
                           else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
                if (activeFilterCount > 0) {
                    Box(
                        modifier = Modifier
                            .size(14.dp)
                            .background(MaterialTheme.colorScheme.secondary, CircleShape)
                            .align(Alignment.TopEnd)
                            .padding(end = 2.dp, top = 2.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = activeFilterCount.toString(),
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 8.sp),
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSecondary,
                        )
                    }
                }
            }
        }

        // Steady-state copy in the interface font: "ready", never an implied
        // activity; the privacy promise in plain words, never "offline".
        // Makes room for the results while there is a search.
        // @spec SEARCH-UI-001, SEARCH-UI-002, SEARCH-UI-020
        if (indexedCount != null && indexedCount > 0 && query.isBlank()) {
            Text(
                text = "${quantity(indexedCount, "PDF")} ready · everything stays on this device",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
            )
        } else {
            Spacer(Modifier.height(8.dp))
        }

        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun SearchHistoryList(
    history: List<String>,
    onSelect: (String) -> Unit,
    onRemove: (String) -> Unit,
    onClearAll: () -> Unit,
) {
    LazyColumn(modifier = Modifier.fillMaxSize()) {
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Recent",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    "Clear all",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable(onClick = onClearAll),
                )
            }
        }
        items(history, key = { it }) { item ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onSelect(item) }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Default.History, contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(12.dp))
                Text(item, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                IconButton(onClick = { onRemove(item) }, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Default.Clear, contentDescription = "Remove", modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
        }
    }
}

@Composable
private fun SkeletonResultList() {
    val infiniteTransition = rememberInfiniteTransition(label = "shimmer")
    val alpha by infiniteTransition.animateFloat(
        initialValue = 0.25f,
        targetValue = 0.55f,
        animationSpec = infiniteRepeatable(tween(750), RepeatMode.Reverse),
        label = "alpha",
    )
    val shimmerColor = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha)

    LazyColumn(modifier = Modifier.fillMaxSize()) {
        items(7) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 13.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Box(modifier = Modifier.fillMaxWidth(0.55f).height(14.dp).background(shimmerColor, RoundedCornerShape(4.dp)))
                    Box(modifier = Modifier.width(40.dp).height(14.dp).background(shimmerColor, RoundedCornerShape(4.dp)))
                }
                Spacer(Modifier.height(8.dp))
                Box(modifier = Modifier.fillMaxWidth().height(11.dp).background(shimmerColor, RoundedCornerShape(4.dp)))
                Spacer(Modifier.height(5.dp))
                Box(modifier = Modifier.fillMaxWidth(0.75f).height(11.dp).background(shimmerColor, RoundedCornerShape(4.dp)))
                Spacer(Modifier.height(5.dp))
                Box(modifier = Modifier.fillMaxWidth(0.4f).height(10.dp).background(shimmerColor, RoundedCornerShape(4.dp)))
            }
            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
        }
    }
}

private const val COLLAPSED_PAGE_ROWS = 3

private data class DocGroup(
    val docId: Long,
    val pages: List<SearchResult>,
)

private sealed interface ResultListEntry {
    // LazyColumn key — Long lineIds for rows, prefixed strings for synthetic items,
    // so the two namespaces can never collide.
    val key: Any

    data class FileMatch(val result: SearchResult) : ResultListEntry {
        override val key: Any get() = result.lineId
    }

    data class DocHeader(val group: DocGroup) : ResultListEntry {
        override val key: Any get() = "doc-${group.docId}"
    }

    data class PageRow(val result: SearchResult, val isLastInCard: Boolean) : ResultListEntry {
        override val key: Any get() = result.lineId
    }

    data class ExpandToggle(
        val docId: Long,
        val listedPages: Int,
        val matchingPages: Int,
        val expanded: Boolean,
    ) : ResultListEntry {
        override val key: Any get() = "toggle-$docId"
    }
}

// Groups content results by document in order of first appearance (preserving the
// relevance ranking); filename matches stay standalone rows at their original position.
private fun buildResultEntries(
    results: List<SearchResult>,
    expandedDocIds: Set<Long>,
): List<ResultListEntry> {
    val entries = mutableListOf<ResultListEntry>()
    val grouped = LinkedHashMap<Long, MutableList<SearchResult>>()
    for (result in results) {
        if (result.isFilenameMatch) {
            entries.add(ResultListEntry.FileMatch(result))
        } else {
            grouped.getOrPut(result.docId) { mutableListOf() }.add(result)
        }
    }
    for ((docId, pages) in grouped) {
        entries.add(ResultListEntry.DocHeader(DocGroup(docId, pages)))
        val needsToggle = pages.size > COLLAPSED_PAGE_ROWS
        val expanded = docId in expandedDocIds
        val visible = if (needsToggle && !expanded) pages.take(COLLAPSED_PAGE_ROWS) else pages
        visible.forEachIndexed { i, page ->
            entries.add(ResultListEntry.PageRow(page, isLastInCard = !needsToggle && i == visible.lastIndex))
        }
        if (needsToggle) {
            // A note is a row of its own beside the pages.
            val matching = pages.maxOf { it.docPageCount } + pages.count { it.isNoteMatch }
            entries.add(ResultListEntry.ExpandToggle(docId, pages.size, matching, expanded))
        }
    }
    return entries
}

@Composable
internal fun ResultList(
    query: String,
    listState: LazyListState,
    results: List<SearchResult>,
    someWords: List<SearchResult>,
    isTruncated: Boolean,
    isIndexing: Boolean,
    onResultClick: (SearchResult) -> Unit,
    onResultDetails: (SearchResult) -> Unit = {},
) {
    // @spec SEARCH-UI-021
    // @spec SEARCH-SOME-003
    val label = when {
        isTruncated -> "First ${results.size} results"
        results.isNotEmpty() -> quantity(results.size, "result")
        isIndexing -> "No page has all these words yet. Lumen is still reading your PDFs."
        else -> "No page has all these words"
    }
    val nearMisses = remember(results, someWords) {
        // A result that arrives meanwhile leaves the pages with some of the words.
        val listed = results.mapTo(HashSet()) { it.lineId }
        someWords.filter { it.lineId !in listed }
    }
    // List<Long> rather than Set: autoSaver can round-trip it through the Bundle.
    // @spec SEARCH-UI-031
    var expandedDocIds by rememberSaveable(query) { mutableStateOf(listOf<Long>()) }
    val entries = remember(results, expandedDocIds) {
        buildResultEntries(results, expandedDocIds.toSet())
    }

    LazyColumn(modifier = Modifier.fillMaxSize(), state = listState) {
        item(key = "results-count") {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            )
        }
        itemsIndexed(entries, key = { _, entry -> entry.key }) { index, entry ->
            // Cap the stagger: an uncapped index * 20ms left rows scrolled to from
            // deep in the list invisible for seconds after they composed.
            val delay = index.coerceAtMost(10) * 20
            androidx.compose.animation.AnimatedVisibility(
                visible = true,
                enter = fadeIn(animationSpec = tween(220, delayMillis = delay)) +
                    slideInHorizontally(animationSpec = tween(220, delayMillis = delay), initialOffsetX = { it / 4 }),
            ) {
                when (entry) {
                    is ResultListEntry.FileMatch -> ResultRow(
                        query = query,
                        result = entry.result,
                        onClick = { onResultClick(entry.result) },
                        onDetails = { onResultDetails(entry.result) },
                    )
                    is ResultListEntry.DocHeader -> DocumentGroupHeader(
                        group = entry.group,
                        onClick = { onResultClick(entry.group.pages.first()) },
                    )
                    is ResultListEntry.PageRow -> PageMatchRow(
                        query = query,
                        result = entry.result,
                        isLastInCard = entry.isLastInCard,
                        onClick = { onResultClick(entry.result) },
                        onDetails = { onResultDetails(entry.result) },
                    )
                    is ResultListEntry.ExpandToggle -> ExpandToggleRow(
                        expanded = entry.expanded,
                        listedPages = entry.listedPages,
                        matchingPages = entry.matchingPages,
                        onToggle = {
                            expandedDocIds = if (entry.docId in expandedDocIds) {
                                // The rows on screen go away, and the list would stay at their number:
                                // far down in other PDFs. The first item is the count line.
                                val header = entries.indexOfFirst { it.key == "doc-${entry.docId}" } + 1
                                if (header < listState.firstVisibleItemIndex) listState.requestScrollToItem(header)
                                expandedDocIds - entry.docId
                            } else {
                                expandedDocIds + entry.docId
                            }
                        },
                    )
                }
            }
        }
        // @spec SEARCH-SOME-003
        if (nearMisses.isNotEmpty()) {
            item(key = "some-words") {
                Text(
                    text = "Pages with some of your words",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier
                        .padding(start = 16.dp, end = 16.dp, top = if (results.isEmpty()) 0.dp else 20.dp, bottom = 4.dp)
                        .semantics { heading() },
                )
            }
            // Their own keys: the same PDF can have a card above.
            items(nearMisses, key = { "some-${it.lineId}" }) { result ->
                ResultRow(
                    query = query,
                    result = result,
                    onClick = { onResultClick(result) },
                    onDetails = { onResultDetails(result) },
                )
            }
        }
        if (isTruncated) {
            item(key = "truncated-footer") {
                Text(
                    text = "Showing first ${results.size} results, try a more specific query",
                    style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }
        }
    }
}

@Composable
private fun DocumentGroupHeader(
    group: DocGroup,
    onClick: () -> Unit,
) {
    val first = group.pages.first()
    // @spec SEARCH-CNT-003
    val totalHits = group.pages.maxOf { it.docHitCount }
    val matchesLabel = when {
        totalHits == 1 -> "1 match"
        totalHits > 1 -> "$totalHits matches"
        group.pages.size == 1 -> "1 page"
        else -> "${group.pages.size} pages"
    }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 6.dp),
        shape = RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp),
        tonalElevation = 2.dp,
        color = MaterialTheme.colorScheme.surface,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(width = 48.dp, height = 64.dp)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp)),
                contentAlignment = Alignment.Center,
            ) {
                PdfThumbnail(
                    uriString = first.uri,
                    pageIndex = first.pageNumber,
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(RoundedCornerShape(8.dp)),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    // @spec SEARCH-UI-006
                    text = first.displayTitle,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (first.displayTitle != first.filename) {
                    Text(
                        // @spec LIB-TTL-003
                        text = first.filename,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.MiddleEllipsis,
                    )
                }
                if (first.folderName.isNotEmpty()) {
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = first.folderName,
                        style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.height(6.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = matchesLabel,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier
                            .background(MaterialTheme.colorScheme.secondary.copy(alpha = 0.12f), RoundedCornerShape(4.dp))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                    if (group.pages.any { it.isOcr }) {
                        Text(
                            text = "OCR",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(4.dp))
                                .padding(horizontal = 5.dp, vertical = 2.dp),
                        )
                    }
                    // @spec SEARCH-NOTE-004
                    if (group.pages.any { it.isNoteMatch }) {
                        NoteBadge()
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PageMatchRow(
    query: String,
    result: SearchResult,
    isLastInCard: Boolean,
    onClick: () -> Unit,
    onDetails: (() -> Unit)? = null,
) {
    val haptic = LocalHapticFeedback.current
    var showMenu by remember { mutableStateOf(false) }

    Box {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 12.dp, bottom = if (isLastInCard) 6.dp else 0.dp),
            shape = if (isLastInCard) {
                RoundedCornerShape(bottomStart = 14.dp, bottomEnd = 14.dp)
            } else {
                RoundedCornerShape(0.dp)
            },
            tonalElevation = 2.dp,
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column {
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 12.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .combinedClickable(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onClick()
                            },
                            onLongClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                showMenu = true
                            },
                        )
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "p. ${result.pageNumber + 1}",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier
                            .background(MaterialTheme.colorScheme.secondary.copy(alpha = 0.12f), RoundedCornerShape(4.dp))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                    // The snippet is the user's own bookmark note, not page text.
                    // @spec SEARCH-NOTE-004
                    if (result.isNoteMatch) {
                        NoteBadge()
                    }
                    Text(
                        text = buildHighlightedSnippet(
                            snippet = result.snippet,
                            highlights = result.snippetHighlights,
                            highlightColor = AmberAccent.copy(alpha = 0.35f),
                            highlightTextColor = MaterialTheme.colorScheme.onBackground,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        lineHeight = 19.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        // With very large text two lines end before the match.
                        // @spec SEARCH-SNIP-005
                        maxLines = if (LocalDensity.current.fontScale >= 1.5f) 4 else 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (result.hitCount > 1) {
                        Text(
                            text = "×${result.hitCount}",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(4.dp))
                                .padding(horizontal = 5.dp, vertical = 2.dp),
                        )
                    }
                }
            }
        }

        SnippetContextMenu(
            result = result,
            expanded = showMenu,
            onDismiss = { showMenu = false },
            onOpen = onClick,
            onDetails = onDetails,
        )
    }
}

@Composable
private fun ExpandToggleRow(
    expanded: Boolean,
    listedPages: Int,
    matchingPages: Int,
    onToggle: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, bottom = 6.dp),
        shape = RoundedCornerShape(bottomStart = 14.dp, bottomEnd = 14.dp),
        tonalElevation = 2.dp,
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column {
            HorizontalDivider(
                modifier = Modifier.padding(horizontal = 12.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
            )
            Text(
                // @spec SEARCH-CNT-003
                text = when {
                    expanded -> "Show fewer pages"
                    matchingPages > listedPages -> "Show $listedPages of $matchingPages pages"
                    else -> "Show all $listedPages pages"
                },
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggle)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            )
        }
    }
}

// The OCR chip's visual, badging rows whose match lives in a bookmark note
// rather than page content.
// @spec SEARCH-NOTE-004
@Composable
private fun NoteBadge() {
    Text(
        text = "note",
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Bold,
        letterSpacing = 0.5.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(4.dp))
            .padding(horizontal = 5.dp, vertical = 2.dp),
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ResultRow(
    query: String,
    result: SearchResult,
    onClick: () -> Unit = {},
    onDetails: (() -> Unit)? = null,
) {
    val haptic = LocalHapticFeedback.current
    var showMenu by remember { mutableStateOf(false) }

    Box {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            shape = RoundedCornerShape(14.dp),
            tonalElevation = 2.dp,
            color = MaterialTheme.colorScheme.surface,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .combinedClickable(
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onClick()
                        },
                        onLongClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            showMenu = true
                        },
                    )
                    .padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(width = 48.dp, height = 64.dp)
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    PdfThumbnail(
                        uriString = result.uri,
                        pageIndex = result.pageNumber,
                        modifier = Modifier
                            .fillMaxSize()
                            .clip(RoundedCornerShape(8.dp)),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            // @spec SEARCH-UI-006
                            text = result.displayTitle,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onBackground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = if (result.isFilenameMatch) "name" else "p. ${result.pageNumber + 1}",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier
                                .padding(start = 8.dp)
                                .background(MaterialTheme.colorScheme.secondary.copy(alpha = 0.12f), RoundedCornerShape(4.dp))
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }

                    // The file may be called something else than the title above.
                    // @spec SEARCH-UI-022
                    if (result.displayTitle != result.filename) {
                        Text(
                            text = result.filename,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.MiddleEllipsis,
                        )
                    }

                    Spacer(Modifier.height(4.dp))

                    Text(
                        text = if (result.isFilenameMatch) {
                            androidx.compose.ui.text.AnnotatedString(result.snippet)
                        } else {
                            buildHighlightedSnippet(
                                snippet = result.snippet,
                                highlights = result.snippetHighlights,
                                highlightColor = AmberAccent.copy(alpha = 0.35f),
                                highlightTextColor = MaterialTheme.colorScheme.onBackground,
                            )
                        },
                        style = MaterialTheme.typography.bodySmall,
                        lineHeight = 19.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )

                    // @spec SEARCH-SOME-003
                    result.someWords?.missing?.takeIf { it.isNotEmpty() }?.let { missing ->
                        Spacer(Modifier.height(3.dp))
                        Text(
                            text = "Missing: ${missing.joinToString(", ")}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    if (result.folderName.isNotEmpty()) {
                        Spacer(Modifier.height(3.dp))
                        Text(
                            text = result.folderName,
                            style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.sp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    if (result.isOcr) {
                        Spacer(Modifier.height(5.dp))
                        Text(
                            text = "OCR",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(4.dp))
                                .padding(horizontal = 5.dp, vertical = 2.dp),
                        )
                    }
                    // @spec SEARCH-NOTE-004
                    if (result.isNoteMatch) {
                        Spacer(Modifier.height(5.dp))
                        NoteBadge()
                    }
                }
            }
        }

        SnippetContextMenu(
            result = result,
            expanded = showMenu,
            onDismiss = { showMenu = false },
            onOpen = onClick,
            onDetails = onDetails,
        )
    }
}

// Long-press menu on every search result row — one definition, so it holds on
// the dedicated Search screen and the merged Documents screen alike.
// @spec SEARCH-UI-009
@Composable
private fun SnippetContextMenu(
    result: SearchResult,
    expanded: Boolean,
    onDismiss: () -> Unit,
    onOpen: () -> Unit,
    onDetails: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
    ) {
        DropdownMenuItem(
            text = { Text(if (result.isFilenameMatch) "Open" else "Open at page ${result.pageNumber + 1}") },
            leadingIcon = { Icon(Icons.AutoMirrored.Filled.OpenInNew, null, modifier = Modifier.size(18.dp)) },
            onClick = {
                onDismiss()
                onOpen()
            },
        )
        if (onDetails != null) {
            // Opens the shared document detail sheet (rename lives there).
            // @spec LIB-REN-007
            DropdownMenuItem(
                text = { Text("Details") },
                leadingIcon = { Icon(Icons.Default.Info, null, modifier = Modifier.size(18.dp)) },
                onClick = {
                    onDismiss()
                    onDetails()
                },
            )
        }
        // A file name match has no text of the PDF to copy.
        // @spec SEARCH-UI-022
        if (result.isFilenameMatch) return@DropdownMenu
        DropdownMenuItem(
            text = { Text("Copy snippet") },
            leadingIcon = { Icon(Icons.Default.ContentCopy, null, modifier = Modifier.size(18.dp)) },
            onClick = {
                onDismiss()
                // Plain snippet text, verbatim — the highlight styling is
                // render-only markup (SEARCH-SNIP-002).
                // @spec SEARCH-UI-009
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Lumen snippet", result.snippet))
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    Toast.makeText(context, "Snippet copied", Toast.LENGTH_SHORT).show()
                }
            },
        )
        DropdownMenuItem(
            text = { Text("Share snippet") },
            leadingIcon = { Icon(Icons.Default.Share, null, modifier = Modifier.size(18.dp)) },
            onClick = {
                onDismiss()
                // Quoted snippet + attribution, so the pasted text stays
                // self-identifying wherever it lands.
                // @spec SEARCH-UI-006, SEARCH-UI-010
                val text = "“${result.snippet}”\n— ${result.displayTitle}, p. ${result.pageNumber + 1}"
                context.startActivity(
                    Intent.createChooser(
                        Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, text)
                        },
                        "Share snippet"
                    )
                )
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun SearchFilterSheet(
    filters: SearchFilters,
    availableFolders: Set<android.net.Uri>,
    onFiltersChange: (SearchFilters) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Search filters", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                TextButton(
                    onClick = { onFiltersChange(SearchFilters()) },
                    enabled = filters != SearchFilters(),
                ) {
                    Text("Reset", fontWeight = FontWeight.SemiBold)
                }
            }

            if (availableFolders.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Folder", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        availableFolders.forEach { uri ->
                            val folderId = folderIdFromTreeUri(uri)
                            val label = folderDisplayName(uri)
                            FilterChip(
                                selected = folderId in filters.folderIds,
                                onClick = {
                                    val newSet = filters.folderIds.toMutableSet()
                                    if (folderId in newSet) newSet.remove(folderId) else newSet.add(folderId)
                                    onFiltersChange(filters.copy(folderIds = newSet))
                                },
                                label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            )
                        }
                    }
                }
            }

            HorizontalDivider()

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Indexed", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    IndexedWithin.entries.forEach { option ->
                        FilterChip(
                            selected = filters.indexedWithin == option,
                            onClick = { onFiltersChange(filters.copy(indexedWithin = option)) },
                            label = { Text(option.displayName) },
                        )
                    }
                }
            }

            HorizontalDivider()

            // @spec SEARCH-A11Y-001
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .toggleable(filters.ocrOnly, role = Role.Switch) { onFiltersChange(filters.copy(ocrOnly = it)) },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("OCR results only", style = MaterialTheme.typography.bodyMedium)
                    Text("Show only scanned pages", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = filters.ocrOnly, onCheckedChange = null)
            }

            HorizontalDivider()

            Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Sort by", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                SortOrder.entries.forEach { order ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .selectable(filters.sortOrder == order, role = Role.RadioButton) {
                                onFiltersChange(filters.copy(sortOrder = order))
                            },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = filters.sortOrder == order, onClick = null)
                        Spacer(Modifier.width(12.dp))
                        Text(order.displayName, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }

        }
    }
}

internal fun folderIdFromTreeUri(uri: Uri): String =
    runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrDefault(uri.toString())

private fun folderLabel(folderId: String, availableFolders: Set<Uri>): String =
    availableFolders.firstOrNull { folderIdFromTreeUri(it) == folderId }
        ?.let { folderDisplayName(it) } ?: folderId

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ActiveFiltersRow(
    filters: SearchFilters,
    availableFolders: Set<Uri>,
    onRemoveFolder: (String) -> Unit,
    onToggleOcrOnly: () -> Unit,
    onResetSort: () -> Unit,
    onResetIndexedWithin: () -> Unit,
    onClearAll: () -> Unit,
) {
    if (filters == SearchFilters()) return

    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        filters.folderIds.forEach { folderId ->
            FilterChip(
                selected = true,
                onClick = { onRemoveFolder(folderId) },
                label = { Text("Folder: ${folderLabel(folderId, availableFolders)}") },
                leadingIcon = { Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp)) },
            )
        }

        if (filters.ocrOnly) {
            FilterChip(
                selected = true,
                onClick = onToggleOcrOnly,
                label = { Text("OCR only") },
            )
        }

        if (filters.sortOrder != SortOrder.RELEVANCE) {
            FilterChip(
                selected = true,
                onClick = onResetSort,
                label = { Text("Sort: ${filters.sortOrder.displayName}") },
            )
        }

        if (filters.indexedWithin != IndexedWithin.ANY_TIME) {
            FilterChip(
                selected = true,
                onClick = onResetIndexedWithin,
                label = { Text("Indexed: ${filters.indexedWithin.displayName}") },
            )
        }

        FilterChip(
            selected = false,
            onClick = onClearAll,
            label = { Text("Clear all") },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SearchEmptyState(
    indexedCount: Int?,
    recentSearches: List<String>,
    recentDocuments: List<RecentDocument>?,
    expiredKeepFile: Map<String, Boolean>,
    onSelectRecentSearch: (String) -> Unit,
    onOpenRecent: (uri: String, filename: String, page: Int) -> Unit,
    // Live external rows route through the readability probe (SEARCH-UI-014).
    onOpenExternalRecent: (docUri: String, displayName: String, persisted: Boolean) -> Unit,
    onKeepAccessRequest: (docUri: String) -> Unit,
    onRemoveExternalRecent: (docUri: String) -> Unit,
    onOpenLibrary: () -> Unit,
    customTitles: Map<String, String> = emptyMap(),
    lastPages: Map<String, Int> = emptyMap(),
    showNoIndexPrompt: Boolean = true,
    hasFolders: Boolean = false,
    isIndexing: Boolean = false,
    onIndexNow: () -> Unit = {},
    extraContent: (LazyListScope.() -> Unit)? = null,
    listState: LazyListState = rememberLazyListState(),
    isReady: Boolean = true,
) {
    // Not loaded yet — render nothing rather than flashing a message at a user
    // whose library is full.
    if (indexedCount == null || recentDocuments == null || !isReady) {
        Box(modifier = Modifier.fillMaxSize())
        return
    }
    // Nothing indexed yet — keep the original onboarding-style prompt.
    // @spec SEARCH-UI-004
    if (indexedCount == 0 && recentDocuments.isEmpty() && showNoIndexPrompt) {
        if (hasFolders) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                NothingIndexedState(isIndexing = isIndexing, onIndexNow = onIndexNow)
            }
            return
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(96.dp))
            Box(
                modifier = Modifier.size(72.dp).background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(22.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Default.Search, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(26.dp))
            }
            Spacer(Modifier.height(16.dp))
            Text("Nothing indexed yet", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Text(
                "Add a folder of PDFs to start searching offline.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(16.dp))
            Button(onClick = onOpenLibrary) {
                Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.size(8.dp))
                Text("Add a folder")
            }
        }
        return
    }

    // Has content — make the home screen useful: recent searches + recent documents.
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        state = listState,
        contentPadding = PaddingValues(bottom = 24.dp),
    ) {
        if (recentSearches.isNotEmpty()) {
            item {
                Text(
                    // @spec SEARCH-UI-003
                    "Recent searches",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 8.dp),
                )
            }
            item {
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    recentSearches.take(8).forEach { term ->
                        Surface(
                            onClick = { onSelectRecentSearch(term) },
                            shape = RoundedCornerShape(20.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.Default.History, contentDescription = null, modifier = Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                Spacer(Modifier.width(6.dp))
                                Text(term, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }

        if (recentDocuments.isNotEmpty()) {
            item {
                Text(
                    // @spec SEARCH-UI-004, SEARCH-UI-005
                    "Recently opened",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
                )
            }
            items(
                recentDocuments,
                key = { recent ->
                    when (recent) {
                        is RecentDocument.Library -> "lib:${recent.document.id}"
                        is RecentDocument.External -> "ext:${recent.docUri}"
                    }
                },
            ) { recent ->
                when (recent) {
                    is RecentDocument.Library -> {
                        val doc = recent.document
                        RecentDocumentRow(
                            doc = doc,
                            displayTitle = DocumentTitles.displayTitle(customTitles[doc.uri], doc.derivedTitle, doc.filename),
                            progressLabel = lastPageFor(lastPages, doc.uri)
                                ?.let { continueReadingLabel(it, doc.pageCount) },
                            onClick = { onOpenRecent(doc.uri, doc.filename, savedPageOf(doc, lastPages)) },
                        )
                    }
                    // @spec SEARCH-UI-007, SEARCH-UI-011
                    is RecentDocument.External -> ExternalRecentRow(
                        docUri = recent.docUri,
                        displayName = customTitles[recent.docUri] ?: recent.displayName,
                        expired = recent.accessLost,
                        keepFilePickApplies = expiredKeepFile[recent.docUri] == true,
                        // Live rows probe first (SEARCH-UI-014): a transient
                        // grant that died silently must not burn the tap on the
                        // viewer's error screen.
                        onClick = {
                            onOpenExternalRecent(recent.docUri, recent.displayName, recent.persisted)
                        },
                        onKeepAccess = { onKeepAccessRequest(recent.docUri) },
                        onRemove = { onRemoveExternalRecent(recent.docUri) },
                    )
                }
            }
        }

        // @spec SEARCH-UI-023
        if (recentDocuments.isEmpty() && extraContent == null) {
            item(key = "nothing-opened") { NothingOpenedState(onOpenLibrary) }
        }

        // Merged Documents screen: the library body continues the idle surface.
        // @spec NAV-006
        extraContent?.invoke(this)
    }
}

/** The Search page before the first PDF has been opened. */
// @spec SEARCH-UI-023
@Composable
private fun NothingOpenedState(onOpenLibrary: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 56.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier.size(72.dp).background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(22.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Default.Search, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(26.dp))
        }
        Spacer(Modifier.height(16.dp))
        Text("Search inside your PDFs", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        Text(
            "Type a word and Lumen shows the page it's on. PDFs you open will appear here.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(16.dp))
        OutlinedButton(onClick = onOpenLibrary) { Text("Browse library") }
    }
}

@Composable
private fun RecentDocumentRow(
    doc: DocumentEntity,
    displayTitle: String,
    progressLabel: String?,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(width = 36.dp, height = 48.dp)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(6.dp)),
            contentAlignment = Alignment.Center,
        ) {
            PdfThumbnail(
                uriString = doc.uri,
                pageIndex = 0,
                modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(6.dp)),
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                // @spec SEARCH-UI-006
                text = displayTitle,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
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
            Text(
                // Continue-reading framing when a position exists; the plain
                // page count otherwise.
                // @spec LIB-PRG-003, LIB-PLU-001
                text = progressLabel ?: if (doc.pageCount > 0) quantity(doc.pageCount, "page") else "Not indexed",
                style = MaterialTheme.typography.labelSmall,
                color = if (progressLabel != null) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}

/**
 * A recently-opened row for an external VIEW-intent open: stored display name,
 * a "From another app" caption in place of a folder path, best-effort thumbnail
 * (placeholder once the grant has died), opens at page 0.
 *
 * Access-loss honesty: an [expired] row (dead transient grant) renders muted
 * with an honest caption instead of vanishing. When the keep-file re-pick
 * applies, tapping opens the keep-access picker instead of a doomed open
 * attempt; otherwise the tap stays a normal open (the viewer's access-loss
 * surface owns the folder-based escape hatches). Every row is removable via
 * long-press. Reading position is untouched by expiry — it survives for a
 * later successful reopen by design.
 */
// @spec SEARCH-UI-007, SEARCH-UI-011, SEARCH-UI-012, SEARCH-UI-013
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ExternalRecentRow(
    docUri: String,
    displayName: String,
    expired: Boolean = false,
    keepFilePickApplies: Boolean = false,
    caption: String = externalRecentCaption(expired, keepFilePickApplies),
    onClick: () -> Unit,
    onKeepAccess: () -> Unit = {},
    onRemove: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    var showMenu by remember { mutableStateOf(false) }
    val tapAction = externalRecentTapAction(expired, keepFilePickApplies)

    Box {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onClick = {
                        when (tapAction) {
                            ExternalRecentTap.KEEP_ACCESS_PICKER -> onKeepAccess()
                            ExternalRecentTap.OPEN -> onClick()
                        }
                    },
                    onLongClickLabel = "Remove from Lumen",
                    onLongClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        showMenu = true
                    },
                )
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(width = 36.dp, height = 48.dp)
                    .alpha(if (expired) 0.45f else 1f)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(6.dp)),
                contentAlignment = Alignment.Center,
            ) {
                PdfThumbnail(
                    uriString = docUri,
                    pageIndex = 0,
                    modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(6.dp)),
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = if (expired) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onBackground
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = caption,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // @spec SEARCH-UI-013
        DropdownMenu(
            expanded = showMenu,
            onDismissRequest = { showMenu = false },
        ) {
            DropdownMenuItem(
                text = { Text("Remove from Lumen") },
                leadingIcon = { Icon(Icons.Default.Clear, null, modifier = Modifier.size(18.dp)) },
                onClick = {
                    showMenu = false
                    onRemove()
                },
            )
        }
    }
}

@Composable
private fun SearchErrorState() {
    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            "Search failed",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            "Something went wrong while searching the index. Edit the query to try again.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun NoResultsState(
    query: String,
    hasActiveFilters: Boolean,
    isIndexing: Boolean,
    onOpenLibrary: () -> Unit,
    onClearQuery: () -> Unit,
    onClearFilters: () -> Unit,
) {
    Column(
        // Scrolls for when the keyboard leaves too little room for the buttons.
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .size(64.dp)
                .background(MaterialTheme.colorScheme.surfaceVariant, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Default.Search, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.height(10.dp))
        Text("No results for “$query”", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Text(
            // @spec SEARCH-UI-018
            "Lumen looks for pages containing every word. Try fewer words, or use \"quotes\" for an exact phrase. " +
                if (isIndexing) "Lumen is still reading your PDFs. New results appear by themselves."
                else "Also check that the folder is indexed.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (hasActiveFilters) {
            Spacer(Modifier.height(8.dp))
            Text(
                "Filters are active and may be hiding matches.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.secondary,
            )
        }
        Spacer(Modifier.height(16.dp))
        // FlowRow, not Row: with the filter button visible all three can't fit on
        // one line, and a plain Row crushes the last button until its label
        // wraps letter-by-letter.
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
        ) {
            if (hasActiveFilters) {
                OutlinedButton(onClick = onClearFilters) { Text("Clear filters", maxLines = 1) }
            }
            OutlinedButton(onClick = onClearQuery) { Text("Clear search", maxLines = 1) }
            Button(onClick = onOpenLibrary) { Text("Open library", maxLines = 1) }
        }
    }
}

// Styles the plain snippet text from its highlight ranges. The snippet string
// itself carries no markup — copy/share uses it verbatim (SEARCH-SNIP-002).
private fun buildHighlightedSnippet(
    snippet: String,
    highlights: List<IntRange>,
    highlightColor: Color,
    highlightTextColor: Color,
): androidx.compose.ui.text.AnnotatedString = buildAnnotatedString {
    append("“")
    var i = 0
    for (range in highlights) {
        // Ranges arrive merged and disjoint (SEARCH-SNIP-004); clamping the
        // start to the cursor keeps an unmerged overlap from re-emitting text.
        val start = range.first.coerceIn(i, snippet.length)
        val endExclusive = (range.last + 1).coerceIn(start, snippet.length)
        if (start > i) append(snippet.substring(i, start))
        withStyle(SpanStyle(color = highlightTextColor, fontWeight = FontWeight.SemiBold, background = highlightColor)) {
            append(snippet.substring(start, endExclusive))
        }
        i = endExclusive
    }
    if (i < snippet.length) append(snippet.substring(i))
    append("”")
}
