package com.max1874.ferry

import java.time.ZoneId
import java.util.TimeZone
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TimeZoneViewModelTest {
    private val device = FerryDevice("a".repeat(32), "Pixel", DeviceKind.ANDROID, "2026-01-01T00:00:00Z")

    private fun service() = FerryViewModelTest.FakeService().apply {
        joinResult = { AccessClaim(device, "token") }
        sessionInfoResult = { SessionInfo(device) }
        accessResult = { false }
    }

    private fun TestScope.createModel(settings: FerryViewModelTest.MemorySettings,
        service: FerryViewModelTest.FakeService = service()): FerryViewModel =
        FerryViewModel(service, FerryViewModelTest.MemoryCredentials(), settings,
            FerryViewModelTest.MemoryContentStore(), "Pixel", backgroundScope, StandardTestDispatcher(testScheduler),
            elapsedMillis = { testScheduler.currentTime })

    @Test fun localPreferencesWorkBeforeConnectingAndSurviveRelaunch() = runTest {
        val settings = FerryViewModelTest.MemorySettings()
        val model = createModel(settings)
        model.openSettings()
        model.updateDisplay(model.state.value.display.copy(customTimeZone = true, deviceTimeZone = "Asia/Kathmandu"))
        assertEquals("Asia/Kathmandu", FerryTimeZones.effective(settings.display).id)
        model.closeSettings()
        val reopened = createModel(settings)
        assertEquals(settings.display, reopened.state.value.display)
        reopened.openSettings()
        reopened.updateDisplay(reopened.state.value.display.copy(customTimeZone = false))
        assertEquals(ZoneId.systemDefault(), FerryTimeZones.effective(settings.display))
        assertEquals("Asia/Kathmandu", settings.display.deviceTimeZone)
    }

    @Test fun firstActivationUsesTheCurrentOsZoneAndLaterActivationsKeepTheChoice() = runTest {
        val previous = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Auckland"))
            val settings = FerryViewModelTest.MemorySettings()
            val model = createModel(settings)
            model.openSettings()
            model.updateDisplay(model.state.value.display.copy(theme = ThemeChoice.Dark))
            assertEquals("", settings.display.deviceTimeZone)
            TimeZone.setDefault(TimeZone.getTimeZone("America/Sao_Paulo"))
            model.updateDisplay(model.state.value.display.copy(customTimeZone = true))
            assertEquals("America/Sao_Paulo", settings.display.deviceTimeZone)
            model.updateDisplay(model.state.value.display.copy(customTimeZone = false))
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
            assertEquals("Asia/Tokyo", FerryTimeZones.effective(settings.display).id)
            model.updateDisplay(model.state.value.display.copy(customTimeZone = true))
            assertEquals("America/Sao_Paulo", FerryTimeZones.effective(settings.display).id)
        } finally { TimeZone.setDefault(previous) }
    }

    @Test fun connectingResumingAndChangingServersLeaveTheLocalChoiceAndDraftAlone() = runTest {
        val settings = FerryViewModelTest.MemorySettings()
        val model = createModel(settings)
        model.updateServerAddress("http://ferry.local"); model.connect(); runCurrent()
        assertEquals(ConnectionPhase.CONNECTED, model.state.value.phase)
        model.updateDraft("Keep this draft")
        model.openSettings(); runCurrent()
        model.updateDisplay(model.state.value.display.copy(customTimeZone = true, deviceTimeZone = "Asia/Kathmandu"))
        assertEquals("Keep this draft", model.state.value.draft)
        model.setActive(false); model.setActive(true); runCurrent()
        assertEquals("Keep this draft", model.state.value.draft)
        assertEquals("Asia/Kathmandu", FerryTimeZones.effective(model.state.value.display).id)
        model.disconnect()
        model.updateServerAddress("http://second.local"); model.connect(); runCurrent()
        assertEquals("Asia/Kathmandu", FerryTimeZones.effective(model.state.value.display).id)
        assertTrue(settings.display.customTimeZone)
        model.disconnect()
    }

    @Test fun unavailableRestoredDeviceZoneDoesNotBlockOtherPreferences() = runTest {
        val preferences = DisplayOptions(customTimeZone = true, deviceTimeZone = "Future/New_City")
        val settings = FerryViewModelTest.MemorySettings(display = preferences)
        val model = createModel(settings)
        model.openSettings()
        model.updateDisplay(model.state.value.display.copy(theme = ThemeChoice.Dark))
        assertEquals(ThemeChoice.Dark, settings.display.theme)
        assertTrue(settings.display.customTimeZone)
        assertEquals("Future/New_City", settings.display.deviceTimeZone)
        assertEquals(ZoneId.systemDefault(), FerryTimeZones.effective(settings.display))
        model.updateDisplay(model.state.value.display.copy(customTimeZone = false))
        assertEquals(ZoneId.systemDefault(), FerryTimeZones.effective(settings.display))
        assertEquals("Future/New_City", settings.display.deviceTimeZone)
        assertNull(model.state.value.settingsMessage)
    }

    @Test fun anUnavailableNewChoiceCannotReplaceTheSavedPreference() = runTest {
        val original = DisplayOptions(customTimeZone = true, deviceTimeZone = "Asia/Tokyo")
        val settings = FerryViewModelTest.MemorySettings(display = original)
        val model = createModel(settings)
        model.openSettings()
        model.updateDisplay(original.copy(deviceTimeZone = "Future/New_City"))
        assertEquals(original, settings.display)
        assertNotNull(model.state.value.settingsMessage)
        model.updateDisplay(original.copy(deviceTimeZone = "../UTC"))
        assertEquals(original, settings.display)
    }
}
