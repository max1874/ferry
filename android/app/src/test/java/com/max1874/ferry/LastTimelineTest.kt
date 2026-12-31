package com.max1874.ferry

import kotlinx.coroutines.CompletableDeferred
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

    @Test fun launchNotificationTakesPrecedenceBeforeAuthenticationStarts() = runTest {
        val settings = RememberingSettings(origin)
        val credentials = FerryViewModelTest.MemoryCredentials().apply { save(origin, "token") }
        settings.rememberTimeline(origin, device, work.id)
        val service = FerryViewModelTest.FakeService().apply {
            timelinesResult = { listOf(TimelineInfo("default", "Default"), work) }
        }
        val drafts = MemoryComposerDraftStore()
        drafts.write(ComposerDraftScope(origin, device, work.id), "Saved Work draft")
        val model = FerryViewModel(service, credentials, settings, FerryViewModelTest.MemoryContentStore(), "Android",
            this, StandardTestDispatcher(testScheduler), draftStore = drafts)
        model.openFromNotification(origin, "default")
        model.start(); runCurrent()
        assertTrue(model.state.value.timeline.isDefault)
        assertEquals("default", settings.lastTimeline(origin, device))
        assertTrue(model.state.value.draft.isEmpty())
        assertTrue(service.sentTexts.isEmpty())
        model.setActive(false)
    }

    @Test fun typingWhileTheStartupCatalogIsPendingKeepsTheDraftInDefault() = runTest {
        val settings = RememberingSettings(origin)
        val credentials = FerryViewModelTest.MemoryCredentials().apply { save(origin, "token") }
        settings.rememberTimeline(origin, device, work.id)
        val catalog = CompletableDeferred<List<TimelineInfo>>()
        val service = FerryViewModelTest.FakeService().apply { timelinesResult = { catalog.await() } }
        val drafts = MemoryComposerDraftStore()
        val named = ComposerDraftScope(origin, device, work.id)
        val normal = ComposerDraftScope(origin, device, "default")
        drafts.write(named, "Saved Work draft")
        val model = FerryViewModel(service, credentials, settings, FerryViewModelTest.MemoryContentStore(), "Android",
            this, StandardTestDispatcher(testScheduler), draftStore = drafts)
        model.start(); runCurrent()
        assertNull(model.state.value.currentDevice)
        model.updateDraft("Typed while connecting")
        catalog.complete(listOf(TimelineInfo("default", "Default"), work)); runCurrent()
        assertTrue(model.state.value.timeline.isDefault)
        assertEquals("Typed while connecting", model.state.value.draft)
        assertEquals("Typed while connecting", drafts.read(normal))
        assertEquals("Saved Work draft", drafts.read(named))
        assertEquals("default", settings.lastTimeline(origin, device))
        assertTrue(service.sentTexts.isEmpty())
        model.setActive(false)
    }

    @Test fun notificationDuringStartupCatalogDoesNotAdmitTheRememberedRoomsDraft() = runTest {
        val settings = RememberingSettings(origin)
        val credentials = FerryViewModelTest.MemoryCredentials().apply { save(origin, "token") }
        settings.rememberTimeline(origin, device, work.id)
        val catalog = CompletableDeferred<List<TimelineInfo>>()
        val service = FerryViewModelTest.FakeService().apply { timelinesResult = { catalog.await() } }
        val stored = MemoryComposerDraftStore()
        val reads = mutableListOf<String>()
        val drafts = object : ComposerDraftStore by stored {
            override fun read(scope: ComposerDraftScope): String? {
                reads += scope.timeline
                return stored.read(scope)
            }
        }
        stored.write(ComposerDraftScope(origin, device, work.id), "Saved Work draft")
        val model = FerryViewModel(service, credentials, settings, FerryViewModelTest.MemoryContentStore(), "Android",
            this, StandardTestDispatcher(testScheduler), draftStore = drafts)
        model.start(); runCurrent()
        model.openFromNotification(origin, "default"); runCurrent()
        catalog.complete(listOf(TimelineInfo("default", "Default"), work)); runCurrent()
        assertTrue(model.state.value.timeline.isDefault)
        assertEquals(listOf("default"), reads)
        assertTrue(model.state.value.draft.isEmpty())
        assertTrue(service.sentTexts.isEmpty())
        model.setActive(false)
    }

    @Test fun sharesFollowTheOrdinaryTimelineLastOpen() = runTest {
        val settings = RememberingSettings(origin)
        val credentials = FerryViewModelTest.MemoryCredentials().apply { save(origin, "token") }
        val home = TimelineInfo("default", "Default")
        val agent = TimelineInfo("c".repeat(32), "Agent", protected = true)
        var rows = listOf(home, work, agent)
        val service = FerryViewModelTest.FakeService().apply { timelinesResult = { rows } }
        val model = FerryViewModel(service, credentials, settings, FerryViewModelTest.MemoryContentStore(), "Android",
            this, StandardTestDispatcher(testScheduler))
        fun target() = ShareDestination.decode(settings.shareDestination)?.timeline?.id
        model.start(); runCurrent()
        assertEquals("default", target())
        model.requestTimeline(work)
        assertEquals("Before the server confirms the switch", work.id, target())
        runCurrent()
        assertEquals(work.id, target())
        model.requestTimeline(agent); runCurrent()
        assertEquals(agent.id, model.state.value.timelineId)
        assertEquals("Agent takes no shares", work.id, target())
        rows = listOf(home, agent)
        model.loadTimelines(); runCurrent()
        assertEquals("default", target())
        model.setActive(false)
    }

    private class RememberingSettings(origin: String) : SettingsStore by FerryViewModelTest.MemorySettings(origin = origin) {
        private val timelines = mutableMapOf<Pair<String, String>, String>()
        override fun lastTimeline(origin: String, device: String) = timelines[origin to device]
        override fun rememberTimeline(origin: String, device: String, timeline: String) { timelines[origin to device] = timeline }
    }
}
