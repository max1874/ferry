package com.max1874.ferry

import java.io.IOException
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TimeZoneViewModelTest {
    private val device = FerryDevice("a".repeat(32), "Pixel", DeviceKind.ANDROID, "2026-01-01T00:00:00Z")

    private fun service(zone: String? = "UTC") = FerryViewModelTest.FakeService().apply {
        joinResult = { AccessClaim(device, "token") }
        sessionInfoResult = { SessionInfo(device, timeZone = zone) }
        accessResult = { false }
        timeZoneResult = { zone ?: throw FerryApiException(404, "not_found", "old server") }
    }

    private fun TestScope.connected(service: FerryViewModelTest.FakeService,
        settings: FerryViewModelTest.MemorySettings = FerryViewModelTest.MemorySettings()): FerryViewModel {
        val model = FerryViewModel(service, FerryViewModelTest.MemoryCredentials(), settings,
            FerryViewModelTest.MemoryContentStore(), "Pixel", backgroundScope, StandardTestDispatcher(testScheduler),
            elapsedMillis = { testScheduler.currentTime })
        model.updateServerAddress("http://ferry.local")
        model.connect()
        runCurrent()
        assertEquals(ConnectionPhase.CONNECTED, model.state.value.phase)
        return model
    }

    @Test fun sessionAndPollingPropagateButKeepTheConfirmedSettingsValueForCas() = runTest {
        var stored = "America/Sao_Paulo"
        val writes = mutableListOf<Pair<String, String>>()
        val service = service(stored).apply {
            timeZoneResult = { stored }
            setTimeZoneResult = { value, expected -> writes += value to expected; value }
        }
        val model = connected(service)
        assertEquals(stored, model.state.value.serverTimeZone)
        model.openSettings(); runCurrent()
        assertEquals(stored, model.state.value.timeZonePanel.expected)
        stored = "Europe/Paris"
        advanceTimeBy(16_000); runCurrent()
        assertEquals(stored, model.state.value.serverTimeZone)
        assertEquals("America/Sao_Paulo", model.state.value.timeZonePanel.expected)
        model.saveTimeZone("Asia/Tokyo"); runCurrent()
        assertEquals(listOf("Asia/Tokyo" to "America/Sao_Paulo"), writes)
        assertEquals("Asia/Tokyo", model.state.value.serverTimeZone)
        model.disconnect()
    }

    @Test fun aLatePeriodicReadCannotUndoASavedTimezone() = runTest {
        var stored = "UTC"
        lateinit var late: Continuation<String>
        val service = service().apply { timeZoneResult = { stored } }
        val model = connected(service)
        model.openSettings(); runCurrent()
        service.timeZoneResult = { suspendCoroutine { late = it } }
        advanceTimeBy(16_000); runCurrent()
        service.setTimeZoneResult = { value, expected ->
            assertEquals("UTC", expected)
            stored = value
            value
        }
        model.saveTimeZone("America/Sao_Paulo"); runCurrent()
        late.resume("Europe/Paris"); runCurrent()
        assertEquals("America/Sao_Paulo", model.state.value.serverTimeZone)
        assertEquals("America/Sao_Paulo", model.state.value.timeZonePanel.expected)
        model.disconnect()
    }

    @Test fun aDelayedSessionReadCannotUndoANewerConfirmedSave() = runTest {
        var stored = "UTC"
        lateinit var sessionReply: Continuation<SessionInfo>
        val service = service().apply {
            sessionInfoResult = { suspendCoroutine { sessionReply = it } }
            timeZoneResult = { stored }
            setTimeZoneResult = { value, _ -> stored = value; value }
        }
        val model = connected(service)
        assertFalse(model.state.value.sessionInfoLoaded)
        model.openSettings(); runCurrent()
        model.saveTimeZone("Asia/Tokyo"); runCurrent()
        sessionReply.resume(SessionInfo(device, timeZone = "UTC")); runCurrent()
        assertTrue(model.state.value.sessionInfoLoaded)
        assertEquals("Asia/Tokyo", model.state.value.serverTimeZone)
        assertEquals("Asia/Tokyo", model.state.value.timeZonePanel.expected)
        model.disconnect()
    }

    @Test fun aConflictNeedsAnExplicitReadAndNeverRetriesTheWriteAutomatically() = runTest {
        var stored = "UTC"
        var reads = 0
        val writes = mutableListOf<Pair<String, String>>()
        val service = service().apply {
            timeZoneResult = { reads++; stored }
            setTimeZoneResult = { value, expected ->
                writes += value to expected
                if (expected != stored) throw FerryApiException(409, "time_zone_changed", "changed")
                stored = value
                value
            }
        }
        val model = connected(service)
        model.openSettings(); runCurrent()
        val before = reads
        stored = "Europe/Paris"
        model.saveTimeZone("Asia/Tokyo"); runCurrent()
        assertNull(model.state.value.timeZonePanel.expected)
        assertTrue(model.state.value.timeZonePanel.error!!.contains("another device"))
        assertEquals(before, reads)
        model.saveTimeZone("Asia/Tokyo"); runCurrent()
        assertEquals(1, writes.size)
        model.requestTimeZone(); runCurrent()
        assertEquals("Europe/Paris", model.state.value.timeZonePanel.expected)
        model.saveTimeZone("Asia/Tokyo"); runCurrent()
        assertEquals(listOf("Asia/Tokyo" to "UTC", "Asia/Tokyo" to "Europe/Paris"), writes)
        model.disconnect()
    }

    @Test fun failedRefreshKeepsTheKnownZoneAndDoesNotStopMessages() = runTest {
        val service = service("Asia/Tokyo")
        val model = connected(service)
        service.timeZoneResult = { throw IOException("offline") }
        advanceTimeBy(16_000); runCurrent()
        assertEquals("Asia/Tokyo", model.state.value.serverTimeZone)
        assertEquals(ConnectionPhase.CONNECTED, model.state.value.phase)
        assertNotNull(model.state.value.timeZoneRefreshError)
        model.setActive(false)
        service.timeZoneResult = { "Europe/Paris" }
        model.setActive(true); runCurrent()
        assertEquals("Europe/Paris", model.state.value.serverTimeZone)
        assertNull(model.state.value.timeZoneRefreshError)
        model.disconnect()
    }

    @Test fun anOldServerStillAllowsAPersistedDeviceOverride() = runTest {
        val settings = FerryViewModelTest.MemorySettings()
        val model = connected(service(null), settings)
        assertEquals(false, model.state.value.timeZoneSupported)
        assertEquals("UTC", model.state.value.serverTimeZone)
        model.openSettings(); runCurrent()
        assertNull(model.state.value.timeZonePanel.expected)
        model.updateDisplay(model.state.value.display.copy(customTimeZone = true, deviceTimeZone = "Asia/Kathmandu"))
        assertEquals("Asia/Kathmandu", FerryTimeZones.effective(model.state.value.serverTimeZone, settings.display).id)
        model.updateDisplay(model.state.value.display.copy(customTimeZone = false))
        assertEquals("UTC", FerryTimeZones.effective(model.state.value.serverTimeZone, settings.display).id)
        assertEquals("Asia/Kathmandu", settings.display.deviceTimeZone)
        model.disconnect()
    }

    @Test fun resumingAnUpgradedOldServerRefreshesItsDefaultWithoutChangingLocalPreferences() = runTest {
        val service = service(null)
        val model = connected(service)
        assertEquals(false, model.state.value.timeZoneSupported)
        model.setActive(false)
        service.timeZoneResult = { "Europe/Paris" }
        model.setActive(true); runCurrent()
        assertEquals(true, model.state.value.timeZoneSupported)
        assertEquals("Europe/Paris", model.state.value.serverTimeZone)
        assertFalse(model.state.value.display.customTimeZone)
        model.disconnect()
    }

    @Test fun unavailableRestoredDeviceZoneDoesNotBlockOtherPreferencesOrSilentlyFollowTheServer() = runTest {
        val preferences = DisplayOptions(customTimeZone = true, deviceTimeZone = "Future/New_City")
        val settings = FerryViewModelTest.MemorySettings(display = preferences)
        val model = connected(service("Asia/Tokyo"), settings)
        model.openSettings(); runCurrent()
        model.updateDisplay(model.state.value.display.copy(theme = ThemeChoice.Dark))
        assertEquals(ThemeChoice.Dark, settings.display.theme)
        assertTrue(settings.display.customTimeZone)
        assertEquals("Future/New_City", settings.display.deviceTimeZone)
        assertEquals(java.time.ZoneOffset.UTC, FerryTimeZones.effective(model.state.value.serverTimeZone, settings.display))
        model.updateDisplay(model.state.value.display.copy(customTimeZone = false))
        assertEquals("Asia/Tokyo", FerryTimeZones.effective(model.state.value.serverTimeZone, settings.display).id)
        model.disconnect()
    }

    @Test fun changingServersRejectsLateRepliesAndResetsSharedState() = runTest {
        lateinit var late: Continuation<String>
        val service = service("America/Sao_Paulo")
        val model = connected(service)
        model.openSettings(); runCurrent()
        service.setTimeZoneResult = { _, _ -> suspendCoroutine { late = it } }
        model.saveTimeZone("Asia/Tokyo"); runCurrent()
        model.disconnect()
        assertEquals("UTC", model.state.value.serverTimeZone)
        assertNull(model.state.value.timeZoneSupported)
        service.sessionInfoResult = { SessionInfo(device, timeZone = "Europe/Paris") }
        service.timeZoneResult = { "Europe/Paris" }
        model.updateServerAddress("http://second.local")
        model.connect(); runCurrent()
        late.resume("Asia/Tokyo"); runCurrent()
        assertEquals("Europe/Paris", model.state.value.serverTimeZone)
        assertNull(model.state.value.timeZonePanel.expected)
        model.disconnect()
    }

    @Test fun closingSettingsCancelsItsReadAndDoesNotAcceptTheLateResult() = runTest {
        lateinit var late: Continuation<String>
        val service = service("Asia/Tokyo")
        val model = connected(service)
        service.timeZoneResult = { suspendCoroutine { late = it } }
        model.openSettings(); runCurrent()
        model.closeSettings()
        late.resume("Europe/Paris"); runCurrent()
        assertEquals("Asia/Tokyo", model.state.value.serverTimeZone)
        assertNull(model.state.value.timeZonePanel.expected)
        model.disconnect()
    }

    @Test fun resumingTheSameSettingsVisitDoesNotRebaseItsCasSnapshot() = runTest {
        var stored = "UTC"
        val writes = mutableListOf<Pair<String, String>>()
        val service = service().apply {
            timeZoneResult = { stored }
            setTimeZoneResult = { value, expected ->
                writes += value to expected
                if (expected != stored) throw FerryApiException(409, "time_zone_changed", "changed")
                stored = value
                value
            }
        }
        val model = connected(service)
        model.openSettings(); runCurrent()
        model.setActive(false)
        stored = "Asia/Tokyo"
        model.setActive(true); runCurrent()
        assertEquals("Asia/Tokyo", model.state.value.serverTimeZone)
        assertEquals("UTC", model.state.value.timeZonePanel.expected)
        model.saveTimeZone("America/New_York"); runCurrent()
        assertEquals(listOf("America/New_York" to "UTC"), writes)
        assertNull(model.state.value.timeZonePanel.expected)
        model.setActive(false); model.setActive(true); runCurrent()
        assertNull(model.state.value.timeZonePanel.expected)
        assertNotNull(model.state.value.timeZonePanel.error)
        model.requestTimeZone(); runCurrent()
        assertEquals("Asia/Tokyo", model.state.value.timeZonePanel.expected)
        model.disconnect()
    }

    @Test fun aPendingSaveSurvivesClosingSettingsWithoutStartingAnotherWrite() = runTest {
        var stored = "UTC"
        var writes = 0
        lateinit var late: Continuation<String>
        val service = service().apply {
            timeZoneResult = { stored }
            setTimeZoneResult = { _, _ -> writes++; suspendCoroutine { late = it } }
        }
        val model = connected(service)
        model.openSettings(); runCurrent()
        model.saveTimeZone("Asia/Tokyo"); runCurrent()
        model.closeSettings(); model.openSettings()
        model.saveTimeZone("Europe/Paris"); runCurrent()
        assertEquals(1, writes)
        assertTrue(model.state.value.timeZonePanel.busy)
        stored = "Asia/Tokyo"
        late.resume(stored); runCurrent()
        assertEquals(stored, model.state.value.serverTimeZone)
        assertEquals(stored, model.state.value.timeZonePanel.expected)
        assertFalse(model.state.value.timeZonePanel.busy)
        model.disconnect()
    }
}
