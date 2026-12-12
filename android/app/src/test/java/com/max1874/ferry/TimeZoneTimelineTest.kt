package com.max1874.ferry

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A display change recomposes the real rows without rewriting their stored UTC timestamps. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TimeZoneTimelineTest {
    @get:Rule val compose = createComposeRule()

    @Test fun midnightAndDstTimesUpdateInLightAppearance() = exercise(false)
    @Test fun midnightAndDstTimesUpdateInDarkAppearance() = exercise(true)

    private fun exercise(dark: Boolean) {
        val midnight = FerryMessage.Text("1".repeat(32), 1, "Review browser", DeviceKind.BROWSER,
            "2026-01-01T00:30:00Z", "Meeting notes saved just after midnight UTC.")
        val transition = FerryMessage.Text("2".repeat(32), 2, "Review phone", DeviceKind.ANDROID,
            "2026-03-08T07:00:00Z", "The daylight saving change keeps the same instant.", isCurrentDevice = true)
        val display = mutableStateOf(DisplayOptions(customTimeZone = false, deviceTimeZone = "America/New_York"))
        val model = FerryViewModel(FerryViewModelTest.FakeService(), FerryViewModelTest.MemoryCredentials(),
            FerryViewModelTest.MemorySettings(), FerryViewModelTest.MemoryContentStore(), "Review phone")
        val base = FerryUiState(serverTimeZone = "UTC", phase = ConnectionPhase.CONNECTED, sessionInfoLoaded = true,
            currentDevice = FerryDevice("a".repeat(32), "Review phone", DeviceKind.ANDROID, "2026-01-01T00:00:00Z"),
            deviceName = "Review phone", messages = listOf(midnight, transition), timelinePage = PagePosition(before = 0))
        compose.setContent {
            val state = base.copy(display = display.value)
            CompositionLocalProvider(LocalDisplayTimeZone provides FerryTimeZones.effective(state.serverTimeZone, state.display)) {
                FerryTheme(darkTheme = dark) {
                    Surface(Modifier.fillMaxSize().testTag("timezone-timeline"), color = MaterialTheme.colorScheme.background) {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                            MessageRow(midnight, state, model, onDownload = { _, _ -> })
                            MessageRow(transition, state, model, onDownload = { _, _ -> })
                        }
                    }
                }
            }
        }
        val mode = if (dark) "dark" else "light"
        compose.onNodeWithText("00:30").assertIsDisplayed()
        compose.onNodeWithText("07:00").assertIsDisplayed()
        compose.onNodeWithTag("timezone-timeline").saveUiScreenshot("android-timezone-timeline-utc-" + mode + ".png")
        compose.runOnIdle { display.value = display.value.copy(customTimeZone = true) }
        compose.onNodeWithText("19:30").assertIsDisplayed()
        compose.onNodeWithText("03:00").assertIsDisplayed()
        compose.onNodeWithTag("timezone-timeline").saveUiScreenshot("android-timezone-timeline-new-york-" + mode + ".png")
        compose.runOnIdle {
            assertEquals("2026-01-01T00:30:00Z", midnight.createdAt)
            assertEquals("2026-03-08T07:00:00Z", transition.createdAt)
            display.value = display.value.copy(customTimeZone = false)
        }
        compose.onNodeWithText("00:30").assertIsDisplayed()
        compose.onNodeWithText("07:00").assertIsDisplayed()
    }
}
