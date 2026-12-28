package com.lumen.app.ui.viewer

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Bookmarks
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.BrightnessHigh
import androidx.compose.material.icons.filled.BrightnessLow
import androidx.compose.material.icons.filled.BrightnessMedium
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pin
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.lumen.app.MainActivity
import com.lumen.app.data.db.FtsQuerySanitizer
import com.lumen.app.data.db.entity.BookmarkEntity
import com.lumen.app.data.fs.ExternalAccessOffer
import com.lumen.app.data.fs.ExternalAccessPickerTargets
import com.lumen.app.data.fs.LumenPdfsFolder
import com.lumen.app.data.fs.savePdfCopy
import com.lumen.app.data.pdf.PdfHighlighter
import com.lumen.app.data.pdf.withMuPdfDocument
import com.lumen.app.domain.model.DocumentTitles
import com.lumen.app.domain.usecase.KeepExternalAccessUseCase
import com.lumen.app.ui.common.PickFolder
import com.lumen.app.ui.common.QuickPickFolder
import com.lumen.app.ui.common.quantity
import com.lumen.app.ui.common.quickPickInitialUriString
import com.lumen.app.ui.common.rememberTextFieldValue
import com.lumen.app.ui.theme.LocalLumenDarkTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.math.roundToInt

// A PDF chosen again from the error screen may turn out to be password-protected.
// @spec VIEW-EXT-006
private const val MSG_KEPT = "This PDF stays searchable for 7 days unless it's password-protected. " +
    "Opening it again restarts the 7 days."

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PdfViewerScreen(
    uri: String,
    pageNumber: Int,
    filename: String,
    keyword: String = "",
    occurrence: Int = 0,
    // External VIEW-intent request id (0 for in-app opens): a redelivery of
    // the SAME document changes only this value, and it must re-attempt the
    // open — the redelivery carries a fresh transient grant that can recover
    // a Failed/expired state (VIEW-EXT-010).
    deliveryId: Long = 0L,
    onBack: () -> Unit,
    // A file rename changed the document's URI: the host replaces this nav
    // entry so the route arguments carry the new URI (LIB-REN-008).
    onRenamed: (newUri: String, newFilename: String, page: Int, search: String) -> Unit = { _, _, _, _ -> },
    viewModel: PdfViewerViewModel = hiltViewModel(),
    libraryViewModel: com.lumen.app.ui.library.LibraryViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val view = LocalView.current
    val activity = context as? Activity
    // The resolved Theme setting, not the system theme: the viewer's status-bar
    // contrast and canvas colors must follow the user's choice. Only the chrome
    // and the canvas AROUND pages are themed — page content renders exactly as
    // the document specifies, never inverted.
    // @spec SET-APPEAR-003, SET-APPEAR-004
    val isDarkTheme = LocalLumenDarkTheme.current
    val parsedUriIsValid = remember(uri) { runCatching { Uri.parse(uri) }.getOrNull() != null }

    val documentState by viewModel.documentState.collectAsState()
    val scrollHorizontal by viewModel.scrollHorizontal.collectAsState()
    val matchPages by viewModel.matchPages.collectAsState()
    val occurrenceOrdinal by viewModel.occurrenceOrdinal.collectAsState()
    val occurrenceTotal by viewModel.occurrenceTotal.collectAsState()
    val activePage by viewModel.activePage.collectAsState()
    val activeRectIndexOnPage by viewModel.activeRectIndexOnPage.collectAsState()
    val pageHighlights by viewModel.pageHighlights.collectAsState()
    val bookmarks by viewModel.bookmarks.collectAsState()
    val runningSearch by viewModel.runningSearch.collectAsState()
    // Make-permanent offer state for the CURRENT external document (null for
    // library documents); decided once per open by the ViewModel.
    // @spec VIEW-EXT-003
    val externalAccess by viewModel.externalAccess.collectAsState()

    // ── Viewer-only Compose state ─────────────────────────────────────────────
    // Per-document state carries the document URI as its remember key: a
    // singleTop swap into a live viewer (an external VIEW intent) reuses this
    // nav entry, and the old document's search/password/dialog state must not
    // survive into the new one. Cross-document prefs (brightness, controls)
    // stay unkeyed.
    // @spec VIEW-SESS-002
    //
    // Page currently on screen, surviving process death (the ViewModel doesn't).
    // After rotation the ViewModel remembers where the reader actually was; after
    // process death this does; only a fresh open starts at the nav-arg page.
    // @spec VIEW-SESS-001
    var savedViewedPage by rememberSaveable(uri) { mutableIntStateOf(-1) }
    // True only when the process was killed mid-session: the saveable page
    // survived while the ViewModel restarted empty.
    val restoredAfterProcessDeath = remember(uri) {
        viewModel.lastViewedPage < 0 && savedViewedPage >= 0
    }
    val initialPage = viewModel.lastViewedPage.takeIf { it >= 0 }
        ?: savedViewedPage.takeIf { it >= 0 }
        ?: pageNumber
    val displayPage = remember(uri) { mutableIntStateOf(initialPage) }
    val pageCount = remember(uri) { mutableIntStateOf(0) }
    var showPageJump by rememberSaveable(uri) { mutableStateOf(false) }
    var pageJumpInput by rememberSaveable(uri) { mutableStateOf("") }
    var showPasswordPrompt by remember(uri) { mutableStateOf(false) }
    // Saveable: losing this on rotation reopened an unlocked encrypted PDF with a
    // null password and re-prompted the reader.
    var activePdfPassword by rememberSaveable(uri) { mutableStateOf<String?>(null) }
    // Counts password submissions so resubmitting an identical (wrong) password
    // still retries the open — the password value alone can't key the open effect.
    // @spec VIEW-LOCK-001
    var passwordAttempt by rememberSaveable(uri) { mutableIntStateOf(0) }
    // When opened from global search, pre-fill the in-document search bar with the
    // keyword so the reader can immediately step between occurrences.
    var isViewerSearchActive by rememberSaveable(uri) { mutableStateOf(keyword.isNotBlank()) }
    var viewerSearchText by rememberSaveable(uri) { mutableStateOf(keyword) }
    fun openSearch() = if (isViewerSearchActive) viewerSearchText.trim() else ""
    // The query whose highlights stay on screen when the search bar is hidden.
    // Cleared on explicit dismiss (X / toggle off) — falling back to the nav-arg
    // keyword there resurrected the original search and teleported the view back
    // to its first match.
    var committedQuery by rememberSaveable(uri) { mutableStateOf(keyword) }
    // Pass the tapped occurrence to the first search only.
    var initialSearchDone by rememberSaveable(uri) { mutableStateOf(false) }
    var resumePromptShown by rememberSaveable(uri) { mutableStateOf(false) }
    // After process death the restored query re-runs only to rebuild highlights
    // and counts — its landing jump must not steal the restored reading position.
    // Fresh opens and rotation never set this flag.
    // @spec VIEW-SESS-001
    val restoredQuery = remember(uri) {
        (if (isViewerSearchActive) viewerSearchText else committedQuery).trim()
    }
    var suppressRestoredSearchJump by remember(uri) {
        mutableStateOf(restoredAfterProcessDeath && FtsQuerySanitizer.canSearch(restoredQuery))
    }
    // The view may pan to the active match only once a search action of this
    // composition asked for it: a restored or rotated viewer shows the same match
    // as active while the reader may have moved on.
    // @spec VIEW-SESS-001
    var panToMatch by remember(uri) { mutableStateOf(false) }
    // Highlights last handed to the view, to tell a new query from a growing one.
    var paintedHighlights by remember(uri) {
        mutableStateOf(emptyMap<Int, PdfHighlighter.PageHighlights>())
    }
    var showBrightnessSlider by remember { mutableStateOf(false) }
    var showOverflowMenu by remember { mutableStateOf(false) }
    var showBookmarksSheet by remember(uri) { mutableStateOf(false) }
    var noteDialogBookmarkId by rememberSaveable(uri) { mutableStateOf<Long?>(null) }
    var noteDialogText by rememberSaveable(uri) { mutableStateOf("") }
    var deleteAskId by rememberSaveable(uri) { mutableStateOf<Long?>(null) }
    // Seed from the system brightness so opening the slider doesn't jump the
    // screen to an arbitrary 50%; the override only applies once the user drags.
    val systemBrightness = remember {
        runCatching {
            android.provider.Settings.System.getInt(
                context.contentResolver,
                android.provider.Settings.System.SCREEN_BRIGHTNESS,
            ) / 255f
        }.getOrDefault(0.5f).coerceIn(0f, 1f)
    }
    // The override lives in the window, which a turned phone makes anew.
    var brightness by rememberSaveable { mutableFloatStateOf(systemBrightness) }
    var brightnessTouched by rememberSaveable { mutableStateOf(false) }
    var showControls by remember { mutableStateOf(true) }
    var controlsTouchTick by remember { mutableIntStateOf(0) }
    var zoomPercent by remember(uri) { mutableIntStateOf(100) }
    // True while the fast-scroll thumb is dragged or a fling runs — the zoom
    // pill yields to the thumb (they share the right edge).
    var scrollActivity by remember { mutableStateOf(false) }

    // Auto-hiding chrome is unreachable under TalkBack: the canvas-tap toggle is
    // unannounced and a hidden pill leaves the semantics tree. Keep chrome up.
    // @spec VIEW-PILL-003
    var touchExplorationEnabled by remember { mutableStateOf(false) }
    DisposableEffect(Unit) {
        val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE)
            as android.view.accessibility.AccessibilityManager
        touchExplorationEnabled = am.isTouchExplorationEnabled
        val listener = android.view.accessibility.AccessibilityManager
            .TouchExplorationStateChangeListener { touchExplorationEnabled = it }
        am.addTouchExplorationStateChangeListener(listener)
        onDispose { am.removeTouchExplorationStateChangeListener(listener) }
    }

    // A PDF opened with a password stays at its old address when it is saved or handed over.
    // If Android ends the app then, that address is dead and only this leads to the PDF.
    // @spec VIEW-EXT-014
    var copyUri by rememberSaveable(uri) { mutableStateOf<String?>(null) }
    val copyAtStart = remember(uri) { copyUri.takeIf { restoredAfterProcessDeath } }
    val movedTo by viewModel.movedTo.collectAsState()
    LaunchedEffect(uri, movedTo) { if (copyAtStart == null) copyUri = movedTo[uri] }
    // Like every move of the viewer it waits while a note is being typed.
    // @spec VIEW-EXT-012
    LaunchedEffect(uri, noteDialogBookmarkId) {
        if (noteDialogBookmarkId == null) copyAtStart?.let { onRenamed(it, filename, savedViewedPage, openSearch()) }
    }

    val pdfDocView = remember { mutableStateOf<PdfDocumentView?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    // Details sheet for the open document (library documents only). The Open
    // action is hidden — the document is already open. A successful file rename
    // swaps this screen to the new URI at the current page.
    // @spec LIB-REN-007, LIB-REN-008
    val libraryDocument by viewModel.libraryDocument.collectAsState()
    // Live, so that a new name shows at once.
    // @spec SEARCH-UI-006
    val customTitles by libraryViewModel.customTitles.collectAsState()
    val resolvedTitle = libraryDocument?.takeIf { it.uri == uri }?.let {
        DocumentTitles.displayTitle(customTitles[it.uri], it.derivedTitle, it.filename)
    }
    com.lumen.app.ui.library.LibraryDocumentSheetHost(
        viewModel = libraryViewModel,
        // "Open PDF" is hidden here, so only the bookmarks in the sheet call this.
        onOpenDocument = { _, _, page -> pdfDocView.value?.jumpToPage(page, animate = true) },
        snackbarHostState = snackbarHostState,
        showOpenAction = false,
        onFileRenamed = { newUri, newFilename ->
            onRenamed(newUri, newFilename, viewModel.lastViewedPage.coerceAtLeast(0), openSearch())
        },
    )

    // "Save a copy" — the reader picks a destination via the system file picker;
    // the PDF bytes are streamed there directly, never through app storage.
    val saveCopyLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/pdf"),
    ) { dest ->
        if (dest != null) {
            scope.launch {
                val saved = withContext(Dispatchers.IO) {
                    savePdfCopy(context.contentResolver, Uri.parse(viewModel.addressNow(uri)), dest)
                }
                snackbarHostState.showSnackbar(if (saved) "Copy saved" else "Couldn't save copy")
            }
        }
    }

    // ── External-access offer plumbing ────────────────────────────────────────
    // Saving copies the PDF into Lumen's library folder; keeping the single file is for a PDF
    // whose access would otherwise die with the next VIEW intent. Pickers pre-aim via
    // EXTRA_INITIAL_URI targets built from the document id (LIB-EXT-013).

    // @spec VIEW-EXT-013
    val savingUris by viewModel.saving.collectAsState()
    val saving = uri in savingUris
    val askForSaveFolder by viewModel.askForSaveFolder.collectAsState()
    // null = still being created, false = the user has to create it.
    var saveFolderReady by remember(uri) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(askForSaveFolder) {
        if (askForSaveFolder) {
            saveFolderReady = null
            saveFolderReady = withContext(Dispatchers.IO) {
                Build.VERSION.SDK_INT >= 29 && LumenPdfsFolder.ensureExists(context)
            }
        }
    }
    val saveFolderLauncher = rememberLauncherForActivityResult(
        PickFolder(),
    ) { tree -> if (tree != null) viewModel.saveToLumenPdfs(uri, filename, tree) }
    // The reader tapped the page to hide the offer: a zoom brings back only the controls.
    // @spec VIEW-EXT-003
    var offerHidden by remember(uri) { mutableStateOf(false) }
    // Single-file re-pick, pre-aimed at the containing folder when one is
    // derivable. The contract is remembered per document URI, and the
    // banner's document URI is captured at LAUNCH time — a document swap while
    // the picker is up must not misclassify the pick against the new document.
    // @spec VIEW-EXT-004, VIEW-EXT-006
    var keepAccessOriginal by rememberSaveable(uri) { mutableStateOf<String?>(null) }
    val keepFileContract = remember(uri) {
        object : ActivityResultContracts.OpenDocument() {
            override fun createIntent(context: Context, input: Array<String>): Intent =
                super.createIntent(context, input).apply {
                    ExternalAccessPickerTargets.containingFolderInitialUri(uri)?.let { aim ->
                        putExtra(DocumentsContract.EXTRA_INITIAL_URI, Uri.parse(aim))
                    }
                }
        }
    }
    val keepFileLauncher = rememberLauncherForActivityResult(keepFileContract) { picked ->
        val original = keepAccessOriginal
        keepAccessOriginal = null
        if (picked != null && original != null) {
            viewModel.onKeepAccessPicked(original, picked, filename)
        } else if (original != null) {
            scope.launch {
                snackbarHostState.showSnackbar(
                    "Nothing was kept. If you couldn't find the file, save it from the other app first, then try again."
                )
            }
        }
    }
    val chooseFile: () -> Unit = {
        // One picker at a time: a double tap would open two, and only the first
        // answer counts.
        if (keepAccessOriginal == null) {
            keepAccessOriginal = uri
            runCatching { keepFileLauncher.launch(arrayOf("application/pdf")) }
                .onSuccess {
                    Toast.makeText(context, "Find “$filename” and tap it", Toast.LENGTH_LONG).show()
                }
                .onFailure {
                    keepAccessOriginal = null
                    scope.launch { snackbarHostState.showSnackbar("Couldn't open the file picker") }
                }
        }
    }

    // Keep-access outcomes that leave the document where it is.
    // @spec VIEW-EXT-006
    LaunchedEffect(Unit) {
        viewModel.keepAccessEvents.collect { event ->
            when (val result = event.result) {
                is KeepExternalAccessUseCase.Result.Kept -> snackbarHostState.showSnackbar(MSG_KEPT)
                is KeepExternalAccessUseCase.Result.Failed -> snackbarHostState.showSnackbar(result.message)
                else -> Unit
            }
        }
    }

    // The document is at a different URI now: the nav entry is replaced (the same
    // replace pattern a file rename uses — the old URI's stores were re-keyed). Not
    // while a bookmark note is being typed; an open search goes along. Toasts, because
    // the replacement would take a snackbar away with it.
    // @spec VIEW-EXT-002, VIEW-EXT-006, VIEW-EXT-011, VIEW-EXT-012
    val redirect by viewModel.redirect.collectAsState()
    LaunchedEffect(uri, redirect, noteDialogBookmarkId) {
        val event = redirect?.takeIf { it.docUri == uri && noteDialogBookmarkId == null } ?: return@LaunchedEffect
        fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()
        when (val result = event.result) {
            is KeepExternalAccessUseCase.Result.Rekeyed -> {
                toast(MSG_KEPT)
                onRenamed(result.newUri, event.newDisplayName ?: filename, displayPage.intValue, openSearch())
            }
            is KeepExternalAccessUseCase.Result.DifferentDocument -> {
                toast("That's a different PDF. It's searchable for 7 days unless it's password-protected.")
                onRenamed(result.newUri, event.newDisplayName ?: "PDF", 0, "")
            }
            is KeepExternalAccessUseCase.Result.AlreadySearchable -> {
                if (event.fromPick) {
                    toast(
                        if (result.sameDocument) "This PDF is in one of your Lumen folders."
                        else "That's a different PDF. It's in one of your Lumen folders."
                    )
                }
                onRenamed(
                    result.uri,
                    event.newDisplayName ?: if (result.sameDocument) filename else "PDF",
                    if (result.sameDocument) displayPage.intValue else 0,
                    if (result.sameDocument) openSearch() else "",
                )
            }
            else -> Unit
        }
    }

    // The query whose occurrences drive the overlay: the in-document search text
    // while the bar is open, otherwise the last committed query.
    val effectiveQuery = (if (isViewerSearchActive) viewerSearchText else committedQuery).trim()
    val viewerSearchQuery = viewerSearchText.trim()
    // Loaded FOR THIS URI: during a singleTop swap the old document's Loaded
    // state is still current for a frame and must not gate the new document's
    // resume/search effects open.
    val isLoaded =
        (documentState as? PdfViewerViewModel.DocumentState.Loaded)?.uri == uri
    val viewerChromeColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.96f)
    val statusBarScrimColor = MaterialTheme.colorScheme.surfaceVariant
    val canvasBackground = MaterialTheme.colorScheme.surfaceVariant.toArgb()
    val canvasDivider = MaterialTheme.colorScheme.outlineVariant.toArgb()
    val statusBarColor = statusBarScrimColor.toArgb()
    var topBarHeightPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val topBarHeightDp = with(density) { topBarHeightPx.toDp() }
    val isFailed = documentState is PdfViewerViewModel.DocumentState.Failed
    val isLocked = documentState is PdfViewerViewModel.DocumentState.NeedsPassword && !showPasswordPrompt
    val topChromePadding by animateDpAsState(
        targetValue = if (showControls || isViewerSearchActive) topBarHeightDp else 0.dp,
        animationSpec = tween(180),
        label = "viewer_top_chrome_padding",
    )

    // Back undoes a followed link for as long as the reader stays where it led.
    // @spec VIEW-LINK-007
    val followedLink = viewModel.followedLinks.lastOrNull()
    // The page number changes once half of the page is gone, which is where many footnotes are.
    var pagesShown by remember(uri) { mutableStateOf(IntRange.EMPTY) }
    val atLinkTarget = followedLink != null &&
        (displayPage.intValue == followedLink.to || followedLink.to in pagesShown)
    fun returnFromLink() {
        val link = viewModel.followedLinks.removeLastOrNull() ?: return
        pdfDocView.value?.returnTo(link.from, link.place)
    }
    BackHandler(enabled = atLinkTarget) { returnFromLink() }
    // An address the reader should see before it opens.
    // @spec VIEW-LINK-004
    var addressToOpen by rememberSaveable(uri) { mutableStateOf<String?>(null) }

    // System Back closes the in-document search before leaving the screen.
    BackHandler(enabled = isViewerSearchActive) {
        isViewerSearchActive = false
        viewerSearchText = ""
        committedQuery = ""
    }

    // Declared last, so it comes before the search bar and the way back.
    // @spec VIEW-SEL-006
    var textSelected by remember { mutableStateOf(false) }
    BackHandler(enabled = textSelected) { pdfDocView.value?.clearTextSelection() }

    val focusManager = LocalFocusManager.current
    fun say(message: String) {
        // Only the newest matters. One with a button keeps its time.
        snackbarHostState.currentSnackbarData?.takeIf { it.visuals.actionLabel == null }?.dismiss()
        scope.launch { snackbarHostState.showSnackbar(message) }
    }
    fun openAddress(address: String) = handleExternalLink(context, address) { say("No app can open this link") }

    // ── Open the document on first composition / when password changes ───────
    // passwordAttempt keys the effect so resubmitting an identical password
    // still retries instead of silently doing nothing. deliveryId keys it so a
    // singleTop REDELIVERY of the same external document re-attempts the open
    // with the fresh grant it carries — without it, a viewer stuck on the
    // expired screen ignores the very reopen the screen asks for (the VM's
    // no-op guard keeps an already-Loaded document from reloading).
    // @spec VIEW-LOCK-001, VIEW-EXT-010
    LaunchedEffect(uri, activePdfPassword, passwordAttempt, deliveryId) {
        if (!parsedUriIsValid || copyAtStart != null) return@LaunchedEffect
        viewModel.openDocument(uri, activePdfPassword, displayName = filename, delivery = deliveryId)
    }

    // Another app can hand over a PDF while the details of this one are open.
    // @spec VIEW-SESS-002
    LaunchedEffect(uri) {
        libraryViewModel.hideDetailOfOthers(uri)
    }

    // The file can be edited in another app while Lumen is in the background.
    // @spec VIEW-SESS-003
    LifecycleEventEffect(Lifecycle.Event.ON_START) { viewModel.reloadIfReplaced() }

    // ── React to VM state transitions ─────────────────────────────────────────
    LaunchedEffect(documentState) {
        when (documentState) {
            is PdfViewerViewModel.DocumentState.NeedsPassword -> {
                showPasswordPrompt = true
                showControls = true
            }
            is PdfViewerViewModel.DocumentState.Failed -> {
                // Another password would not help.
                showPasswordPrompt = false
                showControls = true
            }
            is PdfViewerViewModel.DocumentState.Loaded -> {
                if (showPasswordPrompt) showPasswordPrompt = false
            }
            else -> Unit
        }
    }

    // Status-bar contrast — keep the icon contrast aligned with the app theme.
    if (activity != null) {
        // Captured during composition, before the SideEffect below paints the
        // opaque scrim color over it, so leaving the viewer restores the host
        // screens' status bar instead of leaking the scrim everywhere.
        val previousStatusBarColor = remember { activity.window.statusBarColor }
        SideEffect {
            val window = activity.window
            window.statusBarColor = statusBarColor
            WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = !isDarkTheme
        }
        DisposableEffect(Unit) {
            onDispose {
                val window = activity.window
                val lp = window.attributes
                lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                window.attributes = lp
                // A viewer entry replaced in place (the LIB-REN-008 rename swap)
                // composes under the previous viewer's scrim, so the captured
                // color can itself be the scrim — restoring it would leak the
                // scrim onto every later screen; fall back to the edge-to-edge
                // default instead.
                window.statusBarColor =
                    if (previousStatusBarColor == statusBarColor) android.graphics.Color.TRANSPARENT
                    else previousStatusBarColor
            }
        }
    }

    // The keep offer shows with the other controls: a tap on the page hides both.
    // @spec VIEW-EXT-003
    val access = externalAccess?.takeIf { it.docUri == uri && isLoaded }
    val offerVisible = access != null && (access.offer != ExternalAccessOffer.NONE || access.introduceSaving) &&
        showControls && !offerHidden && !isViewerSearchActive

    // Auto-hide controls after 4.2s — but never while an error, password prompt
    // or offer is shown (the toolbar is the only way out), and never under
    // touch exploration (hidden chrome is unreachable to a screen reader).
    // @spec VIEW-PILL-001, VIEW-PILL-003, VIEW-EXT-003
    LaunchedEffect(
        showControls, controlsTouchTick, isFailed, isLocked, showOverflowMenu, touchExplorationEnabled, offerVisible,
        isViewerSearchActive,
    ) {
        if (showControls && !isViewerSearchActive && !isFailed && !isLocked &&
            !showOverflowMenu && !touchExplorationEnabled && !offerVisible
        ) {
            delay(4200)
            showControls = false
            showBrightnessSlider = false
        }
    }

    // Brightness override — only after the user has actually dragged the slider.
    LaunchedEffect(brightness, brightnessTouched) {
        if (brightnessTouched) {
            val window = activity?.window
            if (window != null) {
                val lp = window.attributes
                lp.screenBrightness = brightness
                window.attributes = lp
            }
        }
    }

    // Resume-at-last-page snackbar. The saved page is captured by the ViewModel
    // before this session writes any progress, so this cannot race the first save.
    LaunchedEffect(uri, isLoaded) {
        if (!isLoaded || resumePromptShown) return@LaunchedEffect
        val lastPage = viewModel.resumePage?.takeIf { it >= 0 } ?: return@LaunchedEffect
        // The file may have fewer pages now than when the page was saved.
        val pages = (documentState as? PdfViewerViewModel.DocumentState.Loaded)?.renderer?.pageCount ?: 0
        if (lastPage >= pages) return@LaunchedEffect
        // Also compare against initialPage: restoring after process death already
        // opens at the saved page, so offering to "resume" there is noise.
        if (lastPage != pageNumber && lastPage != initialPage) {
            val result = snackbarHostState.showSnackbar(
                message = "Resume from p. ${lastPage + 1}",
                actionLabel = "Go",
                // An action snackbar otherwise defaults to Indefinite.
                // @spec VIEW-RESUME-001
                withDismissAction = true,
                duration = SnackbarDuration.Long,
            )
            // Not before: turning the phone takes the message away, and it must come back.
            resumePromptShown = true
            if (result == SnackbarResult.ActionPerformed) {
                pdfDocView.value?.jumpToPage(lastPage, animate = true)
            }
        }
    }

    // Debounced occurrence enumeration. The first run (the keyword the viewer was
    // opened with) carries the tapped page + occurrence so it opens on the exact
    // match; later runs (typing in the search bar) start at the first match.
    val renderer = (documentState as? PdfViewerViewModel.DocumentState.Loaded)?.takeIf { it.uri == uri }?.renderer
    var searchedRenderer by remember(uri) { mutableStateOf<MuPdfPageRenderer?>(null) }
    var searchedQuery by remember(uri) { mutableStateOf("") }
    LaunchedEffect(uri, effectiveQuery, activePdfPassword, renderer) {
        if (renderer == null) return@LaunchedEffect
        delay(180)
        // The same document again, because its file was replaced.
        // @spec VIEW-SESS-003
        val reloaded = searchedRenderer != null && searchedRenderer !== renderer
        searchedRenderer = renderer
        searchedQuery = effectiveQuery
        // Any query other than the restored one is user-driven — its jumps must
        // never be swallowed, even if the restored search itself found nothing.
        // @spec VIEW-SESS-001
        if (effectiveQuery != restoredQuery) suppressRestoredSearchJump = false
        if (!FtsQuerySanitizer.canSearch(effectiveQuery)) {
            viewModel.clearSearch()
            return@LaunchedEffect
        }
        if (!initialSearchDone && keyword.isNotBlank() && effectiveQuery == keyword.trim()) {
            initialSearchDone = true
            // Below 0 the search only goes on at a new address: the page stays.
            // @spec VIEW-EXT-012
            viewModel.runInDocumentSearch(
                uri, effectiveQuery, activePdfPassword, pageNumber, occurrence, land = occurrence >= 0,
            )
        } else if (reloaded || suppressRestoredSearchJump) {
            // The counter goes on from where the reader is.
            // @spec VIEW-SESS-001
            suppressRestoredSearchJump = false
            panToMatch = false
            viewModel.runInDocumentSearch(
                uri, effectiveQuery, activePdfPassword, preferredPage = displayPage.intValue, land = false,
            )
        } else {
            viewModel.runInDocumentSearch(uri, effectiveQuery, activePdfPassword)
        }
    }

    // Bookmark add/remove feedback. Added offers a jump into the optional note.
    // Per document, like the note dialog it opens.
    LaunchedEffect(uri) {
        // Latest: "Add note" of an older message would write to a bookmark that is gone.
        viewModel.bookmarkEvents.collectLatest { event ->
            when (event) {
                is PdfViewerViewModel.BookmarkEvent.Added -> {
                    val result = snackbarHostState.showSnackbar(
                        message = "Bookmarked p. ${event.page + 1}",
                        actionLabel = "Add note",
                        duration = SnackbarDuration.Short,
                    )
                    if (result == SnackbarResult.ActionPerformed) {
                        noteDialogText = ""
                        noteDialogBookmarkId = event.id
                    }
                }
                PdfViewerViewModel.BookmarkEvent.Removed -> {
                    snackbarHostState.showSnackbar(
                        message = "Bookmark removed",
                        duration = SnackbarDuration.Short,
                    )
                }
            }
        }
    }

    // Bring a match's page into view on explicit search actions only. Event-based:
    // keying on activePage state re-jumped the view on every recomposition-restart
    // (e.g. rotation), losing the reader's position.
    LaunchedEffect(uri) {
        viewModel.scrollToPage.collect { page ->
            panToMatch = true
            pdfDocView.value?.jumpToPage(page, animate = true)
        }
    }

    // Lazily compute highlight rects for the on-screen page and its neighbours (a
    // no-op for non-match and already-computed pages). Covers search jumps and
    // manual scrolling onto a match page; the background count pass fills the rest.
    LaunchedEffect(displayPage.intValue, matchPages) {
        viewModel.ensurePageHighlights(displayPage.intValue)
        viewModel.ensurePageHighlights(displayPage.intValue - 1)
        viewModel.ensurePageHighlights(displayPage.intValue + 1)
    }

    // Push every computed page's highlights to the view — visible neighbours paint
    // too, not just the centre page.
    // @spec VIEW-MATCH-007
    LaunchedEffect(pageHighlights, activePage, activeRectIndexOnPage, runningSearch) {
        val v = pdfDocView.value ?: return@LaunchedEffect
        val drawable = pageHighlights
            .filterValues { it.occurrences.isNotEmpty() && it.pageWidthPts > 0f }
        if (drawable.isEmpty()) {
            // The previous query's highlights stay up until this one has its own;
            // clearing them here made them blink at every pause while typing.
            if (runningSearch == 0) v.clearHighlight()
            return@LaunchedEffect
        }
        // Entries are never replaced within one search, so a changed one means a new
        // query, whose active match the view must pan to even at the same page and index.
        if (paintedHighlights.any { (page, ph) -> drawable[page] !== ph }) v.clearHighlight()
        paintedHighlights = drawable
        v.setHighlights(
            byPage = drawable.mapValues { (_, ph) ->
                PdfDocumentView.PageHighlightSet(ph.occurrences.flatten(), ph.pageWidthPts, ph.pageHeightPts)
            },
            activePage = activePage,
            activeIndex = drawable[activePage]?.firstRectOf(activeRectIndexOnPage) ?: -1,
            activeCount = drawable[activePage]?.occurrences?.getOrNull(activeRectIndexOnPage)?.size ?: 1,
            allowPan = panToMatch,
        )
    }

    fun stepToMatch(step: () -> Unit) {
        suppressRestoredSearchJump = false
        panToMatch = true
        step()
    }

    // Sync scroll mode → view
    LaunchedEffect(scrollHorizontal) {
        pdfDocView.value?.setScrollHorizontal(scrollHorizontal)
    }

    // Activating in-document search clears any active text selection — both
    // overlays compete for the same page real estate and the same amber/green
    // visual channel.
    // @spec VIEW-SEL-006
    LaunchedEffect(isViewerSearchActive) {
        if (isViewerSearchActive) pdfDocView.value?.clearTextSelection()
    }

    // Sync renderer → view when the document loads / changes. The uri check
    // matters during a singleTop swap: the old document's Loaded state is still
    // current for a frame and must not be wired to the new document's view.
    LaunchedEffect(documentState) {
        val v = pdfDocView.value ?: return@LaunchedEffect
        when (val state = documentState) {
            is PdfViewerViewModel.DocumentState.Loaded -> {
                if (state.uri != uri) return@LaunchedEffect
                v.setRenderer(state.renderer, initialPage, viewModel.takePosition(uri))
                v.wordProvider = { page -> viewModel.wordsForPage(page) }
                v.setScrollHorizontal(scrollHorizontal)
                pageCount.intValue = state.renderer.pageCount
            }
            else -> Unit
        }
    }

    // ── Dialogs ───────────────────────────────────────────────────────────────
    if (showPasswordPrompt) {
        PasswordDialog(
            wrongPassword =
                (documentState as? PdfViewerViewModel.DocumentState.NeedsPassword)?.wrongPassword == true,
            onSubmit = { password ->
                activePdfPassword = password.ifBlank { null }
                // Every tap retries, even with an identical password; the
                // dialog stays up so a rejection surfaces its error line
                // right here (Loaded closes it).
                // @spec VIEW-LOCK-001
                passwordAttempt++
            },
            onDismiss = { showPasswordPrompt = false },
        )
    }

    if (showPageJump && pageCount.intValue > 0) {
        val goToPage = {
            val target = pageJumpInput.toIntOrNull()?.minus(1)
            if (target != null && target in 0 until pageCount.intValue) {
                pdfDocView.value?.jumpToPage(target, animate = true)
            }
            showPageJump = false
            pageJumpInput = ""
        }
        AlertDialog(
            onDismissRequest = { showPageJump = false; pageJumpInput = "" },
            title = { Text("Go to page") },
            text = {
                TextField(
                    value = pageJumpInput,
                    onValueChange = { pageJumpInput = it.filter { c -> c.isDigit() } },
                    label = { Text("Page (1–${pageCount.intValue})") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = { goToPage() }),
                )
            },
            confirmButton = { TextButton(onClick = goToPage) { Text("Go") } },
            dismissButton = {
                TextButton(onClick = { showPageJump = false; pageJumpInput = "" }) { Text("Cancel") }
            },
        )
    }

    // A note is the reader's own words, so it does not go with one tap.
    // @spec VIEW-BMK-001
    deleteAskId?.let { id ->
        AlertDialog(
            onDismissRequest = { deleteAskId = null },
            title = { Text("Delete bookmark?") },
            text = { Text("Its note will be deleted too.") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteBookmark(id)
                    deleteAskId = null
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deleteAskId = null }) { Text("Cancel") }
            },
        )
    }

    val editingBookmarkId = noteDialogBookmarkId
    if (editingBookmarkId != null) {
        AlertDialog(
            onDismissRequest = { noteDialogBookmarkId = null },
            title = { Text("Bookmark note") },
            text = {
                var fieldValue by rememberTextFieldValue(noteDialogText)
                TextField(
                    value = fieldValue,
                    onValueChange = {
                        fieldValue = it
                        noteDialogText = it.text
                    },
                    label = { Text("Note (optional)") },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.setBookmarkNote(editingBookmarkId, noteDialogText)
                    noteDialogBookmarkId = null
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { noteDialogBookmarkId = null }) { Text("Cancel") }
            },
        )
    }

    if (showBookmarksSheet) {
        BookmarksSheet(
            bookmarks = bookmarks,
            onJump = { page ->
                showBookmarksSheet = false
                pdfDocView.value?.jumpToPage(page, animate = true)
            },
            onDelete = { bm ->
                if (bm.note.isNullOrBlank()) viewModel.deleteBookmark(bm.id) else deleteAskId = bm.id
            },
            onEditNote = { bm ->
                noteDialogText = bm.note.orEmpty()
                noteDialogBookmarkId = bm.id
            },
            onDismiss = { showBookmarksSheet = false },
        )
    }

    if (askForSaveFolder) {
        SaveFolderSheet(
            folderReady = saveFolderReady,
            onContinue = {
                viewModel.saveFolderAsked()
                runCatching {
                    // Android's screen cannot open at a folder that does not exist, and shows
                    // its Downloads list then, whose folders have another address.
                    saveFolderLauncher.launch(
                        Uri.parse(
                            if (saveFolderReady == false) {
                                quickPickInitialUriString(QuickPickFolder.DOWNLOADS.documentId)
                            } else {
                                ExternalAccessPickerTargets.lumenPdfsInitialUri()
                            }
                        )
                    )
                }.onFailure {
                    scope.launch { snackbarHostState.showSnackbar("Couldn't open the folder picker") }
                }
            },
            onDismiss = { viewModel.saveFolderAsked() },
        )
    }

    // @spec VIEW-LINK-004
    addressToOpen?.let { address ->
        AlertDialog(
            onDismissRequest = { addressToOpen = null },
            title = { Text("Open this address?") },
            text = { Text(address) },
            confirmButton = {
                TextButton(onClick = { addressToOpen = null; openAddress(address) }) { Text("Open") }
            },
            dismissButton = { TextButton(onClick = { addressToOpen = null }) { Text("Cancel") } },
        )
    }

    // ── Main layout ───────────────────────────────────────────────────────────
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(top = topChromePadding)
                // The window is edge to edge, so a match could hide behind the keyboard.
                // @spec VIEW-MATCH-010
                .imePadding(),
        ) {
            if (!parsedUriIsValid) {
                PdfErrorScreen(
                    message = "Unable to open this PDF — the link is invalid.",
                    onBack = onBack,
                )
            } else {
                val state = documentState
                if (state is PdfViewerViewModel.DocumentState.Failed) {
                    // An expired external doc gets its escape hatch right on the
                    // failure screen — the same keep-file picker the banner
                    // offers, not a dead-end message.
                    // @spec VIEW-EXT-009, LIB-EXT-021
                    val accessExpired = state.message == MSG_EXTERNAL_ACCESS_EXPIRED &&
                        com.lumen.app.domain.model.ExternalAccessFeature.OFFERS_ENABLED
                    PdfErrorScreen(
                        message = state.message,
                        onBack = onBack,
                        onRetry = when {
                            accessExpired -> chooseFile
                            state.canRetry -> { { viewModel.retry() } }
                            else -> null
                        },
                        retryLabel = if (accessExpired) "Choose the file again" else "Try again",
                    )
                } else if (isLocked) {
                    PdfErrorScreen(
                        message = "This PDF is password-protected.",
                        onBack = onBack,
                        onRetry = { showPasswordPrompt = true },
                        retryLabel = "Enter password",
                    )
                } else {
                    // key(uri): a singleTop document swap must rebuild the view and
                    // its listener — both capture per-document state objects (and
                    // the URI reading progress is saved under), which are re-created
                    // for the new document.
                    // @spec VIEW-SESS-002
                    key(uri) {
                        AndroidView(
                            factory = { ctx ->
                                PdfDocumentView(ctx).also { v ->
                                    pdfDocView.value = v
                                    v.setListener(object : PdfDocumentView.Listener {
                                        override fun onPageChanged(currentPage: Int, totalPages: Int) {
                                            displayPage.intValue = currentPage
                                            pageCount.intValue = totalPages
                                            savedViewedPage = currentPage
                                            viewModel.noteCurrentPage(uri, currentPage)
                                        }
                                        override fun onSingleTap() {
                                            // Under TalkBack a hidden bar cannot be found again.
                                            // @spec VIEW-PILL-003
                                            showControls = touchExplorationEnabled || !showControls
                                            offerHidden = !showControls
                                            if (!showControls) {
                                                showBrightnessSlider = false
                                                // Hiding chrome keeps the current query's
                                                // highlights alive — only X/toggle dismisses.
                                                if (isViewerSearchActive) {
                                                    committedQuery = viewerSearchText
                                                    isViewerSearchActive = false
                                                }
                                            }
                                            controlsTouchTick++
                                        }
                                        // @spec VIEW-LINK-001, VIEW-LINK-002, VIEW-LINK-003, VIEW-LINK-007
                                        override fun onLinkTap(target: LinkTarget) = when (target) {
                                            is LinkTarget.Address ->
                                                if (target.ask) addressToOpen = target.uri else openAddress(target.uri)
                                            is LinkTarget.Page -> {
                                                viewModel.followedLinks +=
                                                    PdfViewerViewModel.FollowedLink(displayPage.intValue, v.position(), target.index)
                                                v.jumpToPage(target.index, y = target.y)
                                            }
                                            LinkTarget.OtherFile -> say("This link leads to another file, which Lumen can't open from here")
                                            LinkTarget.Dead -> say("This link can't be opened")
                                        }
                                        override fun onSelectionChanged(active: Boolean) { textSelected = active }
                                        override fun onPagesShown(pages: IntRange) {
                                            pagesShown = pages
                                        }
                                        // Zoom activity counts as interaction: show the
                                        // controls (with the pill's readout) and restart
                                        // the auto-hide timer.
                                        // @spec VIEW-PILL-002
                                        override fun onZoomChanged(zoom: Float) {
                                            val percent = (zoom * 100).roundToInt().coerceAtLeast(1)
                                            // The end of a page turn reports the zoom too.
                                            if (percent == zoomPercent) return
                                            zoomPercent = percent
                                            showControls = true
                                            controlsTouchTick++
                                        }
                                        override fun onScrollActivityChanged(active: Boolean) {
                                            scrollActivity = active
                                        }
                                    })
                                    v.setCanvasColors(canvasBackground, canvasDivider)
                                    if (state is PdfViewerViewModel.DocumentState.Loaded &&
                                        state.uri == uri
                                    ) {
                                        v.setRenderer(state.renderer, initialPage, viewModel.takePosition(uri))
                                        v.wordProvider = { page -> viewModel.wordsForPage(page) }
                                        v.setScrollHorizontal(scrollHorizontal)
                                        pageCount.intValue = state.renderer.pageCount
                                    }
                                }
                            },
                            update = { v -> v.setCanvasColors(canvasBackground, canvasDivider) },
                            // @spec VIEW-SESS-004
                            onRelease = { v ->
                                viewModel.viewReleased(uri, v.position())
                                textSelected = false
                            },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }

            if (!isFailed && !isLocked && parsedUriIsValid) {
                // Zoom pill: − · % · +. Tapping the percentage snaps back to 100%.
                // One chrome lifecycle: the pill shows and fades with the top-bar
                // controls, and yields to the fast-scroll thumb mid-scroll.
                // @spec VIEW-PILL-001, VIEW-PILL-004
                AnimatedVisibility(
                    visible = (showControls || isViewerSearchActive) && !scrollActivity,
                    modifier = Modifier.align(Alignment.BottomEnd),
                    enter = fadeIn(),
                    exit = fadeOut(),
                ) {
                Surface(
                    modifier = Modifier.padding(16.dp),
                    shape = RoundedCornerShape(percent = 50),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    shadowElevation = 4.dp,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    ) {
                        IconButton(
                            onClick = {
                                pdfDocView.value?.zoomBy(1f / 1.25f)
                                showControls = true
                                controlsTouchTick++
                            },
                            modifier = Modifier.size(40.dp),
                        ) {
                            Icon(
                                Icons.Default.Remove,
                                contentDescription = "Zoom out",
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Text(
                            text = "$zoomPercent%",
                            style = MaterialTheme.typography.labelMedium,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .clickable {
                                    pdfDocView.value?.resetZoom()
                                    showControls = true
                                    controlsTouchTick++
                                }
                                .widthIn(min = 48.dp)
                                .padding(vertical = 10.dp),
                            softWrap = false,
                        )
                        IconButton(
                            onClick = {
                                pdfDocView.value?.zoomBy(1.25f)
                                showControls = true
                                controlsTouchTick++
                            },
                            modifier = Modifier.size(40.dp),
                        ) {
                            Icon(
                                Icons.Default.Add,
                                contentDescription = "Zoom in",
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
                }
            }

            // @spec VIEW-LINK-007
            AnimatedVisibility(
                visible = followedLink != null && (atLinkTarget || showControls) &&
                    !isViewerSearchActive && !scrollActivity && !isFailed && !isLocked,
                modifier = Modifier.align(Alignment.BottomStart),
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                // The page stays readable while the button fades out.
                val page = remember { mutableIntStateOf(0) }
                followedLink?.let { page.intValue = it.from }
                Surface(
                    onClick = ::returnFromLink,
                    modifier = Modifier.padding(16.dp),
                    shape = RoundedCornerShape(percent = 50),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    shadowElevation = 4.dp,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.heightIn(min = 40.dp).padding(start = 12.dp, end = 16.dp),
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            "Back to p. ${page.intValue + 1}",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }
            }

            if (documentState is PdfViewerViewModel.DocumentState.Loading) {
                CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center),
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 90.dp),
            )

            // Keep offer: one quiet, dismissible card under the top chrome, only
            // for the current external document while an offer applies. Dismissal
            // persists — the offer never nags.
            // @spec VIEW-EXT-003, VIEW-EXT-004
            if (offerVisible) {
                ExternalPdfCard(
                    searchable = access.offer == ExternalAccessOffer.NONE,
                    saving = saving,
                    onSave = { viewModel.saveToLumenPdfs(uri, filename) },
                    onChooseFile = chooseFile,
                    onDismiss = { viewModel.dismissExternalOffer() },
                    modifier = Modifier.align(Alignment.TopCenter),
                )
            }
        }

        // Status-bar scrim — keep the status-bar zone opaque so the PDF doesn't
        // bleed/blur into it on edge-to-edge displays.
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .statusBarsPadding()
                .background(statusBarScrimColor),
        )

        AnimatedVisibility(
            visible = showControls || isViewerSearchActive,
            modifier = Modifier.align(Alignment.TopCenter),
            enter = fadeIn(tween(220)) + slideInVertically(tween(220)) { -it / 2 },
            exit = fadeOut(tween(180)) + slideOutVertically(tween(180)) { -it / 2 },
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .onSizeChanged { topBarHeightPx = it.height }
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
                color = viewerChromeColor,
                shadowElevation = 4.dp,
            ) {
                Column(modifier = Modifier.padding(vertical = 8.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = {
                            showControls = true
                            controlsTouchTick++
                            onBack()
                        }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                // Display title, falling back to the filename arg
                                // (which keeps serving share/print/save-copy).
                                // @spec SEARCH-UI-006
                                text = resolvedTitle ?: filename,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (pageCount.intValue > 0) {
                                Text(
                                    text = "p. ${displayPage.intValue + 1} of ${pageCount.intValue}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.clickable {
                                        showPageJump = true
                                        controlsTouchTick++
                                    },
                                )
                            }
                        }
                        val pageBookmark = bookmarks.firstOrNull { it.pageNumber == displayPage.intValue }
                        val currentPageBookmarked = pageBookmark != null
                        // No page is known while the PDF is locked or could not be opened.
                        // @spec VIEW-LOCK-003
                        IconButton(enabled = pageCount.intValue > 0, onClick = {
                            if (pageBookmark?.note.isNullOrBlank()) viewModel.toggleBookmark(displayPage.intValue)
                            else deleteAskId = pageBookmark?.id
                            showControls = true
                            controlsTouchTick++
                        }) {
                            Icon(
                                imageVector = if (currentPageBookmarked) Icons.Default.Bookmark else Icons.Default.BookmarkBorder,
                                contentDescription = if (currentPageBookmarked) "Remove bookmark" else "Bookmark this page",
                                tint = if (currentPageBookmarked) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurface.copy(alpha = if (pageCount.intValue > 0) 1f else 0.38f),
                            )
                        }
                        IconButton(onClick = {
                            isViewerSearchActive = !isViewerSearchActive
                            if (!isViewerSearchActive) {
                                viewerSearchText = ""
                                committedQuery = ""
                            }
                            showControls = true
                            controlsTouchTick++
                        }) {
                            Icon(
                                Icons.Default.Search,
                                contentDescription = "Search in document",
                                tint = if (isViewerSearchActive) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                        Box {
                            IconButton(onClick = {
                                showOverflowMenu = true
                                controlsTouchTick++
                            }) {
                                Icon(Icons.Default.MoreVert, contentDescription = "More options")
                            }
                            DropdownMenu(
                                expanded = showOverflowMenu,
                                onDismissRequest = { showOverflowMenu = false },
                            ) {
                                DropdownMenuItem(
                                    text = { Text("Share") },
                                    leadingIcon = { Icon(Icons.Default.Share, contentDescription = null) },
                                    onClick = {
                                        showOverflowMenu = false
                                        controlsTouchTick++
                                        sharePdf(context, viewModel.addressNow(uri), filename) {
                                            showControls = true
                                            controlsTouchTick++
                                        }
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("Print") },
                                    leadingIcon = { Icon(Icons.Default.Print, contentDescription = null) },
                                    onClick = {
                                        showOverflowMenu = false
                                        controlsTouchTick++
                                        printPdf(context, viewModel.addressNow(uri), filename) {
                                            scope.launch { snackbarHostState.showSnackbar("Couldn't print this PDF") }
                                        }
                                    },
                                )
                                // @spec VIEW-EXT-013
                                if (com.lumen.app.domain.model.ExternalAccessFeature.OFFERS_ENABLED &&
                                    access != null && !access.coveredByLibrary
                                ) {
                                    DropdownMenuItem(
                                        text = { Text("Save to ${LumenPdfsFolder.FOLDER_NAME}") },
                                        leadingIcon = { Icon(Icons.Default.CreateNewFolder, contentDescription = null) },
                                        enabled = !saving,
                                        onClick = {
                                            showOverflowMenu = false
                                            controlsTouchTick++
                                            viewModel.saveToLumenPdfs(uri, filename)
                                        },
                                    )
                                }
                                DropdownMenuItem(
                                    text = { Text("Save a copy") },
                                    leadingIcon = { Icon(Icons.Default.Download, contentDescription = null) },
                                    onClick = {
                                        showOverflowMenu = false
                                        controlsTouchTick++
                                        runCatching { saveCopyLauncher.launch(filename) }
                                            .onFailure {
                                                scope.launch { snackbarHostState.showSnackbar("Couldn't open the file picker") }
                                            }
                                    },
                                )
                                // Stays after "Not now", and comes back after a removal.
                                // @spec VIEW-EXT-004
                                if (com.lumen.app.domain.model.ExternalAccessFeature.OFFERS_ENABLED &&
                                    access != null && !access.coveredByLibrary &&
                                    libraryDocument == null && activePdfPassword == null
                                ) {
                                    DropdownMenuItem(
                                        text = { Text("Keep this PDF searchable") },
                                        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                                        onClick = {
                                            showOverflowMenu = false
                                            controlsTouchTick++
                                            chooseFile()
                                        },
                                    )
                                }
                                if (libraryDocument != null) {
                                    // Opens the shared document detail sheet
                                    // (rename lives there). External opens that
                                    // were not kept have no row and no Details.
                                    // @spec LIB-REN-007
                                    DropdownMenuItem(
                                        text = { Text("Details") },
                                        leadingIcon = { Icon(Icons.Default.Info, contentDescription = null) },
                                        onClick = {
                                            showOverflowMenu = false
                                            controlsTouchTick++
                                            libraryDocument?.let { libraryViewModel.showDocumentDetail(it) }
                                        },
                                    )
                                }
                                DropdownMenuItem(
                                    text = { Text("Go to page") },
                                    leadingIcon = { Icon(Icons.Default.Pin, contentDescription = null) },
                                    enabled = pageCount.intValue > 0,
                                    onClick = {
                                        showOverflowMenu = false
                                        showPageJump = true
                                        controlsTouchTick++
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("Bookmarks") },
                                    leadingIcon = { Icon(Icons.Default.Bookmarks, contentDescription = null) },
                                    onClick = {
                                        showOverflowMenu = false
                                        showBookmarksSheet = true
                                        controlsTouchTick++
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("Brightness") },
                                    leadingIcon = {
                                        Icon(
                                            Icons.Default.BrightnessMedium,
                                            contentDescription = null,
                                            tint = if (showBrightnessSlider) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurface,
                                        )
                                    },
                                    onClick = {
                                        showOverflowMenu = false
                                        showBrightnessSlider = !showBrightnessSlider
                                        controlsTouchTick++
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(if (scrollHorizontal) "Vertical scroll" else "Horizontal scroll") },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = if (scrollHorizontal) Icons.Default.SwapVert else Icons.Default.SwapHoriz,
                                            contentDescription = null,
                                        )
                                    },
                                    onClick = {
                                        showOverflowMenu = false
                                        viewModel.toggleScrollMode()
                                        controlsTouchTick++
                                    },
                                )
                            }
                        }
                    }
                    AnimatedVisibility(
                        visible = isViewerSearchActive,
                        enter = expandVertically(),
                        exit = shrinkVertically(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            var fieldValue by rememberTextFieldValue(viewerSearchText)
                            // Opened from a search result, the bar has its text already.
                            // @spec VIEW-MATCH-009
                            val searchField = remember { FocusRequester() }
                            LaunchedEffect(Unit) { if (viewerSearchText.isEmpty()) searchField.requestFocus() }
                            TextField(
                                value = fieldValue,
                                onValueChange = {
                                    fieldValue = it
                                    viewerSearchText = it.text
                                    controlsTouchTick++
                                },
                                modifier = Modifier.weight(1f).focusRequester(searchField),
                                placeholder = { Text("Search in document…", style = MaterialTheme.typography.bodySmall) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
                                colors = TextFieldDefaults.colors(
                                    focusedContainerColor = Color.Transparent,
                                    unfocusedContainerColor = Color.Transparent,
                                    focusedIndicatorColor = Color.Transparent,
                                    unfocusedIndicatorColor = Color.Transparent,
                                ),
                                textStyle = MaterialTheme.typography.bodyMedium,
                            )
                            if (matchPages.isNotEmpty()) {
                                // Pages can match although nothing on them can be
                                // highlighted; then the arrows step through the pages.
                                // @spec VIEW-MATCH-008
                                Text(
                                    text = when {
                                        occurrenceTotal > 0 && runningSearch != 0 ->
                                            "${occurrenceOrdinal.coerceAtLeast(1)} / $occurrenceTotal"
                                        occurrenceTotal > 0 -> "$occurrenceOrdinal / $occurrenceTotal"
                                        runningSearch != 0 -> "Searching…"
                                        else -> "Found on ${quantity(matchPages.size, "page")}"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = if (occurrenceTotal > 0) FontFamily.Monospace else null,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 4.dp),
                                )
                                // Ordinal 0: the reader is on a page without a highlight.
                                val canNavigate = occurrenceTotal > 1 || occurrenceTotal == 1 && occurrenceOrdinal == 0 ||
                                    (occurrenceTotal == 0 && runningSearch == 0 && matchPages.size > 1)
                                IconButton(
                                    onClick = { stepToMatch { viewModel.prevOccurrence() } },
                                    enabled = canNavigate,
                                    modifier = Modifier.size(36.dp),
                                ) {
                                    Icon(
                                        Icons.Default.KeyboardArrowUp,
                                        contentDescription = "Previous match",
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                                IconButton(
                                    onClick = { stepToMatch { viewModel.nextOccurrence() } },
                                    enabled = canNavigate,
                                    modifier = Modifier.size(36.dp),
                                ) {
                                    Icon(
                                        Icons.Default.KeyboardArrowDown,
                                        contentDescription = "Next match",
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            } else if (viewerSearchQuery.isNotEmpty() && !FtsQuerySanitizer.canSearch(viewerSearchQuery)) {
                                Text(
                                    "Type at least 2 letters",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    // With large text it wraps and leaves the field its half.
                                    modifier = Modifier.weight(1f, fill = false).padding(horizontal = 8.dp),
                                )
                            } else if (runningSearch != 0 ||
                                // Not started yet: the document is still opening.
                                // @spec VIEW-MATCH-006
                                (viewerSearchQuery.isNotEmpty() && !isFailed && !isLocked &&
                                    (viewerSearchQuery != searchedQuery || searchedRenderer !== renderer))
                            ) {
                                Text(
                                    "Searching…",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 8.dp),
                                )
                            } else if (viewerSearchText.isNotBlank() && renderer != null) {
                                Text(
                                    "No matches",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 8.dp),
                                )
                            }
                            IconButton(
                                onClick = {
                                    isViewerSearchActive = false
                                    viewerSearchText = ""
                                    committedQuery = ""
                                    controlsTouchTick++
                                },
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(Icons.Default.Close, contentDescription = "Close search", modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                    AnimatedVisibility(
                        visible = showBrightnessSlider,
                        enter = expandVertically(),
                        exit = shrinkVertically(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                Icons.Default.BrightnessLow,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Slider(
                                value = brightness,
                                onValueChange = {
                                    brightness = it
                                    brightnessTouched = true
                                    controlsTouchTick++
                                },
                                modifier = Modifier.weight(1f),
                                colors = SliderDefaults.colors(
                                    thumbColor = MaterialTheme.colorScheme.secondary,
                                    activeTrackColor = MaterialTheme.colorScheme.secondary,
                                ),
                            )
                            Icon(
                                Icons.Default.BrightnessHigh,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = "${(brightness * 100).toInt()}%",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.widthIn(min = 36.dp),
                                softWrap = false,
                                textAlign = TextAlign.End,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** [rawUri] is a [LinkTarget.Address], so it carries its own scheme. */
// @spec VIEW-LINK-001
internal fun handleExternalLink(
    context: android.content.Context,
    rawUri: String,
    onError: () -> Unit,
) {
    val uri = Uri.parse(rawUri).normalizeScheme()
    try {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, uri).apply {
                // Into any other app only where it lets web pages in: a PDF deserves no more trust.
                if (uri.scheme !in OPENS_AT_ONCE) addCategory(Intent.CATEGORY_BROWSABLE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
        )
    } catch (_: ActivityNotFoundException) {
        onError()
    } catch (_: SecurityException) {
        onError()
    }
}

private fun sharePdf(
    context: android.content.Context,
    rawUri: String,
    filename: String,
    onError: () -> Unit,
) {
    val uri = runCatching { Uri.parse(rawUri) }.getOrNull()
    if (uri == null) {
        onError()
        return
    }
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "application/pdf"
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_TITLE, filename)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    try {
        context.startActivity(
            Intent.createChooser(send, "Share PDF").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                // @spec NAV-028
                putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(context, MainActivity::class.java)))
            },
        )
    } catch (_: ActivityNotFoundException) {
        onError()
    } catch (_: SecurityException) {
        onError()
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun BookmarksSheet(
    bookmarks: List<BookmarkEntity>,
    onJump: (Int) -> Unit,
    onDelete: (BookmarkEntity) -> Unit,
    onEditNote: (BookmarkEntity) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(modifier = Modifier.padding(bottom = 28.dp)) {
            Text(
                "Bookmarks",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            )
            if (bookmarks.isEmpty()) {
                Text(
                    "No bookmarks yet. Tap the bookmark icon in the top bar to mark the current page.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                )
            } else {
                val dateFormat = remember {
                    java.text.SimpleDateFormat("MMM d, yyyy", java.util.Locale.getDefault())
                }
                LazyColumn {
                    items(bookmarks, key = { it.id }) { bm ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .combinedClickable(
                                    onClick = { onJump(bm.pageNumber) },
                                    onLongClick = { onEditNote(bm) },
                                )
                                .padding(horizontal = 20.dp, vertical = 8.dp),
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
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = bm.note?.takeIf { it.isNotBlank() } ?: "No note — long-press to add",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (bm.note.isNullOrBlank()) {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = dateFormat.format(java.util.Date(bm.createdAt)),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            IconButton(onClick = { onDelete(bm) }) {
                                Icon(
                                    Icons.Default.Delete,
                                    contentDescription = "Delete bookmark on page ${bm.pageNumber + 1}",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Print via the system print framework; see [PdfPrintAdapter]. */
private fun printPdf(
    context: android.content.Context,
    rawUri: String,
    filename: String,
    onError: () -> Unit,
) {
    val uri = runCatching { Uri.parse(rawUri) }.getOrNull()
    if (uri == null) {
        onError()
        return
    }
    val printManager = context.getSystemService(android.content.Context.PRINT_SERVICE)
        as? android.print.PrintManager
    if (printManager == null) {
        onError()
        return
    }
    val resolver = context.contentResolver
    val adapter = PdfPrintAdapter(filename) { signal ->
        // Up to Android 15 the print system crashes the app that hands it a PDF it cannot
        // open, such as one with a password.
        // @spec VIEW-PRINT-002
        withMuPdfDocument(context, uri) { } ?: throw IOException("cannot be opened")
        resolver.openAssetFileDescriptor(uri, "r", signal)?.createInputStream()
    }
    try {
        printManager.print(filename, adapter, android.print.PrintAttributes.Builder().build())
    } catch (_: Exception) {
        onError()
    }
}

@Composable
private fun PdfErrorScreen(
    message: String,
    onBack: () -> Unit,
    onRetry: (() -> Unit)? = null,
    retryLabel: String = "Try again",
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(28.dp))
        if (onRetry != null) {
            Button(onClick = onRetry, modifier = Modifier.fillMaxWidth()) {
                Text(retryLabel)
            }
            Spacer(Modifier.height(10.dp))
        }
        OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
            Text("Go back")
        }
    }
}

/** The card about a PDF from another app, in the same floating style as the zoom pill. */
// @spec VIEW-EXT-003, VIEW-EXT-013
@Composable
private fun ExternalPdfCard(
    searchable: Boolean,
    saving: Boolean,
    onSave: () -> Unit,
    onChooseFile: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.97f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shadowElevation = 4.dp,
    ) {
        Column(modifier = Modifier.padding(start = 14.dp, end = 4.dp, top = 8.dp, bottom = 2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = if (searchable) {
                        "This PDF is from another app. Lumen keeps it for 7 days after you last open it. " +
                            "Save it to keep it for good."
                    } else {
                        "Lumen can't search this PDF yet. Save it to keep it in your library, or choose the " +
                            "file once to make it searchable for 7 days without a copy."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onDismiss) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = "Not now",
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            FlowRow(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                if (!searchable) TextButton(onClick = onChooseFile) { Text("Choose the file") }
                TextButton(onClick = onSave, enabled = !saving) {
                    Text(if (saving) "Saving…" else "Save to ${LumenPdfsFolder.FOLDER_NAME}")
                }
            }
        }
    }
}

/** Asks for the password of a PDF. The keyboard must take it for one: it learns ordinary
 *  words, suggests them later, and may send them to its maker. */
// @spec VIEW-LOCK-001, VIEW-LOCK-002
@Composable
internal fun PasswordDialog(wrongPassword: Boolean, onSubmit: (String) -> Unit, onDismiss: () -> Unit) {
    var password by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("This PDF needs a password") },
        text = {
            Column {
                TextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("Enter PDF password") },
                    singleLine = true,
                    isError = wrongPassword,
                    visualTransformation =
                        if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { visible = !visible }) {
                            Icon(
                                if (visible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                contentDescription = if (visible) "Hide password" else "Show password",
                            )
                        }
                    },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Go,
                    ),
                    keyboardActions = KeyboardActions(onGo = { onSubmit(password) }),
                )
                if (wrongPassword) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Incorrect password. Try again.",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = { onSubmit(password) }) { Text("Open") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Shown once, before Android's own folder screen, which does not say what it is for. */
// @spec VIEW-EXT-013
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SaveFolderSheet(folderReady: Boolean?, onContinue: () -> Unit, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
        ) {
            Text(
                "Save to ${LumenPdfsFolder.FOLDER_NAME}",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "Lumen saves your PDFs in Download/${LumenPdfsFolder.FOLDER_NAME} on this phone. " +
                    "Android asks you to allow this folder. " +
                    if (folderReady == false) {
                        "On the next screen, open the folder ${LumenPdfsFolder.FOLDER_NAME} (make it first " +
                            "if it is not there), then confirm. "
                    } else {
                        "On the next screen, tap Use this folder, then Allow. "
                    } +
                    "You only do this once.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(20.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) { Text("Cancel") }
                Spacer(Modifier.width(8.dp))
                Button(onClick = onContinue, enabled = folderReady != null) { Text("Continue") }
            }
        }
    }
}
