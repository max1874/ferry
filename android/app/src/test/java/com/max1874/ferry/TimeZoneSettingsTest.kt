package com.max1874.ferry

import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Real production Settings in both appearances, including the searchable native chooser. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h900dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TimeZoneSettingsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun lightSettingsKeepDeviceAndServerChoicesSeparate() = exercise(dark = false)
    @Test fun darkSettingsKeepDeviceAndServerChoicesSeparate() = exercise(dark = true)

    private fun exercise(dark: Boolean) {
        val device = FerryDevice("a".repeat(32), "Pixel", DeviceKind.ANDROID, "2026-01-01T00:00:00Z")
        var stored = "UTC"
        val writes = mutableListOf<Pair<String, String>>()
        val settings = FerryViewModelTest.MemorySettings(display = DisplayOptions(deviceTimeZone = "America/Sao_Paulo"))
        val service = FerryViewModelTest.FakeService().apply {
            joinResult = { AccessClaim(device, "token") }
            sessionInfoResult = { SessionInfo(device, timeZone = stored) }
            accessResult = { false }
            timeZoneResult = { stored }
            setTimeZoneResult = { value, expected -> writes += value to expected; stored = value; value }
        }
        val model = FerryViewModel(service, FerryViewModelTest.MemoryCredentials(), settings,
            FerryViewModelTest.MemoryContentStore(), "Pixel")
        val mode = if (dark) "dark" else "light"
        compose.setContent { FerryTheme(darkTheme = dark) { SettingsScreen(model.state.collectAsState().value, model, {}) } }
        compose.runOnIdle { model.updateServerAddress("http://ferry.local"); model.connect() }
        compose.waitUntil { model.state.value.timeZoneSupported == true }
        compose.runOnIdle { model.openSettings() }
        compose.waitUntil { model.state.value.timeZonePanel.expected == "UTC" }
        compose.onNodeWithContentDescription("Save default timezone").assertIsNotEnabled()
        compose.onNodeWithText("This device follows the server timezone: UTC.").performScrollTo()
        compose.onNode(isDialog()).saveUiScreenshot("android-timezone-server-" + mode + ".png")

        compose.onNodeWithText("Use a custom time zone on this device").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Device time zone: America/Sao_Paulo").performScrollTo().performClick()
        compose.onNodeWithText("Search time zones").performTextInput("Kathmandu")
        compose.onNode(isDialog() and hasAnyDescendant(hasText("Search time zones")))
            .saveUiScreenshot("android-timezone-picker-" + mode + ".png")
        compose.onNodeWithContentDescription("Time zone: Asia/Kathmandu").performClick()
        compose.waitUntil { model.state.value.display.deviceTimeZone == "Asia/Kathmandu" }
        compose.runOnIdle {
            assertTrue(settings.display.customTimeZone)
            assertEquals("Asia/Kathmandu", settings.display.deviceTimeZone)
            assertTrue(writes.isEmpty())
        }
        compose.onNodeWithText("Only changes how times are shown on this device.").performScrollTo()
        compose.onNode(isDialog()).saveUiScreenshot("android-timezone-device-" + mode + ".png")

        compose.onNodeWithContentDescription("Default timezone: UTC").performScrollTo().performClick()
        compose.onNodeWithText("Search time zones").performTextInput("Tokyo")
        compose.onNodeWithContentDescription("Time zone: Asia/Tokyo").performClick()
        compose.onNodeWithContentDescription("Save default timezone").performScrollTo().assertIsEnabled().performClick()
        compose.waitUntil { model.state.value.timeZonePanel.expected == "Asia/Tokyo" }
        compose.runOnIdle {
            assertEquals(listOf("Asia/Tokyo" to "UTC"), writes)
            assertEquals("Asia/Kathmandu", FerryTimeZones.effective(model.state.value.serverTimeZone, settings.display).id)
        }
        compose.onNodeWithText("Use a custom time zone on this device").performScrollTo().performClick()
        compose.onNodeWithText("This device follows the server timezone: Asia/Tokyo.").performScrollTo().assertExists()
        compose.runOnIdle {
            assertEquals("Asia/Tokyo", FerryTimeZones.effective(model.state.value.serverTimeZone, settings.display).id)
            assertEquals("Asia/Kathmandu", settings.display.deviceTimeZone)
            model.disconnect()
        }
    }
}
