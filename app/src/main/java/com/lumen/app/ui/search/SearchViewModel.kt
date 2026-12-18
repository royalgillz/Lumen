package com.lumen.app.ui.search

import android.content.Context
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.withContext
import android.os.Build
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.lumen.app.data.db.FtsQuerySanitizer
import com.lumen.app.data.db.dao.DocumentDao
import com.lumen.app.data.db.dao.DocumentTitleDao
import com.lumen.app.data.db.dao.ExternalOpenDao
import com.lumen.app.data.fs.ExternalAccessOffers
import com.lumen.app.data.fs.SafRepository
import com.lumen.app.data.repository.SearchRepository
import com.lumen.app.di.ApplicationScope
import com.lumen.app.BuildConfig
import com.lumen.app.domain.model.ExternalOpensGate
import com.lumen.app.domain.model.IndexedWithin
import com.lumen.app.domain.model.ScorerVariant
import com.lumen.app.domain.model.RecentDocument
import com.lumen.app.domain.model.SearchFilters
import com.lumen.app.domain.model.SearchResult
import com.lumen.app.domain.model.SortOrder
import com.lumen.app.domain.model.mergeRecents
import com.lumen.app.domain.usecase.ExternalDocuments
import com.lumen.app.domain.usecase.KeepExternalAccessUseCase
import com.lumen.app.domain.usecase.SearchUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import java.io.IOException

@HiltViewModel
class SearchViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val searchUseCase: SearchUseCase,
    private val documentDao: DocumentDao,
    documentTitleDao: DocumentTitleDao,
    private val externalOpenDao: ExternalOpenDao,
    private val workManager: WorkManager,
    private val safRepository: SafRepository,
    private val keepExternalAccess: KeepExternalAccessUseCase,
    private val externalDocuments: ExternalDocuments,
    // Keep-access and recents-removal write external_opens rows and grants —
    // they must run to completion even when the user leaves the screen
    // mid-round-trip (a cancelled keep-access would leak the taken grant).
    @ApplicationScope private val appScope: CoroutineScope,
    // Android can end the app while a result is open; Back leads to the same search then.
    // @spec SEARCH-UI-028
    private val savedState: SavedStateHandle,
) : ViewModel() {

    val query: MutableStateFlow<String> = savedState.getMutableStateFlow("query", "")
    val filters = MutableStateFlow(
        SearchFilters(
            folderIds = savedState.get<Array<String>>("folders").orEmpty().toSet(),
            indexedWithin = IndexedWithin.valueOf(savedState["within"] ?: IndexedWithin.ANY_TIME.name),
            ocrOnly = savedState["ocr"] ?: false,
            sortOrder = SortOrder.valueOf(savedState["sort"] ?: SortOrder.RELEVANCE.name),
        )
    )

    private val _results = MutableStateFlow<List<SearchResult>>(emptyList())
    val results: StateFlow<List<SearchResult>> = _results

    // Pages with only some of the words, listed below the results.
    // @spec SEARCH-SOME-004
    private val _someWords = MutableStateFlow<List<SearchResult>>(emptyList())
    val someWords: StateFlow<List<SearchResult>> = _someWords

    private val _isSearching = MutableStateFlow(false)
    val isSearching: StateFlow<Boolean> = _isSearching

    private val _isTruncated = MutableStateFlow(false)
    val isTruncated: StateFlow<Boolean> = _isTruncated

    private val _searchFailed = MutableStateFlow(false)
    val searchFailed: StateFlow<Boolean> = _searchFailed

    // The search the shown results answer; the background refresh runs it again.
    private val _shownSearch = MutableStateFlow<Triple<String, SearchFilters, ScorerVariant>?>(null)
    val shownSearch: StateFlow<Triple<String, SearchFilters, ScorerVariant>?> = _shownSearch

    // Null until the first DB emission, so the UI can distinguish "still loading"
    // from a genuinely empty library and not flash the "Nothing indexed" state.
    val indexedCount: StateFlow<Int?> = documentDao.observeIndexedCount()
        .map<Int, Int?> { it }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val isIndexing: StateFlow<Boolean> = workManager
        .getWorkInfosByTagFlow("index")
        .map { infos -> infos.any { it.state == WorkInfo.State.RUNNING } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val searchHistory: StateFlow<List<String>> = safRepository.searchHistory
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    // Recently OPENED documents, surfaced on the Search home screen — user
    // recency, not indexer recency; status-blind by design. Library opens and
    // PDFs from other apps with lasting access merge into one recency-ordered
    // list of 8. Null until it has loaded.
    // @spec SEARCH-UI-004
    val recentDocuments: StateFlow<List<RecentDocument>?> = combine(
        documentDao.observeRecentlyOpened(8),
        externalOpenDao.observeRecent(8),
    ) { library, external -> mergeRecents(library, external) }
        .map<List<RecentDocument>, List<RecentDocument>?> { it }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * docUri → "the keep-file re-pick applies" for the expired (access-lost)
     * external rows currently on the recents list — the fact that turns a row's
     * tap into the keep-access picker instead of a doomed open attempt.
     * Recomputed when the recents list or the library folders change; absent
     * key = normal open. Dismissal is deliberately not consulted: it silences
     * proactive offers, and a tap on an expired row is the user explicitly
     * seeking access.
     */
    // @spec SEARCH-UI-012
    val expiredKeepFile: StateFlow<Map<String, Boolean>> =
        combine(recentDocuments, safRepository.folderUris) { rows, _ -> rows.orEmpty() }
            .map { rows ->
                rows.filterIsInstance<RecentDocument.External>()
                    .filter { it.accessLost }
                    .associate { it.docUri to keepFilePickAppliesFor(it.docUri) }
            }
            // Grant probing (binder) and coverage checks (DataStore) off main.
            .flowOn(Dispatchers.IO)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    private suspend fun keepFilePickAppliesFor(docUri: String): Boolean = runCatching {
        // @spec LIB-EXT-021
        if (!com.lumen.app.domain.model.ExternalAccessFeature.OFFERS_ENABLED) return@runCatching false
        val offer = ExternalAccessOffers.decide(
            docUri = docUri,
            apiLevel = Build.VERSION.SDK_INT,
            hasPersistedGrant = safRepository.hasPersistedRead(Uri.parse(docUri)),
            coveredByLibraryTree = safRepository.anyLiveLibraryTreeCovers(docUri),
            offerDismissed = false,
        )
        keepFilePickApplies(offer)
    }.getOrDefault(false)

    /** Outcome of a keep-access picker round-trip started from a recents row. */
    sealed class KeepAccessOutcome {
        /** Access kept (possibly under a re-keyed or fresh URI) — open it. */
        data class Open(val uri: String, val displayName: String) : KeepAccessOutcome()
        data class Failed(val message: String) : KeepAccessOutcome()
    }

    private val _keepAccessOutcomes = MutableSharedFlow<KeepAccessOutcome>(extraBufferCapacity = 4)
    val keepAccessOutcomes: SharedFlow<KeepAccessOutcome> = _keepAccessOutcomes.asSharedFlow()

    /** Outcome of tapping a LIVE external recents row. */
    sealed class ExternalTap {
        data class Open(val uri: String, val displayName: String) : ExternalTap()
        data class NeedsKeepAccess(val uri: String) : ExternalTap()
    }

    private val _externalTaps = MutableSharedFlow<ExternalTap>(extraBufferCapacity = 4)
    val externalTaps: SharedFlow<ExternalTap> = _externalTaps.asSharedFlow()

    /**
     * A live-looking external row's transient grant may have died silently
     * since its last open. Probe readability first (an fd open, no bytes
     * read) so the tap never burns on the viewer's error screen: a dead grant
     * marks the row expired on the spot and hands back the keep-file picker
     * instead. Persisted rows skip the probe — the held grant is the proof.
     */
    // @spec SEARCH-UI-014
    fun onExternalRecentTap(docUri: String, displayName: String, persisted: Boolean) {
        viewModelScope.launch {
            val readable = persisted || withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openFileDescriptor(Uri.parse(docUri), "r")?.use { }
                    true
                }.getOrDefault(false)
            }
            if (readable) {
                _externalTaps.emit(ExternalTap.Open(docUri, displayName))
            } else {
                // The probe just proved the loss — record it so the row renders
                // expired from now on; app scope + gate like every other
                // external_opens write.
                appScope.launch(Dispatchers.IO) {
                    runCatching {
                        ExternalOpensGate.mutex.withLock { externalOpenDao.markAccessLost(docUri) }
                    }
                }
                _externalTaps.emit(ExternalTap.NeedsKeepAccess(docUri))
            }
        }
    }

    /**
     * ACTION_OPEN_DOCUMENT result of a row-tap keep-access re-pick. The use
     * case owns grant-taking, same/rekey/fresh classification, and the
     * ephemeral index kickoff; every success path resolves to "open this URI".
     * Its two failure messages are distinct by design (grant failure vs
     * post-grant record failure) and surface verbatim.
     */
    // @spec SEARCH-UI-012
    fun onKeepAccessPicked(originalUri: String, picked: Uri) {
        // Application scope: the grant is taken inside the use case, and a
        // navigation away mid-round-trip must not cancel the row writes that
        // make it discoverable (the use case rethrows cancellation by design).
        appScope.launch {
            when (val result = keepExternalAccess(originalUri, picked)) {
                is KeepExternalAccessUseCase.Result.Kept -> emitKeepAccessOpen(result.uri)
                is KeepExternalAccessUseCase.Result.Rekeyed -> emitKeepAccessOpen(result.newUri)
                is KeepExternalAccessUseCase.Result.DifferentDocument -> emitKeepAccessOpen(result.newUri)
                is KeepExternalAccessUseCase.Result.AlreadySearchable -> emitKeepAccessOpen(result.uri)
                is KeepExternalAccessUseCase.Result.Failed ->
                    _keepAccessOutcomes.emit(KeepAccessOutcome.Failed(result.message))
            }
        }
    }

    private suspend fun emitKeepAccessOpen(uri: String) {
        val name = runCatching {
            externalOpenDao.getByUri(uri)?.displayName ?: documentDao.getByUri(uri)?.filename
        }.getOrNull() ?: "PDF"
        _keepAccessOutcomes.emit(KeepAccessOutcome.Open(uri, name))
    }

    /** Long-press removal of an external recents row, and of its searchable text. */
    // @spec SEARCH-UI-013, LIB-EXT-023
    fun removeExternalRecent(docUri: String) {
        appScope.launch(Dispatchers.IO) { runCatching { externalDocuments.remove(docUri) } }
    }

    /** docUri → user rename, for display titles on the recently-opened rows. */
    val customTitles: StateFlow<Map<String, String>> = documentTitleDao.observeAll()
        .map { rows -> rows.associate { it.docUri to it.title } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    val availableFolders: StateFlow<Set<Uri>> = safRepository.folderUris
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    init {
        // A folder that leaves the library takes its filter with it: nothing would match any more.
        // @spec SEARCH-FLT-001
        viewModelScope.launch {
            safRepository.folderUris.collect { uris ->
                val ids = uris.mapTo(HashSet(), ::folderIdFromTreeUri)
                filters.update { it.copy(folderIds = it.folderIds intersect ids) }
            }
        }

        // Restore persisted filter settings (folder filters are kept only while the app is
        // open — they can be stale)
        viewModelScope.launch {
            val ocrOnly = safRepository.savedFilterOcrOnly.first()
            val sortOrderStr = safRepository.savedFilterSortOrder.first()
            val sortOrder = runCatching { SortOrder.valueOf(sortOrderStr) }.getOrDefault(SortOrder.RELEVANCE)
            if (ocrOnly || sortOrder != SortOrder.RELEVANCE) {
                filters.value = filters.value.copy(ocrOnly = ocrOnly, sortOrder = sortOrder)
            }
        }

        // Shimmer turns on immediately while typing, but results are only replaced
        // when the debounced search lands — clearing them per keystroke caused
        // flicker, and combining the eager clear with distinctUntilChanged left the
        // screen stuck on an empty shimmer when a keystroke was reverted within the
        // debounce window (the duplicate emission was suppressed, so nothing ever
        // reset isSearching). No distinctUntilChanged: re-running an identical FTS
        // query is cheap and guarantees the searching flag always resolves.
        // Debug builds may switch the ranking scorer via Settings; release
        // builds always rank with the production default.
        // @spec SEARCH-RANK-007
        // distinctUntilChanged is load-bearing: DataStore's data flow emits on
        // EVERY preferences write (history saves, filter persistence), and an
        // undeduped echo here would re-fire the whole search pipeline on each
        // of them. (The pipeline's own no-distinctUntilChanged rule below is
        // about the combined query tuple, not this source.)
        val scorerVariant = if (BuildConfig.DEBUG) {
            safRepository.debugScorerVariant
                .map { ScorerVariant.fromPref(it) }
                .distinctUntilChanged()
        } else {
            flowOf(ScorerVariant.DEFAULT)
        }

        // A search from before Android ended the app: its place in the list can lie in the lower
        // part, so its first answer brings both parts.
        // @spec SEARCH-UI-028
        val isRestored = query.value.isNotBlank()
        @OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
        combine(query, filters, scorerVariant) { q, f, v -> Triple(q.trim(), f, v) }
            .onEach { (q, _, _) ->
                _isSearching.value = FtsQuerySanitizer.canSearch(q)
                // Editing the query dismisses a previous failure immediately —
                // showing "Search failed" over a query being corrected is noise.
                _searchFailed.value = false
            }
            .debounce(200)
            .transformLatest { search ->
                val outcome = runSearch(search)
                // Pages with all the words never wait for the others; without any, both
                // come together, so the screen does not say "no results" in between.
                // @spec SEARCH-SOME-004
                val found = outcome is SearchOutcome.Success && outcome.output.results.isNotEmpty()
                val inTwoParts = found && !(isRestored && _shownSearch.value == null)
                if (inTwoParts) {
                    // Those of the previous search do not belong below these results.
                    if (search != _shownSearch.value) _someWords.value = emptyList()
                    emit(search to outcome)
                }
                _someWords.value = runSomeWords(search, outcome)
                if (!inTwoParts) emit(search to outcome)
            }
            .onEach { (search, outcome) ->
                _shownSearch.value = search
                show(outcome)
                // A letter typed meanwhile has its own search to come, which ends the loading state.
                if (search.first == query.value.trim() && search.second == filters.value) _isSearching.value = false
            }
            .launchIn(viewModelScope)

        // Shown results follow the library: a renamed file, a removed folder, a
        // document that finished indexing. Apart from the pipeline above, because
        // indexing writes faster than its debounce and would starve the user's own
        // search. Only while a screen shows the results; coming back refreshes once.
        // @spec SEARCH-UI-016
        @OptIn(ExperimentalCoroutinesApi::class)
        _results.subscriptionCount
            .map { it > 0 }
            .distinctUntilChanged()
            .flatMapLatest { shown ->
                val visit = Any()
                if (shown) documentTitleDao.observeSearchSources().map { visit } else emptyFlow()
            }
            .atMostEvery(REFRESH_INTERVAL_MS)
            // Read after the pause, so a large library is not read for every write.
            .map { visit -> visit to documentTitleDao.searchSources() }
            .distinctUntilChanged()
            .onEach { refreshResults() }
            .launchIn(viewModelScope)

        // Persist filter changes, skipping the initial default emission
        filters
            .drop(1)
            .onEach { f ->
                savedState["folders"] = f.folderIds.toTypedArray()
                savedState["within"] = f.indexedWithin.name
                savedState["ocr"] = f.ocrOnly
                savedState["sort"] = f.sortOrder.name
                try {
                    safRepository.saveFilterOcrOnly(f.ocrOnly)
                    safRepository.saveFilterSortOrder(f.sortOrder.name)
                } catch (_: IOException) {
                    // A full disk: the filter applies, it is just not remembered.
                }
            }
            .launchIn(viewModelScope)
    }

    private suspend fun runSearch(search: Triple<String, SearchFilters, ScorerVariant>): SearchOutcome {
        val (q, f, v) = search
        if (!FtsQuerySanitizer.canSearch(q)) return SearchOutcome.Idle
        return try {
            SearchOutcome.Success(searchUseCase(q, f, v))
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            SearchOutcome.Error
        }
    }

    private fun show(outcome: SearchOutcome) {
        when (outcome) {
            SearchOutcome.Idle -> {
                _results.value = emptyList()
                _isTruncated.value = false
                _searchFailed.value = false
            }
            is SearchOutcome.Success -> {
                _results.value = outcome.output.results
                _isTruncated.value = outcome.output.isTruncated
                _searchFailed.value = false
            }
            SearchOutcome.Error -> {
                _results.value = emptyList()
                _isTruncated.value = false
                _searchFailed.value = true
            }
        }
    }

    // Runs the shown search again without a loading state. A search the user has
    // started meanwhile reads the same new data, so its results win; a refresh that
    // fails leaves the list as it is.
    // @spec SEARCH-UI-016
    private suspend fun refreshResults() {
        _isSearching.first { !it }
        val search = _shownSearch.value ?: return
        val outcome = runSearch(search)
        val someWords = runSomeWords(search, outcome)
        if (outcome is SearchOutcome.Success && search === _shownSearch.value && !_isSearching.value) {
            show(outcome)
            _someWords.value = someWords
        }
    }

    private suspend fun runSomeWords(
        search: Triple<String, SearchFilters, ScorerVariant>,
        outcome: SearchOutcome,
    ): List<SearchResult> {
        if (outcome !is SearchOutcome.Success) return emptyList()
        return try {
            searchUseCase.someWords(search.first, search.second, outcome.output)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            emptyList()
        }
    }

    fun onResultSelected(q: String) {
        appScope.launch { safRepository.addToSearchHistory(q.trim()) }
    }

    fun removeHistoryItem(q: String) {
        appScope.launch { safRepository.removeFromSearchHistory(q) }
    }

    fun clearHistory() {
        appScope.launch { safRepository.clearSearchHistory() }
    }

    private sealed class SearchOutcome {
        data object Idle : SearchOutcome()
        data class Success(val output: SearchRepository.Output) : SearchOutcome()
        data object Error : SearchOutcome()
    }

    private companion object {
        const val REFRESH_INTERVAL_MS = 2_000L
    }
}

/** The first value at once, then the newest one at most every [intervalMs]: the last
 *  value of a burst always arrives. */
// @spec SEARCH-UI-016
internal fun <T> Flow<T>.atMostEvery(intervalMs: Long): Flow<T> =
    conflate().transform {
        emit(it)
        delay(intervalMs)
    }
