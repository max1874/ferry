package com.max1874.ferry

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w320dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SelectionActionsUiTest {
    @get:Rule val compose = createComposeRule()
    private val row = FerryMessage.Text("1".repeat(32), 1, "Other device", DeviceKind.BROWSER,
        "2026-12-07T13:17:00Z", "**A selected message**")
    private val tag = TagInfo("a".repeat(32), "Work", TagColor.BLUE, TagScope.ALL)
    private val model = FerryViewModel(
        FerryViewModelTest.FakeService(), FerryViewModelTest.MemoryCredentials(),
        FerryViewModelTest.MemorySettings(), FerryViewModelTest.MemoryContentStore(), "Pixel",
    )
    private val state = FerryUiState(
        deviceName = "Pixel", currentDevice = FerryDevice("pixel", "Pixel", DeviceKind.ANDROID, "2026-12-07T13:17:00Z"),
        phase = ConnectionPhase.CONNECTED, messages = listOf(row), editSupported = true,
        bulkRecall = BulkRecall(setOf(row.id)), favorites = Favorites(pollCursor = 0),
        tags = Tags(catalog = TagCatalog("b".repeat(32), listOf(tag)), pollCursor = 0),
    ).let { it.copy(bulkRecall = it.bulkRecall!!.copy(context = it.messageActionContext)) }

    @Test fun narrowSelectionBarOffersEveryActionAndATouchNavigableTagMenu() {
        compose.setContent {
            FerryTheme {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    SelectionToolbar(state, model)
                }
            }
        }
        compose.onNodeWithText("Cancel").assertIsDisplayed()
        compose.onNodeWithText("1 selected").assertIsDisplayed()
        compose.onNodeWithText("Delete 1").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithContentDescription("Selected message actions").assertIsEnabled().performClick()
        val labels = listOf("Copy", "Forward", "Add to favorites", "Tags")
        compose.onNodeWithText("Edit").assertDoesNotExist()
        compose.onNodeWithText("Delete").assertDoesNotExist()
        val bounds = labels.map { compose.onNodeWithText(it).assertIsDisplayed().fetchSemanticsNode().boundsInRoot }
        assertTrue(bounds.zipWithNext().all { (a, b) -> a.top < b.top })
        val menu = compose.onNode(isPopup()).fetchSemanticsNode().boundsInRoot
        assertTrue("The actions must fit within a 320 dp phone", menu.width <= 320f)
        compose.onNode(isPopup()).saveUiScreenshot("android-selection-actions-320.png")
        compose.onNodeWithText("Tags").performClick()
        compose.onNodeWithText("Work").assertIsDisplayed().performClick()
        compose.onNodeWithText("Apply to all selected").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText("Remove from all selected").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithContentDescription("Back to tags").performClick()
        compose.onNodeWithContentDescription("Back to actions").performClick()
        compose.onNodeWithText("Copy").assertIsDisplayed()
    }

    @Test fun anEmptySelectionCannotOpenActions() {
        compose.setContent { FerryTheme { SelectionActionsMenu(state.copy(bulkRecall = BulkRecall(context = state.messageActionContext)), model) } }
        compose.onNodeWithContentDescription("Selected message actions").assertIsNotEnabled()
    }

    @Test fun anUploadKeepsDeleteRetryAvailableWhileMenuActionsAreDisabled() {
        val retry = state.copy(isSending = true, bulkRecall = state.bulkRecall?.copy(attemptSize = 2))
        compose.setContent { FerryTheme { Row { SelectionToolbar(retry, model) } } }
        compose.onNodeWithText("Retry 1").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithContentDescription("Selected message actions").assertIsNotEnabled()
    }

    @Test fun selectedFilesKeepCopyDisabledAndDoNotExposeEdit() {
        val file = FerryMessage.File("2".repeat(32), 2, "Other device", DeviceKind.BROWSER,
            "2026-12-07T13:17:00Z", FerryFile("notes.txt", "text/plain", 2, "/file"))
        val mixed = state.copy(messages = listOf(row, file), bulkRecall = BulkRecall(setOf(row.id, file.id), context = state.messageActionContext))
        compose.setContent { FerryTheme { SelectionActionsMenu(mixed, model) } }
        compose.onNodeWithContentDescription("Selected message actions").performClick()
        compose.onNodeWithText("Copy").assertIsNotEnabled()
        compose.onNodeWithText("Forward").assertIsDisplayed()
        compose.onNodeWithText("Edit").assertDoesNotExist()
        compose.onNodeWithText("Add to favorites").assertIsEnabled()
        compose.onNodeWithText("Delete").assertDoesNotExist()
    }
}
