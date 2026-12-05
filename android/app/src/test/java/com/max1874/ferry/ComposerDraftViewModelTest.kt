package com.max1874.ferry

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ComposerDraftViewModelTest {
    private val origin = "http://10.0.0.2:42817"
    private val otherOrigin = "http://10.0.0.3:42817"
    private val device = FerryDevice("0123456789abcdef0123456789abcdef", "Pixel", DeviceKind.ANDROID, "2026-12-05T12:00:00Z")
    private val default = TimelineInfo("default", "Default")
    private val work = TimelineInfo("a".repeat(32), "Work")
    private val agent = TimelineInfo("b".repeat(32), "Agent", protected = true)
    private fun key(timeline: String = default.id, at: String = origin, owner: String = device.id) = ComposerDraftScope(at, owner, timeline)
    private fun text(value: String) = FerryMessage.Text("m1", 1, "Pixel", DeviceKind.ANDROID, "2026-12-05T12:00:00Z", value, isCurrentDevice = true)

    private fun peer() = FerryViewModelTest.FakeService().apply {
        joinResult = { AccessClaim(device, "token") }
        sessionResult = { device }
        timelinesResult = { listOf(default, work, agent) }
        historyResult = { _, _ -> HistoryPage(SearchPage(emptyList(), 0), 0, 0, 0, 0) }
        aiResult = { _, _ -> LocalAiStatus(true, agent.id, "Agent", "d".repeat(32), canOperate = true, online = true) }
        sendTextResult = { text(it) }
    }

    private fun TestScope.model(store: ComposerDraftStore, service: FerryViewModelTest.FakeService = peer(),
        settings: FerryViewModelTest.MemorySettings = FerryViewModelTest.MemorySettings(origin, "Pixel"),
        credentials: FerryViewModelTest.MemoryCredentials = FerryViewModelTest.MemoryCredentials().apply { values[origin] = "token" }): FerryViewModel =
        FerryViewModel(service, credentials, settings, FerryViewModelTest.MemoryContentStore(), "Android",
            backgroundScope, StandardTestDispatcher(testScheduler), elapsedMillis = { 0L }, draftStore = store)

    private fun TestScope.open(model: FerryViewModel) {
        model.start(); runCurrent()
        model.loadTimelines(); runCurrent()
        assertEquals(ConnectionPhase.CONNECTED, model.state.value.phase)
    }

    @Test fun processRecreationAndTimelineRoundTripsRestoreOnlyTextWithoutSending() = runTest {
        val store = MemoryComposerDraftStore()
        val service = peer()
        val first = model(store, service)
        open(first)
        first.updateDraft("  Default\n🛶  ")
        first.requestTimeline(work); runCurrent()
        assertNull(first.state.value.pendingTimeline)
        assertEquals(work.id, first.state.value.timelineId)
        assertEquals("", first.state.value.draft)
        first.updateDraft("work draft")
        first.requestTimeline(default); runCurrent()
        assertEquals("  Default\n🛶  ", first.state.value.draft)
        first.finishFilePick(first.beginFilePick(), listOf("queued")); runCurrent()
        assertEquals(1, first.state.value.files.size)
        first.setActive(false)
        val reopened = model(store, service)
        open(reopened)
        assertEquals("  Default\n🛶  ", reopened.state.value.draft)
        reopened.requestTimeline(work); runCurrent()
        assertEquals("work draft", reopened.state.value.draft)
        assertTrue(reopened.state.value.files.isEmpty())
        assertNull(reopened.state.value.reply)
        assertNull(reopened.state.value.edit)
        assertTrue(service.sentTexts.isEmpty())
        assertTrue(service.interactions.isEmpty())
        reopened.finishFilePick(reopened.beginFilePick(), listOf("queued")); runCurrent()
        reopened.requestTimeline(default)
        assertEquals(default, reopened.state.value.pendingTimeline)
        reopened.confirmTimelineSwitch(); runCurrent()
        assertTrue(reopened.state.value.files.isEmpty())
        assertEquals("  Default\n🛶  ", reopened.state.value.draft)
        assertEquals("work draft", store.read(key(work.id)))
    }

    @Test fun typingBeforeColdSessionRecoveryWinsOverTheOlderSavedDraft() = runTest {
        reconnectWithUnboundInput("new offline text")
    }

    @Test fun clearingBeforeColdSessionRecoveryDoesNotResurrectTheOlderSavedDraft() = runTest {
        reconnectWithUnboundInput("")
    }

    private fun TestScope.reconnectWithUnboundInput(replacement: String) {
        val store = MemoryComposerDraftStore().apply { write(key(), "older saved text") }
        val service = peer().apply { sessionResult = { throw IOException("server unreachable") } }
        val model = model(store, service)
        model.start(); runCurrent()
        assertEquals(ConnectionPhase.OFFLINE, model.state.value.phase)
        assertNull(model.state.value.currentDevice)
        assertFalse(model.state.value.canSend)
        model.updateDraft("typing before identity")
        model.updateDraft(replacement)
        assertEquals(replacement, model.state.value.draft)
        assertEquals("older saved text", store.read(key()))
        assertTrue(model.state.value.draftError!!.contains("only in memory"))
        service.sessionResult = { device }
        advanceTimeBy(2_000); runCurrent()
        assertEquals(ConnectionPhase.CONNECTED, model.state.value.phase)
        assertEquals(replacement, model.state.value.draft)
        assertEquals(replacement.takeIf { it.isNotEmpty() }, store.read(key()))
        assertNull(model.state.value.draftError)
        assertTrue(service.sentTexts.isEmpty())
    }

    @Test fun failedAndUncertainSendsRemainStoredWhileAcknowledgementsRespectLaterTyping() = runTest {
        val store = MemoryComposerDraftStore()
        val service = peer()
        val model = model(store, service)
        open(model)
        model.updateDraft("unconfirmed")
        service.sendTextResult = { throw IOException("connection reset") }
        model.send(); runCurrent()
        assertEquals("unconfirmed", store.read(key()))
        assertEquals("unconfirmed", model.state.value.draft)
        assertNotNull(model.state.value.sendError)
        val response = CompletableDeferred<FerryMessage>()
        service.sendTextResult = { response.await() }
        model.send(); runCurrent()
        model.updateDraft("new typing")
        response.complete(text("unconfirmed")); runCurrent()
        assertEquals("new typing", store.read(key()))
        assertEquals("new typing", model.state.value.draft)
        service.sendTextResult = { text(it) }
        model.send(); runCurrent()
        assertEquals("", model.state.value.draft)
        assertNull(store.read(key()))
        model.updateDraft("erase explicitly")
        model.updateDraft("")
        assertNull(store.read(key()))
    }

    @Test fun agentUnknownOutcomeKeepsItsTextAndReopeningNeverSubmitsIt() = runTest {
        val store = MemoryComposerDraftStore()
        val service = peer().apply { interactionResult = { throw IOException("reply lost") } }
        val first = model(store, service)
        open(first)
        first.requestTimeline(agent); runCurrent()
        first.updateDraft("/status")
        first.send(); runCurrent()
        assertTrue(first.state.value.agent.pending?.unknown == true)
        assertEquals("/status", store.read(key(agent.id)))
        first.setActive(false)
        val reopened = model(store, service)
        open(reopened)
        reopened.requestTimeline(agent); runCurrent()
        assertEquals("/status", reopened.state.value.draft)
        assertNull(reopened.state.value.agent.pending)
        assertEquals(1, service.interactions.size)
    }

    @Test fun aLocalLockDefersAllDraftReadsUntilUnlockAndValidatedIdentity() = runTest {
        val backing = MemoryComposerDraftStore().apply { write(key(), "private") }
        var reads = 0
        val store = object : ComposerDraftStore by backing {
            override fun read(scope: ComposerDraftScope): String? { reads++; return backing.read(scope) }
        }
        val settings = FerryViewModelTest.MemorySettings(origin, lockRecord = OpeningPassword.create("local"))
        val model = model(store, settings = settings)
        model.start(); runCurrent()
        assertTrue(model.state.value.locked)
        assertEquals("", model.state.value.draft)
        assertEquals(0, reads)
        model.unlock("local"); runCurrent()
        assertFalse(model.state.value.locked)
        assertEquals("private", model.state.value.draft)
        assertEquals(1, reads)
        model.updateDraft("private latest")
        model.lockNow()
        assertEquals("private latest", backing.read(key()))
        model.updateDraft("blocked")
        assertEquals("private latest", backing.read(key()))
    }

    @Test fun storageFailuresKeepCurrentTextAndBlockTimelineLossUntilRetrySucceeds() = runTest {
        val backing = MemoryComposerDraftStore()
        var fail = false
        val store = object : ComposerDraftStore by backing {
            override fun write(scope: ComposerDraftScope, text: String) {
                if (fail) throw IOException("disk full")
                backing.write(scope, text)
            }
        }
        val model = model(store)
        open(model)
        model.updateDraft("saved")
        fail = true
        model.updateDraft("kept in editor")
        model.requestTimeline(work); runCurrent()
        assertEquals(default.id, model.state.value.timelineId)
        assertEquals("kept in editor", model.state.value.draft)
        assertTrue(model.state.value.draftError!!.contains("disk full"))
        assertEquals("saved", backing.read(key()))
        fail = false
        model.requestTimeline(work); runCurrent()
        assertEquals(work.id, model.state.value.timelineId)
        assertEquals("kept in editor", backing.read(key()))
        model.requestTimeline(default); runCurrent()
        model.updateDraft("é".repeat(MAX_COMPOSER_DRAFT_BYTES / 2 + 1))
        assertTrue(model.state.value.draftError!!.contains("1 MiB"))
        assertEquals("kept in editor", backing.read(key()))
    }

    @Test fun aFailedReadNeverOverwritesTheStoredValueWithAnAutomaticEmptyDraft() = runTest {
        val backing = MemoryComposerDraftStore().apply { write(key(), "preserved") }
        val store = object : ComposerDraftStore by backing {
            override fun read(scope: ComposerDraftScope): String? = throw IOException("unreadable")
        }
        val model = model(store)
        open(model)
        assertNotNull(model.state.value.draftError)
        model.setActive(false)
        assertEquals("preserved", backing.read(key()))
    }

    @Test fun tokenRotationKeepsTheIdentityButOtherDevicesAndServersCannotRestoreIt() = runTest {
        val store = MemoryComposerDraftStore().apply { write(key(), "original identity") }
        val credentials = FerryViewModelTest.MemoryCredentials().apply { values[origin] = "rotated token" }
        val current = model(store, credentials = credentials)
        open(current)
        assertEquals("original identity", current.state.value.draft)
        current.setActive(false)
        val another = device.copy(id = "c".repeat(32))
        val otherDevice = model(store, peer().apply { sessionResult = { another } })
        open(otherDevice)
        assertEquals("", otherDevice.state.value.draft)
        otherDevice.setActive(false)
        val otherServer = model(store, settings = FerryViewModelTest.MemorySettings(otherOrigin),
            credentials = FerryViewModelTest.MemoryCredentials().apply { values[otherOrigin] = "other" })
        open(otherServer)
        assertEquals("", otherServer.state.value.draft)
        assertEquals("original identity", store.read(key()))
    }

    @Test fun serverReplacementChecksDraftsHiddenInOtherTimelinesBeforeShowingTheExistingConfirmation() = runTest {
        val store = MemoryComposerDraftStore()
        val model = model(store)
        open(model)
        model.updateDraft("Default text kept locally")
        model.requestTimeline(work); runCurrent()
        assertEquals("", model.state.value.draft)
        model.beginServerChange()
        assertTrue(model.serverChangeNeedsConfirmation())
        model.cancelServerChange()
        assertEquals("Default text kept locally", store.read(key()))
        model.requestTimeline(default); runCurrent()
        model.updateDraft("")
        model.requestTimeline(work); runCurrent()
        model.beginServerChange()
        assertFalse(model.serverChangeNeedsConfirmation())
        model.cancelServerChange()
    }

    @Test fun cancelledAndFailedReplacementKeepDraftsAndConfirmedReplacementRetiresOnlyOldConnection() = runTest {
        val store = MemoryComposerDraftStore().apply {
            write(key(work.id), "old work")
            write(key(at = otherOrigin), "other connection")
        }
        val service = peer()
        val model = model(store, service)
        open(model)
        model.updateDraft("old default")
        model.beginServerChange(); model.updateChangeServerAddress(otherOrigin); model.cancelServerChange()
        assertEquals("old default", store.read(key()))
        service.joinResult = { throw IOException("offline") }
        model.beginServerChange(); model.updateChangeServerAddress(otherOrigin); model.confirmServerChange(); runCurrent()
        assertEquals("old default", store.read(key()))
        assertEquals("offline", model.state.value.serverChange?.error)
        model.cancelServerChange()
        service.joinResult = { AccessClaim(device, "replacement") }
        model.beginServerChange(); model.updateChangeServerAddress(otherOrigin); model.confirmServerChange(); runCurrent()
        assertNull(store.read(key()))
        assertNull(store.read(key(work.id)))
        assertEquals("other connection", model.state.value.draft)
        assertEquals("other connection", store.read(key(at = otherOrigin)))
    }

    @Test fun aRevokedOlderCredentialCannotRetireDraftsOwnedByANewerProfile() = runTest {
        val newer = key(owner = "c".repeat(32))
        val store = MemoryComposerDraftStore().apply {
            write(newer, "new profile text")
            activate(origin, newer.device, composerCredentialFingerprint("new token"))
        }
        val credentials = FerryViewModelTest.MemoryCredentials().apply { values[origin] = "older saved token" }
        val service = peer().apply { sessionResult = { throw FerryApiException(401, "revoked", "revoked") } }
        val model = model(store, service, credentials = credentials)
        model.start(); runCurrent()
        assertEquals(ConnectionPhase.SETUP, model.state.value.phase)
        assertEquals("new profile text", store.read(newer))
        assertEquals("", model.state.value.draft)
    }

    @Test fun revokedColdStartRetiresOnlyTheLastAuthenticatedIdentity() = runTest {
        val store = MemoryComposerDraftStore().apply {
            write(key(), "old")
            write(key(work.id), "old work")
            write(key(owner = "c".repeat(32)), "other identity")
            activate(origin, device.id, composerCredentialFingerprint("token"))
        }
        val model = model(store, peer().apply { sessionResult = { throw FerryApiException(401, "revoked", "revoked") } })
        model.start(); runCurrent()
        assertEquals(ConnectionPhase.SETUP, model.state.value.phase)
        assertNull(store.read(key()))
        assertNull(store.read(key(work.id)))
        assertEquals("other identity", store.read(key(owner = "c".repeat(32))))
        assertEquals("", model.state.value.draft)
    }
}
