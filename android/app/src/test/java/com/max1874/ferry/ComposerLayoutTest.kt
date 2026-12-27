package com.max1874.ferry

import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** Use the production composer and its real EditText. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w1000dp-h1400dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalCoroutinesApi::class)
class ComposerLayoutTest {
    @get:Rule val compose = createComposeRule()
    private val width = mutableStateOf(360.dp)
    private val dark = mutableStateOf(false)
    private val state = mutableStateOf(FerryUiState(deviceName = "Pixel", timelinePage = PagePosition(before = 0)))
    private lateinit var host: View
    private lateinit var inputMode: InputModeManager
    private lateinit var back: OnBackPressedDispatcher
    private var appHost: ComposerAppHost? = null
    private val scope = TestScope()
    private val service = FerryViewModelTest.FakeService()
    private val model = FerryViewModel(
        service,
        FerryViewModelTest.MemoryCredentials(),
        FerryViewModelTest.MemorySettings(),
        FerryViewModelTest.MemoryContentStore(),
        "Pixel", scope, StandardTestDispatcher(scope.testScheduler),
    )

    @After fun close() {
        model.disconnect()
        scope.cancel()
        appHost?.close()
    }

    private fun show(fontScale: Float = 1f, focused: Boolean = true, liveState: Boolean = false, timeline: Boolean = false) {
        RuntimeEnvironment.setFontScale(fontScale)
        if (timeline) appHost = ComposerAppHost(model)
        compose.setContent {
            host = LocalView.current
            inputMode = LocalInputModeManager.current
            back = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            val modelState = model.state.collectAsState().value
            FerryTheme(darkTheme = dark.value) {
                Box(Modifier.width(width.value).background(MaterialTheme.colorScheme.background).testTag("composer-review")) {
                    if (timeline) FerryApp(model, false, checkNotNull(appHost).pickers,
                        modelState.copy(display = modelState.display.copy(theme = if (dark.value) ThemeChoice.Dark else ThemeChoice.Light)),
                        onCamera = {})
                    else Composer(if (liveState) modelState else state.value.copy(draft = modelState.draft), model,
                        onPickPhoto = {}, onPickFile = {}, onCamera = {})
                }
            }
        }
        compose.waitForIdle()
        focusEditor(focused)
    }

    @Test fun everyWidthAndTextSizeKeepsOneRowAroundTheSameEditor() {
        show(fontScale = 2f, focused = false)
        val original = compose.runOnIdle { editor() }
        for (focused in listOf(false, true)) for (dp in listOf(320, 360, 800)) {
            compose.runOnIdle { width.value = dp.dp }
            focusEditor(focused)
            assertRow("Record voice message")
        }
        compose.runOnIdle {
            assertEquals(2f, editor().resources.configuration.fontScale, .01f)
            editor().setText("A preserved draft\nwith another line")
            editor().setSelection(2, 7)
            width.value = 360.dp
        }
        focusEditor(false)
        assertRow("Send")
        compose.runOnIdle {
            assertSame(original, editor())
            assertEquals("A preserved draft\nwith another line", editor().text.toString())
            assertEquals(editor().text.toString(), model.state.value.draft)
            assertEquals(2, editor().selectionStart)
            assertEquals(7, editor().selectionEnd)
            assertEquals(5, editor().maxLines)
        }
    }

    @Test fun wrappingKeepsTheDraftSelectionFocusAndImeComposition() {
        width.value = 800.dp
        show()
        val original = compose.runOnIdle {
            editor().apply {
                requestFocus()
                setText("A draft with an unfinished word")
                setSelection(2, 7)
                requireNotNull(onCreateInputConnection(EditorInfo())).setComposingRegion(2, 7)
            }
        }
        for (dp in listOf(360, 800, 320)) {
            compose.runOnIdle { width.value = dp.dp }
            assertRow("Send")
            compose.runOnIdle {
                val current = editor()
                assertSame("Resizing must not replace the native editor", original, current)
                assertTrue("Resizing must not dismiss the keyboard's focused editor", current.hasFocus())
                assertEquals("A draft with an unfinished word", current.text.toString())
                assertEquals(current.text.toString(), model.state.value.draft)
                assertEquals(2, current.selectionStart)
                assertEquals(7, current.selectionEnd)
                assertEquals(2, BaseInputConnection.getComposingSpanStart(current.text))
                assertEquals(7, BaseInputConnection.getComposingSpanEnd(current.text))
            }
        }
    }

    @Test fun changingThemeKeepsTheDraftSelectionFocusAndImeComposition() {
        show()
        val original = compose.runOnIdle {
            editor().apply {
                requestFocus()
                setText("A draft with an unfinished word")
                setSelection(2, 7)
                requireNotNull(onCreateInputConnection(EditorInfo())).setComposingRegion(2, 7)
            }
        }
        for (isDark in listOf(true, false, true)) {
            compose.runOnIdle { dark.value = isDark }
            compose.waitForIdle()
            compose.runOnIdle {
                val current = editor()
                assertSame("Changing theme must not replace the native editor", original, current)
                assertTrue(current.hasFocus())
                assertEquals("A draft with an unfinished word", current.text.toString())
                assertEquals(current.text.toString(), model.state.value.draft)
                assertEquals(2, current.selectionStart)
                assertEquals(7, current.selectionEnd)
                assertEquals(2, BaseInputConnection.getComposingSpanStart(current.text))
                assertEquals(7, BaseInputConnection.getComposingSpanEnd(current.text))
                assertEquals(ferryColorScheme(isDark).onSurface.toArgb(), current.currentTextColor)
                assertEquals(ferryColorScheme(isDark).onSurfaceVariant.toArgb(), current.currentHintTextColor)
            }
            compose.onNodeWithTag("composer-review").saveUiScreenshot(
                "android-theme-focused-composer-${if (isDark) "dark" else "light"}.png")
        }
    }

    @Test fun expiryLivesInTheAddMenuAndIsAnnouncedOnItsButton() {
        service.historyResult = { _, _ -> HistoryPage(SearchPage(emptyList(), 0), 0, 0, 0, 0) }
        connect()
        show(focused = false, liveState = true)
        val add = compose.onNodeWithContentDescription("Add attachments")
        add.performClick()
        compose.onNodeWithText("Message expiry").assertIsDisplayed().performClick()
        compose.onNodeWithText("1 hour").performClick()
        compose.runOnIdle { assertEquals(3_600L, model.state.value.expiryChoice) }
        assertEquals("Message expiry: 1 hour", add.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        assertRow("Record voice message")
    }

    @Test fun aReplyKeepsExpiryAvailableWithoutFiles() {
        val message = FerryMessage.Text("original", 1, "Browser", DeviceKind.BROWSER,
            "2026-12-06T12:00:00Z", "A message to quote")
        state.value = state.value.copy(reply = PendingReply(message.id, message, false, "default"))
        show(focused = false)
        compose.onNodeWithContentDescription("Add attachments").assertIsEnabled().performClick()
        for (label in listOf("Photos", "Files")) compose.onNodeWithText(label).assertIsNotEnabled()
        compose.onNodeWithText("Message expiry").assertIsEnabled()
    }

    @Test fun onlyANonblankDraftReplacesTheMicrophoneWithoutMovingTheEditor() {
        show()
        val original = compose.runOnIdle { editor() }
        val bounds = compose.runOnIdle { editorBounds() }
        for (draft in listOf("", "A draft", "   ", "Another")) {
            compose.runOnIdle { editor().setText(draft) }
            assertRow(if (draft.isBlank()) "Record voice message" else "Send")
            compose.runOnIdle {
                assertSame(original, editor())
                assertEquals(bounds, editorBounds())
                assertEquals(draft, model.state.value.draft)
            }
        }
    }

    @Test fun pendingAttachmentsAndPreparationKeepSendAvailableWithoutEditing() {
        show(focused = false)
        val attachments = listOf(
            queued("notes.txt", "text/plain"),
            queued("photo.heic", "image/heic"),
            queued("Pasted image.png", "image/png"),
            queued("Pasted text.txt", "text/plain", bytes = byteArrayOf(1, 2)),
            queued("Camera.jpg", "image/jpeg"),
            queued("Recording.m4a", "audio/mp4"),
            queued("Video.mp4", "video/mp4"),
        )
        for (attachment in attachments) {
            compose.runOnIdle { state.value = state.value.copy(files = listOf(attachment)) }
            assertRow("Send queued files")
            compose.runOnIdle { state.value = state.value.copy(files = emptyList()) }
            assertRow("Record voice message")
        }
        compose.runOnIdle { state.value = state.value.copy(pendingCamera = PendingCamera("capture")) }
        compose.onNodeWithContentDescription("Send").assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(pendingCamera = PendingCamera("capture", preparing = true)) }
        compose.onNodeWithContentDescription("Send").assertIsDisplayed().assertIsNotEnabled()
        compose.runOnIdle { state.value = state.value.copy(pendingCamera = null) }
        compose.onNodeWithContentDescription("Send").assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(preparingFile = true) }
        compose.onNodeWithContentDescription("Send").assertIsDisplayed().assertIsNotEnabled()
        compose.runOnIdle {
            state.value = state.value.copy(preparingFile = false,
                agent = AgentPanel(media = AgentMedia(ids = listOf("uploaded"), total = 1, batch = null, revision = "current")))
        }
        compose.onNodeWithContentDescription("Send").assertIsDisplayed()
        compose.runOnIdle {
            state.value = state.value.copy(agent = AgentPanel(),
                files = listOf(queued("notes.txt", "text/plain").copy(error = "Upload interrupted")))
        }
        assertRow("Retry queued files")
        assertEquals("Retry takes the same room as Send", 48f, action("Retry queued files").width, 1f)
        compose.runOnIdle { state.value = state.value.copy(files = emptyList()) }
        assertRow("Record voice message")
    }

    @Test fun queuedFilesSitInsideTheFieldAndStopTakesSendsPlace() {
        show(focused = false)
        val first = queued("Harbour notes.txt", "text/plain")
        compose.runOnIdle { state.value = state.value.copy(files = listOf(first, first.copy(id = 2, file = first.file.copy(name = "Tides.txt")))) }
        assertRow("Send queued files")
        val remove = action("Remove Harbour notes.txt")
        assertTrue("Above the text, with a full touch target: $remove", remove.bottom <= editorBounds().top && remove.width >= 47 && remove.height >= 47)
        assertTrue("Text can be added to queued files", compose.runOnIdle { editor().isEnabled })
        compose.runOnIdle { state.value = state.value.copy(isSending = true, upload = UploadProgress(1, 1, 2, "Harbour notes.txt", 0, 1024, 2048, 4096)) }
        assertRow("Stop sending")
        compose.onNodeWithContentDescription("Sending 1 of 2: Harbour notes.txt").assertIsDisplayed()
        compose.onNodeWithContentDescription("Remove Harbour notes.txt").assertDoesNotExist()
        assertTrue(compose.runOnIdle { !editor().isEnabled })
    }

    @Test fun theHintNamesOnlyAnUnusualDestination() {
        show(focused = false)
        val message = FerryMessage.Text("original", 1, "Browser", DeviceKind.BROWSER,
            "2026-12-06T12:00:00Z", "A message to quote")
        val contexts = listOf(
            state.value to "",
            state.value.copy(reply = PendingReply(message.id, message, false, "default")) to "Write your reply",
            state.value.copy(timeline = TimelineInfo("agent", "Agent", protected = true)) to "Message the AI connector",
            state.value.copy(timeline = TimelineInfo("agent", "Agent", protected = true),
                agent = AgentPanel(media = AgentMedia(total = 1, batch = null, revision = "current"))) to "Optional caption",
        )
        for ((context, hint) in contexts) {
            compose.runOnIdle { state.value = context }
            compose.runOnIdle {
                assertEquals(hint, editor().hint.toString())
                assertEquals(hint.ifEmpty { "Message" }, editor().createAccessibilityNodeInfo().hintText.toString())
            }
        }
    }

    @Test fun sendPressSurvivesEditorBlurAndCancellationDoesNotSend() {
        connect()
        model.updateDraft("A deliberate message")
        show(focused = false, liveState = true)
        compose.onNodeWithContentDescription("Send").assertIsDisplayed()
        focusEditor(true)
        val send = compose.onNodeWithContentDescription("Send").assertIsEnabled()
        val position = action("Send")
        send.performTouchInput { down(center) }
        focusEditor(false)
        assertEquals(position, action("Send"))
        send.performTouchInput { cancel() }
        compose.runOnIdle { scope.runCurrent() }
        compose.runOnIdle {
            assertTrue(service.sentTexts.isEmpty())
            assertEquals("A deliberate message", model.state.value.draft)
        }
        focusEditor(true)
        send.performTouchInput { down(center) }
        focusEditor(false)
        send.performTouchInput { up() }
        compose.runOnIdle { scope.runCurrent() }
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(listOf("default" to "A deliberate message"), service.sentTexts)
            assertEquals("", model.state.value.draft)
            assertFalse(model.state.value.isSending)
        }
    }

    @Test fun backDismissesActualFocusAndKeepsTheDraft() {
        show()
        val original = compose.runOnIdle { editor() }
        for (draft in listOf("", " \n\t", "A preserved draft\nwith another line")) {
            focusEditor(true)
            compose.runOnIdle { editor().setText(draft); editor().setSelection(0, draft.length) }
            compose.runOnIdle { back.onBackPressed() }
            compose.waitForIdle()
            compose.runOnIdle {
                assertSame(original, editor())
                assertFalse("Back must leave the native editor unfocused", editor().hasFocus())
                assertEquals(draft, editor().text.toString())
                assertEquals(draft, model.state.value.draft)
                assertEquals(0, editor().selectionStart)
                assertEquals(draft.length, editor().selectionEnd)
            }
        }
    }

    @Test fun hidingTheImeReleasesFocusButAnInitiallyHiddenKeyboardDoesNot() {
        show()
        compose.runOnIdle { assertTrue("Hardware keyboard focus must survive a hidden IME", editor().hasFocus()) }
        for (draft in listOf(" \t\n", "A preserved draft")) {
            focusEditor(true)
            compose.runOnIdle { editor().setText(draft) }
            dispatchIme(visible = true)
            compose.runOnIdle { assertTrue(editor().hasFocus()) }
            dispatchIme(visible = false)
            compose.runOnIdle {
                assertFalse("IME dismissal must clear native focus, not just hide the keyboard", editor().hasFocus())
                assertEquals(draft, model.state.value.draft)
            }
        }
        focusEditor(true)
        dispatchIme(visible = false)
        compose.runOnIdle { assertTrue("No visible-to-hidden transition means no dismissal", editor().hasFocus()) }
    }

    @Test fun emptyTimelineBackgroundTapDismissesFocusWithoutChangingTheDraft() {
        connect()
        show(timeline = true)
        assertBackgroundDismissal()
    }

    @Test fun populatedTimelineBackgroundTapDismissesFocusAndKeepsMessageActions() {
        val message = FerryMessage.Text("background", 1, "Browser", DeviceKind.BROWSER,
            "2026-12-15T12:00:00Z", "A timeline message")
        service.historyResult = { _, _ -> HistoryPage(SearchPage(listOf(message), 0), 1, 0, 0, 0) }
        connect()
        show(timeline = true)
        compose.onNodeWithText(message.text).assertIsDisplayed()
        assertBackgroundDismissal()
        focusEditor(true)
        compose.onNodeWithText(message.text).performTouchInput { longClick() }
        compose.onNodeWithText("Copy").assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription("Open menu").performTouchInput { click() }
        compose.onNodeWithText("Devices").assertIsDisplayed()
        compose.runOnIdle {
            assertFalse("Opening navigation must retire the composer's focus even without an IME", editor().hasFocus())
            back.onBackPressed()
        }
        compose.waitForIdle()
        compose.onNodeWithText("Devices").assertIsNotDisplayed()
        compose.runOnIdle {
            assertFalse("Returning from navigation must not restore the dismissed editor focus", editor().hasFocus())
            assertEquals("A preserved draft\nwith another line", model.state.value.draft)
        }
    }

    @Test fun aGrowingDraftKeepsTheNewestMessageAboveTheComposer() {
        val messages = (1..40).map { FerryMessage.Text("m$it", it.toLong(), "Browser", DeviceKind.BROWSER, "2026-12-15T12:00:00Z", "Message number $it") }
        service.historyResult = { _, _ -> HistoryPage(SearchPage(messages, 0), 40, 0, 0, 0) }
        connect()
        show(timeline = true)
        val newest = compose.onNodeWithText("Message number 40").assertIsDisplayed()
        val before = newest.getUnclippedBoundsInRoot().bottom
        val height = compose.runOnIdle { editor().height }
        compose.runOnIdle { editor().setText("one\ntwo\nthree\nfour\nfive") }
        compose.waitForIdle()
        val grown = compose.runOnIdle { editor().height } - height
        assertTrue("The draft must take room from the timeline", grown > 40)
        assertEquals(grown.toFloat(), (before - newest.getUnclippedBoundsInRoot().bottom).value, 2f)
    }

    private fun assertBackgroundDismissal() {
        val original = compose.runOnIdle { editor() }
        for (draft in listOf("", " \t\n", "A preserved draft\nwith another line")) {
            focusEditor(true)
            compose.runOnIdle { editor().setText(draft); editor().setSelection(0, draft.length) }
            // The real empty/populated timeline's gutter, outside message controls and the composer.
            compose.onNodeWithTag("composer-review").performTouchInput { click(Offset(2f, 140f)) }
            compose.waitForIdle()
            compose.runOnIdle {
                assertSame(original, editor())
                assertFalse("A background tap must clear the native editor's actual focus", editor().hasFocus())
                assertEquals(draft, editor().text.toString())
                assertEquals(draft, model.state.value.draft)
                assertEquals(0, editor().selectionStart)
                assertEquals(draft.length, editor().selectionEnd)
            }
        }
    }

    private fun dispatchIme(visible: Boolean) {
        compose.runOnIdle {
            ViewCompat.dispatchApplyWindowInsets(host, WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, if (visible) 300 else 0))
                .setVisible(WindowInsetsCompat.Type.ime(), visible)
                .build())
        }
        compose.waitForIdle()
    }

    @Test fun keyboardTraversalReachesTheMicrophoneAndBackLeavesTheControls() {
        connect()
        show(focused = false, liveState = true)
        // Asked for before the editor has focus: Compose answers by searching downward, and nothing is below the row.
        compose.runOnIdle { assertTrue(inputMode.requestInputMode(InputMode.Keyboard)) }
        focusEditor(true)
        val visited = mutableListOf<String>()
        val trace = JSONArray()
        for (step in 1..6) {
            compose.onRoot().performKeyInput { pressKey(Key.Tab) }
            val next = listOf("Record voice message").firstOrNull { label ->
                compose.onNodeWithContentDescription(label).fetchSemanticsNode().config
                    .getOrElse(SemanticsProperties.Focused) { false }
            }
            compose.runOnIdle {
                trace.put(JSONObject().put("step", step).put("action", next ?: "leading")
                    .put("editor_focused", editor().hasFocus()).put("draft", editor().text.toString()))
                assertFalse("Tab must release the native editor: $trace", editor().hasFocus())
                assertEquals("Tab navigates without adding text: $trace", "", model.state.value.draft)
            }
            if (next != null) visited += next
            if (next == "Record voice message") break
        }
        assertEquals("The microphone remains reachable with an empty draft: $trace", listOf("Record voice message"), visited)
        fun recordFocus(stage: String): JSONObject {
            val controls = JSONObject()
            for (label in listOf("Add attachments", "Record voice message")) {
                controls.put(label, compose.onNodeWithContentDescription(label).fetchSemanticsNode().config
                    .getOrElse(SemanticsProperties.Focused) { false })
            }
            return compose.runOnIdle {
                JSONObject().put("stage", stage).put("controls", controls)
                    .put("editor_focused", editor().hasFocus()).put("host_focused", host.isFocused)
                    .put("native_focus", host.rootView.findFocus()?.javaClass?.name)
                    .put("root_focus_order", (host.rootView as? ViewGroup)?.descendantFocusability)
                    .put("root_accessibility", host.rootView.importantForAccessibility)
                    .put("editor_bounds", editorBounds().toString()).put("max_lines", editor().maxLines)
            }
        }
        trace.put(recordFocus("before_back"))
        compose.runOnIdle { back.onBackPressed() }
        compose.waitForIdle()
        trace.put(recordFocus("after_back"))
        compose.runOnIdle { assertFalse("Back must leave the native editor unfocused: $trace", editor().hasFocus()) }
        compose.onNodeWithContentDescription("Send").assertDoesNotExist()
        uiScreenshotDirectory()?.let {
            File(it, "android-composer-empty-keyboard.json").writeText(JSONObject().put("steps", trace)
                .put("editor_focused_after_back", false).toString(2))
        }
    }

    @Test fun keyboardFocusCanMoveFromTheEditorToSendAndActivateIt() {
        connect()
        val draft = "Send using the keyboard"
        model.updateDraft(draft)
        show(focused = false, liveState = true)
        // Compose key injection bypasses Android's hardware-key Touch -> Keyboard transition.
        // Asked for before the editor has focus: Compose answers by searching downward, and nothing is below the row.
        compose.runOnIdle { assertTrue(inputMode.requestInputMode(InputMode.Keyboard)) }
        focusEditor(true)
        compose.runOnIdle {
            assertEquals(InputMode.Keyboard, inputMode.inputMode)
            assertTrue(editor().hasFocus())
        }
        val visited = mutableListOf<String>()
        val nativeFocus = mutableListOf<Boolean>()
        val trace = JSONArray()
        for (step in 1..6) {
            compose.onRoot().performKeyInput { pressKey(Key.Tab) }
            val next = listOf("Send").firstOrNull { label ->
                compose.onNodeWithContentDescription(label).fetchSemanticsNode().config
                    .getOrElse(SemanticsProperties.Focused) { false }
            }
            compose.runOnIdle {
                nativeFocus += editor().hasFocus()
                trace.put(JSONObject().put("step", step).put("action", next ?: "leading")
                    .put("editor_focused", editor().hasFocus()).put("draft", editor().text.toString()))
                assertEquals("Tab must navigate without adding a tab to the native editor", draft, editor().text.toString())
                assertEquals(draft, model.state.value.draft)
            }
            if (next != null) visited += next
            if (next == "Send") break
        }
        assertEquals("Tab must reach Send: $trace", listOf("Send"), visited)
        assertTrue("The native editor releases focus during traversal: $trace", nativeFocus.none { it })
        compose.onNodeWithContentDescription("Send").assertIsFocused().assertIsDisplayed()
        compose.onRoot().performKeyInput { pressKey(Key.Enter) }
        compose.runOnIdle { scope.runCurrent() }
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(listOf("default" to draft), service.sentTexts)
            assertEquals("", model.state.value.draft)
            assertFalse(model.state.value.isSending)
        }
        uiScreenshotDirectory()?.let {
            File(it, "android-composer-keyboard.json").writeText(JSONObject().put("steps", trace)
                .put("confirmed_sends", service.sentTexts.size).put("final_draft", model.state.value.draft).toString(2))
        }
    }

    @Test fun restingDraftQueuedAndExpiringStatesUseBothProductionThemes() {
        state.value = state.value.copy(
            currentDevice = FerryDevice("pixel", "Pixel", DeviceKind.ANDROID, "2026-12-12T12:00:00Z"),
            phase = ConnectionPhase.CONNECTED, sessionInfoLoaded = true,
        )
        show(focused = false)
        val resting = state.value
        for (isDark in listOf(false, true)) {
            val mode = if (isDark) "dark" else "light"
            fun capture(name: String, action: String, draft: String = "", shown: FerryUiState = resting) {
                compose.runOnIdle { dark.value = isDark; state.value = shown; model.updateDraft(draft) }
                assertRow(action)
                compose.onNodeWithTag("composer-review").saveUiScreenshot("android-composer-$name-$mode.png")
            }
            capture("resting", "Record voice message")
            capture("draft", "Send", draft = "A preserved draft\nwith another line", shown = resting.copy(expiryOverride = 3_600))
            capture("attachment", "Send queued files", shown = resting.copy(files = listOf(queued("Harbour notes.txt", "text/plain"))))
        }
    }

    private fun queued(name: String, type: String, bytes: ByteArray? = null) =
        QueuedFile(1, SelectedContent("content://review/attachment", name, type, bytes?.size?.toLong() ?: 2048, bytes))

    private fun connect() {
        val device = FerryDevice("0123456789abcdef0123456789abcdef", "Pixel", DeviceKind.ANDROID, "2026-12-06T12:00:00Z")
        service.joinResult = { AccessClaim(device, "review-token") }
        service.sessionResult = { device }
        service.sendTextResult = { text ->
            FerryMessage.Text("confirmed", 1, "Pixel", DeviceKind.ANDROID, "2026-12-06T12:01:00Z", text, isCurrentDevice = true)
        }
        model.updateServerAddress("http://10.0.0.2:42817")
        model.connect()
        scope.runCurrent()
        assertEquals(ConnectionPhase.CONNECTED, model.state.value.phase)
        assertTrue(model.state.value.sessionInfoLoaded)
    }

    /** "+" · the editor · its one action, all standing on the same line. */
    private fun assertRow(action: String) {
        compose.waitForIdle()
        val input = compose.runOnIdle { editorBounds() }
        val add = action("Add attachments")
        val trailing = action(action)
        val order = "$add / $input / $trailing"
        assertTrue("Nothing may cover the editor: $order", add.right <= input.left && input.right <= trailing.left + 1)
        assertTrue("The controls stay at the last line: $order", add.bottom >= input.bottom - 1 && trailing.bottom >= input.bottom - 1)
        assertTrue("Every target is at least 48dp: $order", listOf(add, trailing).all { it.width >= 47 && it.height >= 47 } && input.height >= 47)
        for (other in listOf("Record voice message", "Send", "Send queued files") - action) {
            compose.onNodeWithContentDescription(other).assertDoesNotExist()
        }
    }

    private fun focusEditor(focused: Boolean) {
        compose.runOnIdle {
            if (focused) editor().requestFocus()
            else {
                host.rootView.isFocusableInTouchMode = true
                host.rootView.requestFocus()
                editor().clearFocus()
            }
        }
        compose.waitForIdle()
    }

    private fun action(label: String) = compose.onNodeWithContentDescription(label).fetchSemanticsNode().boundsInRoot

    private fun editor(): EditText = requireNotNull(findEditor(host))

    private fun findEditor(view: View): EditText? {
        if (view is EditText) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) findEditor(view.getChildAt(i))?.let { return it }
        return null
    }

    private fun editorBounds(): Rect {
        val field = editor()
        val origin = IntArray(2).also(host::getLocationOnScreen)
        val location = IntArray(2).also(field::getLocationOnScreen)
        val left = (location[0] - origin[0]).toFloat()
        val top = (location[1] - origin[1]).toFloat()
        return Rect(left, top, left + field.width, top + field.height)
    }
}

/** Registers production pickers before STARTED; the scene never opens a system picker. */
private class ComposerAppHost(model: FerryViewModel) : AutoCloseable {
    private val activity = Robolectric.buildActivity(ComponentActivity::class.java).create()
    val pickers = FerryPickers(activity.get(), model)
    override fun close() { activity.destroy() }
}
