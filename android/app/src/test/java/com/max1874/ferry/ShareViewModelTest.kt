package com.max1874.ferry

import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.channels.ClosedChannelException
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
    private val writes = mutableListOf<SelectedContent>()
    private val batches = mutableListOf<String?>()
    private var receiptId: (Int) -> String = { it.toString(16).padStart(32, '0') }
    private var action: suspend (SelectedContent) -> Unit = {}
    private val recording = object : FerryService by peer {
        override suspend fun sendExpiringFile(endpoint: ServerEndpoint, token: String, file: SelectedContent,
                                             limit: Long, batchId: String?, expiresIn: Long?, progress: (Long) -> Unit): FerryMessage {
            assertEquals(work.id, endpoint.timeline)
            assertEquals(settings.display.defaultExpiry.takeIf { it > 0 }, expiresIn)
            assertEquals("saved", token)
            writes += file
            batches += batchId
            action(file)
            val id = receiptId(writes.size)
            val presentation = FilePresentation.File.takeIf { file.mediaType.startsWith("image/") }
            return FerryMessage.File(id, writes.size.toLong(), "Android", DeviceKind.ANDROID, "2026-12-22T12:00:00Z",
                FerryFile(file.name, file.mediaType, file.size!!, "/api/v1/files/$id", presentation), batchId = batchId)
        }
    }
    private fun TestScope.model(input: IncomingShare = IncomingShare(listOf(pdf))): ShareViewModel =
        ShareViewModel(settings, credentials, recording, store, temp.root,
            StandardTestDispatcher(testScheduler), this).apply { start(input) }

    @Test fun namedTimelineRequiresExplicitChoiceAndSendAndUsesReviewedBytesOnce() = runTest {
        val model = model(IncomingShare(listOf(pdf, photo)))
        runCurrent()
        val review = model.state.value as ShareState.Review
        assertEquals(listOf(home, work), review.timelines)
        assertEquals(listOf("receipt.pdf · 9 B", "lake.jpg · 3 B"), review.files)
        assertNull(review.target)
        model.choose(agent.id); model.send(); runCurrent()
        model.choose(work.id); runCurrent()
        assertTrue(writes.isEmpty())
        val original = bytes.toMap()
        bytes.clear()
        action = { assertArrayEquals(original[it.uri], it.open(store).use { stream -> stream.readBytes() }) }
        model.send(); model.send(); runCurrent()
        assertEquals(listOf(pdf, photo), writes.map { it.uri })
        assertNotNull(batches.first())
        assertEquals(1, batches.distinct().size)
        val result = model.state.value as ShareState.Result
        assertTrue(result.sent && result.message.contains("1 photo sent as a file"))
        writes.forEach { assertThrows(ClosedChannelException::class.java) { it.open(store) } }
        assertTrue(temp.root.listFiles()!!.isEmpty())
    }

    @Test fun theOnlyTimelineReceivesTheShareOnceWithoutAChoice() = runTest {
        peer.timelinesResult = { listOf(work, agent) }
        val model = model(); runCurrent()
        val result = model.state.value as ShareState.Result
        assertTrue(result.sent && result.closes)
        assertEquals("Sent to Work.", result.message)
        model.send(); runCurrent()
        assertEquals(listOf(pdf), writes.map { it.uri })
    }

    @Test fun theOnlyTimelineReceivesNothingBeforeUnlock() = runTest {
        settings.lockRecord = OpeningPassword.create("local")
        peer.timelinesResult = { listOf(work, agent) }
        val model = model(); runCurrent()
        model.unlock("wrong"); runCurrent()
        assertTrue(writes.isEmpty())
        model.unlock("local"); runCurrent()
        assertTrue((model.state.value as ShareState.Result).sent)
        assertEquals(1, writes.size)
    }

    @Test fun aNoticeAfterADirectSendStaysOpen() = runTest {
        peer.timelinesResult = { listOf(work, agent) }
        val model = model(IncomingShare(listOf(photo))); runCurrent()
        val result = model.state.value as ShareState.Result
        assertTrue(result.sent && result.message.contains("1 photo sent as a file"))
        assertFalse(result.closes)
    }

    @Test fun largeSelectionUsesMultipleDownloadableGroupsWithOneConfirmation() = runTest {
        val limit = TimelineJson.MAX_GROUP_FILES
        val model = model(IncomingShare(List(limit + 2) { pdf })); runCurrent()
        assertEquals(limit + 2, (model.state.value as ShareState.Review).files.size)
        assertTrue(writes.isEmpty())
        model.choose(work.id); model.send(); runCurrent()
        assertTrue((model.state.value as ShareState.Result).sent)
        assertEquals(listOf(limit, 2), batches.groupingBy { it }.eachCount().values.toList())
        assertFalse(batches.contains(null))
    }

    @Test fun longShareBecomesOneReviewedUtf8FileWithTheOriginalBytes() = runTest {
        val text = "é".repeat(32_769)
        val model = model(IncomingShare(text = text)); runCurrent()
        val review = model.state.value as ShareState.Review
        assertNull(review.text)
        assertNull(review.target)
        assertTrue(review.files.single().startsWith("Shared text.txt"))
        assertTrue(writes.isEmpty())
        model.choose(work.id); model.send(); runCurrent()
        assertTrue((model.state.value as ShareState.Result).sent)
        assertEquals("text/plain", writes.single().mediaType)
        assertArrayEquals(text.toByteArray(), writes.single().open(store).use { it.readBytes() })
    }

    @Test fun generatedTextFileStillHonorsTheServerLimit() = runTest {
        peer.sessionInfoResult = { SessionInfo(peer.sessionResult(), maxFileBytes = 1024) }
        val model = model(IncomingShare(text = "x".repeat(65_537))); runCurrent()
        assertTrue((model.state.value as ShareState.Result).message.contains("limit"))
        assertTrue(writes.isEmpty())
    }

    @Test fun textShareDoesNotSendUntilConfirmed() = runTest {
        val sent = mutableListOf<String>()
        peer.sendTextResult = { text ->
            sent += text
            FerryMessage.Text("1".repeat(32), 1, "Android", DeviceKind.ANDROID, "2026-12-22T12:00:00Z", text)
        }
        val model = model(IncomingShare(text = "https://example.org/read")); runCurrent()
        model.choose(home.id); runCurrent()
        assertTrue(sent.isEmpty())
        model.send(); runCurrent()
        assertEquals(listOf("https://example.org/read"), sent)
        assertTrue((model.state.value as ShareState.Result).sent)
    }

    @Test fun lockBlocksCatalogAndFileReadsUntilVerified() = runTest {
        settings.lockRecord = OpeningPassword.create("local")
        var reads = 0
        peer.timelinesResult = { reads++; listOf(home, work) }
        val model = model()
        model.unlock("wrong"); runCurrent()
        assertNotNull((model.state.value as ShareState.Locked).error)
        assertEquals(0, reads)
        model.unlock("local"); runCurrent()
        assertEquals(1, reads)
        model.choose(work.id)
        settings.lockRecord = "changed"
        model.send(); runCurrent()
        assertTrue(writes.isEmpty())
        assertFalse((model.state.value as ShareState.Result).sent)
    }

    @Test fun noConnectionAndReplacedCredentialCannotSend() = runTest {
        credentials.remove(origin)
        val missing = model(); runCurrent()
        assertTrue((missing.state.value as ShareState.Result).message.contains("connect"))
        credentials.save(origin, "saved")
        val review = model(); runCurrent()
        review.choose(work.id)
        credentials.save(origin, "other")
        review.send(); runCurrent()
        assertFalse((review.state.value as ShareState.Result).sent)
        assertTrue(writes.isEmpty())
    }

    @Test fun changedDestinationNeverFallsBackToDefault() = runTest {
        val model = model(); runCurrent()
        model.choose(work.id)
        peer.timelinesResult = { listOf(home, work.copy(name = "Renamed")) }
        model.send(); runCurrent()
        assertFalse((model.state.value as ShareState.Result).sent)
        assertTrue(writes.isEmpty())
    }

    @Test fun oversizedUnknownLengthOrMissingFileRejectsWholeShare() = runTest {
        peer.sessionInfoResult = { SessionInfo(peer.sessionResult(), maxFileBytes = 4) }
        val model = model(IncomingShare(listOf(photo, pdf))); runCurrent()
        assertTrue((model.state.value as ShareState.Result).message.contains("limit"))
        assertTrue(temp.root.listFiles()!!.isEmpty())
        bytes.clear()
        val missing = model(); runCurrent()
        assertFalse((missing.state.value as ShareState.Result).sent)
        assertTrue(writes.isEmpty())
    }

    @Test fun partialFailureReportsConfirmedCountAndNeverReplays() = runTest {
        val model = model(IncomingShare(listOf(pdf, photo))); runCurrent()
        action = { if (it.uri == photo) throw IOException("lost response") }
        model.choose(work.id); model.send(); runCurrent()
        val result = model.state.value as ShareState.Result
        assertTrue(!result.sent && result.message.contains("1 confirmed") && result.message.contains("may have arrived"))
        model.send(); runCurrent()
        assertEquals(2, writes.size)
    }

    @Test fun repeatedReceiptForEqualSizeFilesCannotConfirmAnotherUpload() = runTest {
        bytes[pdf] = "PDF".toByteArray() // Matches the length of the photo, but not its contents.
        receiptId = { "f".repeat(32) }
        val model = model(IncomingShare(listOf(pdf, photo, pdf))); runCurrent()
        model.choose(work.id); model.send(); runCurrent()
        val result = model.state.value as ShareState.Result
        assertTrue(!result.sent && result.message.contains("1 confirmed") && result.message.contains("may have arrived"))
        assertFalse(result.message.contains("photo sent as a file"))
        model.send(); runCurrent()
        assertEquals(listOf(pdf, photo), writes.map { it.uri })
    }

    @Test fun serverRejectionStopsTheBatchAndKeepsConfirmedPhotoNotice() = runTest {
        val model = model(IncomingShare(listOf(photo, pdf, photo))); runCurrent()
        action = { if (it.uri == pdf) throw FerryApiException(413, "payload_too_large", "New server limit") }
        model.choose(work.id); model.send(); runCurrent()
        val result = model.state.value as ShareState.Result
        assertFalse(result.sent)
        assertTrue(result.message.contains("1 confirmed") && result.message.contains("too large"))
        assertTrue(result.message.contains("1 photo sent as a file"))
        assertFalse(result.message.contains("may have arrived"))
        assertEquals(listOf(photo, pdf), writes.map { it.uri })
    }

    @Test fun serverErrorAfterUploadIsStillUncertain() = runTest {
        val model = model(IncomingShare(listOf(photo, pdf))); runCurrent()
        action = { throw FerryApiException(500, "internal_error", "No receipt") }
        model.choose(work.id); model.send(); runCurrent()
        val result = model.state.value as ShareState.Result
        assertTrue(!result.sent && result.message.contains("0 confirmed") && result.message.contains("may have arrived"))
        assertFalse(result.message.contains("photo sent as a file"))
        assertEquals(photo, writes.single().uri)
    }

    @Test fun cancelStopsFollowingUploadsAndReleasesTheSnapshot() = runTest {
        val blocker = CompletableDeferred<Unit>()
        action = { blocker.await() }
        val model = model(IncomingShare(listOf(pdf, photo))); runCurrent()
        model.choose(work.id); model.send(); runCurrent()
        model.cancel(); blocker.complete(Unit); runCurrent()
        assertTrue((model.state.value as ShareState.Result).message.contains("may have arrived"))
        assertEquals(pdf, writes.single().uri)
        assertThrows(ClosedChannelException::class.java) { writes.single().open(store) }
    }

    @Test fun defaultExpiryIsReviewedAndMissingAcknowledgementStopsTheBatch() = runTest {
        settings.display = settings.display.copy(defaultExpiry = 3600)
        val model = model(IncomingShare(listOf(pdf, photo))); runCurrent()
        assertEquals(3600L, (model.state.value as ShareState.Review).expiresIn)
        model.choose(work.id); model.send(); runCurrent()
        assertEquals(1, writes.size)
        assertTrue((model.state.value as ShareState.Result).message.contains("did not apply expiry"))
    }

    @Test fun cancelledPreparationCannotPublishAReview() = runTest {
        val gate = CompletableDeferred<List<TimelineInfo>>()
        peer.timelinesResult = { gate.await() }
        val model = model(); runCurrent()
        model.cancel(); gate.complete(listOf(work)); runCurrent()
        assertFalse(model.state.value is ShareState.Review)
        assertTrue(writes.isEmpty())
    }
}
