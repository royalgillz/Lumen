package com.lumen.app

import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteFullException
import android.net.Uri
import android.os.Looper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lumen.app.data.db.LumenDatabase
import com.lumen.app.data.db.dao.DocumentDao
import com.lumen.app.data.fs.SafRepository
import com.lumen.app.data.repository.LibraryRepository
import com.lumen.app.data.repository.SearchTextUpgrade
import com.lumen.app.domain.model.ExternalOpensGate
import com.lumen.app.domain.usecase.ExternalDocuments
import com.lumen.app.domain.usecase.IndexLibraryUseCase
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MainViewModelTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val db = Room.inMemoryDatabaseBuilder(context, LumenDatabase::class.java).build()
    private val saf = SafRepository(
        context,
        PreferenceDataStoreFactory.create {
            File(context.cacheDir, "main-${System.nanoTime()}.preferences_pb")
        },
    )

    @get:Rule
    val work = WorkManagerRule()

    @After
    fun close() = db.close()

    private fun viewModel(documentDao: DocumentDao = db.documentDao()) = MainViewModel(
        saf,
        IndexLibraryUseCase(LibraryRepository(saf, documentDao), work.workManager, ExternalDocuments(context, documentDao, db.externalOpenDao(), saf, work.workManager)),
        documentDao,
        db.pageTextDao(),
        db.externalOpenDao(),
        ExternalDocuments(context, documentDao, db.externalOpenDao(), saf, work.workManager),
        SearchTextUpgrade(db, saf),
    )

    private suspend fun until(condition: suspend () -> Boolean) =
        withTimeout(10_000) {
            while (!condition()) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(10)
            }
        }

    // @spec LIB-EXT-020
    @Test
    fun orphanSweep_sparesTheGrantOfThePdfBeingOpened() = runBlocking {
        val opening = Uri.parse("content://mail/document/opening")
        val orphan = Uri.parse("content://mail/document/orphan")

        // The sweep waits for the gate while the opening PDF's grant is taken.
        ExternalOpensGate.mutex.lock()
        try {
            viewModel().takePersistableReadIfOffered(opening, Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            context.contentResolver.takePersistableUriPermission(orphan, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } finally {
            ExternalOpensGate.mutex.unlock()
        }

        until { !saf.hasPersistedRead(orphan) }
        assertTrue(saf.hasPersistedRead(opening))
    }

    // @spec NAV-019
    @Test
    fun notifications_areAskedForOnce_fromTheFirstFolderOn() = runBlocking {
        val vm = viewModel()
        assertFalse(vm.shouldAskForNotifications.first())

        saf.addFolder(Uri.parse("content://docs/tree/primary%3ADownload"))
        assertTrue(vm.shouldAskForNotifications.first())

        vm.onNotificationsAsked()
        val nextLaunch = viewModel()
        until { !nextLaunch.shouldAskForNotifications.first() }
    }

    // @spec NAV-024
    @Test
    fun rescan_runsAgainInTheSameActivity_onceSixHoursPassed() = runBlocking {
        val vm = viewModel()
        vm.rescanIfDue()
        until { saf.lastAutoRescanAt.first() > 0 }

        val sevenHoursAgo = System.currentTimeMillis() - 7 * 60 * 60 * 1000L
        saf.setLastAutoRescanAt(sevenHoursAgo)
        vm.rescanIfDue()
        until { saf.lastAutoRescanAt.first() > sevenHoursAgo }
    }

    // @spec NAV-021
    @Test
    fun fullDiskAtStartup_doesNotEndTheApp() = runBlocking {
        val real = db.documentDao()
        val asked = AtomicReference<String>()
        val full = Proxy.newProxyInstance(
            DocumentDao::class.java.classLoader, arrayOf(DocumentDao::class.java),
        ) { _, method, args ->
            if (method.name == "docsNeedingTitles") {
                asked.set(method.name)
                throw SQLiteFullException()
            }
            try {
                method.invoke(real, *args.orEmpty())
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        } as DocumentDao

        val crash = AtomicReference<Throwable>()
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> if (e is SQLiteFullException) crash.set(e) }
        try {
            viewModel(full)
            until { asked.get() != null }
            delay(300)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
        assertNull(crash.get())
    }
}
