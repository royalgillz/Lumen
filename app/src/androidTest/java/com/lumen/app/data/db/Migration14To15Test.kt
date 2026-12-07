package com.lumen.app.data.db

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Migration14To15Test {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        LumenDatabase::class.java,
    )

    // @spec LIB-IDX-005, LIB-IDX-006, LIB-IDX-013
    @Test
    fun migrate14To15_keepsTheIndex_andReadsAsFinished() {
        val name = "migration-14-15-test"
        helper.createDatabase(name, 14).use { db ->
            db.execSQL(
                "INSERT INTO documents (id, uri, filename, treeUri, status, pageCount, lastModified, addedAt, sizeBytes) " +
                    "VALUES (1, 'content://d/1', 'a.pdf', 'content://tree/t', 'indexed', 1, 0, 0, 0)"
            )
            db.execSQL("INSERT INTO pages (id, docId, pageNumber, isOcr, wordCount) VALUES (1, 1, 0, 1, 2)")
            db.execSQL("INSERT INTO page_text (pageId, text, textNorm) VALUES (1, 'Some Words', 'some words')")
            // Called indexed by the old build, with nothing stored.
            db.execSQL(
                "INSERT INTO documents (id, uri, filename, treeUri, status, pageCount, lastModified, addedAt, sizeBytes) " +
                    "VALUES (2, 'content://d/2', 'scan.pdf', 'content://tree/t', 'indexed', 1, 0, 0, 0)"
            )
            db.execSQL("INSERT INTO pages (id, docId, pageNumber, isOcr, wordCount) VALUES (2, 2, 0, 0, 0)")
            // Interrupted by the old build, after it had stored a page.
            db.execSQL(
                "INSERT INTO documents (id, uri, filename, treeUri, status, pageCount, lastModified, addedAt, sizeBytes) " +
                    "VALUES (3, 'content://d/3', 'c.pdf', 'content://tree/t', 'indexing', 1, 5, 0, 7)"
            )
            db.execSQL("INSERT INTO pages (id, docId, pageNumber, isOcr, wordCount) VALUES (3, 3, 0, 0, 0)")
        }
        val db = helper.runMigrationsAndValidate(name, 15, true, LumenDatabase.MIGRATION_14_15)
        db.query(
            "SELECT d.status, d.indexAttempts, p.ocrState FROM documents d JOIN pages p ON p.docId = d.id ORDER BY d.id"
        ).use { c ->
            c.moveToFirst()
            assertEquals("indexed", c.getString(0))
            assertEquals(0, c.getInt(1))
            assertEquals(0, c.getInt(2))
            c.moveToNext()
            assertEquals("a scan stored without a word is read again", "pending", c.getString(0))
            assertEquals(1, c.getInt(2))
        }
        // Starts over whatever the provider reports, a missing time and size included.
        db.query("SELECT lastModified, sizeBytes FROM documents WHERE id = 3").use { c ->
            c.moveToFirst()
            assertEquals(-1L, c.getLong(0))
            assertEquals(0L, c.getLong(1))
        }
    }
}
