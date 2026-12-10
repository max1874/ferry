package com.max1874.ferry

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LastTimelineTest {
    private val origin = "http://10.0.0.2:42817"
    private val work = TimelineInfo("b".repeat(32), "Work")
    private val device = "0123456789abcdef0123456789abcdef"

    @Test fun restartRestoresTheNamedTimelineBeforeItsFeedAndDraft() = runTest {
        val settings = RememberingSettings(origin)
        val credentials = FerryViewModelTest.MemoryCredentials().apply { save(origin, "token") }
        val service = FerryViewModelTest.FakeService().apply {
            timelinesResult = { listOf(TimelineInfo("default", "Default"), work) }
        }
        settings.rememberTimeline(origin, device, work.id)
        val drafts = MemoryComposerDraftStore()
        drafts.write(ComposerDraftScope(origin, device, work.id), "Work only")
        drafts.write(ComposerDraftScope(origin, device, "default"), "Default only")
        val model = FerryViewModel(service, credentials, settings, FerryViewModelTest.MemoryContentStore(), "Android",
            this, StandardTestDispatcher(testScheduler), draftStore = drafts)
        model.start(); runCurrent()
        assertEquals(work, model.state.value.timeline)
        assertEquals("Work only", model.state.value.draft)
        assertTrue(service.sentTexts.isEmpty())
        model.setActive(false)
    }

    @Test fun removedTimelineFallsBackAndReplacesTheStalePreference() = runTest {
        val settings = RememberingSettings(origin)
        val credentials = FerryViewModelTest.MemoryCredentials().apply { save(origin, "token") }
        settings.rememberTimeline(origin, device, work.id)
        val service = FerryViewModelTest.FakeService().apply {
            timelinesResult = { listOf(TimelineInfo("default", "Default")) }
        }
        val model = FerryViewModel(service, credentials, settings, FerryViewModelTest.MemoryContentStore(), "Android",
            this, StandardTestDispatcher(testScheduler))
        model.start(); runCurrent()
        assertTrue(model.state.value.timeline.isDefault)
        assertEquals("default", settings.lastTimeline(origin, device))
        assertTrue(service.sentTexts.isEmpty())
        model.setActive(false)
    }

    @Test fun anotherAuthenticatedDeviceCannotRestoreTheOldDevicesSelection() = runTest {
        val settings = RememberingSettings(origin)
        val credentials = FerryViewModelTest.MemoryCredentials().apply { save(origin, "token") }
        settings.rememberTimeline(origin, "a".repeat(32), work.id)
        val service = FerryViewModelTest.FakeService()
        val model = FerryViewModel(service, credentials, settings, FerryViewModelTest.MemoryContentStore(), "Android",
            this, StandardTestDispatcher(testScheduler))
        model.start(); runCurrent()
        assertTrue(model.state.value.timeline.isDefault)
        assertEquals(work.id, settings.lastTimeline(origin, "a".repeat(32)))
        model.setActive(false)
    }

    private class RememberingSettings(origin: String) : SettingsStore by FerryViewModelTest.MemorySettings(origin = origin) {
        private val timelines = mutableMapOf<Pair<String, String>, String>()
        override fun lastTimeline(origin: String, device: String) = timelines[origin to device]
        override fun rememberTimeline(origin: String, device: String, timeline: String) { timelines[origin to device] = timeline }
    }
}
