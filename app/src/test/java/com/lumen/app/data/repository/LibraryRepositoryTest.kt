package com.lumen.app.data.repository

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lumen.app.data.db.LumenDatabase
import com.lumen.app.data.db.entity.BookmarkEntity
import com.lumen.app.data.db.entity.DocumentEntity
import com.lumen.app.data.db.entity.DocumentTitleEntity
import com.lumen.app.data.db.entity.PageEntity
import com.lumen.app.data.fs.SafRepository
import com.lumen.app.domain.model.ExternalOpensGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Library folders that overlap, lose access, or are removed, against a real database. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LibraryRepositoryTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: LumenDatabase
    private lateinit var saf: SafRepository
    private lateinit var library: LibraryRepository

    private val docs = tree("primary:Docs")
    private val work = tree("primary:Docs/Work")
    private val old = tree("primary:Docs/Work/Old")

    // The same file, as listed by each folder.
    private val inDocs = file(docs, "primary:Docs/Work/a.pdf")
    private val inWork = file(work, "primary:Docs/Work/a.pdf")

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(context, LumenDatabase::class.java).allowMainThreadQueries().build()
        saf = SafRepository(context, InMemoryPreferences())
        library = LibraryRepository(saf, db.documentDao())
    }

    @After
    fun close() = db.close()

    // @spec LIB-DUP-001
    @Test
    fun closestFolderAround_isTheInnermostOneThatCanBeRead() = runBlocking {
        library.addFolder(docs)
        library.addFolder(work)
        assertEquals(work, library.closestFolderAround(old))
        assertEquals(docs, library.closestFolderAround(work))
        assertNull(library.closestFolderAround(docs))

        loseAccess(work)
        assertEquals(docs, library.closestFolderAround(old))
    }

    // @spec LIB-DUP-002
    @Test
    fun folderInside_isLeftOutOnlyWhileItCanBeRead() = runBlocking {
        library.addFolder(docs)
        library.addFolder(work)
        loseAccess(work)
        assertEquals(emptyList<Uri>(), library.foldersInside(docs))

        library.addFolder(work)
        assertEquals(listOf(work), library.foldersInside(docs))
    }

    // @spec LIB-DUP-002, LIB-DUP-003
    @Test
    fun oldDuplicate_goesAway_andItsUserDataMovesToTheCopyThatStays() = runBlocking {
        library.addFolder(docs)
        library.addFolder(work)
        val own = file(docs, "primary:Docs/own.pdf")
        add(own, docs)
        add(inDocs, docs, lastOpenedAt = 20)
        add(inWork, work, lastOpenedAt = 10)
        bookmark(inDocs, 1, "from the outer copy")
        bookmark(inWork, 1, "from the inner copy")
        bookmark(inDocs, 2, null)
        db.documentTitleDao().upsert(DocumentTitleEntity(inDocs, "My name"))
        saf.saveLastPage(inDocs, 7)
        saf.saveLastPage(inWork, 3)

        val nested = library.foldersInside(docs)
        assertEquals(listOf(work), nested)
        library.removeVanishedDocuments(docs, setOf(own), nested, listedAt = Long.MAX_VALUE)

        assertEquals(setOf(own, inWork), db.documentDao().observeAll().first().map { it.uri }.toSet())
        val bookmarks = db.bookmarkDao().observeForDocument(inWork).first()
        assertEquals(listOf(1, 2), bookmarks.map { it.pageNumber })
        assertEquals("from the inner copy / from the outer copy", bookmarks[0].note)
        assertEquals("My name", db.documentTitleDao().getTitle(inWork))
        assertEquals("the copy opened last knows the place", 7, saf.getLastPage(inWork))
        assertEquals(20L, db.documentDao().getByUri(inWork)!!.lastOpenedAt)
    }

    // The user can save a PDF into the folder while its files are being listed.
    // @spec LIB-SAVE-002
    @Test
    fun aDocumentSavedAfterTheListing_stays() = runBlocking {
        library.addFolder(docs)
        add(inDocs, docs)
        val saved = db.documentDao().getByUri(inDocs)!!.addedAt
        library.removeVanishedDocuments(docs, emptySet(), emptyList(), listedAt = saved)
        assertNotNull(db.documentDao().getByUri(inDocs))
        library.removeVanishedDocuments(docs, emptySet(), emptyList(), listedAt = saved + 1)
        assertNull(db.documentDao().getByUri(inDocs))
    }

    // The phone's date was ahead when the file was added.
    // @spec LIB-IDX-023
    @Test
    fun aDocumentAddedInTheFuture_canStillGo() = runBlocking {
        library.addFolder(docs)
        val now = System.currentTimeMillis()
        db.documentDao().upsert(
            DocumentEntity(uri = inDocs, filename = "a.pdf", treeUri = docs.toString(), addedAt = now + 86_400_000)
        )
        library.removeVanishedDocuments(docs, emptySet(), emptyList(), listedAt = now)
        assertNull(db.documentDao().getByUri(inDocs))
    }

    // @spec LIB-DUP-003
    @Test
    fun documentANewInnerFolderHasNotReadYet_movesThereWithItsText() = movesWithItsText(listed = false)

    // @spec LIB-DUP-003, LIB-IDX-018
    @Test
    fun documentANewInnerFolderHasOnlyListed_movesThereWithItsText() = movesWithItsText(listed = true)

    // @spec LIB-DUP-003, LIB-IDX-019
    @Test
    fun documentANewInnerFolderHasReadHalfway_givesWayToTheFinishedOne() =
        movesWithItsText(listed = true, halfway = true)

    private fun movesWithItsText(listed: Boolean, halfway: Boolean = false) = runBlocking {
        library.addFolder(docs)
        add(inDocs, docs, lastOpenedAt = 20)
        val id = db.documentDao().getByUri(inDocs)!!.id
        db.pageDao().insert(PageEntity(docId = id, pageNumber = 0))
        library.addFolder(work)
        if (listed) {
            db.documentDao().addMissing(listOf(DocumentEntity(uri = inWork, filename = "a.pdf", treeUri = work.toString())))
        }
        if (halfway) {
            db.documentDao().updateStatus(id, DocumentEntity.STATUS_INDEXED)
            db.pageDao().insert(PageEntity(docId = db.documentDao().getByUri(inWork)!!.id, pageNumber = 0))
        }

        library.removeVanishedDocuments(docs, emptySet(), library.foldersInside(docs), listedAt = Long.MAX_VALUE)

        val moved = db.documentDao().observeAll().first().single()
        assertEquals(listOf(id, inWork, work.toString(), 20L), listOf(moved.id, moved.uri, moved.treeUri, moved.lastOpenedAt))
        assertEquals(1, db.pageDao().countPages(id))
    }

    // @spec LIB-DUP-003
    @Test
    fun removingAnInnerFolder_handsItsDocumentsToTheFolderAround() = runBlocking {
        library.addFolder(docs)
        library.addFolder(work)
        add(inWork, work, lastOpenedAt = 10)
        bookmark(inWork, 4, "note")
        saf.saveLastPage(inWork, 4)

        library.removeFolder(work)

        assertEquals(setOf(docs), library.folders.first())
        assertNull(db.documentDao().getByUri(inWork))
        assertEquals(10L, db.documentDao().getByUri(inDocs)!!.lastOpenedAt)
        assertEquals(docs.toString(), db.documentDao().getByUri(inDocs)!!.treeUri)
        assertEquals("note", db.bookmarkDao().getByPage(inDocs, 4)!!.note)
        assertEquals(4, saf.getLastPage(inDocs))
    }

    // An index pass takes the gate before it looks at the rows of its folder.
    // @spec LIB-IDX-024
    @Test
    fun removingAFolder_holdsTheGate_untilItsRowsAreGone() = runBlocking {
        library.addFolder(work)
        add(inWork, work)
        ExternalOpensGate.mutex.lock()
        val removing = launch(Dispatchers.Default) { library.removeFolder(work) }
        try {
            delay(300)
            assertNotNull("waits its turn", db.documentDao().getByUri(inWork))
        } finally {
            ExternalOpensGate.mutex.unlock()
        }
        removing.join()
        assertNull(db.documentDao().getByUri(inWork))
    }

    // @spec LIB-DUP-003
    @Test
    fun removingAnOuterFolder_handsOverWhatAnInnerOneHolds() = runBlocking {
        library.addFolder(docs)
        library.addFolder(work)
        add(inDocs, docs)
        bookmark(inDocs, 4, "note")

        library.removeFolder(docs)

        assertEquals(work.toString(), db.documentDao().getByUri(inWork)!!.treeUri)
        assertEquals("note", db.bookmarkDao().getByPage(inWork, 4)!!.note)
    }

    // @spec LIB-DUP-003, LIB-TTL-005
    @Test
    fun removingAFolderWithNothingAround_leavesUserDataForItsReturn() = runBlocking {
        library.addFolder(work)
        add(inWork, work)
        bookmark(inWork, 4, "note")

        library.removeFolder(work)

        assertNull(db.documentDao().getByUri(inWork))
        assertEquals("note", db.bookmarkDao().getByPage(inWork, 4)!!.note)
    }

    // @spec LIB-DUP-004
    @Test
    fun replacingAFolderWithOneInsideOrAroundIt_keepsTheUserData() = runBlocking {
        val opened = DocumentsContract.buildDocumentUri(AUTHORITY, "primary:Docs/Work/a.pdf").toString()
        bookmark(opened, 9, "opened from another app")
        library.addFolder(docs)
        add(inDocs, docs)
        bookmark(inDocs, 4, "note")
        db.documentTitleDao().upsert(DocumentTitleEntity(inDocs, "My name"))
        saf.saveLastPage(inDocs, 7)

        library.removeFolder(docs)
        library.addFolder(work)
        assertUserData(inWork)

        library.removeFolder(work)
        library.addFolder(docs)
        assertUserData(inDocs)
        assertEquals("opened from another app", db.bookmarkDao().getByPage(opened, 9)!!.note)
    }

    // @spec LIB-DUP-004
    @Test
    fun adoptedUserData_neverReplacesWhatTheFileAlreadyHas() = runBlocking {
        bookmark(inDocs, 4, "outer")
        bookmark(inWork, 4, "inner")
        db.documentTitleDao().upsert(DocumentTitleEntity(inDocs, "Outer name"))
        db.documentTitleDao().upsert(DocumentTitleEntity(inWork, "Inner name"))
        saf.saveLastPage(inDocs, 7)
        saf.saveLastPage(inWork, 3)

        library.addFolder(work)

        assertEquals("inner / outer", db.bookmarkDao().getByPage(inWork, 4)!!.note)
        assertEquals("Inner name", db.documentTitleDao().getTitle(inWork))
        assertEquals(3, saf.getLastPage(inWork))
    }

    // @spec LIB-DUP-004
    @Test
    fun aFolderThatLostItsAccess_keepsItsUserData() = runBlocking {
        library.addFolder(work)
        bookmark(inWork, 4, "note")
        loseAccess(work)

        library.addFolder(docs)

        assertEquals("note", db.bookmarkDao().getByPage(inWork, 4)!!.note)
    }

    // @spec LIB-IDX-015
    @Test
    fun documentsOfRemovedFolders_areDropped_andNothingElse() = runBlocking {
        library.addFolder(work)
        add(inWork, work)
        val stray = file(tree("primary:Gone"), "primary:Gone/b.pdf")
        add(stray, tree("primary:Gone"))
        db.documentDao().upsert(DocumentEntity(uri = "content://mail/1", filename = "m.pdf", ephemeralExpiresAt = Long.MAX_VALUE))
        db.documentDao().upsert(DocumentEntity(uri = "content://old/1", filename = "o.pdf"))

        library.dropRemovedFolders()

        assertNull(db.documentDao().getByUri(stray))
        listOf(inWork, "content://mail/1", "content://old/1").forEach {
            assertEquals(it, db.documentDao().getByUri(it)?.uri)
        }
    }

    // Picking the same folder again leaves the stored list as it was, so nothing is emitted for it.
    // @spec LIB-CNT-007
    @Test
    fun lostFolder_isFineAgainOnceItIsPickedAgain() = runBlocking {
        library.addFolder(work)
        loseAccess(work)
        val lost = library.lostPermissionFolders.stateIn(this)
        assertEquals(setOf(work), lost.value)

        library.addFolder(work)

        withTimeout(5_000) { lost.first { it.isEmpty() } }
        coroutineContext.cancelChildren()
    }

    private suspend fun assertUserData(uri: String) {
        assertEquals("note", db.bookmarkDao().getByPage(uri, 4)?.note)
        assertEquals("My name", db.documentTitleDao().getTitle(uri))
        assertEquals(7, saf.getLastPage(uri))
    }

    private fun tree(id: String): Uri = DocumentsContract.buildTreeDocumentUri(AUTHORITY, id)

    private fun file(tree: Uri, id: String) = DocumentsContract.buildDocumentUriUsingTree(tree, id).toString()

    private fun loseAccess(tree: Uri) = context.contentResolver.releasePersistableUriPermission(
        tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
    )

    private suspend fun add(uri: String, tree: Uri, lastOpenedAt: Long? = null) {
        db.documentDao().upsert(
            DocumentEntity(uri = uri, filename = "a.pdf", treeUri = tree.toString(), lastOpenedAt = lastOpenedAt)
        )
    }

    private suspend fun bookmark(uri: String, page: Int, note: String?) {
        db.bookmarkDao().insert(BookmarkEntity(docUri = uri, pageNumber = page, note = note, createdAt = 0))
    }

    private companion object {
        const val AUTHORITY = "com.android.externalstorage.documents"
    }
}

/** Like the real store, it emits only when the preferences really changed. */
internal class InMemoryPreferences : DataStore<Preferences> {
    private val state = MutableStateFlow(emptyPreferences())
    override val data: Flow<Preferences> = state
    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
        transform(state.value).also { state.value = it }
}
