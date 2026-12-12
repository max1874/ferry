package com.max1874.ferry

import android.content.ClipboardManager
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w500dp-h1400dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ActionMenuIconsTest {
    @get:Rule val compose = createComposeRule()
    private val scheduler = TestCoroutineScheduler()
    private val dispatcher = StandardTestDispatcher(scheduler)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val peer = FerryViewModelTest.FakeService()
    private val model = FerryViewModel(
        peer,
        FerryViewModelTest.MemoryCredentials(),
        FerryViewModelTest.MemorySettings(),
        FerryViewModelTest.MemoryContentStore(),
        "Pixel", scope, dispatcher,
    )
    private val state = FerryUiState(
        deviceName = "Pixel",
        editSupported = true,
        timelinePage = PagePosition(before = 0),
        favorites = Favorites(pollCursor = 0),
        tags = Tags(catalog = TagCatalog("initial", emptyList()), pollCursor = 0),
    )

    /** Action admission needs the same connected session and visible originals as the rendered row. */
    private fun connected(rows: List<FerryMessage>, features: ServerFeatures = ServerFeatures()): FerryUiState {
        val device = FerryDevice("d".repeat(32), "Pixel", DeviceKind.ANDROID, "2026-12-06T13:17:00Z")
        peer.joinResult = { AccessClaim(device, "synthetic-test-token") }
        peer.sessionInfoResult = { SessionInfo(device, features = features) }
        peer.historyResult = { _, _ -> HistoryPage(SearchPage(rows, 0), rows.maxOf { it.sequence }, 0, 0, 0, 0, "initial") }
        peer.tagsResult = { TagCatalog("initial", emptyList()) }
        peer.taggedFeedResult = { after, retract, edit, favorite, tag -> MessagesPage(emptyList(), after,
            nextRetractionCursor = retract, nextEditCursor = edit, nextFavoriteCursor = favorite,
            nextTagCursor = tag, tagsRevision = "initial") }
        model.updateServerAddress("http://10.0.0.2:42817")
        model.connect(); scheduler.runCurrent()
        assertEquals(ConnectionPhase.CONNECTED, model.state.value.phase)
        assertEquals(rows, model.state.value.messages)
        return model.state.value
    }

    @After fun close() { model.disconnect(); scope.cancel() }

    @Test fun attachmentAndCameraMenusHaveIconsAndKeepTheirPickerCallbacks() {
        var photos = 0
        var files = 0
        val captures = mutableListOf<CameraKind>()
        val composerState = state.copy(
            currentDevice = FerryDevice("pixel", "Pixel", DeviceKind.ANDROID, "2026-12-06T13:17:00Z"),
            phase = ConnectionPhase.CONNECTED,
            sessionInfoLoaded = true,
        )
        compose.setContent {
            FerryTheme {
                Composer(composerState, model, onPickPhoto = { photos++ }, onPickFile = { files++ }, onCamera = { captures += it })
            }
        }
        compose.onNodeWithText("+").performClick()
        assertActionIcons("Photos", "Files")
        compose.onNode(isPopup()).saveUiScreenshot("android-attachment-actions.png")
        compose.onNodeWithText("Photos").performClick()
        assertEquals(1, photos)
        compose.onNodeWithText("+").performClick()
        compose.onNodeWithText("Files").performClick()
        assertEquals(1, files)

        compose.onNodeWithContentDescription("Camera").assertIsEnabled().performClick()
        assertActionIcons("Take photo", "Record video")
        compose.onNodeWithText("Record video").performClick()
        compose.onNodeWithContentDescription("Camera").assertIsEnabled().performClick()
        compose.onNodeWithText("Take photo").performClick()
        assertEquals(listOf(CameraKind.Video, CameraKind.Photo), captures)
    }

    @Test fun messageActionsKeepTheirOrderCopyTextAndDeleteConfirmation() {
        val message = FerryMessage.Text("0123456789abcdef0123456789abcdef", 1, "Pixel", DeviceKind.ANDROID,
            "2026-12-06T13:17:00Z", "A message with selectable text")
        val shown = connected(listOf(message))
        compose.setContent {
            FerryTheme { MessageRow(message, shown, model, onDownload = { _, _ -> }) }
        }
        compose.onNodeWithText(message.text).performTouchInput { longClick() }
        assertActionIcons("Copy", "Select text", "Add to favorites", "Tags", "Edit", "Select messages", "Delete")
        compose.onNode(isPopup()).saveUiScreenshot("android-message-actions.png")
        compose.onNodeWithText("Copy").performClick()
        compose.runOnIdle {
            val clipboard = RuntimeEnvironment.getApplication().getSystemService(ClipboardManager::class.java)
            assertEquals(message.text, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        }
        compose.onNodeWithText(message.text).performTouchInput { longClick() }
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Delete this message?").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
    }

    @Test fun groupedFilesUseTheSameVisibleActionIcons() {
        val files = (1..2).map {
            FerryMessage.File("file-$it", it.toLong(), "Pixel", DeviceKind.ANDROID, "2026-12-06T13:17:00Z",
                FerryFile("document-$it.txt", "text/plain", 10, "/file-$it"), batchId = "batch")
        }
        val shown = connected(files)
        compose.setContent {
            FerryTheme { BatchBubble(TimelineEntry.Batch("batch", files), shown, model, save = { _, _ -> }) }
        }
        compose.onNodeWithText("2 files").performTouchInput { longClick() }
        assertActionIcons("Save group", "Favorite group", "Tags", "Select messages", "Delete group")
    }

    @Test fun aPartialFavoriteGroupOmitsWholeGroupReplyButKeepsIndividualReply() = partialGroupReply(favorites = true)

    @Test fun aPartialSearchGroupOmitsWholeGroupReplyButKeepsIndividualReply() = partialGroupReply(favorites = false)

    private fun partialGroupReply(favorites: Boolean) {
        val batch = "e".repeat(32)
        val files = (1..3).map {
            FerryMessage.File(it.toString().padStart(32, '0'), it.toLong(), "Pixel", DeviceKind.ANDROID,
                "2026-12-06T13:17:00Z", FerryFile(if (it < 3) "document-$it.txt" else "other.txt", "text/plain", 10, "/file-$it"), batchId = batch)
        }
        val shown = files.take(2).reversed()
        connected(files, ServerFeatures(search = true, replies = true, replyGroups = true))
        val stars = shown.mapIndexed { index, row -> FavoriteChange(row.id, true, index + 1L) }
        peer.historyResult = { kind, _ -> HistoryPage(SearchPage(if (kind == History.FAVORITES) shown else files, 0,
            if (kind == History.FAVORITES) stars else emptyList()), 3, 0, 0, 2, 0, "initial") }
        peer.searchResult = { _, _ -> SearchPage(shown, 0) }
        peer.messagesResult = { after, retract -> MessagesPage(files.filter { it.sequence > after }, 3, nextRetractionCursor = retract) }
        model.updateDraft("Keep this draft")
        if (favorites) model.openFavorites()
        else { model.openSearch(); model.updateSearch(SearchQuery("document")); model.search() }
        scheduler.runCurrent()
        assertEquals(shown, model.state.value.visibleActionMessages)
        compose.setContent {
            val state by model.state.collectAsState()
            FerryTheme {
                when {
                    state.viewingFavorites -> FavoritesScreen(state, model, save = { _, _ -> })
                    state.search != null -> SearchDialog(checkNotNull(state.search), state, model, save = { _, _ -> })
                    else -> BatchBubble(TimelineEntry.Batch(batch, files), state, model, save = { _, _ -> })
                }
            }
        }
        fun menu(label: String) = compose.onNode(hasText(label) and hasAnyAncestor(isPopup()))
        compose.onNodeWithText("2 files").performScrollTo().performTouchInput { longClick() }
        menu("Reply").assertDoesNotExist()
        menu("Select messages").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(shown.map { it.id }.toSet(), model.state.value.bulkRecall!!.selectedIds)
            assertNull(model.state.value.reply)
            model.cancelBulkRecall()
        }
        compose.onNodeWithText(files.first().file.name).performScrollTo().performTouchInput { longClick() }
        menu("Reply").assertIsDisplayed().performClick()
        compose.runOnIdle { scheduler.runCurrent() }
        compose.runOnIdle {
            assertFalse(model.state.value.viewingFavorites)
            assertNull(model.state.value.search)
            assertEquals(files.first().id, model.state.value.reply!!.id)
            assertEquals(0, model.state.value.reply!!.group)
            assertEquals("Keep this draft", model.state.value.draft)
            model.cancelReply()
        }
        compose.onNodeWithText("3 files").performTouchInput { longClick() }
        menu("Reply").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(files.first().id, model.state.value.reply!!.id)
            assertEquals(3, model.state.value.reply!!.group)
            assertEquals("Keep this draft", model.state.value.draft)
        }
    }

    @Test fun timelineActionsKeepIconsEvenWhenAnActionIsDisabled() {
        compose.setContent {
            FerryTheme {
                Column {
                    TimelineNavigation(state.copy(timelines = listOf(state.timeline)), model, open = false, close = {})
                }
            }
        }
        compose.onNodeWithContentDescription("Manage timelines").performClick()
        assertActionIcons("Add timeline", "Rename timeline", "Remove timeline")
        compose.onNodeWithText("Rename timeline").assertIsNotEnabled()
        compose.onNodeWithText("Remove timeline").assertIsNotEnabled()
    }

    private fun assertActionIcons(vararg labels: String) {
        val icons = compose.onAllNodesWithTag("action-menu-icon", useUnmergedTree = true)
            .fetchSemanticsNodes().sortedBy { it.boundsInRoot.top }
        assertEquals("Every action must have one icon", labels.size, icons.size)
        val texts = labels.map {
            compose.onNodeWithText(it, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        }
        assertTrue("Action order must stay unchanged", texts.zipWithNext().all { (a, b) -> a.top < b.top })
        for ((icon, text) in icons.zip(texts)) {
            val bounds = icon.boundsInRoot
            assertEquals(20f, bounds.width, 1f)
            assertEquals(20f, bounds.height, 1f)
            assertTrue("The icon must precede its own label", bounds.right < text.left)
            assertEquals("The icon must align with its action", text.center.y, bounds.center.y, 1f)
            assertFalse("Decorative icons must not repeat the spoken label", SemanticsProperties.ContentDescription in icon.config)
            assertFalse("An icon must not become a second button", SemanticsActions.OnClick in icon.config)
        }
    }
}
