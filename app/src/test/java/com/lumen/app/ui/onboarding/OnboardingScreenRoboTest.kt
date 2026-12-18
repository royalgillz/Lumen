package com.lumen.app.ui.onboarding

import android.content.Context
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityOptionsCompat
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lumen.app.WorkManagerRule
import com.lumen.app.data.db.LumenDatabase
import com.lumen.app.data.fs.SafRepository
import com.lumen.app.data.repository.LibraryRepository
import com.lumen.app.domain.usecase.AddFolderUseCase
import com.lumen.app.domain.usecase.ExternalDocuments
import com.lumen.app.domain.usecase.IndexLibraryUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class OnboardingScreenRoboTest {

    @get:Rule(order = 0)
    val work = WorkManagerRule()

    @get:Rule(order = 1)
    val rule = createComposeRule()

    private val db = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext(), LumenDatabase::class.java,
    ).build()

    private val appScope = CoroutineScope(Dispatchers.Default)

    @After
    fun close() {
        runBlocking { appScope.coroutineContext.job.cancelAndJoin() }
        db.close()
    }

    private val picked = Uri.parse("content://docs/tree/primary%3ADownload")

    /** A folder picker where the user confirms [picked] at once. */
    private val picker = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                dispatchResult(requestCode, picked)
            }
        }
    }

    private fun show(fontScale: Float = 1f): SafRepository {
        val context: Context = ApplicationProvider.getApplicationContext()
        val saf = SafRepository(
            context,
            PreferenceDataStoreFactory.create {
                File(context.cacheDir, "onboarding-${System.nanoTime()}.preferences_pb")
            },
        )
        val library = LibraryRepository(saf, db.documentDao())
        val external = ExternalDocuments(context, db.documentDao(), db.externalOpenDao(), saf, work.workManager)
        val viewModel = OnboardingViewModel(
            AddFolderUseCase(library, work.workManager, IndexLibraryUseCase(library, work.workManager, external)),
            work.workManager, saf, appScope,
        )
        rule.setContent {
            CompositionLocalProvider(
                LocalActivityResultRegistryOwner provides picker,
                LocalDensity provides Density(LocalDensity.current.density, fontScale),
            ) {
                OnboardingScreen(onFinished = {}, viewModel = viewModel)
            }
        }
        return saf
    }

    // @spec NAV-023
    @Test
    @Config(qualifiers = "w640dp-h320dp-land")
    fun landscapePhone_keepsEveryButtonFullSize() {
        show()
        rule.onNodeWithText("Skip").assertHeightIsAtLeast(40.dp)
        rule.onNodeWithText("Next").assertHeightIsAtLeast(40.dp).performClick()
        rule.onNodeWithText("Pick folder").assertHeightIsAtLeast(40.dp).performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Folder selected").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Next").performClick()
        rule.onNodeWithText("Start searching", substring = true).assertHeightIsAtLeast(52.dp)
    }

    // @spec NAV-023
    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun largestFont_keepsEveryButtonFullSize() {
        show(fontScale = 2f)
        rule.onNodeWithText("Next").assertHeightIsAtLeast(40.dp).performClick()
        rule.onNodeWithText("Pick folder").assertWidthIsAtLeast(100.dp)
        rule.onNodeWithText("Next").assertHeightIsAtLeast(40.dp).assertWidthIsAtLeast(100.dp)
    }

    // @spec NAV-026, NAV-027
    @Test
    @Config(qualifiers = "w360dp-h800dp")
    fun oneSwipe_isOnePage_andTheLastPagePromisesNothingWithoutAFolder() {
        show()
        fun swipe(dx: Float) = rule.onRoot().performTouchInput {
            down(center)
            repeat(20) { moveBy(Offset(dx.dp.toPx() / 20, 0f)) }
            up()
        }
        swipe(-300f)
        rule.onNodeWithText("Choose your first folder").assertExists()
        swipe(-20f)
        rule.onNodeWithText("Choose your first folder").assertExists()
        swipe(-300f)
        rule.onNodeWithText("No folder chosen yet").assertExists()
        rule.onNodeWithText("Building your search index").assertDoesNotExist()
        swipe(300f)
        rule.onNodeWithText("Choose your first folder").assertExists()
    }

    // @spec LIB-DUP-001
    @Test
    @Config(qualifiers = "w360dp-h800dp")
    fun aFolderInsideAnother_isExplained() {
        val saf = show()
        runBlocking { saf.addFolder(Uri.parse("content://docs/tree/primary%3A")) }
        rule.onNodeWithText("Next").performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Folder selected").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Folder selected").performClick()
        rule.waitUntil(10_000) { ShadowToast.getTextOfLatestToast()?.contains("already in your library") == true }
    }

    // Nothing after the pick is needed: Skip or a killed app must not lose it.
    // @spec NAV-022
    @Test
    @Config(qualifiers = "w360dp-h800dp")
    fun pickedFolder_isAddedAtOnce() {
        val saf = show()
        rule.onNodeWithText("Next").performClick()
        rule.onNodeWithText("Pick folder").performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Folder selected").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(setOf(picked), runBlocking { saf.folderUris.first() })
    }
}
