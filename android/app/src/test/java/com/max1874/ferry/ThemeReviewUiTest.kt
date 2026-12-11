package com.max1874.ferry

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Real production components with synthetic content, rendered by Robolectric Native Graphics.
 * The CI comparison reuses this exact fixture on the upstream base and the reviewed head.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h1000dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ThemeReviewUiTest {
    @get:Rule val compose = createComposeRule()
    private val dark = mutableStateOf(false)
    private val model = FerryViewModel(
        FerryViewModelTest.FakeService(), FerryViewModelTest.MemoryCredentials(),
        FerryViewModelTest.MemorySettings(), FerryViewModelTest.MemoryContentStore(), "Review phone",
    )
    private val incoming = FerryMessage.Text("1".repeat(32), 1, "Review browser", DeviceKind.BROWSER,
        "2026-12-10T12:00:00Z", "The ferry leaves at noon. Meet by the harbour.", tags = listOf("a".repeat(32)))
    private val outgoing = FerryMessage.Text("2".repeat(32), 2, "Review phone", DeviceKind.ANDROID,
        "2026-12-10T12:01:00Z", "I’ll bring the map and the picnic.", isCurrentDevice = true, tags = listOf("b".repeat(32)))
    private val grouped = TimelineEntry.Batch("review-batch", (1..2).map {
        FerryMessage.File("file-$it", it + 2L, "Review phone", DeviceKind.ANDROID, "2026-12-10T12:02:00Z",
            FerryFile("Map-$it.txt", "text/plain", 2048, "/review-file-$it"), isCurrentDevice = true,
            batchId = "review-batch", tags = listOf("b".repeat(32)))
    })
    private val base = FerryUiState(
        deviceName = "Review phone",
        serverAddress = "https://ferry.example",
        currentDevice = FerryDevice("review-phone", "Review phone", DeviceKind.ANDROID, "2026-12-10T12:00:00Z"),
        phase = ConnectionPhase.CONNECTED,
        sessionInfoLoaded = true,
        timelinePage = PagePosition(before = 0),
        editSupported = true,
        messages = listOf(incoming, outgoing),
        favorites = Favorites(pollCursor = 0),
        tags = Tags(catalog = TagCatalog("initial", listOf(
            TagInfo("a".repeat(32), "Travel", TagColor.CORAL, TagScope.ALL),
            TagInfo("b".repeat(32), "Ready", TagColor.GREEN, TagScope.ALL),
        )), pollCursor = 0),
        display = DisplayOptions(automaticImages = false, showStorageIndicator = false),
    )

    private fun show(content: @Composable () -> Unit) {
        compose.setContent {
            FerryTheme(darkTheme = dark.value) {
                Surface(Modifier.fillMaxSize().testTag("theme-review-scene"),
                    color = MaterialTheme.colorScheme.background, contentColor = MaterialTheme.colorScheme.onBackground,
                    content = content)
            }
        }
    }

    private fun bothThemes(review: (String) -> Unit) {
        for (isDark in listOf(false, true)) {
            compose.runOnIdle { dark.value = isDark }
            compose.waitForIdle()
            review(if (isDark) "dark" else "light")
        }
    }

    @Test fun messagesOfflineWarningAndQueuedErrorUseProductionSurfaces() {
        val draft = "Keep this draft while reconnecting."
        model.updateDraft(draft)
        val state = base.copy(
            phase = ConnectionPhase.OFFLINE, statusMessage = "Offline — reconnect to send.",
            draft = draft,
            files = listOf(QueuedFile(1, SelectedContent("content://review/notes", "Harbour notes.txt", "text/plain", 2048),
                error = "Example upload interrupted. Retry when connected.")),
        )
        show {
            Column(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    MessageRow(incoming, state, model, onDownload = { _, _ -> })
                    MessageRow(outgoing, state, model, onDownload = { _, _ -> })
                    BatchBubble(grouped, state, model, save = { _, _ -> })
                }
                Spacer(Modifier.weight(1f))
                Composer(state, model, onPickPhoto = {}, onPickFile = {}, onCamera = {})
            }
        }
        bothThemes { mode ->
            compose.onNodeWithText("Offline — reconnect to send.").assertIsDisplayed()
            compose.onNodeWithText("Example upload interrupted. Retry when connected.").assertIsDisplayed()
            compose.onNodeWithTag("theme-review-scene").saveUiScreenshot("android-theme-messages-queue-$mode.png")
        }
    }

    @Test fun navigationSelectionAndDisabledManagementActionsRemainVisible() {
        val state = base.copy(timelines = listOf(base.timeline, TimelineInfo("3".repeat(32), "Travel plans")))
        show { NavigationMenu(state, model, open = false, close = {}) }
        bothThemes { mode ->
            compose.onNodeWithText("Travel plans").assertIsDisplayed()
            compose.onNodeWithTag("theme-review-scene").saveUiScreenshot("android-theme-navigation-$mode.png")
            compose.onNodeWithContentDescription("Manage timelines").performClick()
            compose.onNodeWithText("Rename timeline").assertIsNotEnabled()
            compose.onNodeWithText("Remove timeline").assertIsNotEnabled()
            compose.onNode(isPopup()).saveUiScreenshot("android-theme-navigation-menu-$mode.png")
            compose.onNodeWithText("Add timeline").performClick()
        }
    }

    @Test fun appearancePreviewMatchesTheThemeUsedBySettings() {
        val state = base.copy(access = AccessPanel(required = false),
            features = ServerFeatures(senderNames = true, senderPhotos = true))
        show { SettingsScreen(state, model, onPickPhoto = {}) }
        bothThemes { mode ->
            compose.onNodeWithText("I’ll bring the map.").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Appearance preview").assertIsDisplayed()
            compose.onNode(isDialog()).saveUiScreenshot("android-theme-settings-preview-$mode.png")
        }
    }

    @Test fun settingsChoicesAndDisabledControlsUseProductionMenus() {
        val choice = mutableStateOf(ThemeChoice.Light)
        show {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SettingsChoice("Theme", choice.value, ThemeChoice.entries) { choice.value = it }
                SettingsChoice("Unavailable", "No access", listOf("No access"), enabled = false) {}
            }
        }
        bothThemes { mode ->
            compose.runOnIdle { choice.value = ThemeChoice.Light }
            compose.onNodeWithText("No access").assertIsNotEnabled()
            compose.onNodeWithText("Light").performClick()
            compose.onNode(isPopup()).saveUiScreenshot("android-theme-settings-choice-menu-$mode.png")
            compose.onNodeWithText("System").performClick()
        }
    }

    @Test fun messageActionsAndDeleteConfirmationUseTheCurrentTheme() {
        show {
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                MessageRow(incoming, base, model, onDownload = { _, _ -> })
            }
        }
        bothThemes { mode ->
            compose.onNodeWithText(incoming.text).performTouchInput { longClick() }
            compose.onNode(isPopup()).saveUiScreenshot("android-theme-message-menu-$mode.png")
            compose.onNodeWithText("Delete").performClick()
            compose.onNodeWithText("Delete this message?").assertIsDisplayed()
            compose.onNode(isDialog()).saveUiScreenshot("android-theme-delete-dialog-$mode.png")
            compose.onNodeWithText("Cancel").performClick()
        }
    }

    @Test fun customTokenDialogAndItsScopeSelectorUseTheCurrentTheme() {
        // The review is synthetic and never creates a token or supplies a secret.
        val manager = TokenManager(loading = false, action = TokenAction.Create)
        show { TokenDialog(manager, base, model) }
        bothThemes { mode ->
            compose.onNodeWithText("Read only").assertIsDisplayed()
            compose.onNode(isDialog()).saveUiScreenshot("android-theme-token-dialog-$mode.png")
            compose.onNodeWithText("Read only").performClick()
            compose.onNodeWithText("Read and write").assertIsDisplayed()
            compose.onNode(isPopup()).saveUiScreenshot("android-theme-token-scope-menu-$mode.png")
            compose.onNodeWithText("Read and write").performClick()
            compose.onNodeWithText("Read and write").assertIsDisplayed().performClick()
            compose.onNodeWithText("Read only").performClick()
        }
    }

    @Test fun exportOptionsKeepTheirRadioSemanticsAndDisabledConfirmation() {
        show { ExportDialog(ExportPanel(tree = null), model, chooseFolder = {}, chooseZip = {}) }
        bothThemes { mode ->
            compose.onNodeWithText("One file at a time: a folder you choose; can resume later.").assertIsSelected()
            compose.onNodeWithText("Export").assertIsNotEnabled()
            compose.onNode(isDialog()).saveUiScreenshot("android-theme-export-options-$mode.png")
        }
    }
}
