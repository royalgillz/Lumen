package com.lumen.app.ui.library

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.lumen.app.data.db.dao.BookmarkDao
import com.lumen.app.data.db.dao.DocumentDao
import com.lumen.app.data.db.dao.DocumentTitleDao
import com.lumen.app.data.db.dao.ExternalOpenDao
import com.lumen.app.data.db.dao.FolderStatsRow
import com.lumen.app.data.db.dao.PageDao
import com.lumen.app.data.db.entity.BookmarkEntity
import com.lumen.app.data.db.entity.DocumentEntity
import com.lumen.app.data.db.entity.DocumentTitleEntity
import com.lumen.app.data.db.entity.ExternalOpenEntity
import com.lumen.app.data.fs.PdfScanner
import com.lumen.app.data.fs.SafRepository
import com.lumen.app.data.repository.LibraryRepository
import com.lumen.app.di.ApplicationScope
import com.lumen.app.domain.usecase.AddFolderUseCase
import com.lumen.app.domain.usecase.ExternalDocuments
import com.lumen.app.domain.usecase.IndexLibraryUseCase
import com.lumen.app.domain.usecase.RenameDocumentFileUseCase
import com.lumen.app.ui.common.folderDisplayName
import com.lumen.app.worker.IndexWorker
import com.lumen.app.ui.search.LanternLook
import com.lumen.app.ui.search.lanternLook
import com.lumen.app.worker.finishedReadings
import com.lumen.app.worker.isReading
import com.lumen.app.worker.readingProgress
import com.lumen.app.worker.waitingBecause
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update

@HiltViewModel
class LibraryViewModel @Inject constructor(
    private val libraryRepository: LibraryRepository,
    private val addFolderUseCase: AddFolderUseCase,
    private val workManager: WorkManager,
    private val pageDao: PageDao,
    private val documentDao: DocumentDao,
    private val bookmarkDao: BookmarkDao,
    private val documentTitleDao: DocumentTitleDao,
    private val safRepository: SafRepository,
    private val renameDocumentFileUseCase: RenameDocumentFileUseCase,
    private val externalDocuments: ExternalDocuments,
    private val indexLibrary: IndexLibraryUseCase,
    private val pdfScanner: PdfScanner,
    externalOpenDao: ExternalOpenDao,
    @ApplicationScope private val appScope: CoroutineScope,
) : ViewModel() {

    /** The PDFs from other apps that Lumen can open again, last opened first. */
    // @spec LIB-OTH-001
    val otherAppPdfs: StateFlow<List<ExternalOpenEntity>?> = externalOpenDao.observeRecent(ExternalOpenDao.ALL)
        .map<List<ExternalOpenEntity>, List<ExternalOpenEntity>?> { it }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    // Null until the first emission so the UI can tell "loading" from "empty"
    // and not flash the no-folders state at a populated library.
    val documents: StateFlow<List<DocumentEntity>?> = libraryRepository.documents
        // Written several times for every scanned page and shown nowhere: without it such a
        // list equals the last one, and a large library is not sorted again on the main thread.
        .map<List<DocumentEntity>, List<DocumentEntity>?> { docs -> docs.map { it.copy(indexAttempts = 0) } }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val folders: StateFlow<Set<Uri>?> = libraryRepository.folders
        .map<Set<Uri>, Set<Uri>?> { it }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    // Unfinished, not just RUNNING: enqueued work starts within seconds and
    // its scan snapshots pre-rename URIs — it must gate a rename the same way.
    val isIndexing: StateFlow<Boolean> = workManager
        .getWorkInfosByTagFlow("index")
        .map { infos -> infos.any { !it.state.isFinished } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** What the screens show as "Indexing…": work that runs or is about to start, not work
     *  that waits for its next try. */
    // @spec SEARCH-STAT-006
    val isReading: StateFlow<Boolean> = workManager
        .getWorkInfosByTagFlow("index")
        .map { infos -> infos.any { it.isReading() } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** Whether library folders are being read, not only a PDF from another app. */
    // @spec SEARCH-STAT-002
    val isReadingFolders: StateFlow<Boolean> = workManager
        .getWorkInfosByTagFlow("index")
        .map { infos -> infos.any { it.isReading() && IndexWorker.EXTERNAL_TAG !in it.tags } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    // Kept while the tab exists, so that the count does not fall back on return.
    // shortcut: a screen first opened after a folder was done starts without it, share one flow if they must agree
    // @spec SEARCH-STAT-005
    val indexingProgress: StateFlow<Pair<Int, Int>?> = workManager
        .getWorkInfosByTagFlow("index")
        .readingProgress()
        .stateIn(viewModelScope, SharingStarted.Lazily, null)

    // @spec LIB-IDX-026
    val readingPaused: StateFlow<Boolean> = libraryRepository.readingPaused
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    // @spec LIB-IDX-026
    fun pauseReading() {
        appScope.launch { indexLibrary.pause() }
    }

    // @spec LIB-IDX-027
    fun stopReading() {
        appScope.launch { indexLibrary.stop() }
    }

    val lostPermissionFolders: StateFlow<Set<Uri>> = libraryRepository.lostPermissionFolders
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /** Library folders that lost access or whose last pass could not list them. */
    // @spec SEARCH-STAT-009
    val unreadableFolders: StateFlow<Set<Uri>> = combine(
        libraryRepository.folders,
        libraryRepository.lostPermissionFolders,
        workManager.getWorkInfosByTagFlow(IndexWorker.TAG).map { infos ->
            infos.filter { it.state == WorkInfo.State.FAILED }.flatMap { it.tags }.toSet()
        }.distinctUntilChanged(),
    ) { folders, lost, failed ->
        folders.filter { it in lost || IndexWorker.FOLDER_TAG + it in failed }.toSet()
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    // @spec SEARCH-STAT-009
    val waitingBecause: StateFlow<Int?> = workManager.getWorkInfosByTagFlow(IndexWorker.TAG)
        .map { it.waitingBecause() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    // @spec SEARCH-STAT-011
    val lastListedAt: StateFlow<Long> = safRepository.lastListedAt
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0L)

    private val problems: Flow<Set<String>> = combine(documentDao.observeFailedUris(), unreadableFolders) { uris, folders ->
        (uris + folders.map { it.toString() }).map { it.hashCode().toString() }.toSet()
    }.distinctUntilChanged()

    /** While the status sheet is open, what it shows counts as seen. */
    // @spec SEARCH-STAT-008
    suspend fun markProblemsSeen() = combine(problems, isReading, documents) { now, reading, docs ->
        // A problem that is only being looked at again must not come back as a new one.
        val settled = !reading && docs?.none {
            it.status == DocumentEntity.STATUS_PENDING || it.status == DocumentEntity.STATUS_INDEXING
        } == true
        if (settled) now else safRepository.seenProblems.first() + now
    }.distinctUntilChanged().collect { safRepository.setSeenProblems(it) }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val justFinished: Flow<Boolean> = workManager.getWorkInfosByTagFlow(IndexWorker.TAG)
        .finishedReadings()
        .transformLatest { count ->
            if (count > 0) {
                emit(true)
                delay(4_000)
            }
            emit(false)
        }

    // @spec SEARCH-STAT-001
    val lantern: StateFlow<LanternLook> = combine(
        isReading,
        readingPaused,
        combine(problems, safRepository.seenProblems) { now, seen -> (now - seen).isNotEmpty() },
        justFinished,
        ::lanternLook,
    ).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), LanternLook.IDLE)

    fun recheckFolderAccess() = libraryRepository.recheckFolderAccess()

    private val _notice = MutableStateFlow<String?>(null)
    /** A message for the user; shown and consumed by the document-sheet host. */
    val notice: StateFlow<String?> = _notice.asStateFlow()

    fun consumeNotice() {
        _notice.value = null
    }

    // Per-folder index-health numbers (files · pages · OCR pages) for the card.
    val folderStats: StateFlow<List<FolderStatsRow>> = documentDao.observeFolderStats()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Raw-keyed reading positions (one bulk DataStore decode) for the progress
     *  lines on library and recently-opened rows; lookup via `lastPageFor`. */
    // @spec LIB-PRG-002
    val lastPages: StateFlow<Map<String, Int>> = safRepository.lastPages
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    // Library list ordering; persisted choice restored at startup.
    // @spec LIB-SORT-002
    val sortOrder = MutableStateFlow(LibrarySortOrder.RECENTLY_ADDED)

    fun setSortOrder(order: LibrarySortOrder) {
        sortOrder.value = order
        appScope.launch { safRepository.saveLibrarySortOrder(order.name) }
    }

    /** Grid or list; null until the saved choice is known, so the other one never flashes. */
    // @spec LIB-GRID-001
    val gridMode: StateFlow<Boolean?> = safRepository.libraryGrid
        .map<Boolean, Boolean?> { it }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun setGridMode(grid: Boolean) {
        appScope.launch { safRepository.saveLibraryGrid(grid) }
    }

    /** Looks for new and changed PDFs; what is read already is not read again. */
    // @spec SEARCH-STAT-003
    fun checkFolders() {
        appScope.launch {
            val folders = libraryRepository.folders.first()
            if (!withContext(Dispatchers.IO) { folders.all { pdfScanner.canScan(it) } }) {
                _notice.value = UNREADABLE_FOLDER
            }
            indexLibrary.resume()
            indexLibrary(ExistingWorkPolicy.REPLACE)
            externalDocuments.readUnfinished(ExistingWorkPolicy.REPLACE)
        }
    }

    // @spec LIB-IDX-016
    fun reindexFolder(treeUri: String) {
        val parsed = treeUri.takeIf { it.isNotBlank() }?.let { Uri.parse(it) } ?: return
        appScope.launch {
            if (!withContext(Dispatchers.IO) { pdfScanner.canScan(parsed) }) {
                _notice.value = UNREADABLE_FOLDER
                return@launch
            }
            indexLibrary.reindex(parsed)
        }
    }

    /** "Index now" on an empty library: reads every folder. */
    // @spec LIB-CNT-004
    fun indexNow() {
        viewModelScope.launch {
            libraryRepository.folders.first().forEach { reindexFolder(it.toString()) }
        }
    }

    // Document detail sheet: the row itself, so an open sheet shows when its PDF is ready.
    // @spec LIB-DET-002
    private val selectedUri = MutableStateFlow<String?>(null)

    @OptIn(ExperimentalCoroutinesApi::class)
    val selectedDocument: StateFlow<DocumentEntity?> = selectedUri
        .flatMapLatest { uri -> if (uri == null) flowOf(null) else documentDao.observeByUri(uri) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val _selectedDocOcrPages = MutableStateFlow(0)
    val selectedDocOcrPages: StateFlow<Int> = _selectedDocOcrPages

    private val _selectedDocUnreadPages = MutableStateFlow(0)
    val selectedDocUnreadPages: StateFlow<Int> = _selectedDocUnreadPages

    /** docUri → bookmark count, driving the Library's bookmarked filter + badges. */
    val bookmarkCounts: StateFlow<Map<String, Int>> = bookmarkDao.observeCountsByDocument()
        .map { rows -> rows.associate { it.docUri to it.count } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** docUri → user rename, resolved ahead of derived titles and filenames. */
    val customTitles: StateFlow<Map<String, String>> = documentTitleDao.observeAll()
        .map { rows -> rows.associate { it.docUri to it.title } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** Blank or null resets to automatic (deletes the row); input capped at 120
     *  chars to match the derivation gate. App scope: the write must land even
     *  if the user leaves the screen immediately.
     */
    // @spec LIB-TTL-004, LIB-TTL-005
    fun renameDocument(docUri: String, title: String?) {
        appScope.launch {
            val trimmed = title?.trim()?.take(120)
            if (trimmed.isNullOrEmpty()) {
                documentTitleDao.delete(docUri)
            } else {
                documentTitleDao.upsert(DocumentTitleEntity(docUri = docUri, title = trimmed))
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    val selectedDocBookmarks: StateFlow<List<BookmarkEntity>> = selectedDocument
        .flatMapLatest { doc ->
            if (doc == null) flowOf(emptyList()) else bookmarkDao.observeForDocument(doc.uri)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    init {
        viewModelScope.launch {
            // Followed, not read once: the Documents tab changes it too, and this screen can
            // come back later. DataStore repeats a value on every write, hence the distinct.
            safRepository.librarySortOrder.distinctUntilChanged().collect { saved ->
                sortOrder.value = runCatching { LibrarySortOrder.valueOf(saved) }
                    .getOrDefault(LibrarySortOrder.RECENTLY_ADDED)
            }
        }
        viewModelScope.launch {
            selectedDocument.collectLatest { doc ->
                _selectedDocOcrPages.value = if (doc != null) pageDao.getOcrPageCount(doc.id) else 0
                _selectedDocUnreadPages.value = if (doc != null) pageDao.failedOcrCount(doc.id) else 0
            }
        }
    }

    fun showDocumentDetail(doc: DocumentEntity) { selectedUri.value = doc.uri }
    fun hideDocumentDetail() { selectedUri.value = null }

    /** For a host that shows only [uri]: a selection of another document goes. */
    fun hideDetailOfOthers(uri: String) { selectedUri.update { it?.takeIf { selected -> selected == uri } } }

    /** "Remove from Lumen" for a PDF from another app. */
    // @spec LIB-EXT-023
    fun removeExternal(uri: String) {
        appScope.launch {
            runCatching { externalDocuments.remove(uri) }
                .onSuccess { _notice.value = "Removed from Lumen. The file itself was not deleted." }
                .onFailure { _notice.value = "Couldn't remove this PDF" }
        }
    }

    /** Detail sheet from surfaces that hold only a URI (search results, viewer). */
    // @spec LIB-REN-007
    fun showDocumentDetailByUri(uri: String) {
        viewModelScope.launch {
            if (documentDao.getByUri(uri) != null) selectedUri.value = uri
        }
    }

    // ── On-device file rename ─────────────────────────────────────────────────

    /** Why the "Also rename the file" toggle can or cannot act right now. */
    sealed class FileRenameGate {
        object Ready : FileRenameGate()
        /** Scan cleanup would delete a row re-keyed mid-pass. */
        object IndexingRunning : FileRenameGate()
        /** Folder granted read-only by an older build — needs a re-pick. */
        object NeedsWriteGrant : FileRenameGate()
        /** Provider doesn't advertise rename support for this document. */
        object Unsupported : FileRenameGate()
    }

    // Queries WorkManager directly rather than isIndexing: that stateIn flow
    // sits at its false initial value on hosts that never collect it (viewer,
    // merged Documents screen). Unfinished covers ENQUEUED/BLOCKED — one-time
    // index requests about to start would still scan pre-rename URIs and
    // delete the re-keyed row as vanished.
    // @spec LIB-REN-012
    private suspend fun indexingRunning(): Boolean = workManager
        .getWorkInfosByTagFlow("index")
        .first()
        .any { !it.state.isFinished }

    // @spec LIB-REN-004, LIB-REN-009
    suspend fun fileRenameGate(doc: DocumentEntity): FileRenameGate {
        if (indexingRunning()) return FileRenameGate.IndexingRunning
        val treeUri = doc.treeUri.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
            ?: return FileRenameGate.Unsupported
        if (!safRepository.hasWritePermission(treeUri)) return FileRenameGate.NeedsWriteGrant
        if (!renameDocumentFileUseCase.supportsRename(doc.uri)) return FileRenameGate.Unsupported
        return FileRenameGate.Ready
    }

    /** An on-device rename in flight (null [result]) or completed but not yet
     *  consumed. The rename runs on the app scope and its outcome is delivered
     *  here rather than to the launching composable: the dialog's composition
     *  scope dies on rotation, and the viewer's nav-entry replacement
     *  (LIB-REN-008) must still fire from the recreated host. */
    data class FileRenameDelivery(
        val docUri: String,
        val result: RenameDocumentFileUseCase.Result?,
    )

    private val _fileRename = MutableStateFlow<FileRenameDelivery?>(null)
    val fileRename: StateFlow<FileRenameDelivery?> = _fileRename.asStateFlow()

    /** Marks the current delivery handled; exactly one host per ViewModel (the
     *  document-sheet host) consumes, so results are never double-applied. */
    fun consumeFileRename() {
        _fileRename.value = null
    }

    /** App scope so the rename + re-key completes even if the user leaves the
     *  screen; the outcome lands in [fileRename]. No-op while one is in flight. */
    // @spec LIB-REN-002, LIB-REN-012
    fun startFileRename(doc: DocumentEntity, typedName: String) {
        val current = _fileRename.value
        if (current != null && current.result == null) return
        _fileRename.value = FileRenameDelivery(doc.uri, null)
        appScope.launch {
            // Re-checked at Save, not only at dialog-open: the 6-hour auto-rescan
            // can start while the dialog sits open, and its vanished-file cleanup
            // would delete the freshly re-keyed row.
            val result = if (indexingRunning()) {
                RenameDocumentFileUseCase.Result.Failed("Wait for indexing to finish.")
            } else {
                renameDocumentFileUseCase(doc, typedName)
            }
            _fileRename.value = FileRenameDelivery(doc.uri, result)
        }
    }

    fun addFolder(treeUri: Uri) {
        appScope.launch { addFolderAndWait(treeUri) }
    }

    /** Awaitable add, for flows that go on once the folder is there. False when a library
     *  folder already contains it; the user is told so. */
    // @spec LIB-DUP-001
    suspend fun addFolderAndWait(treeUri: Uri): Boolean {
        val parent = addFolderUseCase(treeUri) ?: return true
        _notice.value = alreadyIncludedMessage(treeUri, parent)
        return false
    }

    /** The rename dialog's re-grant. A folder Lumen can already read only gains write
     *  access, so there is nothing new to index. */
    // @spec LIB-REN-016
    suspend fun regrantFolder(treeUri: Uri) {
        if (treeUri in libraryRepository.folders.first() && libraryRepository.hasPermissionFor(treeUri)) {
            libraryRepository.addFolder(treeUri)
        } else {
            addFolderAndWait(treeUri)
        }
    }

    // @spec LIB-IDX-010, LIB-IDX-016
    fun retryDocument(doc: DocumentEntity) {
        appScope.launch {
            val folder = doc.treeUri.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
            val (name, request) = when {
                folder != null && libraryRepository.hasPermissionFor(folder) &&
                    withContext(Dispatchers.IO) { pdfScanner.canScan(folder) } ->
                    "index_$folder" to IndexWorker.buildRequest(folder, force = true, onlyDocUri = doc.uri)
                doc.ephemeralExpiresAt != null && safRepository.mayRead(Uri.parse(doc.uri)) ->
                    "index_external_${doc.uri}" to
                        // Not an opening: the 7 days go on as they are.
                        // @spec LIB-EXT-014
                        IndexWorker.buildExternalRequest(
                            Uri.parse(doc.uri), doc.filename, force = true,
                            openedAt = doc.ephemeralExpiresAt - IndexWorker.EPHEMERAL_TTL_MS,
                        )
                // Nothing could read it again, so it keeps what it has.
                else -> {
                    _notice.value = if (folder != null) UNREADABLE_FOLDER else {
                        "Lumen can't read this file any more. Open it again from the app it came from."
                    }
                    return@launch
                }
            }
            // One that is indexed stays searchable until the pass starts on it.
            if (documentDao.getById(doc.id)?.status != DocumentEntity.STATUS_INDEXED) {
                libraryRepository.requestReindex(doc.id)
            }
            // @spec LIB-IDX-026
            indexLibrary.resume()
            // After a running pass, not dropped in its favour: that pass has already
            // decided which files it will read.
            workManager.enqueueUniqueWork(name, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }
    }
}

internal const val UNREADABLE_FOLDER =
    "Lumen can't read this folder now. Reinsert its SD card or add it again."

internal fun alreadyIncludedMessage(folder: Uri, parent: Uri): String =
    "“${folderDisplayName(folder)}” is already in your library, inside “${folderDisplayName(parent)}”."
