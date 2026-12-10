package com.lumen.app.data.repository

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lumen.app.data.db.FtsQuerySanitizer
import com.lumen.app.data.db.LumenDatabase
import com.lumen.app.data.db.entity.DocumentEntity
import com.lumen.app.data.db.entity.PageEntity
import com.lumen.app.data.db.entity.PageTextEntity
import com.lumen.app.data.fs.SafRepository
import com.lumen.app.data.text.TextNormalizer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SearchTextUpgradeTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val db = Room.inMemoryDatabaseBuilder(context, LumenDatabase::class.java).allowMainThreadQueries().build()
    private val saf = SafRepository(
        context,
        PreferenceDataStoreFactory.create { File(context.cacheDir, "upgrade-${System.nanoTime()}.preferences_pb") },
    )
    private var docId = 0L

    @Before
    fun addDocument() = runBlocking {
        docId = db.documentDao().upsert(DocumentEntity(uri = URI, filename = "a.pdf", status = "indexed"))
    }

    @After
    fun close() = db.close()

    /** A page as version 1.2 stored it: only the punctuation removed. */
    private suspend fun addOld(number: Int, text: String): Long {
        val pageId = db.pageDao().insert(PageEntity(docId = docId, pageNumber = number))
        db.pageTextDao().insert(PageTextEntity(pageId, text, text.filterNot(TextNormalizer::isDeleted)))
        return pageId
    }

    private suspend fun upgrade() = SearchTextUpgrade(db, saf).run()

    private suspend fun pagesWith(query: String) =
        db.pageTextDao().searchPagesInDocument(FtsQuerySanitizer.sanitize(query)!!, URI)

    // @spec SEARCH-IDX-003
    @Test
    fun oldPages_areFoundByTheirLaterPartsAndCharacters() = runBlocking {
        // More than one batch.
        repeat(60) { addOld(it, "计划 2019–2024") }
        assertEquals(emptyList<Int>(), pagesWith("2024"))
        assertEquals(emptyList<Int>(), pagesWith("划"))

        upgrade()

        assertEquals((0 until 60).toList(), pagesWith("2024"))
        assertEquals((0 until 60).toList(), pagesWith("划"))
        assertEquals(Long.MAX_VALUE, saf.searchTextUpgradedTo.first())
    }

    // @spec SEARCH-IDX-004, SEARCH-IDX-006
    @Test
    fun interruptedPass_goesOnAfterTheSavedPage_andRunsOnlyOnce() = runBlocking {
        val first = addOld(0, "2019–2024")
        val second = addOld(1, "2019–2024")
        saf.setSearchTextUpgradedTo(first)

        upgrade()
        assertEquals(listOf(1), pagesWith("2024"))
        assertEquals(listOf(0, 1), pagesWith("2019"))

        db.pageTextDao().setTextNorm(second, "old")
        upgrade()
        assertEquals(listOf(1), pagesWith("old"))
    }

    // @spec SEARCH-IDX-005
    @Test
    fun aPageLargerThanTheCursorWindow_isUpgraded() = runBlocking {
        addOld(0, "合".repeat(999_999) + "同")
        upgrade()
        assertEquals(listOf(0), pagesWith("合同"))
    }

    // @spec SEARCH-IDX-005
    @Test
    fun textAfterAZeroCharacter_isUpgradedToo() = runBlocking {
        addOld(0, "alpha\u0000beta 2019–2024")
        upgrade()
        assertEquals(listOf(0), pagesWith("2024"))
    }

    // @spec SEARCH-IDX-003
    @Test
    fun anEmptyLibrary_isDoneAtOnce() = runBlocking {
        upgrade()
        assertEquals(Long.MAX_VALUE, saf.searchTextUpgradedTo.first())
    }

    private companion object {
        const val URI = "content://d/a"
    }
}
