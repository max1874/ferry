package com.max1874.ferry

import java.io.ByteArrayInputStream
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class ShareViewModelTest {
    @get:Rule val temp = TemporaryFolder()
    private val origin = "https://ferry.example"
    private val settings = FerryViewModelTest.MemorySettings(origin)
    private val credentials = FerryViewModelTest.MemoryCredentials().apply { save(origin, "saved") }
    private val work = TimelineInfo("b".repeat(32), "Work")
    private val agent = TimelineInfo("a".repeat(32), "Agent", protected = true)
    private val home = TimelineInfo("default", "Default")
    private val pdf = "content://files/receipt.pdf"
    private val photo = "content://photos/lake.jpg"
    private val bytes = mutableMapOf(pdf to "%PDF-test".toByteArray(), photo to byteArrayOf(0, 1, -1))
    private val store = object : ContentStore by FerryViewModelTest.MemoryContentStore() {
        override suspend fun describe(uri: String) = SelectedContent(uri, uri.substringAfterLast('/'),
            if (uri == photo) "image/jpeg" else "application/pdf", null)
        override suspend fun snapshot(uri: String, cacheDir: java.io.File, limit: Long) = stageDrop(uri, cacheDir, limit)
        override suspend fun openForDrop(uri: String) = ByteArrayInputStream(bytes.getValue(uri))
    }
    private val peer = FerryViewModelTest.FakeService().apply { timelinesResult = { listOf(home, work, agent) } }
    private val outbox by lazy { ShareOutbox(java.io.File(temp.root, "outbox")) }
    private var dispatched = 0
    private val sent = mutableListOf<Triple<ServerEndpoint, String, String>>()
    private var action: suspend (String) -> Unit = {}
    private var presentation: FilePresentation? = null
    private val recording = object : FerryService by peer {
        override suspend fun sendSharedText(endpoint: ServerEndpoint, token: String, text: String, expiresIn: Long?, sendId: String): FerryMessage {
            sent += Triple(endpoint, text, sendId)
            action(text)
            return FerryMessage.Text("1".repeat(32), 1, "Android", DeviceKind.ANDROID, "2026-12-22T12:00:00Z", text)
        }
        override suspend fun sendSharedFile(endpoint: ServerEndpoint, token: String, file: SelectedContent, limit: Long,
                                            batchId: String?, expiresIn: Long?, sendId: String): FerryMessage {
            assertEquals("saved", token)
            sent += Triple(endpoint, file.name, sendId)
            action(file.name)
            assertArrayEquals(originals.getValue(file.name), file.open(store).use { it.readBytes() })
            return FerryMessage.File("2".repeat(32), 2, "Android", DeviceKind.ANDROID, "2026-12-22T12:00:00Z",
                FerryFile(file.name, file.mediaType, file.size!!, "/api/v1/files/${"2".repeat(32)}", presentation), batchId = batchId)
        }
    }
    private val originals = bytes.mapKeys { it.key.substringAfterLast('/') }
    private fun TestScope.model(input: IncomingShare = IncomingShare(listOf(pdf))): ShareViewModel =
        ShareViewModel(settings, credentials, recording, store, temp.root, outbox, { dispatched++ }, { 0L },
            StandardTestDispatcher(testScheduler), this).apply { start(input) }
    private suspend fun deliver(now: () -> Long = { 0L }, pause: suspend (Long) -> Unit = { fail("Nothing to wait for") }): Int {
        var settled = 0
        outbox.deliver(recording, { item -> credentials.token(item.origin)?.takeIf { shareOwner(item.origin, it) == item.owner } }, now, pause) { settled++ }
        return settled
    }
    private fun only() { peer.timelinesResult = { listOf(home, agent) } }

    @Test fun severalTimelinesRequireAChoiceAndSendTheReviewedBytesOnce() = runTest {
        val model = model(IncomingShare(listOf(pdf, photo))); runCurrent()
        val review = model.state.value as ShareState.Review
        assertEquals(listOf(home, work), review.timelines)
        assertEquals(listOf("receipt.pdf · 9 B", "lake.jpg · 3 B"), review.files)
        assertNull(review.target)
        model.choose(agent.id); model.send(); runCurrent()
        assertTrue(outbox.items().isEmpty())
        bytes.clear()
        model.choose(work.id); model.send(); model.send(); runCurrent()
        assertTrue((model.state.value as ShareState.Result).closes)
        assertEquals(1, dispatched)
        val items = outbox.items()
        assertEquals(listOf("receipt.pdf", "lake.jpg"), items.map { it.name })
        assertNotNull(items[0].batchId)
        assertEquals(items[0].batchId, items[1].batchId)
        assertEquals(0, deliver())
        assertEquals(listOf(work.id, work.id), sent.map { it.first.timeline })
        assertEquals(items.map { it.id }, sent.map { it.third })
        assertTrue(java.io.File(temp.root, "outbox").listFiles()!!.isEmpty())
    }

    @Test fun theOnlyTimelineTakesTheShareWithoutAChoiceAndThenWithoutAskingTheServer() = runTest {
        only()
        val first = model(); runCurrent()
        assertEquals(ShareState.Result("Sending to Default…", closes = true), first.state.value)
        peer.timelinesResult = { throw IOException("unreachable") }
        val again = model(IncomingShare(text = "https://example.org/read")); runCurrent()
        assertTrue((again.state.value as ShareState.Result).closes)
        assertEquals(2, dispatched)
        assertEquals(listOf("receipt.pdf", "Message"), outbox.items().map { it.name }.sortedDescending())
    }

    @Test fun rememberedTimelinesOfAnotherSignInAreNotUsed() = runTest {
        only()
        settings.shareDestinations = ShareDestinations.of(shareOwner(origin, "old"), listOf(work), 1).encode()
        val model = model(); runCurrent()
        assertEquals("Sending to Default…", (model.state.value as ShareState.Result).message)
        assertEquals(listOf(home), ShareDestinations.decode(settings.shareDestinations)!!.timelines)
    }

    @Test fun nothingLeavesBeforeUnlock() = runTest {
        settings.lockRecord = OpeningPassword.create("local")
        only()
        val model = model(); runCurrent()
        model.unlock("wrong"); runCurrent()
        assertNotNull((model.state.value as ShareState.Locked).error)
        assertTrue(outbox.items().isEmpty())
        model.unlock("local"); runCurrent()
        assertEquals(1, outbox.items().size)
    }

    @Test fun aChangedSignInOrLockStopsAReviewedShare() = runTest {
        val model = model(); runCurrent()
        model.choose(work.id)
        credentials.save(origin, "other")
        model.send(); runCurrent()
        assertFalse((model.state.value as ShareState.Result).closes)
        credentials.save(origin, "saved")
        val locked = model(); runCurrent()
        locked.choose(work.id)
        settings.lockRecord = OpeningPassword.create("local")
        locked.send(); runCurrent()
        assertFalse((locked.state.value as ShareState.Result).closes)
        assertTrue(outbox.items().isEmpty())
        assertEquals(0, dispatched)
    }

    @Test fun largeSelectionUsesMultipleDownloadableGroups() = runTest {
        only()
        val limit = TimelineJson.MAX_GROUP_FILES
        model(IncomingShare(List(limit + 2) { pdf })); runCurrent()
        assertEquals(listOf(limit, 2), outbox.items().groupingBy { it.batchId }.eachCount().values.toList())
    }

    @Test fun longTextBecomesAFileAndHonorsTheServerLimit() = runTest {
        only()
        model(IncomingShare(text = "é".repeat(32_769))); runCurrent()
        assertEquals("text/plain", outbox.items().single().mediaType)
        settings.shareDestinations = null
        peer.sessionInfoResult = { SessionInfo(peer.sessionResult(), maxFileBytes = 1024) }
        val model = model(IncomingShare(text = "x".repeat(65_537))); runCurrent()
        assertTrue((model.state.value as ShareState.Result).message.contains("limit"))
        assertEquals(1, outbox.items().size)
    }

    @Test fun anUnreadableOrOversizedFileRejectsTheWholeShare() = runTest {
        only()
        peer.sessionInfoResult = { SessionInfo(peer.sessionResult(), maxFileBytes = 4) }
        val model = model(IncomingShare(listOf(photo, pdf))); runCurrent()
        assertTrue((model.state.value as ShareState.Result).message.contains("limit"))
        bytes.clear()
        val missing = model(); runCurrent()
        assertFalse((missing.state.value as ShareState.Result).closes)
        assertTrue(outbox.items().isEmpty())
    }

    @Test fun cancelledPreparationSendsNothing() = runTest {
        val gate = CompletableDeferred<List<TimelineInfo>>()
        peer.timelinesResult = { gate.await() }
        val model = model(); runCurrent()
        model.cancel(); gate.complete(listOf(home)); runCurrent()
        assertTrue(outbox.items().isEmpty())
        assertEquals(0, dispatched)
    }

    @Test fun anUnreachableServerIsTriedAgainWithTheSameSendUntilTheDeadline() = runTest {
        only()
        model(); runCurrent()
        var tries = 0
        action = { if (++tries < 3) throw IOException("lost answer") }
        val waits = mutableListOf<Long>()
        assertEquals(0, deliver(pause = { waits += it }))
        assertEquals(listOf(5_000L, 10_000L), waits)
        assertEquals(1, sent.map { it.third }.distinct().size)
        assertTrue(outbox.items().isEmpty())

        model(); runCurrent()
        action = { throw IOException("unreachable") }
        assertEquals(1, deliver(now = { OutboxItem.PATIENCE_MS }))
        assertTrue(outbox.items().single().outcome!!.failed)
    }

    @Test fun aRepeatTheServerAlreadyHasCountsAsSent() = runTest {
        only()
        model(); runCurrent()
        action = { throw FerryApiException(409, "already_sent", "this message was already sent") }
        assertEquals(0, deliver())
        assertTrue(outbox.items().isEmpty())
    }

    @Test fun aRefusalKeepsTheItemAndLetsTheRestThrough() = runTest {
        only()
        presentation = FilePresentation.File
        model(IncomingShare(listOf(pdf, photo))); runCurrent()
        action = { if (it == "receipt.pdf") throw FerryApiException(413, "file_too_large", "file is too large") }
        assertEquals(2, deliver())
        val (refused, told) = outbox.items()
        assertEquals(ShareOutcome(true, "“receipt.pdf” is larger than this server accepts."), refused.outcome)
        assertFalse(told.outcome!!.failed)
        assertTrue(told.outcome!!.message.contains("sent as a file"))
    }

    @Test fun aMissingExpiryStopsTheRest() = runTest {
        only()
        settings.display = settings.display.copy(defaultExpiry = 3600)
        model(IncomingShare(listOf(pdf, photo))); runCurrent()
        assertEquals(1, deliver())
        assertEquals(1, sent.size)
        assertEquals(listOf(false, true), outbox.items().map { it.outcome!!.failed })
    }

    @Test fun aShareOfAnEndedSignInIsDropped() = runTest {
        only()
        model(); runCurrent()
        credentials.save(origin, "other")
        assertEquals(0, deliver())
        assertTrue(sent.isEmpty() && outbox.items().isEmpty())
    }
}
