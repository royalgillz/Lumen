package com.lumen.app

import android.app.UiModeManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.lumen.app.domain.model.PendingSearch
import com.lumen.app.launcher.RecentShortcutsUpdater
import com.lumen.app.launcher.SearchLaunch
import com.lumen.app.ui.navigation.LumenNavGraph
import com.lumen.app.ui.theme.LumenTheme
import com.lumen.app.ui.theme.resolveDarkTheme
import com.lumen.app.ui.theme.systemNightModeFor
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()
    @Inject lateinit var recentShortcutsUpdater: RecentShortcutsUpdater
    // Held here, not in the composition: a launch that brings back a killed
    // activity reaches onNewIntent before the first composition.
    // @spec NAV-018
    private val externalPdf = mutableStateOf<ExternalPdf?>(null)
    // Monotonic per-delivery counter: re-sending the same document is a fresh
    // delivery (distinct id → the graph re-pushes the viewer), while rotation /
    // process restore re-processes the sticky intent under the last id (the
    // graph's saved handled-guard suppresses it). Saved so ids never repeat
    // across recreation.
    private var externalPdfRequestId = 0L
    // Resolved once per delivery and carried across recreation: the display-name
    // query is a synchronous cross-process call that must not re-run on the
    // main thread for every rotation with a sticky VIEW intent. Non-null also
    // marks "this intent was accepted as a PDF".
    private var externalPdfName: String? = null

    /** An external VIEW-intent PDF: its URI plus the display name resolved from
     *  the provider while the access grant was live, tagged with the delivery id. */
    data class ExternalPdf(val uri: String, val displayName: String, val requestId: Long)

    private val requestNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* no-op: indexing proceeds regardless */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        externalPdfRequestId = savedInstanceState?.getLong(KEY_EXTERNAL_PDF_REQUEST_ID) ?: 0L
        externalPdfName = savedInstanceState?.getString(KEY_EXTERNAL_PDF_NAME)
        // Opened from Android's list of recent apps, an activity that was closed gets its first
        // intent once more.
        // @spec NAV-025
        val newDelivery = savedInstanceState == null &&
            intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0
        if (newDelivery) routeSearchEntry(intent)
        // Dynamic "recent documents" shortcuts track library recency while the
        // activity is started — publishing from the background risks the
        // ShortcutManager rate limiter for no visible benefit.
        // @spec SEARCH-ENTRY-005
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                recentShortcutsUpdater.observe()
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.rescanIfDue()
                viewModel.checkExternalAccess()
                viewModel.shouldAskForNotifications.collect { if (it) askForNotificationsOnce() }
            }
        }
        externalPdf.value = processExternalIntent(intent, newDelivery)
        // Android 8 always gives some view the focus. Without this it is the search field,
        // and the keyboard opens each time the user comes back to Lumen.
        // @spec SEARCH-UI-029
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            findViewById<View>(android.R.id.content).apply {
                isFocusableInTouchMode = true
                defaultFocusHighlightEnabled = false
            }
        }
        setContent {
            // Nothing composes until theme, layout, and destination have loaded
            // from DataStore — a dark-theme user never sees a light first frame.
            // @spec SET-APPEAR-005, NAV-003
            val themeMode by viewModel.themeMode.collectAsState()
            val navConfig by viewModel.navConfig.collectAsState()
            themeMode?.let { mode ->
                // Android keeps this choice and draws the next launch screen with it.
                // @spec SET-APPEAR-005
                LaunchedEffect(mode) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        getSystemService(UiModeManager::class.java)
                            .setApplicationNightMode(systemNightModeFor(mode))
                    }
                }
                LumenTheme(darkTheme = resolveDarkTheme(mode, isSystemInDarkTheme())) {
                    navConfig?.let { config ->
                        LumenNavGraph(
                            startDestination = config.startDestination,
                            layoutMode = config.layout,
                            externalPdfUri = externalPdf.value?.uri,
                            externalPdfName = externalPdf.value?.displayName,
                            externalPdfRequestId = externalPdf.value?.requestId ?: 0L,
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        routeSearchEntry(intent)
        externalPdf.value = processExternalIntent(intent, newDelivery = true)
    }

    // Launcher search entries (static shortcut, widget, PROCESS_TEXT) hand
    // their query to the search surface through PendingSearch. Only genuine
    // deliveries submit — the sticky intent re-processed on rotation or
    // process restore must not re-fire a search the user already dismissed.
    // @spec SEARCH-ENTRY-001, SEARCH-ENTRY-002, SEARCH-ENTRY-004
    private fun routeSearchEntry(intent: Intent?) {
        SearchLaunch.searchQueryOf(intent)?.let { PendingSearch.submit(it) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(KEY_EXTERNAL_PDF_REQUEST_ID, externalPdfRequestId)
        outState.putString(KEY_EXTERNAL_PDF_NAME, externalPdfName)
    }

    /**
     * On Android 13+ the foreground-service indexing notification is suppressed unless the
     * user has granted POST_NOTIFICATIONS. Request it once; indexing still runs if declined.
     */
    // @spec NAV-019
    private fun askForNotificationsOnce() {
        viewModel.onNotificationsAsked()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            requestNotificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // Resolves everything that needs the live access grant (display name,
    // persistable permission) at intent time — the grant may be single-use.
    // A new delivery takes a fresh request id; recreation reuses the last one
    // so the already-handled sticky intent is not pushed again.
    // @spec LIB-REC-004, NAV-012
    private fun processExternalIntent(intent: Intent?, newDelivery: Boolean): ExternalPdf? {
        if (intent?.action != Intent.ACTION_VIEW && intent?.action != Intent.ACTION_SEND) return null
        val data = receivedPdfUri(intent) ?: return notAPdf(newDelivery)
        val path = data.toString()
        val name: String
        if (newDelivery) {
            val mime = runCatching { contentResolver.getType(data) }.getOrNull().orEmpty()
            val displayName = queryDisplayName(data)
            if (!looksLikePdf(intent.type, mime, path, displayName)) return notAPdf(newDelivery)
            viewModel.takePersistableReadIfOffered(data, intent.flags)
            name = displayName
                ?: data.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                ?: "PDF"
            externalPdfName = name
            externalPdfRequestId++
        } else {
            // Recreation with the sticky intent: it was validated and resolved
            // at delivery (the saved name doubles as the acceptance marker) —
            // no cross-process type/name queries on the main thread here.
            name = externalPdfName ?: return null
        }
        return ExternalPdf(uri = path, displayName = name, requestId = externalPdfRequestId)
    }

    /** Without a word, Lumen would just open its first screen. */
    // @spec NAV-028
    private fun notAPdf(newDelivery: Boolean): ExternalPdf? {
        if (newDelivery) Toast.makeText(this, "Couldn't open this as a PDF", Toast.LENGTH_LONG).show()
        return null
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        contentResolver.query(
            uri,
            arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
            null, null, null,
        )?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getString(0).takeIf { it.isNotBlank() } else null
        }
    }.getOrNull()

    private companion object {
        const val KEY_EXTERNAL_PDF_REQUEST_ID = "external_pdf_request_id"
        const val KEY_EXTERNAL_PDF_NAME = "external_pdf_name"
    }
}

/** The PDF another app opens with Lumen or shares to it. A shared file has no filter for
 *  its address: only `content:` is one that Lumen may read. */
// @spec NAV-020, NAV-028
internal fun receivedPdfUri(intent: Intent): Uri? =
    if (intent.action == Intent.ACTION_SEND) {
        // The other app fills it in, so it can hold anything.
        runCatching { IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java) }.getOrNull()
            ?.takeIf { it.scheme == "content" }
    } else {
        intent.data
    }

/** A VIEW intent is taken as a PDF when the sender, the file's provider, or its
 *  name says so. Senders are often right where a provider answers "unknown". */
// @spec NAV-020
internal fun looksLikePdf(intentType: String?, providerType: String?, uri: String, fileName: String? = null): Boolean =
    intentType.equals("application/pdf", ignoreCase = true) ||
        providerType.equals("application/pdf", ignoreCase = true) ||
        uri.endsWith(".pdf", ignoreCase = true) ||
        fileName?.endsWith(".pdf", ignoreCase = true) == true
