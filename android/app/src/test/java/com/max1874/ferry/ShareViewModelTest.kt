package com.max1874.ferry

import java.io.ByteArrayInputStream
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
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
    private val pdf = "content://files/receipt.pdf"
    private val photo = "content://photos/lake.jpg"
    private val bytes = mutableMapOf(pdf to "%PDF-test".toByteArray(), photo to byteArrayOf(0, 1, -1))
    private val store = object : ContentStore by FerryViewModelTest.MemoryContentStore() {
        override suspend fun describe(uri: String) = SelectedContent(uri, uri.substringAfterLast('/'),
            if (uri == photo) "image/jpeg" else "application/pdf", null)
        override suspend fun snapshot(uri: String, cacheDir: java.io.File, limit: Long) = stageDrop(uri, cacheDir, limit)
        override suspend fun openForDrop(uri: String): ByteArrayInputStream {
            whileReading()
            return ByteArrayInputStream(bytes.getValue(uri))
        }
    }
    private var whileReading: suspend () -> Unit = {}
    private val peer = FerryViewModelTest.FakeService()
    private val outbox by lazy { ShareOutbox(java.io.File(temp.root, "outbox")) }
    private var dispatched = 0
    private val told = mutableListOf<ShareResult>()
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
    private fun TestScope.model(input: IncomingShare = IncomingShare(listOf(pdf)),
                                confirmWaitMs: Long = 0L,
                                onDispatch: () -> Unit = { dispatched++ }): ShareViewModel =
        ShareViewModel(settings, credentials, store, temp.root, outbox, onDispatch, { told += it }, { 0L },
            StandardTestDispatcher(testScheduler), this, confirmWaitMs).apply { start(input) }
    private suspend fun deliver(now: () -> Long = { 0L }, pause: suspend (Long) -> Unit = { fail("Nothing to wait for") }): Int {
        var settled = 0
        outbox.deliver(recording, { item -> credentials.token(item.origin)?.takeIf { shareOwner(item.origin, it) == item.owner } }, now, pause) { settled++ }
        return settled
    }
    /** What the app leaves behind for a share. */
    private fun opened(timeline: TimelineInfo, limit: Long = 1024, token: String = "saved") {
        settings.shareDestination = ShareDestination(shareOwner(origin, token), timeline, limit).encode()
    }
    private val ShareViewModel.refusal get() = result.value!!.also { assertFalse(it.sending) }.message

    @Test fun confirmationReportsSentBackgroundAndFailure() = runTest {
        opened(work)
        val fast = model(confirmWaitMs = ShareViewModel.CONFIRM_WAIT_MS) { launch { deliver() } }
        runCurrent()
        assertEquals(ShareResult(true, "Sent to Work"), fast.result.value)

        settings.lockRecord = OpeningPassword.create("local")
        val locked = model(confirmWaitMs = ShareViewModel.CONFIRM_WAIT_MS) { launch { deliver() } }
        runCurrent()
        assertEquals("The timeline stays behind the password", ShareResult(true, "Sent to FerryDrop"), locked.result.value)
        settings.lockRecord = ""

        val slow = model(confirmWaitMs = ShareViewModel.CONFIRM_WAIT_MS) { dispatched++ }
        runCurrent()
        assertNull(slow.result.value)
        advanceTimeBy(ShareViewModel.CONFIRM_WAIT_MS + 1)
        runCurrent()
        assertEquals(ShareResult(true, "Sending in background"), slow.result.value)
        assertEquals(0, deliver())

        action = { throw FerryApiException(413, "file_too_large", "file is too large") }
        val rejected = model(confirmWaitMs = ShareViewModel.CONFIRM_WAIT_MS) { launch { deliver() } }
        runCurrent()
        assertEquals(ShareResult(false, "“receipt.pdf” is larger than this server accepts."), rejected.result.value)

        // Cancelling during the post-commit confirmation wait never claims the share was not sent.
        action = {}
        outbox.remove(outbox.items())
        val backedOut = model(confirmWaitMs = ShareViewModel.CONFIRM_WAIT_MS) { dispatched++ }
        runCurrent()
        assertNull(backedOut.result.value)
        backedOut.cancel()
        runCurrent()
        assertEquals(ShareResult(true, "Sending in background"), backedOut.result.value)
        assertEquals(0, deliver())

        // A multi-file share whose remaining items are interrupted by an ignored expiry fails right away.
        settings.display = settings.display.copy(defaultExpiry = 3600)
        val expiryFailed = model(IncomingShare(listOf(pdf, photo)), confirmWaitMs = ShareViewModel.CONFIRM_WAIT_MS) { launch { deliver() } }
        runCurrent()
        assertEquals(ShareResult(false, "Sending was interrupted."), expiryFailed.result.value)
    }

    @Test fun aShareGoesToTheTimelineLastOpenAndIsSentOnce() = runTest {
        opened(work)
        val model = model(IncomingShare(listOf(pdf, photo))); runCurrent()
        bytes.clear()
        assertEquals(ShareResult(true, "Sending in background"), model.result.value)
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

    @Test fun withoutAUsableRecordAShareGoesToDefault() = runTest {
        fun target() = outbox.items().single().timeline.id.also { outbox.remove(outbox.items()) }
        model(IncomingShare(text = "https://example.org/read")); runCurrent()
        assertEquals("default", target())
        settings.shareDestination = """{"owner":"${shareOwner(origin, "saved")}","limit":1024,"timelines":[{"id":"${work.id}","name":"Work"}]}"""
        model(); runCurrent()
        assertEquals("default", target())
    }

    @Test fun theLocalPasswordDoesNotHoldAShare() = runTest {
        settings.lockRecord = OpeningPassword.create("local")
        val model = model(); runCurrent()
        assertEquals("The timeline stays behind the password", ShareResult(true, "Sending in background"), model.result.value)
        assertEquals(1, outbox.items().size)
    }

    @Test fun aCredentialLeftByAnEndedSignInSendsNothing() = runTest {
        val newer = shareOwner(origin, "newer")
        for (record in listOf(ShareDestination.NONE, ShareDestination(newer, work).encode(), """{"owner":"$newer","limit":1024,"timelines":[]}""")) {
            settings.shareDestination = record
            assertEquals("Not sent. Open FerryDrop and connect to a server first.", model().also { runCurrent() }.refusal)
        }
        assertTrue(outbox.items().isEmpty())
    }

    @Test fun aSignInThatEndsDuringTheCopyStopsTheShare() = runTest {
        whileReading = { credentials.save(origin, "other") }
        assertEquals("Not sent. Your connection changed. Share again.", model().also { runCurrent() }.refusal)
        settings.origin = null
        assertEquals("Not sent. Open FerryDrop and connect to a server first.", model().also { runCurrent() }.refusal)
        assertTrue(outbox.items().isEmpty())
        assertEquals(0, dispatched)
    }

    @Test fun largeSelectionUsesMultipleDownloadableGroups() = runTest {
        val limit = TimelineJson.MAX_GROUP_FILES
        model(IncomingShare(List(limit + 2) { pdf })); runCurrent()
        assertEquals(listOf(limit, 2), outbox.items().groupingBy { it.batchId }.eachCount().values.toList())
    }

    @Test fun longTextBecomesAFileAndHonorsTheServerLimit() = runTest {
        model(IncomingShare(text = "é".repeat(32_769))); runCurrent()
        assertEquals("text/plain", outbox.items().single().mediaType)
        opened(work, limit = 1024)
        val model = model(IncomingShare(text = "x".repeat(65_537))); runCurrent()
        assertTrue(model.refusal.contains("limit"))
        assertEquals(1, outbox.items().size)
    }

    @Test fun anUnreadableOrOversizedFileRejectsTheWholeShare() = runTest {
        opened(work, limit = 4)
        val model = model(IncomingShare(listOf(photo, pdf))); runCurrent()
        assertTrue(model.refusal.contains("limit"))
        bytes.clear()
        val missing = model(); runCurrent()
        assertTrue(missing.refusal.contains("could not be read"))
        assertTrue(outbox.items().isEmpty())
    }

    @Test fun aCancelledCopySendsNothing() = runTest {
        val gate = CompletableDeferred<Unit>()
        whileReading = { gate.await() }
        val model = model(); runCurrent()
        assertEquals("The service stays for the copy", 1, ShareOutbox.copying.value)
        model.cancel(); gate.complete(Unit); runCurrent()
        assertEquals(0, ShareOutbox.copying.value)
        assertEquals("Leaving is not silent", listOf(ShareViewModel.INTERRUPTED), told)
        assertTrue(outbox.items().isEmpty())
        assertEquals(0, dispatched)
    }

    @Test fun anUnreachableServerIsTriedAgainWithTheSameSendUntilTheDeadline() = runTest {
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
        model(); runCurrent()
        action = { throw FerryApiException(409, "already_sent", "this message was already sent") }
        assertEquals(0, deliver())
        assertTrue(outbox.items().isEmpty())
    }

    @Test fun aRefusalKeepsTheItemAndLetsTheRestThrough() = runTest {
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
        settings.display = settings.display.copy(defaultExpiry = 3600)
        model(IncomingShare(listOf(pdf, photo))); runCurrent()
        assertEquals(1, deliver())
        assertEquals(1, sent.size)
        assertEquals(listOf(false, true), outbox.items().map { it.outcome!!.failed })
    }

    @Test fun aShareOfAnEndedSignInIsDropped() = runTest {
        model(); runCurrent()
        credentials.save(origin, "other")
        assertEquals(0, deliver())
        assertTrue(sent.isEmpty() && outbox.items().isEmpty())
    }
}
