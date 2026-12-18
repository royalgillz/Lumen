package com.lumen.app.ui.viewer

import android.app.Application
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.compose.runtime.mutableStateListOf
import androidx.lifecycle.viewModelScope
import com.lumen.app.data.db.FtsQuerySanitizer
import com.lumen.app.data.db.dao.BookmarkDao
import com.lumen.app.data.db.dao.DocumentDao
import com.lumen.app.data.db.dao.ExternalOpenDao
import com.lumen.app.data.db.dao.PageDao
import com.lumen.app.data.db.entity.BookmarkEntity
import com.lumen.app.data.db.entity.DocumentEntity
import com.lumen.app.data.db.entity.ExternalOpenEntity
import com.lumen.app.data.fs.ExternalAccessOffer
import com.lumen.app.data.fs.ExternalAccessOffers
import com.lumen.app.data.fs.SafRepository
import com.lumen.app.data.ocr.NormWord
import com.lumen.app.data.ocr.OcrWordBoxes
import com.lumen.app.data.pdf.PdfHighlighter
import com.lumen.app.data.repository.SearchRepository
import com.lumen.app.data.text.NormalizedMatcher
import com.lumen.app.di.ApplicationScope
import com.lumen.app.domain.model.ExternalAccessFeature
import com.lumen.app.domain.usecase.ExternalDocuments
import com.lumen.app.domain.usecase.IndexExternalDocumentUseCase
import com.lumen.app.domain.usecase.IndexLibraryUseCase
import com.lumen.app.domain.usecase.KeepExternalAccessUseCase
import com.lumen.app.domain.usecase.SaveToLumenPdfsUseCase
import com.lumen.app.ui.common.ThumbnailCache
import com.lumen.app.worker.IndexWorker
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.FileNotFoundException
import java.io.IOException
import javax.inject.Inject

/** Shared with the screen: the Failed state carrying exactly this message gets
 *  a "Choose the file again" recovery action instead of a dead-end. */
// @spec VIEW-EXT-009
internal const val MSG_EXTERNAL_ACCESS_EXPIRED =
    "Lumen can't open this PDF any more. The file may have been moved or deleted, or access to it " +
        "ended. Choose the file again, or open it from the app it came from."

@HiltViewModel
class PdfViewerViewModel @Inject constructor(
    application: Application,
    private val pdfHighlighter: PdfHighlighter,
    private val searchRepository: SearchRepository,
    private val safRepository: SafRepository,
    private val pageDao: PageDao,
    private val documentDao: DocumentDao,
    private val externalOpenDao: ExternalOpenDao,
    private val bookmarkDao: BookmarkDao,
    private val indexExternalDocument: IndexExternalDocumentUseCase,
    private val keepExternalAccessUseCase: KeepExternalAccessUseCase,
    private val externalDocuments: ExternalDocuments,
    private val saveToLumenPdfsUseCase: SaveToLumenPdfsUseCase,
    private val indexLibrary: IndexLibraryUseCase,
    @ApplicationScope private val appScope: CoroutineScope,
) : AndroidViewModel(application) {

    // ── Document lifecycle ────────────────────────────────────────────────────

    sealed class DocumentState {
        object Idle : DocumentState()
        object Loading : DocumentState()
        /** [uri] identifies which document [renderer] holds — a singleTop swap
         *  briefly recomposes the screen's new URI against the old Loaded state,
         *  and wiring the stale renderer to a new-document view corrupts
         *  per-document state (reading progress, saved page). */
        data class Loaded(val renderer: MuPdfPageRenderer, val uri: String) : DocumentState()
        /** [wrongPassword] is true when a password was supplied and rejected, so
         *  the prompt can say "incorrect" rather than silently reopening. */
        data class NeedsPassword(val wrongPassword: Boolean = false) : DocumentState()
        data class Failed(val message: String, val canRetry: Boolean = false) : DocumentState()
    }

    private val _documentState = MutableStateFlow<DocumentState>(DocumentState.Idle)
    val documentState: StateFlow<DocumentState> = _documentState.asStateFlow()

    private var openJob: Job? = null
    // Guards every currentRenderer swap: an open job cancelled after the native
    // open completed must hand its renderer to close() instead of publishing it,
    // and the superseding path must see any renderer already published — the
    // lock makes "adopt or close" and "swap out and close" atomic, so exactly
    // one owner closes every renderer.
    private val rendererLock = Any()
    private var currentRenderer: MuPdfPageRenderer? = null
    // Serialises the external-open record (adopted-open path) against the
    // unrecorded-grant release (teardown paths): the release must never revoke
    // a grant whose recordOpen has just landed — both blocks run on appScope
    // and would otherwise race their DB checks against the insert.
    // Process-wide, not per-ViewModel: keep-access can also run from a recents
    // row in another package, and its writes must serialize with this session's
    // record/release for the same document.
    private val externalRecordMutex = com.lumen.app.domain.model.ExternalOpensGate.mutex
    private var lastOpenedUri: String? = null
    private var lastOpenedPassword: String? = null
    private var lastDelivery = 0L

    /** Display name from the screen's filename argument — for external opens it
     *  is the provider name MainActivity resolved while the grant was live. */
    private var lastDisplayName: String = ""

    /** URI of the open document as observable state, driving the bookmarks flow. */
    private val openedUri = MutableStateFlow<String?>(null)

    /** The open document's index row while it has one, a kept PDF's temporary row
     *  included — gates the overflow menu's Details and keep entries. */
    // @spec LIB-REN-007, VIEW-EXT-004
    @OptIn(ExperimentalCoroutinesApi::class)
    val libraryDocument: StateFlow<DocumentEntity?> = openedUri
        .flatMapLatest { uri -> if (uri == null) flowOf(null) else documentDao.observeByUri(uri) }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * The page saved from a previous session, captured once per document open
     * BEFORE any save from this session can overwrite it — reading it lazily from
     * the screen raced the first onPageChanged save, which on small documents won
     * and silently suppressed the resume snackbar.
     */
    var resumePage: Int? = null
        private set

    /** Page currently on screen; survives rotation so the recreated view can
     *  reopen where the user actually was, not at the nav-arg page. */
    var lastViewedPage: Int = -1
        private set

    /** The page this document opened at, and whether the reader has left it since. */
    private var openedPage = -1
    private var hasTurnedPage = false

    /** Zoom and place of the view of the document at `first`, left by a view that was taken
     *  away. Taken once: a later view of the same document must not go back to it. */
    // @spec VIEW-SESS-004
    private var leftPosition: Pair<String, PdfDocumentView.Position?>? = null

    /** The next view can name the same place by its neighbour page, which turns no page. */
    // @spec VIEW-RESUME-002
    fun viewReleased(uri: String, position: PdfDocumentView.Position?) {
        leftPosition = uri to position
        if (!hasTurnedPage) openedPage = -1
    }

    fun takePosition(uri: String): PdfDocumentView.Position? =
        leftPosition?.takeIf { it.first == uri }?.second.also { leftPosition = null }

    /** A link was followed from [place] on page [from] to page [to]. */
    class FollowedLink(val from: Int, val place: PdfDocumentView.Position?, val to: Int)

    /** The links followed inside the document, the last one last. */
    // @spec VIEW-LINK-007
    val followedLinks = mutableStateListOf<FollowedLink>()

    /** [delivery] tells a new opening by another app from a rotation, which opens nothing. */
    fun openDocument(
        uriString: String, password: String? = null, displayName: String = "", delivery: Long = lastDelivery,
    ) {
        val deliveredAgain = delivery != lastDelivery
        lastDelivery = delivery
        if (displayName.isNotBlank()) lastDisplayName = displayName
        openJob?.cancel()
        val parsedUri = try {
            Uri.parse(uriString)
        } catch (_: Throwable) {
            _documentState.value = DocumentState.Failed("Unable to open this PDF — the link is invalid.")
            return
        }
        // Same URI + same password + already-loaded → keep it, unless the file changed
        if (uriString == lastOpenedUri && password == lastOpenedPassword &&
            _documentState.value is DocumentState.Loaded) {
            reloadIfReplaced()
            if (deliveredAgain) recordOpen(parsedUri, locked = !password.isNullOrEmpty())
            return
        }
        // Different document reusing this ViewModel (launchSingleTop replaces the
        // nav entry's arguments in place, e.g. an external VIEW intent while the
        // viewer is open): drop every per-document remnant, or the new PDF opens
        // at the old one's page with the old one's search state.
        if (lastOpenedUri != null && uriString != lastOpenedUri) {
            // The outgoing document may hold an unrecorded external grant.
            // @spec VIEW-EXT-001
            releaseUnrecordedExternalGrant()
            resumePage = null
            lastViewedPage = -1
            openedPage = -1
            hasTurnedPage = false
            followedLinks.clear()
            savePageJob?.cancel()
            resetSearch()
            // The offer banner belongs to the outgoing document.
            // @spec VIEW-EXT-003
            _externalAccess.value = null
            _redirect.value = null
            _askForSaveFolder.value = false
        }
        externalDocuments.forgetMove(uriString)
        lastOpenedUri = uriString
        lastOpenedPassword = password
        openedUri.value = uriString
        _documentState.value = DocumentState.Loading
        openJob = viewModelScope.launch(Dispatchers.IO) {
            if (resumePage == null) resumePage = safRepository.getLastPage(uriString) ?: -1
            // Drop any prior session (close() defers the native teardown off-thread).
            val prior = synchronized(rendererLock) {
                currentRenderer.also { currentRenderer = null }
            }
            prior?.close()
            when (val res = MuPdfPageRenderer.open(getApplication(), parsedUri, password)) {
                is MuPdfPageRenderer.OpenResult.Ok -> {
                    // open() returns a live renderer even when this job was
                    // cancelled mid-open (a newer open superseded it); adopt it
                    // under the lock or close it here — never both, never neither.
                    val adopted = synchronized(rendererLock) {
                        if (isActive) {
                            currentRenderer = res.renderer
                            true
                        } else {
                            false
                        }
                    }
                    if (!adopted) {
                        res.renderer.close()
                        return@launch
                    }
                    _documentState.value = DocumentState.Loaded(res.renderer, uriString)
                    // User recency: once per genuine open (the same-document guard
                    // upstream suppresses rotation re-opens). Library documents
                    // update their row; a URI with no row is an external
                    // VIEW-intent open and is recorded in external_opens, with
                    // grants released for anything pruned past the cap.
                    // @spec LIB-REC-001
                    recordOpen(parsedUri, locked = !password.isNullOrEmpty())
                }
                MuPdfPageRenderer.OpenResult.NeedsPassword -> {
                    // A superseded open (open() is NonCancellable, so a cancelled
                    // job still receives its result) must not overwrite the
                    // successor document's state with a stale prompt — same guard
                    // the Ok branch applies at adoption.
                    if (isActive) {
                        _documentState.value =
                            DocumentState.NeedsPassword(wrongPassword = !password.isNullOrEmpty())
                    }
                }
                is MuPdfPageRenderer.OpenResult.Error -> {
                    // Access loss on an external recents entry (revoked grant,
                    // vanished file — never a parse or memory failure on a
                    // readable file) splits on the row's persisted flag: a
                    // persisted row self-heals by deletion (a held grant that
                    // fails means the file itself is gone), a transient row is
                    // kept and marked expired so it renders honestly instead of
                    // silently vanishing. The dead grant — if one is somehow
                    // held — is released either way (exact-URI match; library
                    // tree grants live under different URIs).
                    // @spec LIB-REC-005, LIB-EXT-002
                    val cause = res.cause
                    // Read before the row action below can delete/mark it: an
                    // external doc's access loss gets an external explanation —
                    // the default permission text prescribes library-folder
                    // surgery that cannot apply to a document with no folder.
                    // Its rows are gone after the first failure or an expiry, but
                    // the address still tells: library documents are all tree-form.
                    // @spec LIB-EXT-002, LIB-EXT-019, VIEW-EXT-009
                    val externalLost = cause != null && isAccessLoss(cause) && (
                        parsedUri.pathSegments.firstOrNull() != "tree" ||
                            runCatching { externalOpenDao.getByUri(uriString) }.getOrNull() != null
                        )
                    if (cause != null && isAccessLoss(cause)) {
                        appScope.launch {
                            runCatching {
                                // Same mutex as record: the row read + write must
                                // not interleave with a concurrent recordOpen or
                                // grant release for this document.
                                externalRecordMutex.withLock {
                                    when (accessLossRowAction(externalOpenDao.getByUri(uriString))) {
                                        AccessLossRowAction.DELETE_ROW ->
                                            externalOpenDao.delete(uriString)
                                        AccessLossRowAction.MARK_EXPIRED ->
                                            externalOpenDao.markAccessLost(uriString)
                                        AccessLossRowAction.NONE -> Unit
                                    }
                                    // A row that just proved unopenable must stop
                                    // being offered by search — drop its ephemeral
                                    // index rows with the row/mark (a MARK_EXPIRED
                                    // doc re-indexes on a successful keep-access).
                                    // @spec LIB-EXT-019
                                    documentDao.getByUri(uriString)?.let { doc ->
                                        if (doc.ephemeralExpiresAt != null) documentDao.delete(doc.id)
                                    }
                                    // @spec LIB-REC-007
                                    safRepository.releasePersistedRead(uriString)
                                }
                            }
                        }
                    }
                    // Guarded like NeedsPassword; the row eviction above still
                    // runs — access loss for the old document stays true even
                    // when a newer open superseded this one.
                    if (isActive) {
                        _documentState.value = if (externalLost) {
                            DocumentState.Failed(MSG_EXTERNAL_ACCESS_EXPIRED)
                        } else {
                            openFailure(res.cause)
                        }
                    }
                }
            }
        }
    }

    /** Shows the file as it is now when another app has replaced or edited it. */
    // @spec VIEW-SESS-003
    fun reloadIfReplaced() {
        val uri = lastOpenedUri ?: return
        val shown = (_documentState.value as? DocumentState.Loaded)?.renderer ?: return
        openJob?.cancel()
        openJob = viewModelScope.launch(Dispatchers.IO) {
            if (!shown.isOutdated(getApplication(), Uri.parse(uri))) return@launch
            // What is on screen is better than an error: it is checked again next time.
            val now = MuPdfPageRenderer.open(getApplication(), Uri.parse(uri), lastOpenedPassword)
            if (now is MuPdfPageRenderer.OpenResult.Error) return@launch
            (now as? MuPdfPageRenderer.OpenResult.Ok)?.renderer?.close()
            ThumbnailCache.forget(uri)
            withContext(Dispatchers.Main) {
                resetSearch()
                // Places in the old file.
                // @spec VIEW-LINK-007
                followedLinks.clear()
                _documentState.value = DocumentState.Loading
                retry()
            }
        }
    }

    fun retry() {
        val uri = lastOpenedUri ?: return
        openDocument(uri, lastOpenedPassword)
    }

    override fun onCleared() {
        super.onCleared()
        openJob?.cancel()
        // @spec VIEW-EXT-001
        releaseUnrecordedExternalGrant()
        val prior = synchronized(rendererLock) {
            currentRenderer.also { currentRenderer = null }
        }
        prior?.close()
    }

    /** Counts an opening of [parsedUri]; [locked] when a password opened it. */
    // @spec LIB-REC-001, LIB-EXT-004
    private fun recordOpen(parsedUri: Uri, locked: Boolean) {
        appScope.launch {
            runCatching {
                val uriStr = parsedUri.toString()
                // Another app can hand over a PDF Lumen already has under a
                // new address. Looked up before the lock: it reads whole files.
                // @spec VIEW-EXT-011
                val copy = if (ExternalAccessFeature.OFFERS_ENABLED &&
                    documentDao.getByUri(uriStr) == null &&
                    libraryUriForSameDocument(uriStr) == null
                ) {
                    runCatching { externalDocuments.searchableCopyOf(parsedUri) }.getOrNull()
                } else {
                    null
                }
                externalRecordMutex.withLock {
                    val now = System.currentTimeMillis()
                    val updated = documentDao.markOpened(uriStr, now)
                    if (updated > 0) {
                        // Edited since it was read: not left to the next check, hours away.
                        // @spec LIB-IDX-028
                        documentDao.getByUri(uriStr)?.takeIf { textIsOutdated(it) }
                            ?.let { indexLibrary.again(Uri.parse(it.treeUri)) }
                    } else {
                        // A VIEW intent can carry the tree-less document
                        // form of a file the library stores tree-form —
                        // exact-string markOpened misses it. Match by
                        // provider identity (authority + document id) and
                        // go on there instead of double-recording the
                        // same file as an external open.
                        // @spec VIEW-EXT-002
                        val libraryUri = libraryUriForSameDocument(uriStr)
                        // Permission that survives a restart is worth more than a
                        // lent one: the copy then comes here instead.
                        // @spec VIEW-EXT-011
                        val lentCopy = copy != null && safRepository.hasPersistedRead(parsedUri) &&
                            documentDao.getByUri(copy)?.ephemeralExpiresAt != null &&
                            !safRepository.hasPersistedRead(Uri.parse(copy))
                        // Reconciliation requires the grant of the folder
                        // that owns the row to be ALIVE: library rows
                        // survive tree-grant loss, and releasing the
                        // doc-form grant on the strength of a dead tree
                        // would destroy the one access path that works —
                        // including a grant the user kept seconds ago.
                        // @spec LIB-EXT-018
                        val target = libraryUri?.takeIf {
                            safRepository.hasPersistedPermission(
                                Uri.parse(it.substringBefore("/document/"))
                            )
                        } ?: copy?.takeIf { !lentCopy && documentDao.getByUri(it) != null }
                        if (target == null) {
                            // No library row — or covered on paper only
                            // (dead tree grant): the external era stays,
                            // and the doc-form grant with it. The
                            // library row's own recency still bumps so
                            // the surfaces agree the doc was read.
                            if (libraryUri != null) documentDao.markOpened(libraryUri, now)
                            recordExternalOpen(parsedUri, uriStr, now, locked)
                            if (copy != null && lentCopy) {
                                // Its reading place comes along, not the page just opened.
                                // @spec VIEW-RESUME-002
                                if (openedUri.value == uriStr && !hasTurnedPage && (resumePage ?: -1) < 0) {
                                    savePageJob?.cancel()
                                    safRepository.mergeLastPage(copy, uriStr)
                                    resumePage = safRepository.getLastPage(uriStr) ?: -1
                                }
                                externalDocuments.handOver(copy, uriStr)
                            }
                        } else {
                            // The page this address opened on must not replace
                            // the one the copy offers to resume.
                            if (openedUri.value == uriStr) savePageJob?.cancel()
                            externalDocuments.handOver(uriStr, target)
                            externalDocuments.markOpened(target, now)
                            if (!locked) {
                                redirectToCopy(uriStr, target)
                            } else if (openedUri.value == uriStr &&
                                documentDao.getByUri(target)?.ephemeralExpiresAt != null
                            ) {
                                // It stays here, or the password would be asked again; and it
                                // can still be saved for good.
                                // @spec VIEW-EXT-013
                                _externalAccess.value = ExternalAccessUi(
                                    uriStr, lastDisplayName.ifBlank { "PDF" }, persisted = true,
                                    coveredByLibrary = safRepository.anyLiveLibraryTreeCovers(uriStr),
                                    offer = ExternalAccessOffer.NONE,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * A read grant persisted at VIEW-intent time is only discoverable through an
     * external_opens row; when this session ends without one (password prompt
     * abandoned, non-access-loss open failure), release the grant so it cannot
     * outlive every privacy control. Document grants for the exact external URI
     * only — library rows are skipped, and tree grants live under different URIs.
     */
    // @spec VIEW-EXT-001
    private fun releaseUnrecordedExternalGrant() {
        if (_documentState.value is DocumentState.Loaded) return
        // Adoption is the atomic "a record is coming" signal: an adopted open's
        // appScope block records the open (or releases the grant itself on the
        // library-row path) even after this ViewModel clears — Loading with an
        // adopted renderer means the Loaded write simply hasn't landed yet.
        if (synchronized(rendererLock) { currentRenderer != null }) return
        val uriStr = lastOpenedUri ?: return
        appScope.launch {
            runCatching {
                externalRecordMutex.withLock {
                    if (documentDao.getByUri(uriStr) != null) return@withLock
                    if (uriStr in externalOpenDao.getAllUris()) return@withLock
                    safRepository.releasePersistedRead(uriStr)
                }
            }
        }
    }

    /** Library row URI naming the same provider document as [externalUri] (same
     *  authority + SAF document id), or null. Tree-form library URIs and the
     *  tree-less VIEW-intent form never match by string, so compare identity. */
    private suspend fun libraryUriForSameDocument(externalUri: String): String? {
        val authority = SafDocumentUris.authorityOf(externalUri) ?: return null
        val docId = SafDocumentUris.documentIdOf(externalUri) ?: return null
        for (tree in documentDao.distinctTreeUris()) {
            if (SafDocumentUris.authorityOf(tree) != authority) continue
            for (row in documentDao.idUrisByTreeUri(tree)) {
                if (SafDocumentUris.documentIdOf(row.uri) == docId) return row.uri
            }
        }
        return null
    }

    // ── External document access (offers + keep-access) ───────────────────────

    /** Capability facts + the decided offer for the CURRENT external document;
     *  null for library documents and while nothing external is open. */
    data class ExternalAccessUi(
        val docUri: String,
        val displayName: String,
        /** Lumen's read access to this exact URI outlives the screen (record-time check). */
        val persisted: Boolean,
        /** A library folder covers the document — the folder pass owns it. */
        val coveredByLibrary: Boolean,
        val offer: ExternalAccessOffer,
        /** The card that offers to save this PDF, shown on its first opening only. */
        // @spec VIEW-EXT-013
        val introduceSaving: Boolean = false,
    )

    private val _externalAccess = MutableStateFlow<ExternalAccessUi?>(null)
    val externalAccess: StateFlow<ExternalAccessUi?> = _externalAccess.asStateFlow()

    /** A keep-access outcome for the document at [docUri].
     *  [newDisplayName] is the stored display name of the document the viewer goes
     *  to, for the nav-entry replacement. [fromPick] is false when Lumen itself
     *  noticed that it has the opened PDF already. */
    data class KeepAccessEvent(
        val docUri: String,
        val result: KeepExternalAccessUseCase.Result,
        val newDisplayName: String? = null,
        val fromPick: Boolean = true,
    )

    /** Outcomes that leave the document where it is: only a message. */
    private val _keepAccessEvents = MutableSharedFlow<KeepAccessEvent>(extraBufferCapacity = 4)
    val keepAccessEvents: SharedFlow<KeepAccessEvent> = _keepAccessEvents.asSharedFlow()

    /** The outcome that takes the viewer to another address. State, so that it is not lost
     *  while the screen is being recreated; following it ends this ViewModel. */
    // @spec VIEW-EXT-006, VIEW-EXT-012
    private val _redirect = MutableStateFlow<KeepAccessEvent?>(null)
    val redirect: StateFlow<KeepAccessEvent?> = _redirect.asStateFlow()

    init {
        // @spec VIEW-EXT-012
        viewModelScope.launch {
            externalDocuments.handedOver.collect { (from, to) ->
                // Reopening it would ask for the password again.
                // @spec VIEW-EXT-002
                if (lastOpenedPassword.isNullOrEmpty()) redirectToCopy(from, to)
            }
        }
    }

    private suspend fun redirectToCopy(from: String, to: String) {
        if (openedUri.value != from) return
        _redirect.value = KeepAccessEvent(
            from,
            KeepExternalAccessUseCase.Result.AlreadySearchable(to, sameDocument = true),
            documentDao.getByUri(to)?.filename,
            fromPick = false,
        )
    }

    /**
     * Records an external open (no library row matched) and evaluates the
     * make-permanent offer, all inside the caller's [externalRecordMutex] hold.
     * The row's `persisted` flag says whether Lumen's access outlives this screen,
     * checked at record time — never inferred from intent flags. A persisted
     * open feeds the rolling-TTL ephemeral indexer, except when a library
     * folder covers the document (its index rows are the folder pass's job —
     * a second, ephemeral row would double-list the file in search). When a
     * password opened it ([locked]), only its name and status are stored.
     */
    // @spec LIB-EXT-001, LIB-EXT-007, LIB-EXT-016, VIEW-EXT-003
    private suspend fun recordExternalOpen(parsedUri: Uri, uriStr: String, now: Long, locked: Boolean) {
        val displayName = lastDisplayName.ifBlank { "PDF" }
        // @spec LIB-EXT-001
        // A folder of the library reads the file by itself.
        val covered = runCatching { safRepository.anyLiveLibraryTreeCovers(uriStr) }.getOrDefault(false)
        // @spec LIB-EXT-026
        val persisted = if (covered || !ExternalAccessFeature.OFFERS_ENABLED) {
            safRepository.hasPersistedRead(parsedUri)
        } else {
            safRepository.keepRead(parsedUri, IndexWorker.EPHEMERAL_TTL_MS)
        }
        val pruned = externalOpenDao.recordOpen(
            ExternalOpenEntity(
                docUri = uriStr,
                displayName = displayName,
                lastOpenedAt = now,
                persisted = persisted,
            )
        )
        // @spec LIB-REC-007, LIB-EXT-019
        pruned.forEach { externalDocuments.forget(it) }
        // Also a row that is not read now: a protected PDF, or while reading is paused.
        // @spec LIB-EXT-004
        if (persisted) {
            documentDao.setEphemeralExpiry(uriStr, now + IndexWorker.EPHEMERAL_TTL_MS)
        }
        // @spec LIB-EXT-021
        if (ExternalAccessFeature.OFFERS_ENABLED && persisted && !covered) {
            // Rolling TTL: an indexed ephemeral row just gets its 7-day window
            // restamped; anything else enqueues the single-document pass.
            // @spec LIB-EXT-016
            runCatching {
                indexExternalDocument(
                    uriStr, grantPersists = true, displayName = displayName,
                    fileChanged = externalDocuments.fileChanged(uriStr),
                )
            }
        }
        if (covered) {
            // New since the last check, which may be hours away.
            // @spec VIEW-EXT-003
            if (libraryUriForSameDocument(uriStr) == null) {
                safRepository.liveLibraryTreeCovering(uriStr)?.let { indexLibrary.again(Uri.parse(it)) }
            }
            // A covering folder arrived after this doc was ephemeral-indexed:
            // drop the doc-form row now rather than waiting out its TTL — the
            // tree-form row serves search, and two rows double-list every hit.
            // @spec VIEW-EXT-002
            runCatching {
                documentDao.getByUri(uriStr)?.let { doc ->
                    if (doc.ephemeralExpiresAt != null) documentDao.delete(doc.id)
                }
            }
        }
        val dismissed = externalOpenDao.getByUri(uriStr)?.offerDismissed ?: false
        // @spec LIB-EXT-021
        val offer = if (!ExternalAccessFeature.OFFERS_ENABLED) {
            ExternalAccessOffer.NONE
        } else {
            val decided = ExternalAccessOffers.decide(
                docUri = uriStr,
                apiLevel = Build.VERSION.SDK_INT,
                hasPersistedGrant = persisted,
                coveredByLibraryTree = covered,
                offerDismissed = dismissed,
            )
            presentedOffer(decided, locked)
        }
        // @spec VIEW-EXT-013
        val introduceSaving = ExternalAccessFeature.OFFERS_ENABLED && persisted && !covered && !dismissed
        if (introduceSaving || offer != ExternalAccessOffer.NONE) externalOpenDao.setOfferDismissed(uriStr)
        // Evaluated once per open; guarded so a superseding document swap's
        // banner never shows the outgoing document's offer.
        if (openedUri.value == uriStr) {
            _externalAccess.value = ExternalAccessUi(uriStr, displayName, persisted, covered, offer, introduceSaving)
        }
    }

    /** The user dismissed the make-permanent banner: hides it now and persists
     *  the dismissal — the offer appears at most once per document, never nags. */
    // @spec LIB-EXT-005, VIEW-EXT-004
    fun dismissExternalOffer() {
        val ui = _externalAccess.value ?: return
        _externalAccess.value = ui.copy(offer = ExternalAccessOffer.NONE, introduceSaving = false)
        appScope.launch {
            runCatching { externalOpenDao.setOfferDismissed(ui.docUri) }
        }
    }

    /** The PDFs that are being saved; the viewer can go to another one meanwhile. */
    private val _saving = MutableStateFlow<Set<String>>(emptySet())
    val saving: StateFlow<Set<String>> = _saving.asStateFlow()

    /** The screen must explain, then open Android's folder screen. */
    private val _askForSaveFolder = MutableStateFlow(false)
    val askForSaveFolder: StateFlow<Boolean> = _askForSaveFolder.asStateFlow()

    fun saveFolderAsked() { _askForSaveFolder.value = false }

    /** Saves the PDF from another app at [source] into the library, and goes on reading the
     *  copy. [picked] is the folder the user has just allowed. */
    // appScope: leaving the viewer must not leave half a file behind.
    // @spec LIB-SAVE-001, VIEW-EXT-013
    fun saveToLumenPdfs(source: String, filename: String, picked: Uri? = null) {
        if (source in _saving.value) return
        _saving.update { it + source }
        appScope.launch {
            val result = try {
                saveToLumenPdfsUseCase(Uri.parse(source), filename, picked)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                SaveToLumenPdfsUseCase.Result.Failed
            } finally {
                _saving.update { it - source }
            }
            val message = when (result) {
                is SaveToLumenPdfsUseCase.Result.Saved ->
                    if (result.wasThere) "This PDF is already in Lumen-pdfs" else "Saved in Download/Lumen-pdfs"
                SaveToLumenPdfsUseCase.Result.WrongFolder ->
                    "That's a different folder. Tap Save again and choose Lumen-pdfs."
                SaveToLumenPdfsUseCase.Result.Failed ->
                    "Couldn't save this PDF. Check your free space or open it again."
                SaveToLumenPdfsUseCase.Result.NeedsFolder -> null
            }
            // A toast: the viewer goes to the copy, which would take a snackbar away with it.
            withContext(Dispatchers.Main) {
                if (message != null) Toast.makeText(getApplication(), message, Toast.LENGTH_LONG).show()
            }
            if (openedUri.value != source) return@launch
            when (result) {
                SaveToLumenPdfsUseCase.Result.NeedsFolder -> _askForSaveFolder.value = true
                is SaveToLumenPdfsUseCase.Result.Saved -> {
                    _externalAccess.update {
                        if (it?.docUri != source) it
                        else it.copy(coveredByLibrary = true, offer = ExternalAccessOffer.NONE, introduceSaving = false)
                    }
                    // Reopening the copy would ask for the password again.
                    if (lastOpenedPassword.isNullOrEmpty()) redirectToCopy(source, result.uri)
                }
                else -> Unit
            }
        }
    }

    /**
     * ACTION_OPEN_DOCUMENT result of the keep-file offer. [original] is the
     * banner's document URI captured when the picker was LAUNCHED — reading
     * the current document at result time would misclassify the pick after a
     * document swap while the picker was up. The use case takes the
     * process-wide external-opens gate INTERNALLY (it is also invoked from
     * the recents row in another package) — do not wrap the call in
     * [externalRecordMutex]: they are the same non-reentrant lock, and nesting
     * would deadlock. Outcomes land in [keepAccessEvents] or [redirect]; a Kept outcome also
     * flips the banner state to persisted/no-offer and opens a document that had
     * failed to open.
     */
    // @spec LIB-EXT-017, VIEW-EXT-006, VIEW-EXT-009
    fun onKeepAccessPicked(original: String, pickedUri: Uri, originalName: String) {
        appScope.launch {
            val result = keepExternalAccessUseCase(original, pickedUri, originalName)
            val newUri = when (result) {
                is KeepExternalAccessUseCase.Result.Rekeyed -> result.newUri
                is KeepExternalAccessUseCase.Result.DifferentDocument -> result.newUri
                is KeepExternalAccessUseCase.Result.AlreadySearchable -> result.uri
                else -> null
            }
            val newName = newUri?.let {
                runCatching {
                    externalOpenDao.getByUri(it)?.displayName ?: documentDao.getByUri(it)?.filename
                }.getOrNull()
            }
            val ui = _externalAccess.value
            if (result is KeepExternalAccessUseCase.Result.Kept && ui != null && ui.docUri == original) {
                _externalAccess.value = ui.copy(persisted = true, offer = ExternalAccessOffer.NONE)
            }
            if (result is KeepExternalAccessUseCase.Result.Kept && lastOpenedUri == original &&
                _documentState.value is DocumentState.Failed
            ) {
                viewModelScope.launch { retry() }
            }
            // A document swap while the picker was up orphans the outcome —
            // never re-point the viewer at a URI the user has moved past. Null: Android
            // ended Lumen under the picker, and the screen has not reopened it yet.
            if (lastOpenedUri == null || lastOpenedUri == original) {
                val event = KeepAccessEvent(original, result, newName)
                if (newUri == null) _keepAccessEvents.tryEmit(event) else _redirect.value = event
            }
        }
    }

    // ── In-document search (match-page model, lazy per-page highlights) ────────
    //
    // Navigation is page-based: the FTS index gives the matching pages cheaply
    // (size-independent), and the user steps page to page. Highlight rects are
    // produced per page on demand:
    //   • OCR/scanned page → from word boxes stored at index time (a free DB read);
    //     always drawn, no size check.
    //   • Text-layer page  → MuPDF structured text for that one page only, computed
    //     lazily when the page is visited, gated, with a per-page OOM catch. If a
    //     single heavy page fails it yields empty rects and search still navigates
    //     there; it just doesn't paint on that page.
    // No whole-file size gate exists: search and OCR highlights work at any size.

    private val _matchPages = MutableStateFlow<List<Int>>(emptyList())
    val matchPages: StateFlow<List<Int>> = _matchPages.asStateFlow()

    /** 1-based ordinal of the active occurrence across the whole document; 0 = none. */
    private val _occurrenceOrdinal = MutableStateFlow(0)
    val occurrenceOrdinal: StateFlow<Int> = _occurrenceOrdinal.asStateFlow()

    /** Total occurrences known so far. Grows as the background gated counting pass
     *  finishes scanning match pages; settles at the true total. */
    private val _occurrenceTotal = MutableStateFlow(0)
    val occurrenceTotal: StateFlow<Int> = _occurrenceTotal.asStateFlow()

    /** Page to bring into view for the active occurrence; -1 when none. */
    private val _activePage = MutableStateFlow(-1)
    val activePage: StateFlow<Int> = _activePage.asStateFlow()

    /** Occurrence on the active page to emphasise; -1 when none / not yet known. */
    private val _activeRectIndexOnPage = MutableStateFlow(-1)
    val activeRectIndexOnPage: StateFlow<Int> = _activeRectIndexOnPage.asStateFlow()

    /**
     * One-shot "scroll the view to this page" requests, emitted only by explicit
     * search actions (a new search landing, next/prev navigation). Events rather
     * than state: re-collecting state after rotation would re-jump the view to the
     * match page and lose the reader's restored position. Emitted BEFORE the new
     * active occurrence is published, so the screen already knows it may pan to it.
     */
    private val _scrollToPage = MutableSharedFlow<Int>(extraBufferCapacity = 4)
    val scrollToPage: SharedFlow<Int> = _scrollToPage.asSharedFlow()

    /** Lazily-populated per-page highlights, keyed by page index. An entry without
     *  occurrences means "computed, nothing to draw"; entries are never replaced
     *  within one search. */
    private val _pageHighlights = MutableStateFlow<Map<Int, PdfHighlighter.PageHighlights>>(emptyMap())
    val pageHighlights: StateFlow<Map<Int, PdfHighlighter.PageHighlights>> = _pageHighlights.asStateFlow()

    private var searchJob: Job? = null
    private var countJob: Job? = null
    private var navJob: Job? = null
    // Serialises mutations to the rect cache + derived counts across the count pass,
    // navigation, and on-demand page computes.
    private val cacheMutex = kotlinx.coroutines.sync.Mutex()

    // Context retained so a page's rects can be computed lazily on visit.
    private var searchDocUri: String = ""
    private var searchUri: Uri? = null
    private var searchKeyword: String = ""
    private var searchPassword: String? = null
    /** False while a search only repaints a reloaded document: the reader stays put. */
    // @spec VIEW-SESS-003
    @Volatile private var landOnMatch = true
    // Bumped whenever the search context changes; a highlight compute started
    // under an older generation must never write into the new search's cache.
    @Volatile private var searchGeneration = 0

    /** Generation of the search still finding pages or counting matches; 0 when
     *  idle. Holding the generation, not a flag, keeps a replaced search that
     *  ends late from declaring the current one finished. */
    // @spec VIEW-MATCH-006
    private val _runningSearch = MutableStateFlow(0)
    val runningSearch: StateFlow<Int> = _runningSearch.asStateFlow()

    /**
     * Run an in-document search for [keyword]. Always proceeds regardless of file
     * size. Lists matching pages from the FTS index, positions the active occurrence,
     * and kicks off a background gated pass that counts occurrences per page so the
     * total settles to its true value. [preferredPage]/[preferredOccurrence] let a
     * global-search result open on the exact occurrence the user tapped.
     */
    fun runInDocumentSearch(
        docUri: String,
        keyword: String,
        password: String? = null,
        preferredPage: Int? = null,
        preferredOccurrence: Int = 0,
        land: Boolean = true,
    ) {
        val trimmed = keyword.trim()
        // Same live search (e.g. the screen recomposing after rotation): keep the
        // existing match state instead of resetting and re-jumping to a match page.
        if (docUri == searchDocUri && trimmed == searchKeyword && _matchPages.value.isNotEmpty()) {
            return
        }
        searchJob?.cancel()
        countJob?.cancel()
        navJob?.cancel()
        val parsedUri = runCatching { Uri.parse(docUri) }.getOrNull() ?: run { resetSearch(); return }
        // Same gate as content search: sanitize returns null for a query not worth
        // searching.
        // @spec VIEW-MATCH-005
        val sanitized = FtsQuerySanitizer.sanitize(trimmed) ?: run { resetSearch(); return }
        searchDocUri = docUri
        searchUri = parsedUri
        searchKeyword = trimmed
        searchPassword = password
        landOnMatch = land
        val generation = ++searchGeneration
        _runningSearch.value = generation
        searchJob = viewModelScope.launch(Dispatchers.IO) {
            // The page count is set once the text of every page is stored; before that the
            // index would pass off its first pages as the whole document. Read first, so that
            // an index pass that ends in between does no harm.
            // @spec VIEW-MATCH-003
            val doc = runCatching { documentDao.getByUri(docUri) }.getOrNull()
            val outdated = doc != null && textIsOutdated(doc)
            val pages = if (doc != null && doc.pageCount > 0 && !outdated) {
                searchRepository.searchPagesInDocument(sanitized, docUri)
            } else {
                emptyList()
            }
            _pageHighlights.value = emptyMap()
            _occurrenceTotal.value = 0
            _occurrenceOrdinal.value = 0
            _activePage.value = -1
            _activeRectIndexOnPage.value = -1
            _matchPages.value = pages
            if (pages.isEmpty()) {
                // A document that is not or not completely in the index (being read,
                // failed, encrypted, not kept, or edited since): scan the open file's text instead.
                val scanned = if (doc?.status == DocumentEntity.STATUS_INDEXED && !outdated) emptyList() else {
                    scanOpenDocument(trimmed, preferredPage ?: 0)
                }
                ensureActive()
                if (scanned.isEmpty()) {
                    _runningSearch.compareAndSet(generation, 0)
                    return@launch
                }
                recompute()
                startCountPass(generation)
                return@launch
            }
            // Land on the first occurrence at/after the start page (wrapping), so a page
            // that matched in FTS but has no drawable rects is skipped — unless the reader
            // tapped that very page.
            // @spec VIEW-SESS-001
            val startPage = preferredPage?.let { page -> pages.firstOrNull { it >= page } } ?: pages.first()
            val startIdx = pages.indexOf(startPage)
            var landed = false
            for (off in 0 until pages.size) {
                val p = pages[(startIdx + off) % pages.size]
                val n = rectsFor(p).occurrences.size
                if (n > 0 || p == preferredPage) {
                    if (land) _scrollToPage.tryEmit(p)
                    _activePage.value = p
                    _activeRectIndexOnPage.value = when {
                        n == 0 -> -1
                        p == startPage -> preferredOccurrence.coerceIn(0, n - 1)
                        else -> 0
                    }
                    landed = true
                    break
                }
            }
            if (!landed) {
                // Pages matched but none yielded rects (e.g. all heavy text pages that
                // OOM-skipped). Still position on the start page so search "works".
                if (land) _scrollToPage.tryEmit(startPage)
                _activePage.value = startPage
                _activeRectIndexOnPage.value = -1
            }
            recompute()
            startCountPass(generation)
        }
    }

    /**
     * Fallback in-document search for unindexed documents: walk every page's
     * MuPDF structured text with phrase-aware AND matching (mirroring FTS
     * semantics — every query phrase somewhere on the page, quoted phrases
     * adjacent), so page membership agrees with the phrase-aware highlighter
     * and the viewer never jumps to a "match" page with zero highlights.
     * Goes from [startPage] around to the page before it, publishes match pages
     * progressively and lands on the first match as soon as it's found, so the
     * reader isn't waiting on a full scan of a large file. Scanned pages without a text layer yield no words and
     * simply never match.
     */
    // @spec VIEW-MATCH-003
    private suspend fun scanOpenDocument(keyword: String, startPage: Int): List<Int> {
        val renderer = currentRenderer ?: return emptyList()
        if (NormalizedMatcher.phrasesOf(keyword).isEmpty()) return emptyList()
        val found = mutableListOf<Int>()
        for (i in 0 until renderer.pageCount) {
            val p = (startPage + i) % renderer.pageCount
            currentCoroutineContext().ensureActive()
            val words = runCatching { renderer.wordsForPage(p) }.getOrNull().orEmpty()
            if (words.isEmpty()) continue
            if (!NormalizedMatcher.matchesAllPhrases(pageTextOf(words), keyword)) continue
            // Reading a page cannot be interrupted, so a search replaced meanwhile
            // only learns it here, before it publishes anything.
            currentCoroutineContext().ensureActive()
            found += p
            _matchPages.value = found.sorted()
            if (found.size == 1) {
                // Land immediately on the first hit while the scan continues.
                val n = rectsFor(p).occurrences.size
                if (landOnMatch) _scrollToPage.tryEmit(p)
                _activePage.value = p
                _activeRectIndexOnPage.value = if (n > 0) 0 else -1
                recompute()
            }
        }
        return found
    }

    /**
     * Ensure rects for [page] are computed and cached, if [page] is a match page and
     * not already done. Called when a match page is scrolled to, so its highlights
     * paint even if the background count pass hasn't reached it yet.
     */
    fun ensurePageHighlights(page: Int) {
        if (page < 0 || page !in _matchPages.value) return
        if (_pageHighlights.value.containsKey(page)) return
        if (searchKeyword.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) { rectsFor(page) }
    }

    /**
     * Background gated pass: compute rects for every match page, one at a time, so the
     * occurrence total settles. Each page goes through [rectsFor], which shares the
     * single MuPDF render permit and catches per-page OOM — safe on huge files.
     */
    private fun startCountPass(generation: Int) {
        countJob?.cancel()
        countJob = viewModelScope.launch(Dispatchers.IO) {
            for (p in _matchPages.value) {
                if (!isActive) break
                rectsFor(p)
            }
            _runningSearch.compareAndSet(generation, 0)
        }
    }

    /**
     * Return rects for [page], computing and caching on first request. Cache writes
     * and the derived occurrence counts are guarded by [cacheMutex] so the count
     * pass, navigation, and scroll-driven computes don't race.
     */
    private suspend fun rectsFor(page: Int): PdfHighlighter.PageHighlights {
        _pageHighlights.value[page]?.let { return it }
        val uri = searchUri ?: return PdfHighlighter.PageHighlights(page, emptyList(), 0f, 0f)
        val keyword = searchKeyword
        if (keyword.isEmpty()) return PdfHighlighter.PageHighlights(page, emptyList(), 0f, 0f)
        val generation = searchGeneration
        val computed = computePageHighlights(uri, page, keyword, searchPassword)
        return cacheMutex.withLock {
            // A compute cancelled mid-flight, or started for a superseded search,
            // must not poison the new search's cleared cache (the uncontended
            // mutex fast path acquires without a cancellation check, and empty
            // entries are never recomputed).
            currentCoroutineContext().ensureActive()
            if (generation != searchGeneration) return@withLock computed
            _pageHighlights.value[page] ?: run {
                _pageHighlights.value = _pageHighlights.value + (page to computed)
                recomputeCounts()
                computed
            }
        }
    }

    /** OCR page → DB boxes (free); else text-layer page → lazy MuPDF rects,
     *  preferring the viewer's already-open document over a per-page reopen. */
    private suspend fun computePageHighlights(
        uri: Uri,
        page: Int,
        keyword: String,
        password: String?,
    ): PdfHighlighter.PageHighlights {
        ocrHighlightsForPage(page, keyword)?.let { return it }
        // Cancellation is rethrown, never swallowed: a cancelled compute falling
        // through the fallbacks would yield stale-keyword or empty rects.
        currentRenderer?.let { renderer ->
            try {
                renderer.withDocumentGated { doc ->
                    pdfHighlighter.findOnPageInDocument(doc, page, keyword)
                }?.let { return it }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
        }
        // Renderer closed / not ready — fall back to a one-shot open.
        return try {
            pdfHighlighter.findOnPage(uri, page, keyword, password)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            PdfHighlighter.PageHighlights(page, emptyList(), 0f, 0f)
        }
    }

    /**
     * Highlight rects for a single scanned page from its stored OCR word boxes.
     * Returns null when [page] is not an OCR page (caller falls back to text);
     * returns a (possibly empty-rect) result when it is, so we never recompute it.
     */
    // @spec VIEW-MATCH-002
    private suspend fun ocrHighlightsForPage(page: Int, keyword: String): PdfHighlighter.PageHighlights? {
        val renderer = currentRenderer ?: return null
        if (NormalizedMatcher.phrasesOf(keyword).isEmpty()) return null
        val rows = try {
            pageDao.ocrWordBoxes(searchDocUri, listOf(page))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        val row = rows?.firstOrNull() ?: return null
        val size = renderer.pageSize(page) ?: return PdfHighlighter.PageHighlights(page, emptyList(), 0f, 0f)
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return PdfHighlighter.PageHighlights(page, emptyList(), 0f, 0f)
        val occurrences = ocrOccurrences(OcrWordBoxes.decode(row.wordBoxesJson), keyword)
            .map { boxes -> boxes.map { RectF(it.left * w, it.top * h, it.right * w, it.bottom * h) } }
        return PdfHighlighter.PageHighlights(page, occurrences, w, h)
    }

    /**
     * Words for long-press selection on [page]: structured text when the page has
     * a text layer, else the OCR word boxes stored at index time — so selection
     * also works on scanned pages. Keyed by the open document's own URI (not the
     * search context, which only exists during an in-document search).
     */
    suspend fun wordsForPage(page: Int): List<MuPdfPageRenderer.WordBox> {
        val renderer = currentRenderer
        val textWords = renderer?.let { runCatching { it.wordsForPage(page) }.getOrNull() }.orEmpty()
        if (textWords.isNotEmpty()) return textWords
        val docUri = lastOpenedUri ?: return emptyList()
        val rows = runCatching { pageDao.ocrWordBoxes(docUri, listOf(page)) }.getOrNull()
        val row = rows?.firstOrNull() ?: return emptyList()
        val size = renderer?.pageSize(page) ?: return emptyList()
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return emptyList()
        val boxes = OcrWordBoxes.decode(row.wordBoxesJson)
        // OCR boxes carry no structural line order — derive it, so multi-word
        // selection unions per line and copies with line breaks on scans too.
        // @spec VIEW-SEL-008
        val lines = TextSelectionModel.assignLineIndices(
            boxes.map { TextSelectionModel.Box(it.left, it.top, it.right, it.bottom) },
        )
        return boxes.mapIndexed { i, box ->
            MuPdfPageRenderer.WordBox(
                box.text,
                RectF(box.left * w, box.top * h, box.right * w, box.bottom * h),
                lines[i],
            )
        }
    }

    fun nextOccurrence() = step(+1)

    fun prevOccurrence() = step(-1)

    /**
     * Step one occurrence in [dir] (+1 next, -1 prev). Walks matches within the active
     * page first, then advances to the adjacent match page that has rects (computing
     * lazily, wrapping around), skipping match pages with no drawable rects. When no
     * page has any, steps through the match pages themselves.
     */
    // @spec VIEW-MATCH-008
    private fun step(dir: Int) {
        val pages = _matchPages.value
        if (pages.isEmpty()) return
        navJob?.cancel()
        // IO, not Main: an uncached page runs native structured-text extraction here.
        navJob = viewModelScope.launch(Dispatchers.IO) {
            val page = _activePage.value
            val onPage = if (page >= 0) rectsFor(page).occurrences.size else 0
            val target = _activeRectIndexOnPage.value + dir
            if (page >= 0 && target in 0 until onPage) {
                _activeRectIndexOnPage.value = target
                recompute()
                return@launch
            }
            val base = pages.indexOf(page).coerceAtLeast(0)
            for (off in 1..pages.size) {
                val p = pages[((base + dir * off) % pages.size + pages.size) % pages.size]
                val n = rectsFor(p).occurrences.size
                if (n > 0) {
                    _scrollToPage.tryEmit(p)
                    _activePage.value = p
                    _activeRectIndexOnPage.value = if (dir > 0) 0 else n - 1
                    recompute()
                    return@launch
                }
            }
            val adjacent = pages[(base + dir).mod(pages.size)]
            _scrollToPage.tryEmit(adjacent)
            _activePage.value = adjacent
        }
    }

    fun clearSearch() = resetSearch()

    /** Recompute the displayed ordinal/total from the rects cached so far. Total only
     *  counts computed pages, so it grows as the count pass fills in. */
    private fun recomputeCounts() {
        val pages = _matchPages.value
        val hl = _pageHighlights.value
        var total = 0
        for (p in pages) total += hl[p]?.occurrences?.size ?: 0
        val active = _activePage.value
        val rect = _activeRectIndexOnPage.value
        val ordinal = if (active < 0 || rect < 0) {
            0
        } else {
            var before = 0
            for (p in pages) {
                if (p == active) break
                before += hl[p]?.occurrences?.size ?: 0
            }
            before + rect + 1
        }
        _occurrenceOrdinal.value = ordinal
        _occurrenceTotal.value = maxOf(total, ordinal)
    }

    private suspend fun recompute() = cacheMutex.withLock { recomputeCounts() }

    private fun resetSearch() {
        searchJob?.cancel()
        countJob?.cancel()
        navJob?.cancel()
        searchGeneration++
        _runningSearch.value = 0
        _matchPages.value = emptyList()
        _pageHighlights.value = emptyMap()
        _occurrenceOrdinal.value = 0
        _occurrenceTotal.value = 0
        _activePage.value = -1
        _activeRectIndexOnPage.value = -1
        searchDocUri = ""
        searchUri = null
        searchKeyword = ""
        searchPassword = null
    }

    // ── Scroll mode ───────────────────────────────────────────────────────────

    val scrollHorizontal: StateFlow<Boolean> = safRepository.viewerScrollHorizontal
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun toggleScrollMode() {
        appScope.launch {
            safRepository.setViewerScrollHorizontal(!scrollHorizontal.value)
        }
    }

    // ── Bookmarks ─────────────────────────────────────────────────────────────

    sealed class BookmarkEvent {
        data class Added(val id: Long, val page: Int) : BookmarkEvent()
        data object Removed : BookmarkEvent()
    }

    /** One-shot add/remove notifications driving the snackbar ("Bookmarked p. N —
     *  Add note"). Events, not state: replaying on rotation would re-show it. */
    private val _bookmarkEvents = MutableSharedFlow<BookmarkEvent>(extraBufferCapacity = 4)
    val bookmarkEvents: SharedFlow<BookmarkEvent> = _bookmarkEvents.asSharedFlow()

    // @spec LIB-EXT-025
    @OptIn(ExperimentalCoroutinesApi::class)
    val bookmarks: StateFlow<List<BookmarkEntity>> = openedUri
        .combine(externalDocuments.movedTo) { uri, movedTo -> movedTo[uri] ?: uri }
        .distinctUntilChanged()
        .flatMapLatest { uri ->
            if (uri == null) flowOf(emptyList()) else bookmarkDao.observeForDocument(uri)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Where the file of [uri] is now: a password PDF that was saved or found in the library
     *  stays open at its old address, which Lumen may no longer read. */
    // @spec LIB-EXT-025
    val movedTo: StateFlow<Map<String, String>> = externalDocuments.movedTo

    fun addressNow(uri: String): String = externalDocuments.movedTo.value[uri] ?: uri

    /** Runs [write] with the address that the user data of [uri] belongs to now, under the
     *  lock that is held while it moves. */
    // @spec LIB-EXT-025
    private suspend fun writeUserData(uri: String, write: suspend (String) -> Unit) =
        externalRecordMutex.withLock { write(addressNow(uri)) }

    /** Toggle a bookmark on [page]: adds when absent, removes when present. On the
     *  application scope, because a redirect may be about to close this viewer. */
    fun toggleBookmark(page: Int) {
        val openUri = lastOpenedUri ?: return
        if (page < 0) return
        appScope.launch {
            writeUserData(openUri) { uri ->
                val existing = bookmarkDao.getByPage(uri, page)
                if (existing != null) {
                    bookmarkDao.deleteById(existing.id)
                    _bookmarkEvents.tryEmit(BookmarkEvent.Removed)
                } else {
                    val id = bookmarkDao.insert(
                        BookmarkEntity(docUri = uri, pageNumber = page, createdAt = System.currentTimeMillis())
                    )
                    _bookmarkEvents.tryEmit(BookmarkEvent.Added(id, page))
                }
            }
        }
    }

    fun setBookmarkNote(id: Long, note: String) {
        appScope.launch {
            bookmarkDao.updateNote(id, note.trim().ifBlank { null })
        }
    }

    fun deleteBookmark(id: Long) {
        appScope.launch {
            bookmarkDao.deleteById(id)
            _bookmarkEvents.tryEmit(BookmarkEvent.Removed)
        }
    }

    private var outdatedText: Pair<Any, Boolean>? = null

    /** Whether the file of the indexed [doc] holds other text than the index. Asked once per
     *  opening and stored text: some storage apps answer slowly. */
    // @spec VIEW-MATCH-010
    private suspend fun textIsOutdated(doc: DocumentEntity): Boolean {
        if (doc.status != DocumentEntity.STATUS_INDEXED || doc.lastModified <= 0 && doc.sizeBytes <= 0) return false
        val asked = listOf(currentRenderer, doc.uri, doc.lastModified, doc.sizeBytes)
        outdatedText?.takeIf { it.first == asked }?.let { return it.second }
        return externalDocuments.fileChanged(doc.uri).also { outdatedText = asked to it }
    }

    // ── Reading progress ──────────────────────────────────────────────────────

    private var savePageJob: Job? = null

    /**
     * Record the page currently on screen. The DataStore write is debounced (a
     * fling emits every page it crosses) and runs on the application scope so the
     * final position lands even if the user exits the viewer inside the window.
     */
    fun noteCurrentPage(uri: String, page: Int) {
        lastViewedPage = page
        if (openedPage < 0) openedPage = page
        if (page != openedPage) hasTurnedPage = true
        // Looking at the page a chat or a search result opened is not reading on: the place
        // the viewer offers to resume stays until the reader turns a page.
        // @spec VIEW-RESUME-002
        // A page this file does not have is the place of an older file at the same address.
        val pages = currentRenderer?.pageCount ?: Int.MAX_VALUE
        if (!hasTurnedPage && (resumePage ?: -1) in 0 until pages) return
        savePageJob?.cancel()
        savePageJob = appScope.launch {
            delay(400)
            writeUserData(uri) { safRepository.saveLastPage(it, page) }
        }
    }
}

/** What the viewer shows of a decided offer: only keeping the single file, and nothing for a
 *  PDF opened with a password, whose text Lumen would not store. */
// @spec LIB-EXT-007, LIB-EXT-021
internal fun presentedOffer(decided: ExternalAccessOffer, locked: Boolean): ExternalAccessOffer =
    if (locked || decided == ExternalAccessOffer.NONE) ExternalAccessOffer.NONE else ExternalAccessOffer.KEEP_FILE

/** [words] joined in reading order as the highlighter sees them: a newline between
 *  lines lets the matcher join a word hyphenated across them. */
// @spec VIEW-MATCH-003
internal fun pageTextOf(words: List<MuPdfPageRenderer.WordBox>): String = buildString {
    words.forEachIndexed { i, w ->
        if (i > 0) append(if (w.line == words[i - 1].line) ' ' else '\n')
        append(w.text)
    }
}

/** The [boxes] each occurrence of [keyword] on a scanned page covers. They hold about one
 *  word each, so the matcher reads them joined: a phrase can span several. */
// @spec VIEW-MATCH-002
internal fun ocrOccurrences(boxes: List<NormWord>, keyword: String): List<List<NormWord>> {
    // A line break joins a box ending in a hyphen with the next, so only where the line ends.
    val lines = TextSelectionModel.assignLineIndices(
        boxes.map { TextSelectionModel.Box(it.left, it.top, it.right, it.bottom) },
    )
    val text = buildString {
        boxes.forEachIndexed { i, box ->
            append(box.text).append(if (i < boxes.lastIndex && lines[i + 1] != lines[i]) '\n' else ' ')
        }
    }
    val boxAt = boxes.flatMapIndexed { i, box -> List(box.text.length + 1) { i } }
    var lastBox = -1
    return NormalizedMatcher.findMatches(text, keyword)
        .sortedWith(compareBy({ it.first }, { -it.last }))
        // Several matches in one box, or inside a longer match, are one place to go to.
        .filter { span -> (boxAt[span.last] > lastBox).also { if (it) lastBox = boxAt[span.last] } }
        .map { span -> boxes.subList(boxAt[span.first], boxAt[span.last] + 1) }
}

/** What the reader is told when a PDF does not open. The library's own error text
 *  never reaches the screen, and a retry is offered only where it can help. */
// @spec VIEW-FAIL-001
internal fun openFailure(cause: Throwable?): PdfViewerViewModel.DocumentState.Failed {
    // MuPDF rethrows what the file stream threw as its own exception, so the
    // original type often survives only in the message.
    val msg = cause?.message.orEmpty()
    fun says(vararg parts: String) = parts.any { msg.contains(it, ignoreCase = true) }
    val (text, canRetry) = when {
        cause is OutOfMemoryError || says("Failed to allocate", "OutOfMemory", "OOM") ->
            OOM_MESSAGE to true
        cause is SecurityException || says("permission") ->
            "Lumen can't read this PDF now.\nAdd its folder again in Settings › Data. You don't need to remove it first." to false
        cause is FileNotFoundException || says("FileNotFound", "No such file") ->
            "File not found.\nThis PDF may have been moved or deleted." to true
        // A pipe instead of a real file: some apps stream what they share.
        says("Illegal seek", "ESPIPE") ->
            "The other app doesn't let Lumen read this PDF directly.\nSave it to your device, then open it from there." to false
        cause is IOException || says("IOException") ->
            "Couldn't read this PDF." to true
        else -> "This PDF looks damaged and can't be opened." to false
    }
    return PdfViewerViewModel.DocumentState.Failed(text, canRetry)
}

private const val OOM_MESSAGE =
    "This PDF requires too much memory to display. Close other apps and try again, " +
        "or view it on a PC if it contains many high-resolution scanned pages."
