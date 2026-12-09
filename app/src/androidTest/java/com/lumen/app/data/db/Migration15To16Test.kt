package com.lumen.app.data.db

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Migration15To16Test {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        LumenDatabase::class.java,
    )

    // @spec LIB-IDX-017
    @Test
    fun migrate15To16_indexesTheUri() {
        val name = "migration-15-16-test"
        helper.createDatabase(name, 15).close()
        val db = helper.runMigrationsAndValidate(name, 16, true, LumenDatabase.MIGRATION_15_16)
        db.query("SELECT 1 FROM sqlite_master WHERE type = 'index' AND name = 'index_documents_uri'").use { c ->
            assertEquals("documents can be found by uri without reading them all", 1, c.count)
        }
    }
}
