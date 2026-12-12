package com.max1874.ferry

import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Use the production composer and its real EditText, including the extra native camera button. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w1000dp-h1400dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComposerLayoutTest {
    @get:Rule val compose = createComposeRule()
    private val width = mutableStateOf(360.dp)
    private val dark = mutableStateOf(false)
    private val state = mutableStateOf(FerryUiState(deviceName = "Pixel", timelinePage = PagePosition(before = 0)))
    private lateinit var host: View
    private val model = FerryViewModel(
        FerryViewModelTest.FakeService(),
        FerryViewModelTest.MemoryCredentials(),
        FerryViewModelTest.MemorySettings(),
        FerryViewModelTest.MemoryContentStore(),
        "Pixel",
    )

    private fun show(fontScale: Float = 1f, focused: Boolean = true) {
        RuntimeEnvironment.setFontScale(fontScale)
        compose.setContent {
            host = LocalView.current
            val modelState = model.state.collectAsState().value
            FerryTheme(darkTheme = dark.value) {
                Box(Modifier.width(width.value).background(MaterialTheme.colorScheme.background).testTag("composer-review")) {
                    Composer(state.value.copy(draft = modelState.draft), model, onPickPhoto = {}, onPickFile = {}, onCamera = {})
                }
            }
        }
        compose.waitForIdle()
        focusEditor(focused)
    }

    @Test fun narrowPhonesGetAFullWidthLineAndWideWindowsKeepInlineInput() {
        show(focused = false)
        assertCollapsed()
        val original = compose.runOnIdle { editor() }
        focusEditor(true)
        for (dp in listOf(320, 360)) {
            compose.runOnIdle { width.value = dp.dp }
            assertStacked()
        }
        for (dp in listOf(600, 800)) {
            compose.runOnIdle { width.value = dp.dp }
            assertInline()
        }
        compose.runOnIdle {
            editor().setText("A preserved draft\nwith another line")
            editor().setSelection(2, 7)
        }
        focusEditor(false)
        assertInline()
        compose.runOnIdle { assertEquals("Wide editors keep their existing line limit", 5, editor().maxLines) }
        compose.runOnIdle { width.value = 360.dp }
        assertCollapsed()
        focusEditor(true)
        assertStacked()
        compose.runOnIdle {
            assertSame(original, editor())
            assertEquals("A preserved draft\nwith another line", editor().text.toString())
            assertEquals(editor().text.toString(), model.state.value.draft)
            assertEquals(2, editor().selectionStart)
            assertEquals(7, editor().selectionEnd)
            assertEquals(5, editor().maxLines)
        }
        if (uiScreenshotDirectory() != null) {
            compose.runOnIdle {
                state.value = state.value.copy(
                    currentDevice = FerryDevice("pixel", "Pixel", DeviceKind.ANDROID, "2026-12-06T13:17:00Z"),
                    phase = ConnectionPhase.CONNECTED,
                    sessionInfoLoaded = true,
                )
                model.updateDraft("A clear line for your message.\nButtons stay below when space is limited.")
                width.value = 360.dp
            }
            assertStacked()
            compose.onNodeWithTag("composer-review").saveUiScreenshot("android-composer-360.png")
            compose.runOnIdle { width.value = 800.dp }
            assertInline()
            compose.onNodeWithTag("composer-review").saveUiScreenshot("android-composer-800.png")
        }
    }

    @Test fun fontScalingUsesNativeEditorMetricsRatherThanScreenWidthAlone() {
        show(fontScale = 1.5f)
        compose.runOnIdle {
            assertEquals(1.5f, editor().resources.configuration.fontScale, .01f)
            width.value = 360.dp
        }
        assertStacked()
        compose.runOnIdle { width.value = 800.dp }
        assertInline()
    }

    @Test fun doubleSizeTextMovesAboveControlsBeforeItGetsSqueezed() {
        show(fontScale = 2f)
        compose.runOnIdle {
            assertEquals(2f, editor().resources.configuration.fontScale, .01f)
            width.value = 600.dp
        }
        assertStacked()
        compose.runOnIdle { width.value = 800.dp }
        assertInline()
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
            if (dp < 600) assertStacked() else assertInline()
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

    @Test fun optionalExpiryUsesItsRealWidthAndControlsCanWrapBelowTheEditor() {
        width.value = 500.dp
        state.value = state.value.copy(display = DisplayOptions(expiringMessages = false))
        show()
        assertInline()
        val original = compose.runOnIdle { editor() }
        compose.runOnIdle {
            state.value = state.value.copy(display = DisplayOptions(), expiryOverride = 86_400)
        }
        assertStacked()
        compose.runOnIdle {
            assertSame(original, editor())
            width.value = 240.dp
        }
        assertStacked()
        val add = action("Add attachments")
        val camera = action("Camera")
        assertTrue("Button groups must wrap instead of overlapping in a very narrow window", add.bottom <= camera.top)
        assertEquals(48f, camera.width, 1f)
        assertEquals(48f, action("Record voice message").width, 1f)
        assertEquals(48f, action("Send").width, 1f)
    }

    private fun assertStacked() {
        compose.waitForIdle()
        val input = compose.runOnIdle { editorBounds() }
        val actions = listOf("Add attachments", "Camera", "Record voice message", "Send").map(::action)
        assertTrue("The text line must be above every button: $input / $actions",
            actions.all { input.bottom <= it.top })
        assertEquals("The text line must use the full inside width", width.value.value - 36f, input.width, 1f)
    }

    private fun assertInline(enforceWritingWidth: Boolean = true) {
        compose.waitForIdle()
        val input = compose.runOnIdle { editorBounds() }
        val camera = action("Camera")
        val add = action("Add attachments")
        assertTrue("Wide layouts may put text between the button groups", input.left >= add.right && input.right <= camera.left)
        assertTrue("Inline text must share the buttons' vertical band", input.bottom > camera.top && input.top < camera.bottom)
        compose.runOnIdle {
            val field = editor()
            val usable = field.width - field.totalPaddingLeft - field.totalPaddingRight
            val minimum = maxOf(200 * field.resources.displayMetrics.density, 12 * field.textSize)
            if (enforceWritingWidth) assertTrue("Inline typing must retain at least 200dp or 12em of usable space ($usable < $minimum)",
                usable >= minimum)
            else assertTrue("The collapsed editor must keep a 48dp touch target",
                field.width >= 48 * field.resources.displayMetrics.density)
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

    private fun assertCollapsed() {
        assertInline(enforceWritingWidth = false)
        compose.runOnIdle {
            val field = editor()
            assertFalse(field.hasFocus())
            assertEquals(1, field.maxLines)
            val font = field.paint.fontMetricsInt
            val textHeight = field.height - field.compoundPaddingTop - field.compoundPaddingBottom
            assertTrue("The rendered hint and draft must fit within one native text row",
                textHeight <= font.bottom - font.top)
        }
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
