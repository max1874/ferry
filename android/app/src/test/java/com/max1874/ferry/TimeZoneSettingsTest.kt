package com.max1874.ferry

import android.content.Intent
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import java.time.ZoneId
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Real production Settings in both appearances, including the searchable native chooser. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h900dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TimeZoneSettingsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun lightSettingsKeepTheChoiceLocalAndFollowAndroidByDefault() = exercise(dark = false)
    @Test fun darkSettingsKeepTheChoiceLocalAndFollowAndroidByDefault() = exercise(dark = true)

    private fun exercise(dark: Boolean) {
        val settings = FerryViewModelTest.MemorySettings(display = DisplayOptions(deviceTimeZone = "America/Sao_Paulo"))
        val model = FerryViewModel(FerryViewModelTest.FakeService(), FerryViewModelTest.MemoryCredentials(), settings,
            FerryViewModelTest.MemoryContentStore(), "Pixel")
        val system = mutableStateOf(ZoneId.of("America/Sao_Paulo"))
        val mode = if (dark) "dark" else "light"
        compose.setContent {
            CompositionLocalProvider(LocalSystemTimeZone provides system.value) {
                FerryTheme(darkTheme = dark) { SettingsScreen(model.state.collectAsState().value, model, {}) }
            }
        }
        compose.runOnIdle { model.openSettings() }
        compose.onNodeWithText("Default timezone").assertDoesNotExist()
        compose.onNodeWithContentDescription("Save default timezone").assertDoesNotExist()
        compose.onNodeWithText("This device follows Android's time zone: America/Sao Paulo.").performScrollTo()
        compose.onNodeWithContentDescription("Device time zone: America/Sao_Paulo").assertDoesNotExist()
        compose.onNode(isDialog()).saveUiScreenshot("android-timezone-system-" + mode + ".png")

        compose.onNodeWithText("Use a custom time zone on this device").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Device time zone: America/Sao_Paulo").performScrollTo().performClick()
        compose.onNodeWithText("Search time zones").performTextInput("Kathmandu")
        compose.onNodeWithContentDescription("Time zone: America/Sao_Paulo").assertIsSelected()
        compose.onNode(isDialog() and hasAnyDescendant(hasText("Search time zones")))
            .saveUiScreenshot("android-timezone-picker-" + mode + ".png")
        compose.onNodeWithContentDescription("Time zone: Asia/Kathmandu").performClick()
        compose.waitUntil { model.state.value.display.deviceTimeZone == "Asia/Kathmandu" }
        compose.runOnIdle {
            assertTrue(settings.display.customTimeZone)
            assertEquals("Asia/Kathmandu", settings.display.deviceTimeZone)
            assertEquals("Asia/Kathmandu", FerryTimeZones.effective(settings.display, system.value).id)
        }
        compose.onNodeWithText("Only changes how times are shown on this device.").performScrollTo()
        compose.onNode(isDialog()).saveUiScreenshot("android-timezone-device-" + mode + ".png")

        compose.onNodeWithText("Use a custom time zone on this device").performScrollTo().performClick()
        compose.onNodeWithText("This device follows Android's time zone: America/Sao Paulo.").performScrollTo().assertExists()
        compose.runOnIdle {
            system.value = ZoneId.of("Asia/Tokyo")
            assertEquals("Asia/Tokyo", FerryTimeZones.effective(settings.display, system.value).id)
            assertEquals("Asia/Kathmandu", settings.display.deviceTimeZone)
        }
        compose.onNodeWithText("This device follows Android's time zone: Asia/Tokyo.").performScrollTo().assertExists()
        compose.onNodeWithText("Use a custom time zone on this device").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Device time zone: Asia/Kathmandu").performScrollTo().assertExists()
    }

    @Test fun unavailableSavedChoiceIsExplainedAndRetained() {
        val settings = FerryViewModelTest.MemorySettings(display =
            DisplayOptions(customTimeZone = true, deviceTimeZone = "Future/New_City"))
        val model = FerryViewModel(FerryViewModelTest.FakeService(), FerryViewModelTest.MemoryCredentials(), settings,
            FerryViewModelTest.MemoryContentStore(), "Pixel")
        compose.setContent {
            CompositionLocalProvider(LocalSystemTimeZone provides ZoneId.of("Asia/Tokyo")) {
                FerryTheme { TimeZoneSettings(model.state.collectAsState().value, model) }
            }
        }
        compose.onNodeWithText("This time zone is unavailable on this device. Times follow Android's time zone: Asia/Tokyo. " +
            "Your choice is kept. Choose another time zone or update Android.").assertExists()
        compose.runOnIdle {
            assertTrue(settings.display.customTimeZone)
            assertEquals("Future/New_City", settings.display.deviceTimeZone)
        }
    }

    @Test fun androidTimezoneBroadcastRefreshesTheDisplayWithoutNetworkPolling() {
        val previous = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Sao_Paulo"))
            compose.setContent { Text(rememberSystemTimeZone().id) }
            compose.onNodeWithText("America/Sao_Paulo").assertExists()
            compose.runOnIdle {
                TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
                RuntimeEnvironment.getApplication().sendBroadcast(Intent(Intent.ACTION_TIMEZONE_CHANGED))
            }
            compose.waitForIdle()
            compose.onNodeWithText("Asia/Tokyo").assertExists()
        } finally { TimeZone.setDefault(previous) }
    }
}
