package com.max1874.ferry

import android.content.ClipboardManager
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w500dp-h1400dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ActionMenuIconsTest {
    @get:Rule val compose = createComposeRule()
    private val model = FerryViewModel(
        FerryViewModelTest.FakeService(),
        FerryViewModelTest.MemoryCredentials(),
        FerryViewModelTest.MemorySettings(),
        FerryViewModelTest.MemoryContentStore(),
        "Pixel",
    )
    private val state = FerryUiState(
        deviceName = "Pixel",
        editSupported = true,
        timelinePage = PagePosition(before = 0),
        favorites = Favorites(pollCursor = 0),
        tags = Tags(catalog = TagCatalog("initial", emptyList()), pollCursor = 0),
    )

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
            MaterialTheme {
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
        compose.setContent {
            MaterialTheme { MessageRow(message, state, model, onDownload = { _, _ -> }) }
        }
        compose.onNodeWithText(message.text).performTouchInput { longClick() }
        assertActionIcons("Copy", "Select text", "Add to favorites", "Tags", "Edit", "Delete")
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
        compose.setContent {
            MaterialTheme { BatchBubble(TimelineEntry.Batch("batch", files), state, model, save = { _, _ -> }) }
        }
        compose.onNodeWithText("2 files").performTouchInput { longClick() }
        assertActionIcons("Save group", "Favorite group", "Tags", "Delete group")
    }

    @Test fun timelineActionsKeepIconsEvenWhenAnActionIsDisabled() {
        compose.setContent {
            MaterialTheme {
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
