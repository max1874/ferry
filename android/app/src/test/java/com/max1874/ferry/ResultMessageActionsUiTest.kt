package com.max1874.ferry

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.MouseButton
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Mouse input goes through the production messageContext modifier and the real FerryApp.
 * The manual comparison copies only this test into exact upstream source. Baseline assertions
 * document the missing commands; they never pretend the old product supports the new contract.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h1000dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ResultMessageActionsUiTest {
    @get:Rule val compose = createComposeRule()
    private val scheduler = TestCoroutineScheduler()
    private val dispatcher = StandardTestDispatcher(scheduler)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val baseline = System.getenv("FERRY_RESULT_ACTIONS_BASELINE") == "1"
    private val tag = TagInfo("a".repeat(32), "Travel", TagColor.BLUE, TagScope.ALL)
    private val first = FerryMessage.Text("1".repeat(32), 1, "Review browser", DeviceKind.BROWSER,
        "2026-12-12T12:00:00Z", "Harbour map https://example.test/map", tags = listOf(tag.id))
    private val second = first.copy(id = "2".repeat(32), sequence = 2, text = "Harbour notes https://example.test/notes")
    private val head = first.copy(id = "9".repeat(32), sequence = 99, text = "Newer message outside these results", tags = emptyList())
    private val device = FerryDevice("d".repeat(32), "Review phone", DeviceKind.ANDROID, "2026-12-12T12:00:00Z")
    private lateinit var model: FerryViewModel
    private var host: ResultActionsAppHost? = null

    private fun show(context: String, dark: Boolean) {
        val rows = listOf(second, first)
        val stars = rows.mapIndexed { index, row -> FavoriteChange(row.id, true, index + 1L) }
        val peer = FerryViewModelTest.FakeService().apply {
            joinResult = { AccessClaim(device, "synthetic-test-token") }
            sessionInfoResult = { SessionInfo(device, features = ServerFeatures(search = true, messageForward = true, replies = true)) }
            historyResult = { kind, _ -> HistoryPage(SearchPage(if (kind == History.FAVORITES) rows else listOf(head), 0,
                if (kind == History.FAVORITES) stars else emptyList()), 99, 0, 0, 0, 1, "catalog") }
            tagsResult = { TagCatalog("catalog", listOf(tag)) }
            taggedFeedResult = { after, retract, edit, favorite, mark -> MessagesPage(emptyList(), after,
                nextRetractionCursor = retract, nextEditCursor = edit, nextFavoriteCursor = favorite,
                nextTagCursor = mark, tagsRevision = "catalog") }
            searchResult = { _, _ -> SearchPage(rows, 0) }
            timelinesResult = { listOf(TimelineInfo("default", "Default"), TimelineInfo("c".repeat(32), "Work")) }
        }
        model = FerryViewModel(peer, FerryViewModelTest.MemoryCredentials(), FerryViewModelTest.MemorySettings(),
            FerryViewModelTest.MemoryContentStore(), "Review phone", scope, dispatcher, elapsedMillis = { scheduler.currentTime })
        model.updateServerAddress("http://10.0.0.2:42817")
        model.connect(); scheduler.runCurrent()
        model.updateDraft("A draft kept while reviewing results")
        when (context) {
            "favorites" -> model.openFavorites()
            "search" -> { model.openSearch(); model.updateSearch(SearchQuery("Harbour")); model.search() }
            "tags" -> model.changeFilter(emptyList(), listOf(tag.id))
            "types" -> model.changeFilter(listOf(SearchKind.LINK), emptyList())
            else -> error(context)
        }
        scheduler.runCurrent()
        host = ResultActionsAppHost(model)
        compose.setContent {
            val state by model.state.collectAsState()
            Box(Modifier.fillMaxSize().testTag("result-actions-app")) {
                FerryApp(model, false, checkNotNull(host).pickers,
                    state.copy(display = state.display.copy(theme = if (dark) ThemeChoice.Dark else ThemeChoice.Light)), onCamera = {})
            }
        }
        compose.waitForIdle()
    }

    private fun capture(context: String, scene: String, dark: Boolean, popup: Boolean = false) {
        val target = if (popup) compose.onNode(isPopup())
            else if (context == "search") compose.onNode(isDialog())
            else compose.onNodeWithTag("result-actions-app")
        target.saveUiScreenshot("android-results-$context-$scene-${if (dark) "dark" else "light"}.png")
    }

    private fun assertStillIn(context: String) = compose.runOnIdle {
        val state = model.state.value
        assertEquals(context == "favorites", state.viewingFavorites)
        if (context != "favorites") assertEquals(context != "search", state.search!!.filter)
        assertEquals("A draft kept while reviewing results", state.draft)
        assertEquals(listOf(head), state.messages)
    }

    private fun menu(label: String) = compose.onNode(hasText(label) and hasAnyAncestor(isPopup()))

    private fun review(context: String, dark: Boolean) {
        show(context, dark)
        compose.onNodeWithText(first.text).performScrollTo().assertIsDisplayed()
        capture(context, "list", dark)
        compose.onNodeWithText(first.text).performMouseInput { click(center, MouseButton.Secondary) }
        menu("Copy").assertIsDisplayed()
        menu("Forward").assertIsDisplayed()
        assertStillIn(context)
        compose.runOnIdle { assertNull(model.state.value.bulkRecall) }
        capture(context, "message-menu", dark, popup = true)
        if (baseline) {
            menu("Select messages").assertDoesNotExist()
            if (context == "tags" || context == "types") {
                menu("Edit").assertDoesNotExist()
                menu("Delete").assertDoesNotExist()
            }
            return
        }

        val star = if (context == "favorites") "Remove from favorites" else "Add to favorites"
        val ordered = listOf("Reply", "Copy", "Forward", star, "Tags", "Edit", "Select messages", "Delete")
        val bounds = ordered.map { menu(it).assertIsDisplayed().fetchSemanticsNode().boundsInRoot }
        assertTrue(bounds.zipWithNext().all { (a, b) -> a.top < b.top })
        menu("Select messages").performClick()
        compose.runOnIdle { assertEquals(setOf(first.id), model.state.value.bulkRecall!!.selectedIds) }
        assertStillIn(context)
        compose.onNodeWithText("Cancel").performClick()

        // The header command is available independently of a context menu in all four lists.
        val headerMenu = hasContentDescription("More options")
        compose.onNode(if (context == "search") headerMenu and hasAnyAncestor(isDialog()) else headerMenu).performClick()
        menu("Select messages").performClick()
        compose.onNodeWithText("0 selected").assertIsDisplayed()
        val selectFirst = "Select message from ${first.senderName}: ${first.text}"
        val selectSecond = "Select message from ${second.senderName}: ${second.text}"
        compose.onNodeWithContentDescription(selectFirst).performScrollTo().performClick().assertIsOn()
        compose.onNodeWithContentDescription(selectSecond).performScrollTo().performClick().assertIsOn()
        compose.onNodeWithText("2 selected").assertIsDisplayed()
        compose.onNodeWithText("Delete 2").assertIsEnabled()
        assertStillIn(context)
        capture(context, "selection", dark)
        compose.onNodeWithContentDescription("Selected message actions").performClick()
        menu("Copy").assertIsEnabled()
        menu("Forward").assertIsEnabled()
        menu(star).assertIsEnabled()
        menu("Tags").assertIsEnabled()
        capture(context, "selection-actions", dark, popup = true)
        compose.runOnIdle {
            assertEquals(first.text + "\n\n" + second.text, model.selectedTextToCopy())
            assertEquals(setOf(first.id, second.id), model.state.value.bulkRecall!!.selectedIds)
        }
    }

    @Test fun favoritesLight() = review("favorites", false)
    @Test fun favoritesDark() = review("favorites", true)
    @Test fun searchLight() = review("search", false)
    @Test fun searchDark() = review("search", true)
    @Test fun tagsLight() = review("tags", false)
    @Test fun tagsDark() = review("tags", true)
    @Test fun typesLight() = review("types", false)
    @Test fun typesDark() = review("types", true)

    @Test fun touchHoldOpensTheSameResultActionsWithoutStartingSelection() {
        show("tags", false)
        compose.onNodeWithText(first.text).performScrollTo().performTouchInput { longClick() }
        menu("Copy").assertIsDisplayed()
        compose.runOnIdle { assertNull(model.state.value.bulkRecall) }
        assertStillIn("tags")
        if (baseline) menu("Select messages").assertDoesNotExist()
        else {
            menu("Select messages").performClick()
            compose.runOnIdle { assertEquals(setOf(first.id), model.state.value.bulkRecall!!.selectedIds) }
            assertStillIn("tags")
        }
    }

    @After fun close() {
        if (::model.isInitialized) model.disconnect()
        scope.cancel()
        host?.close()
    }
}

/** Production picker contracts are registered before STARTED; no system picker is opened. */
private class ResultActionsAppHost(model: FerryViewModel) : AutoCloseable {
    private val activity = Robolectric.buildActivity(ComponentActivity::class.java).create()
    val pickers = FerryPickers(activity.get(), model)
    override fun close() { activity.destroy() }
}
