package com.lumen.app.ui.library

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ExistingWorkPolicy
import com.lumen.app.WorkManagerRule
import com.lumen.app.data.db.LumenDatabase
import com.lumen.app.data.db.entity.DocumentEntity
import com.lumen.app.data.repository.InMemoryPreferences
import com.lumen.app.data.fs.PdfScanner
import com.lumen.app.data.fs.SafRepository
import com.lumen.app.data.repository.LibraryRepository
import com.lumen.app.domain.usecase.AddFolderUseCase
import com.lumen.app.domain.usecase.ExternalDocuments
import com.lumen.app.domain.usecase.IndexLibraryUseCase
import com.lumen.app.domain.usecase.RenameDocumentFileUseCase
import com.lumen.app.launcher.RecentShortcutsUpdater
import com.lumen.app.ui.search.LanternLook
import com.lumen.app.worker.IndexWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** "Needs you", from the database to the lantern. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LanternStateTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val db = Room.inMemoryDatabaseBuilder(context, LumenDatabase::class.java).build()
    private val saf = SafRepository(context, InMemoryPreferences())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @get:Rule
    val work = WorkManagerRule()

    @After
    fun close() {
        scope.cancel()
        db.close()
    }

    private fun viewModel(): LibraryViewModel {
        val library = LibraryRepository(saf, db.documentDao())
        val external = ExternalDocuments(context, db.documentDao(), db.externalOpenDao(), saf, work.workManager)
        val index = IndexLibraryUseCase(library, work.workManager, external)
        return LibraryViewModel(
            library, AddFolderUseCase(library, work.workManager, index), work.workManager, db.pageDao(), db.documentDao(),
            db.bookmarkDao(), db.documentTitleDao(), saf,
            RenameDocumentFileUseCase(context, db.renameDao(), saf, RecentShortcutsUpdater(context, db.documentDao(), db.documentTitleDao())),
            external, index, PdfScanner(context), db.externalOpenDao(), scope,
        )
    }

    private suspend fun until(condition: suspend () -> Boolean) = withTimeout(10_000) {
        while (!condition()) {
            shadowOf(Looper.getMainLooper()).idle()
            delay(10)
        }
    }

    // @spec SEARCH-STAT-008
    @Test
    fun aProblem_needsYou_untilTheSheetShowedIt() = runBlocking {
        val model = viewModel()
        scope.launch { model.lantern.collect {} }
        val failed = db.documentDao().upsert(DocumentEntity(uri = "content://d/broken.pdf", filename = "broken.pdf", status = DocumentEntity.STATUS_ERROR))
        until { model.lantern.value == LanternLook.NEEDS_YOU }

        val sheet = scope.launch { model.markProblemsSeen() }
        until { model.lantern.value == LanternLook.IDLE }
        val seen = saf.seenProblems.first()
        assertEquals("a number, not the name", listOf(true), seen.map { it.toIntOrNull() != null })

        // Read again while the sheet is open: still an old problem.
        work.workManager.enqueueUniqueWork("x", ExistingWorkPolicy.REPLACE, IndexWorker.buildExternalRequest(Uri.EMPTY)).result.get()
        until { model.lantern.value == LanternLook.READING }
        db.documentDao().updateStatus(failed, DocumentEntity.STATUS_INDEXING)
        until { model.documents.value?.single()?.status == DocumentEntity.STATUS_INDEXING }
        repeat(20) { shadowOf(Looper.getMainLooper()).idle(); delay(10) }
        assertEquals(seen, saf.seenProblems.first())
        db.documentDao().updateStatus(failed, DocumentEntity.STATUS_ERROR)
        work.workManager.cancelUniqueWork("x").result.get()
        until { model.lantern.value == LanternLook.IDLE }

        // A new one, with the sheet closed. One that only needs a password is none.
        sheet.cancel()
        db.documentDao().upsert(DocumentEntity(uri = "content://d/secret.pdf", filename = "secret.pdf", status = DocumentEntity.STATUS_ENCRYPTED))
        until { model.documents.value?.size == 2 }
        repeat(20) { shadowOf(Looper.getMainLooper()).idle(); delay(10) }
        assertEquals(LanternLook.IDLE, model.lantern.value)
        db.documentDao().upsert(DocumentEntity(uri = "content://d/bad.pdf", filename = "bad.pdf", status = DocumentEntity.STATUS_ERROR))
        until { model.lantern.value == LanternLook.NEEDS_YOU }
    }
}
