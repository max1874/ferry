package com.max1874.ferry

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Exercise the production wrappers' selection, focus and disabled behavior. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FerryComponentsUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun choiceMenusKeepOneSelectedValueAndOneCallbackWhileThemeChanges() {
        val dark = mutableStateOf(false)
        val chosen = mutableStateOf("System")
        var changes = 0
        compose.setContent {
            FerryTheme(dark.value) {
                Surface {
                    Column {
                        SettingsChoice("Theme", chosen.value, listOf("System", "Light", "Dark")) {
                            changes++; chosen.value = it
                        }
                        SettingsChoice("Unavailable", "No access", listOf("No access", "Available"), enabled = false) {
                            changes++
                        }
                    }
                }
            }
        }
        compose.onNodeWithText("System").performClick()
        for (mode in listOf(false, true)) {
            compose.runOnIdle { dark.value = mode }
            compose.onNode(hasText("System") and hasAnyAncestor(isPopup())).assertIsSelected()
            compose.onNode(hasText("Light") and hasAnyAncestor(isPopup())).assertIsNotSelected()
            compose.runOnIdle { assertEquals(0, changes) }
        }
        compose.onNode(hasText("Light") and hasAnyAncestor(isPopup())).performClick()
        compose.onNode(isPopup()).assertDoesNotExist()
        compose.runOnIdle { assertEquals("Light", chosen.value); assertEquals(1, changes) }
        compose.onNodeWithText("No access").assertIsNotEnabled().performTouchInput { click() }
        compose.onNode(isPopup()).assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, changes) }
    }

    @Test fun secondaryActionKeepsNativeFocusAcrossThemesAndCannotActivateWhenDisabled() {
        val dark = mutableStateOf(false)
        val enabled = mutableStateOf(true)
        val focus = FocusRequester()
        lateinit var inputMode: InputModeManager
        var clicks = 0
        compose.setContent {
            inputMode = LocalInputModeManager.current
            FerryTheme(dark.value) {
                Surface {
                    FerryOutlinedButton({ clicks++ },
                        Modifier.focusRequester(focus).testTag("secondary-action"), enabled = enabled.value) {
                        Text("Refresh")
                    }
                }
            }
        }
        compose.runOnIdle {
            // Native buttons receive keyboard focus only after leaving touch input mode.
            assertTrue(inputMode.requestInputMode(InputMode.Keyboard))
        }
        compose.runOnIdle { assertTrue(focus.requestFocus()) }
        compose.onNodeWithTag("secondary-action").assertIsFocused()
        for (mode in listOf(false, true)) {
            compose.runOnIdle { dark.value = mode }
            compose.onNodeWithTag("secondary-action").assertIsFocused()
                .saveUiScreenshot("android-theme-secondary-focus-${if (mode) "dark" else "light"}.png")
        }
        compose.onNodeWithTag("secondary-action").performClick()
        compose.runOnIdle { assertEquals(1, clicks); enabled.value = false }
        compose.onNodeWithTag("secondary-action").assertIsNotEnabled().performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, clicks) }
    }
}
