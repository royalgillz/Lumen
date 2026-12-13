package com.lumen.app

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lumen.app.data.db.dao.DocumentDao
import com.lumen.app.data.db.dao.ExternalOpenDao
import com.lumen.app.data.db.dao.PageTextDao
import com.lumen.app.data.fs.SafRepository
import com.lumen.app.data.repository.SearchTextUpgrade
import com.lumen.app.domain.model.DocumentTitles
import com.lumen.app.domain.model.ExternalOpensGate
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import com.lumen.app.domain.usecase.ExternalDocuments
import com.lumen.app.domain.usecase.IndexLibraryUseCase
import com.lumen.app.ui.navigation.NavLayoutMode
import com.lumen.app.ui.navigation.startDestinationFor
import com.lumen.app.ui.theme.ThemeMode
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class MainViewModel @Inject constructor(
    private val safRepository: SafRepository,
    private val indexLibraryUseCase: IndexLibraryUseCase,
    private val documentDao: DocumentDao,
    private val pageTextDao: PageTextDao,
    private val externalOpenDao: ExternalOpenDao,
    private val externalDocuments: ExternalDocuments,
    private val searchTextUpgrade: SearchTextUpgrade,
) : ViewModel() {

    // null = still loading from DataStore; UI waits before composing anything.
    // Gating on the theme (not just the destination) means a dark-theme user
    // never sees a light first frame.
    // @spec SET-APPEAR-005
    val themeMode: StateFlow<ThemeMode?> = safRepository.themeMode
        .map<String?, ThemeMode?> { ThemeMode.fromPref(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    // One object so the keyed NavHost never sees a mismatched layout/destination
    // pair mid-switch (two flows could emit at different instants).
    // @spec NAV-003
    data class NavConfig(val startDestination: String, val layout: NavLayoutMode)

    val navConfig: StateFlow<NavConfig?> =
        combine(safRepository.hasCompletedOnboarding, safRepository.navLayout) { done, layoutPref ->
            val layout = NavLayoutMode.fromPref(layoutPref)
            NavConfig(startDestinationFor(done, layout), layout)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** True from the first library folder on, until Android's notification question has been asked. */
    // @spec NAV-019
    val shouldAskForNotifications: Flow<Boolean> =
        combine(safRepository.folderUris, safRepository.notificationsAsked) { folders, asked ->
            folders.isNotEmpty() && !asked
        }.distinctUntilChanged()

    fun onNotificationsAsked() {
        viewModelScope.launch(logFailure) { safRepository.markNotificationsAsked() }
    }

    // A full disk or a damaged row must not end the app at every start. Only the
    // class is logged: a message can quote document contents.
    // @spec NAV-021
    private val logFailure = CoroutineExceptionHandler { _, e ->
        Log.w("MainViewModel", "Startup work failed: ${e.javaClass.simpleName}")
    }

    init {
        // PDFs from other apps leave 7 days after their last opening (LIB-EXT-004); a
        // cheap no-op when none has expired. Bookmarks and reading positions stay.
        // @spec LIB-EXT-015
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { externalDocuments.forgetExpired(System.currentTimeMillis()) }
        }

        // Orphaned-grant hygiene: a process death between keep-access's
        // grant-take and its row write can leave a held document grant that no
        // row references — undiscoverable by every release path, against
        // LIB-REC-007's promise. Sweep at startup: a persisted doc grant with
        // neither an external_opens row nor a documents row is released.
        // Gated like every grant operation. A PDF being opened right now has no
        // row yet either, so grants taken since the app started are skipped.
        // @spec LIB-EXT-020
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                ExternalOpensGate.mutex.withLock {
                    safRepository.keptReadUris().forEach { uri ->
                        val referenced = externalOpenDao.getByUri(uri) != null ||
                            documentDao.getByUri(uri) != null
                        if (!referenced) safRepository.releaseOrphanedRead(uri)
                    }
                }
            }
        }

        // One-time title backfill for documents indexed before v11: derives from
        // stored page-0 text only (no PDF is opened). Self-gated — the NULL
        // column IS the "not yet attempted" flag, so this no-ops once done.
        // The conditional write makes racing IndexWorker safe in both orders:
        // indexing recomputes from fresher data (metadata included), and a
        // title it lands after this work list was taken is never overwritten.
        // @spec LIB-TTL-008, LIB-TTL-013
        viewModelScope.launch(Dispatchers.IO + logFailure) {
            documentDao.docsNeedingTitles().forEach { doc ->
                // One unreadable row must not end the loop, or the app, at every start.
                try {
                    val derived = DocumentTitles.deriveTitle(
                        metadataTitle = null,
                        pageZeroText = pageTextDao.pageZeroText(doc.id),
                        filename = doc.filename,
                    )
                    documentDao.updateDerivedTitleIfUnset(doc.id, derived)
                } catch (_: android.database.SQLException) {
                } catch (_: IllegalStateException) {
                    ensureActive()
                }
            }
        }

        // Stops on a full disk; the next start goes on from the saved page.
        // @spec SEARCH-IDX-003
        viewModelScope.launch(Dispatchers.IO + logFailure) { searchTextUpgrade.run() }
    }

    // Re-enqueue indexing for all saved folders at most once per 6 hours.
    // IndexWorker skips files whose lastModified hasn't changed, so this
    // only does real work when new or modified PDFs are present.
    // KEEP policy means an already-running index is never interrupted.
    // Called at every activity start: the activity can outlive the 6 hours.
    // @spec NAV-024
    fun rescanIfDue() {
        viewModelScope.launch(logFailure) {
            val lastRescan = safRepository.lastAutoRescanAt.first()
            // A time in the future comes from a clock that was wrong.
            if (System.currentTimeMillis() - lastRescan !in 0..AUTO_RESCAN_INTERVAL_MS) {
                indexLibraryUseCase()
                safRepository.setLastAutoRescanAt(System.currentTimeMillis())
            }
        }
    }

    /** Called at every activity start: the other app may have been updated meanwhile. */
    // @spec LIB-EXT-027
    fun checkExternalAccess() {
        viewModelScope.launch(Dispatchers.IO + logFailure) { externalDocuments.dropUnreachable() }
    }

    /** Persistable read grant for an external VIEW-intent PDF, when offered. */
    // @spec LIB-REC-004, LIB-EXT-020
    fun takePersistableReadIfOffered(uri: android.net.Uri, intentFlags: Int) =
        safRepository.takePersistableReadIfOffered(uri, intentFlags)

    private companion object {
        const val AUTO_RESCAN_INTERVAL_MS = 6 * 60 * 60 * 1000L
    }
}
