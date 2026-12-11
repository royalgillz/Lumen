package com.lumen.app.ui.navigation

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Exercises the no-teardown layout switch against the real NavController and
 * Compose runtime, with stub screens standing in for the Hilt-backed ones.
 * The re-root rules and navigation options come from the SAME production
 * functions LumenNavGraph uses (modeHomeFor, reRootsOnTab, backGuardTarget,
 * barNavOptions, showSearchHome); only the host wiring is mirrored here and must be kept in
 * step with LumenNavGraph by hand.
 */
// @spec NAV-004, NAV-012, NAV-014, NAV-015, NAV-017
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class NavLayoutSwitchRoboTest {

    @get:Rule
    val rule = createComposeRule()

    private class Capture {
        var navController: NavHostController? = null
        var currentEntry: NavBackStackEntry? = null
        var stackRoot: String? = null
        var backDispatcher: OnBackPressedDispatcher? = null
        var exitRequested: Boolean = false
        /** Something is typed in the search field; Back clears it first. */
        val query: MutableState<Boolean> = mutableStateOf(false)
    }

    @Composable
    private fun Harness(
        layoutMode: NavLayoutMode,
        startDestination: String,
        capture: Capture,
        externalPdfUri: String? = null,
        externalPdfRequestId: Long = 0L,
    ) {
        val handledExternalRequestId = rememberSaveable { mutableStateOf(0L) }
        val graphStart = rememberSaveable { startDestination }
        var stackRoot by rememberSaveable { mutableStateOf(graphStart) }
        val navController = rememberNavController()
        val navBackStackEntry by navController.currentBackStackEntryAsState()
        val currentRoute = navBackStackEntry?.destination?.route
        val tabRoutes = tabRoutesFor(layoutMode).toSet()

        capture.navController = navController
        capture.currentEntry = navBackStackEntry
        capture.stackRoot = stackRoot
        capture.backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher

        // @spec NAV-012
        LaunchedEffect(externalPdfRequestId) {
            val uri = externalPdfUri ?: return@LaunchedEffect
            if (handledExternalRequestId.value == externalPdfRequestId) return@LaunchedEffect
            handledExternalRequestId.value = externalPdfRequestId
            navController.navigate("viewer/$uri") { launchSingleTop = true }
        }

        // A Scaffold like the app's: it composes the NavHost late, which decides whose Back wins.
        Scaffold(
            bottomBar = {
                Column {
                    if (currentRoute in tabRoutes) {
                        tabRoutesFor(layoutMode).forEach { route ->
                            Text(
                                text = "tab:$route",
                                modifier = Modifier
                                    .testTag("tab:$route")
                                    .clickable {
                                        // @spec NAV-014
                                        navController.navigate(route) { barNavOptions(stackRoot) }
                                    },
                            )
                        }
                    }
                }
            },
        ) { padding ->
            NavHost(navController, startDestination = graphStart, modifier = Modifier.padding(padding)) {
                listOf(Screen.Search, Screen.Library, Screen.Documents, Screen.Settings).forEach { screen ->
                    composable(screen.route) {
                        // @spec NAV-015
                        StaleRootBackGuard(navController, screen.route, layoutMode, stackRoot) {
                            capture.exitRequested = true
                        }
                        BackHandler(enabled = capture.query.value) { capture.query.value = false }
                        Text(screen.route, Modifier.testTag("screen:${screen.route}"))
                    }
                }
                composable("viewer/{uri}") { Text("v", Modifier.testTag("screen:viewer")) }
            }
        }
    }

    private class HarnessHandle(initial: NavLayoutMode) {
        val mode: MutableState<NavLayoutMode> = mutableStateOf(initial)
        val capture = Capture()
        val externalUri: MutableState<String?> = mutableStateOf(null)
        val externalRequestId: MutableState<Long> = mutableStateOf(0L)
    }

    private fun setHarness(initial: NavLayoutMode): HarnessHandle {
        val handle = HarnessHandle(initial)
        rule.setContent {
            val m = handle.mode.value
            Harness(
                layoutMode = m,
                startDestination = startDestinationFor(onboardingDone = true, layout = m),
                capture = handle.capture,
                externalPdfUri = handle.externalUri.value,
                externalPdfRequestId = handle.externalRequestId.value,
            )
        }
        return handle
    }

    // The switch itself navigates nowhere: the Settings entry survives as the
    // SAME back-stack entry (same state, same ViewModels) and no frame shows
    // another destination.
    // @spec NAV-004
    @Test
    fun switchThreeToTwo_settingsStaysComposed_onTheSameEntry() {
        val h = setHarness(NavLayoutMode.THREE_TAB)
        rule.onNodeWithTag("tab:settings").performClick()
        rule.waitForIdle()
        val entryBefore = h.capture.currentEntry
        assertEquals(Screen.Settings.route, entryBefore?.destination?.route)

        rule.runOnIdle { h.mode.value = NavLayoutMode.TWO_TAB }
        rule.waitForIdle()

        rule.onNodeWithTag("screen:settings").assertExists()
        rule.onNodeWithTag("screen:documents").assertDoesNotExist()
        rule.onNodeWithTag("tab:documents").assertExists()
        assertSame(entryBefore, h.capture.currentEntry)
    }

    // The root is never replaced: home stacks above it with its state
    // restored, and the stale root stays hidden beneath.
    // @spec NAV-014
    @Test
    fun afterSwitch_homeTabTap_opensHome_withoutTouchingTheRoot() {
        val h = setHarness(NavLayoutMode.THREE_TAB)
        rule.onNodeWithTag("tab:settings").performClick()
        rule.runOnIdle { h.mode.value = NavLayoutMode.TWO_TAB }
        rule.waitForIdle()

        rule.onNodeWithTag("tab:documents").performClick()
        rule.waitForIdle()

        rule.onNodeWithTag("screen:documents").assertExists()
        assertEquals(Screen.Search.route, h.capture.stackRoot)
    }

    // The white-page regression: the very first tap after the switch, with no
    // settling time, must land on the home screen — the inclusive root pop
    // this exercised before wedged navigation-compose's transition on device.
    // @spec NAV-014
    @Test
    fun switchThenImmediateHomeTap_showsHome() {
        val h = setHarness(NavLayoutMode.THREE_TAB)
        rule.onNodeWithTag("tab:settings").performClick()
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        rule.runOnIdle { h.mode.value = NavLayoutMode.TWO_TAB }
        // Tap on the very first frame the swapped bar exists.
        var frames = 0
        while (rule.onAllNodesWithTag("tab:documents").fetchSemanticsNodes().isEmpty() && frames < 10) {
            rule.mainClock.advanceTimeByFrame()
            frames++
        }
        rule.onNodeWithTag("tab:documents").performClick()
        rule.mainClock.advanceTimeBy(10_000)
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()

        rule.onNodeWithTag("screen:documents").assertExists()
    }

    // @spec NAV-015
    @Test
    fun afterSwitch_backFromSettings_landsOnNewHome_neverTheStaleRoot() {
        val h = setHarness(NavLayoutMode.THREE_TAB)
        rule.onNodeWithTag("tab:settings").performClick()
        rule.runOnIdle { h.mode.value = NavLayoutMode.TWO_TAB }
        rule.waitForIdle()

        rule.runOnIdle { h.capture.backDispatcher!!.onBackPressed() }
        rule.waitForIdle()

        rule.onNodeWithTag("screen:documents").assertExists()
        rule.onNodeWithTag("screen:search").assertDoesNotExist()
        assertEquals(Screen.Search.route, h.capture.stackRoot)
    }

    // @spec NAV-015
    @Test
    fun afterSwitch_backOnHomeAboveStaleRoot_requestsExit() {
        val h = setHarness(NavLayoutMode.THREE_TAB)
        rule.onNodeWithTag("tab:settings").performClick()
        rule.runOnIdle { h.mode.value = NavLayoutMode.TWO_TAB }
        rule.waitForIdle()
        rule.onNodeWithTag("tab:documents").performClick()
        rule.waitForIdle()

        // @spec SEARCH-UI-019
        rule.runOnIdle { h.capture.query.value = true }
        rule.waitForIdle()
        rule.runOnIdle { h.capture.backDispatcher!!.onBackPressed() }
        rule.waitForIdle()
        assertEquals(listOf(false, false), listOf(h.capture.query.value, h.capture.exitRequested))

        rule.runOnIdle { h.capture.backDispatcher!!.onBackPressed() }
        rule.waitForIdle()

        assertEquals(true, h.capture.exitRequested)
        rule.onNodeWithTag("screen:documents").assertExists()
        rule.onNodeWithTag("screen:search").assertDoesNotExist()
    }

    // A non-home tap above a stale root navigates normally; the home tap that
    // follows still re-roots.
    // @spec NAV-014
    @Test
    fun afterSwitch_settingsReTapThenHomeTap_bothWork() {
        val h = setHarness(NavLayoutMode.THREE_TAB)
        rule.onNodeWithTag("tab:settings").performClick()
        rule.runOnIdle { h.mode.value = NavLayoutMode.TWO_TAB }
        rule.waitForIdle()

        rule.onNodeWithTag("tab:settings").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("screen:settings").assertExists()

        rule.onNodeWithTag("tab:documents").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("screen:documents").assertExists()
        assertEquals(Screen.Search.route, h.capture.stackRoot)
    }

    // @spec NAV-004
    @Test
    fun roundTrip_threeTwoThree_settingsEntrySurvivesBothSwitches_tabsWork() {
        val h = setHarness(NavLayoutMode.THREE_TAB)
        rule.onNodeWithTag("tab:settings").performClick()
        rule.waitForIdle()
        val entryBefore = h.capture.currentEntry

        rule.runOnIdle { h.mode.value = NavLayoutMode.TWO_TAB }
        rule.waitForIdle()
        rule.runOnIdle { h.mode.value = NavLayoutMode.THREE_TAB }
        rule.waitForIdle()

        rule.onNodeWithTag("screen:settings").assertExists()
        assertSame(entryBefore, h.capture.currentEntry)

        rule.onNodeWithTag("tab:search").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("screen:search").assertExists()
    }

    // The leaving viewer stays tappable during its fade: a second Back must not
    // take the start destination with it and leave the app blank.
    // @spec NAV-017
    @Test
    fun closingTheViewerTwice_keepsTheScreenBeneath() {
        val h = setHarness(NavLayoutMode.THREE_TAB)
        rule.runOnIdle { h.capture.navController!!.navigate("viewer/doc1") }
        rule.waitForIdle()

        rule.runOnIdle {
            h.capture.navController!!.closeScreen("viewer/{uri}")
            h.capture.navController!!.closeScreen("viewer/{uri}")
        }
        rule.waitForIdle()

        rule.onNodeWithTag("screen:search").assertExists()
        assertEquals(Screen.Search.route, h.capture.currentEntry?.destination?.route)
    }

    // @spec VIEW-EXT-012
    @Test
    fun replacingTheViewer_happensOnceAndOnlyWhileItIsOpen() {
        val h = setHarness(NavLayoutMode.THREE_TAB)
        rule.runOnIdle { h.capture.navController!!.navigate("viewer/doc1") }
        rule.waitForIdle()
        fun shown() = h.capture.navController!!.currentBackStackEntry!!

        val first = shown()
        rule.runOnIdle {
            h.capture.navController!!.replaceScreen(first, "viewer/doc2")
            h.capture.navController!!.replaceScreen(first, "viewer/doc3")
        }
        rule.waitForIdle()
        assertEquals("doc2", shown().arguments?.getString("uri"))

        val second = shown()
        rule.runOnIdle {
            h.capture.navController!!.closeScreen("viewer/{uri}")
            h.capture.navController!!.replaceScreen(second, "viewer/doc3")
        }
        rule.waitForIdle()
        assertEquals("the viewer is not on the stack twice", Screen.Search.route, shown().destination.route)
    }

    // @spec SEARCH-ENTRY-008
    @Test
    fun searchDelivery_overAViewerOnTheHome_showsTheHome() {
        val h = setHarness(NavLayoutMode.THREE_TAB)
        rule.runOnIdle { h.capture.navController!!.navigate("viewer/doc1") }
        rule.waitForIdle()

        deliverSearch(h)

        rule.onNodeWithTag("screen:search").assertExists()
        rule.onNodeWithTag("screen:viewer").assertDoesNotExist()
    }

    // The tab beneath the viewer keeps its place, without the viewer on it.
    // @spec SEARCH-ENTRY-008
    @Test
    fun searchDelivery_overAViewerOnAnotherTab_showsTheHome_andTheTabReturnsWithoutIt() {
        val h = setHarness(NavLayoutMode.THREE_TAB)
        rule.onNodeWithTag("tab:library").performClick()
        rule.waitForIdle()
        rule.runOnIdle { h.capture.navController!!.navigate("viewer/doc1") }
        rule.waitForIdle()

        deliverSearch(h)
        rule.onNodeWithTag("screen:search").assertExists()

        rule.onNodeWithTag("tab:library").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("screen:library").assertExists()
        rule.onNodeWithTag("screen:viewer").assertDoesNotExist()
    }

    private fun deliverSearch(h: HarnessHandle) {
        rule.runOnIdle {
            h.capture.navController!!.showSearchHome(
                modeHomeFor(h.mode.value), "viewer/{uri}", h.capture.stackRoot!!,
            )
        }
        rule.waitForIdle()
    }

    // A layout switch never replays an already-handled external delivery, and
    // a re-send under a fresh request id reopens the viewer.
    // @spec NAV-012
    @Test
    fun externalDelivery_notReplayedBySwitch_reopenedByFreshRequestId() {
        val h = setHarness(NavLayoutMode.THREE_TAB)
        rule.runOnIdle {
            h.externalUri.value = "doc1"
            h.externalRequestId.value = 1L
        }
        rule.waitForIdle()
        rule.onNodeWithTag("screen:viewer").assertExists()

        rule.runOnIdle { h.capture.navController!!.popBackStack() }
        rule.waitForIdle()
        rule.onNodeWithTag("screen:viewer").assertDoesNotExist()

        rule.runOnIdle { h.mode.value = NavLayoutMode.TWO_TAB }
        rule.waitForIdle()
        rule.onNodeWithTag("screen:viewer").assertDoesNotExist()

        rule.runOnIdle { h.externalRequestId.value = 2L }
        rule.waitForIdle()
        rule.onNodeWithTag("screen:viewer").assertExists()
    }
}
