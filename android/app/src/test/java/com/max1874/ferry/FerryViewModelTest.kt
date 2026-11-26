package com.max1874.ferry

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.nio.channels.ClosedChannelException
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FerryViewModelTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun staleJoinCannotReconnectAfterAddressChanges() = runTest {
        val pending = CompletableDeferred<AccessClaim>()
        val service = FakeService().apply { joinResult = { pending.await() } }
        val model = model(service, this)
        model.updateServerAddress("http://10.0.0.2:42817")
        model.updateDeviceName("Pixel")
        model.connect()
        runCurrent()

        model.updateServerAddress("http://10.0.0.3:42817")
        pending.complete(AccessClaim(device(), "token"))
        runCurrent()

        assertEquals(ConnectionPhase.SETUP, model.state.value.phase)
        assertEquals("http://10.0.0.3:42817", model.state.value.serverAddress)
        assertNull(model.state.value.currentDevice)
    }

    @Test fun authenticatedUnauthorizedResponseRevokesOnlyThatOrigin() = runTest {
        val credentials = MemoryCredentials().apply { values["http://10.0.0.2:42817"] = "expired" }
        val settings = MemorySettings("http://10.0.0.2:42817", "Pixel")
        val service = FakeService().apply {
            sessionResult = { throw FerryApiException(401, "invalid_token", "expired") }
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val model = FerryViewModel(
            service, credentials, settings, MemoryContentStore(), "Android", this, dispatcher,
        )

        model.start()
        runCurrent()

        assertEquals(ConnectionPhase.SETUP, model.state.value.phase)
        assertEquals("This device is no longer connected.", model.state.value.statusMessage)
        assertNull(credentials.values["http://10.0.0.2:42817"])
    }

    @Test fun authenticatedUnauthorizedReportsCredentialCleanupFailure() = runTest {
        val credentials = MemoryCredentials().apply {
            values["http://10.0.0.2:42817"] = "expired"
            removeError = IllegalStateException("storage unavailable")
        }
        val service = FakeService().apply {
            sessionResult = { throw FerryApiException(401, "invalid_token", "expired") }
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val model = FerryViewModel(
            service, credentials, MemorySettings("http://10.0.0.2:42817", "Pixel"),
            MemoryContentStore(), "Android", this, dispatcher,
        )

        model.start()
        runCurrent()

        assertEquals(ConnectionPhase.SETUP, model.state.value.phase)
        assertEquals(
            "This device is no longer connected. Its saved credential could not be removed: storage unavailable",
            model.state.value.statusMessage,
        )
    }

    @Test fun authenticatedUnauthorizedReportsDestinationCleanupFailure() = runTest {
        val credentials = MemoryCredentials().apply { values["http://10.0.0.2:42817"] = "expired" }
        val service = FakeService().apply {
            sessionResult = {
                throw FerryApiException(401, "invalid_token", "expired", cleanupFailed = true)
            }
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val model = FerryViewModel(
            service, credentials, MemorySettings("http://10.0.0.2:42817", "Pixel"),
            MemoryContentStore(), "Android", this, dispatcher,
        )

        model.start()
        runCurrent()

        assertEquals(
            "This device is no longer connected. The incomplete destination file could not be removed.",
            model.state.value.statusMessage,
        )
    }

    @Test fun localSendDoesNotAdvanceTheServerPollCursor() = runTest {
        val service = FakeService().apply {
            joinResult = { AccessClaim(device(), "token") }
            sendTextResult = {
                FerryMessage.Text(
                    "00000000000000000000000000000003", 3, "Pixel", DeviceKind.ANDROID,
                    "2026-08-30T10:00:03Z", it,
                )
            }
        }
        val model = model(service, this)
        model.updateServerAddress("http://10.0.0.2:42817")
        model.updateDeviceName("Pixel")
        model.connect()
        runCurrent()
        model.updateDraft("mine")
        model.send()
        runCurrent()
        advanceTimeBy(2_000)
        runCurrent()

        assertEquals(0, service.messageCursors.last())
        model.disconnect()
    }

    @Test fun laterFileSelectionWinsEvenWhenTheFirstLookupFinishesLast() = runTest {
        val first = CompletableDeferred<SelectedContent>()
        val second = CompletableDeferred<SelectedContent>()
        val content = DeferredContentStore(mapOf("first" to first, "second" to second))
        val model = model(FakeService(), this, content)
        model.selectContent("first")
        model.selectContent("second")
        runCurrent()

        second.complete(SelectedContent("second", "second.txt", "text/plain", 2))
        runCurrent()
        first.complete(SelectedContent("first", "first.txt", "text/plain", 1))
        runCurrent()

        assertEquals("second", model.state.value.selectedFile?.uri)
    }

    @Test fun dropStagesUnderGrantButOnlyExplicitSendUploadsAndFailureRetainsSnapshot() = runTest {
        var releases = 0
        var opens = 0
        val content = object : ContentStore by MemoryContentStore() {
            override suspend fun describe(uri: String) = SelectedContent(uri, "sample.txt", "text/plain", null)
            override fun open(uri: String): ByteArrayInputStream {
                assertEquals(0, releases)
                opens++
                return "payload".byteInputStream()
            }
        }
        val uploads = mutableListOf<String>()
        val service = FakeService().apply {
            joinResult = { AccessClaim(device(), "token") }
            sendFileResult = { file ->
                uploads += file.open(content).bufferedReader().use { it.readText() }
                if (uploads.size == 1) throw FerryProtocolException("offline")
                textMessage(1)
            }
        }
        val model = model(service, this, content)
        model.updateServerAddress("http://10.0.0.2:42817")
        model.connect()
        runCurrent()
        model.updateDraft("keep my draft")
        val uri = "content://documents/1"
        assertTrue(model.dropContent(uri, temp.root) { Closeable { releases++ } })
        assertTrue(!model.dropContent(uri, temp.root) { error("must not acquire another grant") })
        model.send() // Preparing is not ready to send, even with a draft.
        runCurrent()
        assertEquals(1, releases)
        assertEquals(1, opens)
        assertTrue(uploads.isEmpty())
        val staged = model.state.value.selectedFile!!
        assertEquals(7L, staged.size)
        assertNull(staged.bytes)
        assertTrue(!model.dropContent(uri, temp.root) { error("must not replace a ready selection") })
        model.send()
        runCurrent()
        assertEquals(staged, model.state.value.selectedFile)
        assertEquals("offline", model.state.value.sendError)
        model.send()
        runCurrent()
        assertEquals(listOf("payload", "payload"), uploads)
        assertEquals(1, opens)
        assertEquals("keep my draft", model.state.value.draft)
        assertNull(model.state.value.selectedFile)
        assertTrue(runCatching { staged.open(content) }.exceptionOrNull() is ClosedChannelException)
        model.disconnect()
    }

    @Test fun interruptedPreparationReleasesGrantImmediatelyAndCannotReplaceTheNextSelection() = runTest {
        val late = CompletableDeferred<SelectedContent>()
        val uri = "content://documents/1"
        val content = DeferredContentStore(mapOf(uri to late))
        val model = model(FakeService().apply { joinResult = { AccessClaim(device(), "token") } }, this, content)
        model.updateServerAddress("http://10.0.0.2:42817")
        model.connect()
        runCurrent()
        var releases = 0
        assertTrue(model.dropContent(uri, temp.root) { Closeable { releases++ } })
        runCurrent()
        model.cancelPendingDrop() // Activity stopped/destroyed while the provider was still being queried.
        assertEquals(1, releases)
        assertTrue(!model.state.value.preparingFile)
        assertNull(model.state.value.selectedFile)
        assertTrue(!model.dropContent(uri, temp.root) { null })
        assertTrue(model.state.value.sendError!!.contains("permission"))
        model.selectContent(uri)
        assertTrue(!model.dropContent(uri, temp.root) { error("picker lookup owns the slot") })
        late.complete(SelectedContent(uri, "picked.txt", "text/plain", 0))
        runCurrent()
        assertEquals("picked.txt", model.state.value.selectedFile?.name)
        assertEquals(1, releases)
        model.disconnect()
    }

    @Test fun removingOrDisconnectingClosesTheReadyDiskSnapshot() = runTest {
        val content = MemoryContentStore()
        val model = model(FakeService().apply { joinResult = { AccessClaim(device(), "token") } }, this, content)
        model.updateServerAddress("http://10.0.0.2:42817")
        model.connect()
        runCurrent()
        for (disconnect in listOf(false, true)) {
            assertTrue(model.dropContent("content://documents/1", temp.root) { Closeable {} })
            runCurrent()
            val staged = model.state.value.selectedFile!!
            if (disconnect) model.disconnect() else model.clearSelectedFile()
            assertNull(model.state.value.selectedFile)
            assertTrue(runCatching { staged.open(content) }.exceptionOrNull() is ClosedChannelException)
        }
    }

    @Test fun storedSessionRetriesAfterATemporaryFailure() = runTest {
        var attempts = 0
        val service = FakeService().apply {
            sessionResult = {
                attempts++
                if (attempts == 1) throw FerryApiException(503, "unavailable", "offline")
                device()
            }
        }
        val credentials = MemoryCredentials().apply { values["http://10.0.0.2:42817"] = "token" }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val model = FerryViewModel(
            service, credentials, MemorySettings("http://10.0.0.2:42817", "Pixel"),
            MemoryContentStore(), "Android", this, dispatcher,
        )
        model.start()
        runCurrent()
        assertEquals(ConnectionPhase.OFFLINE, model.state.value.phase)

        advanceTimeBy(2_000)
        runCurrent()

        assertEquals(2, attempts)
        assertEquals(ConnectionPhase.CONNECTED, model.state.value.phase)
        assertEquals("Pixel", model.state.value.currentDevice?.name)
        model.disconnect()
    }

    @Test fun downloadWithoutARestoredSessionDeletesTheEmptyDestination() = runTest {
        val content = MemoryContentStore()
        val model = model(FakeService(), this, content)
        model.download(
            FerryFile("file.txt", "text/plain", 1, "/api/v1/files/0123456789abcdef0123456789abcdef"),
            "0123456789abcdef0123456789abcdef",
            "destination",
        )

        assertEquals(listOf("destination"), content.deleted)
        assertEquals("Reconnect to Ferry, then try saving the file again.", model.state.value.sendError)
    }

    @Test fun disconnectReportsWhenTheSavedCredentialCannotBeRemoved() = runTest {
        val credentials = MemoryCredentials().apply { removeError = IllegalStateException("storage unavailable") }
        val service = FakeService().apply { joinResult = { AccessClaim(device(), "token") } }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val model = FerryViewModel(
            service, credentials, MemorySettings(), MemoryContentStore(), "Android", this, dispatcher,
        )
        model.updateServerAddress("http://10.0.0.2:42817")
        model.updateDeviceName("Pixel")
        model.connect()
        runCurrent()

        model.disconnect()

        assertEquals(ConnectionPhase.SETUP, model.state.value.phase)
        assertEquals(
            "Disconnected for now, but the saved credential could not be removed: storage unavailable",
            model.state.value.statusMessage,
        )
    }

    @Test fun userDownloadContinuesWhileTheActivityIsTemporarilyStopped() = runTest {
        val pending = CompletableDeferred<Unit>()
        val service = FakeService().apply {
            joinResult = { AccessClaim(device(), "token") }
            downloadResult = { pending.await() }
        }
        val model = model(service, this)
        model.updateServerAddress("http://10.0.0.2:42817")
        model.updateDeviceName("Pixel")
        model.connect()
        runCurrent()
        val file = FerryFile("file.txt", "text/plain", 1, "/api/v1/files/0123456789abcdef0123456789abcdef")
        model.download(file, "0123456789abcdef0123456789abcdef", "destination")
        runCurrent()

        model.setActive(false)
        pending.complete(Unit)
        runCurrent()

        assertEquals("Saved file.txt", model.state.value.statusMessage)
        model.disconnect()
    }

    // BitmapFactory returns the default null under unitTests.isReturnDefaultValues,
    // so a real decode cannot be proven here. These cover what does not depend on
    // it: the fetch is attempted once, the result is recorded either way, and a
    // response that outlives its session is dropped.
    @Test fun aFailedImageFetchIsRecordedSoTheRowStopsRetrying() = runTest {
        val service = FakeService().apply {
            joinResult = { AccessClaim(device(), "token") }
            attachmentResult = { throw FerryProtocolException("no bytes") }
        }
        val model = model(service, this)
        model.updateServerAddress("http://10.0.0.2:42817")
        model.connect()
        runCurrent()

        model.loadImage(imageMessage())
        runCurrent()
        assertEquals(1, service.attachmentCalls)
        assertTrue(model.state.value.images.containsKey("m1"))
        assertNull(model.state.value.images["m1"])

        model.loadImage(imageMessage())
        runCurrent()
        assertEquals(1, service.attachmentCalls)
        model.disconnect()
    }

    @Test fun anImageArrivingAfterDisconnectDoesNotEnterTheNewTimeline() = runTest {
        val pending = CompletableDeferred<ByteArray>()
        val service = FakeService().apply {
            joinResult = { AccessClaim(device(), "token") }
            attachmentResult = { pending.await() }
        }
        val model = model(service, this)
        model.updateServerAddress("http://10.0.0.2:42817")
        model.connect()
        runCurrent()

        model.loadImage(imageMessage())
        runCurrent()
        model.disconnect()
        pending.complete(ByteArray(4))
        runCurrent()

        assertTrue(model.state.value.images.isEmpty())
    }

    @Test fun oversizedImagesUseSaveableFileCardsWithoutFetchingPreviewBytes() = runTest {
        val service = FakeService().apply { joinResult = { AccessClaim(device(), "token") } }
        val model = model(service, this)
        model.updateServerAddress("http://10.0.0.2:42817")
        model.connect()
        runCurrent()
        val image = imageMessage()
        assertTrue(image.file.copy(size = FerryFile.MAX_INLINE_IMAGE_BYTES).canPreviewInline)
        for (size in listOf(FerryFile.MAX_INLINE_IMAGE_BYTES + 1, 512L shl 20)) {
            val large = image.copy(file = image.file.copy(size = size))
            assertTrue(!large.file.canPreviewInline) // The row takes the normal FileCard/Save branch.
            model.loadImage(large)
        }
        runCurrent()
        assertEquals(0, service.attachmentCalls)
        assertTrue(model.state.value.images.isEmpty())
        model.disconnect()
    }

    @Test fun smallCompressedInputsCannotRequestHugeDecodedBitmaps() {
        assertEquals(1, previewSampleSize(640, 480))
        assertEquals(4, previewSampleSize(4032, 3024))
        assertNull(previewSampleSize(100_000, 100_000))
        assertNull(previewSampleSize(-1, -1))
    }

    @Test fun aNonImageAttachmentIsNeverFetchedForDisplay() = runTest {
        val service = FakeService().apply { joinResult = { AccessClaim(device(), "token") } }
        val model = model(service, this)
        model.updateServerAddress("http://10.0.0.2:42817")
        model.connect()
        runCurrent()

        model.loadImage(
            FerryMessage.File(
                "m2", 2, "Pixel", DeviceKind.ANDROID, "2026-08-30T10:00:00Z",
                FerryFile("notes.txt", "text/plain", 4, "/api/v1/files/m2"),
            ),
        )
        runCurrent()

        assertEquals(0, service.attachmentCalls)
        assertTrue(model.state.value.images.isEmpty())
        model.disconnect()
    }

    @Test fun recallSelectionAndConfirmationCanBothBeCancelledWithoutDeletingAnything() = runTest {
        val service = FakeService()
        val model = connectedTimeline(service, imageMessage(), textMessage(2))
        model.startRecallSelection()
        model.toggleRecallSelection("missing")
        model.toggleRecallSelection("m2")
        model.toggleRecallSelection("m2")
        model.requestBulkRecall()
        assertEquals(BulkRecallPhase.SELECTING, model.state.value.bulkRecall?.phase)
        model.toggleRecallSelection("m1")
        model.toggleRecallSelection("m2")
        model.requestBulkRecall()
        model.toggleRecallSelection("m1") // Cannot change the confirmed scope behind the dialog.
        assertEquals(BulkRecallPhase.CONFIRMING, model.state.value.bulkRecall?.phase)
        model.cancelBulkRecall()
        model.confirmBulkRecall() // Stale confirm callback.
        assertEquals(setOf("m1", "m2"), model.state.value.bulkRecall?.selectedIds)
        model.cancelBulkRecall()
        runCurrent()
        assertNull(model.state.value.bulkRecall)
        assertTrue(service.retractCalls.isEmpty())
        assertEquals(listOf("m1", "m2"), model.state.value.messages.map { it.id })
        model.disconnect()
    }

    @Test fun partialRecallKeepsOnlyFailedRowsSelectedAndRetriesOnlyThoseIds() = runTest {
        val service = FakeService().apply {
            retractResult = { if (it == "m2") throw FerryApiException(503, "unavailable", "Disk unavailable") }
            attachmentResult = { throw FerryProtocolException("no thumbnail") }
        }
        val image = imageMessage()
        val model = connectedTimeline(service, image, textMessage(2), textMessage(3), textMessage(4))
        model.loadImage(image)
        runCurrent()
        assertTrue(model.state.value.images.containsKey("m1"))
        model.startRecallSelection()
        listOf("m1", "m2", "m3").forEach(model::toggleRecallSelection)
        model.requestBulkRecall()
        model.confirmBulkRecall()
        model.confirmBulkRecall()
        model.toggleRecallSelection("m4")
        runCurrent()

        assertEquals(listOf("m1", "m2", "m3"), service.retractCalls)
        val partial = model.state.value
        assertEquals(listOf("m2", "m4"), partial.messages.map { it.id })
        assertTrue(partial.images.isEmpty())
        assertEquals(BulkRecall(setOf("m2"), attemptSize = 3, failures = mapOf("m2" to "Disk unavailable")), partial.bulkRecall)

        service.retractResult = {}
        model.requestBulkRecall()
        model.confirmBulkRecall()
        runCurrent()
        assertEquals(listOf("m1", "m2", "m3", "m2"), service.retractCalls)
        assertEquals(listOf("m4"), model.state.value.messages.map { it.id })
        assertNull(model.state.value.bulkRecall)
        model.disconnect()
    }

    @Test fun stopFinishesTheInFlightDeleteAndLeavesTheRestForExplicitRetry() = runTest {
        val inFlight = CompletableDeferred<Unit>()
        val service = FakeService().apply { retractResult = { if (it == "m2") inFlight.await() } }
        val model = connectedTimeline(service, imageMessage(), textMessage(2), textMessage(3))
        model.startRecallSelection()
        listOf("m1", "m2", "m3").forEach(model::toggleRecallSelection)
        model.requestBulkRecall()
        model.confirmBulkRecall()
        runCurrent()
        model.cancelBulkRecall()
        assertEquals(BulkRecallPhase.STOPPING, model.state.value.bulkRecall?.phase)
        inFlight.complete(Unit)
        runCurrent()
        assertEquals(listOf("m1", "m2"), service.retractCalls)
        assertEquals(listOf("m3"), model.state.value.messages.map { it.id })
        assertEquals(BulkRecall(setOf("m3"), attemptSize = 3), model.state.value.bulkRecall)
        model.requestBulkRecall()
        model.confirmBulkRecall()
        runCurrent()
        assertEquals(listOf("m1", "m2", "m3"), service.retractCalls)
        assertTrue(model.state.value.messages.isEmpty())
        assertNull(model.state.value.bulkRecall)
        model.disconnect()
    }

    @Test fun remoteRetractionsPruneConfirmationAndQueueAndStalePagesCannotRestoreThem() = runTest {
        val inFlight = CompletableDeferred<Unit>()
        val service = FakeService().apply { retractResult = { inFlight.await() } }
        val model = connectedTimeline(service, imageMessage(), textMessage(2), textMessage(3))
        model.startRecallSelection()
        listOf("m1", "m2", "m3").forEach(model::toggleRecallSelection)
        model.requestBulkRecall()
        service.messagesResult = { after, _ -> MessagesPage(listOf(imageMessage()), after, listOf("m1"), 1) }
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(setOf("m2", "m3"), model.state.value.bulkRecall?.selectedIds)
        model.confirmBulkRecall()
        runCurrent()
        service.messagesResult = { after, _ -> MessagesPage(listOf(textMessage(3)), after, listOf("m3"), 2) }
        advanceTimeBy(2_000)
        runCurrent()
        inFlight.complete(Unit)
        runCurrent()
        assertEquals(listOf("m2"), service.retractCalls)
        assertTrue(model.state.value.messages.isEmpty())
        assertNull(model.state.value.bulkRecall)
        model.disconnect()
    }

    @Test fun disconnectStopsTheQueueAndALateDeleteCannotChangeTheNewSession() = runTest {
        lateinit var lateDelete: Continuation<Unit>
        val service = FakeService().apply { retractResult = { suspendCoroutine<Unit> { lateDelete = it } } }
        val model = connectedTimeline(service, imageMessage(), textMessage(2))
        model.startRecallSelection()
        model.toggleRecallSelection("m1")
        model.toggleRecallSelection("m2")
        model.requestBulkRecall()
        model.confirmBulkRecall()
        runCurrent()
        model.disconnect()
        model.connect()
        runCurrent()
        model.startRecallSelection()
        model.toggleRecallSelection("m2")
        lateDelete.resume(Unit)
        runCurrent()
        assertEquals(listOf("m1"), service.retractCalls)
        assertEquals(listOf("m1", "m2"), model.state.value.messages.map { it.id })
        assertEquals(BulkRecall(setOf("m2")), model.state.value.bulkRecall)
        model.disconnect()
    }

    @Test fun revokedCredentialStopsBulkRecallRatherThanOfferingARetryInTheOldSession() = runTest {
        val service = FakeService().apply { retractResult = { throw FerryApiException(401, "invalid_token", "expired") } }
        val model = connectedTimeline(service, imageMessage(), textMessage(2))
        model.startRecallSelection()
        model.toggleRecallSelection("m1")
        model.toggleRecallSelection("m2")
        model.requestBulkRecall()
        model.confirmBulkRecall()
        runCurrent()
        assertEquals(listOf("m1"), service.retractCalls)
        assertEquals(ConnectionPhase.SETUP, model.state.value.phase)
        assertTrue(model.state.value.messages.isEmpty())
        assertNull(model.state.value.bulkRecall)
    }

    private fun TestScope.connectedTimeline(service: FakeService, vararg rows: FerryMessage): FerryViewModel {
        service.joinResult = { AccessClaim(device(), "token") }
        service.messagesResult = { after, retraction ->
            val page = rows.filter { it.sequence > after }.take(FerryJson.MESSAGE_PAGE_LIMIT)
            MessagesPage(page, page.lastOrNull()?.sequence ?: after, nextRetractionCursor = retraction)
        }
        val model = model(service, this)
        model.updateServerAddress("http://10.0.0.2:42817")
        model.connect()
        runCurrent()
        return model
    }

    private fun textMessage(n: Int) = FerryMessage.Text(
        "m$n", n.toLong(), "Browser", DeviceKind.BROWSER, "2026-08-30T10:00:00Z", "Text $n", isCurrentDevice = true,
    )

    private fun imageMessage() = FerryMessage.File(
        "m1", 1, "Pixel", DeviceKind.ANDROID, "2026-08-30T10:00:00Z",
        FerryFile("shot.png", "image/png", 4, "/api/v1/files/m1"),
    )

    private fun model(
        service: FerryService,
        scope: TestScope,
        contentStore: ContentStore = MemoryContentStore(),
    ): FerryViewModel {
        val dispatcher = StandardTestDispatcher(scope.testScheduler)
        return FerryViewModel(
            service, MemoryCredentials(), MemorySettings(), contentStore, "Android", scope, dispatcher,
        )
    }

    private fun device() = FerryDevice(
        "0123456789abcdef0123456789abcdef", "Pixel", DeviceKind.ANDROID, "2026-08-30T10:00:00Z",
    )

    private class FakeService : FerryService {
        var joinResult: suspend () -> AccessClaim = { error("unexpected join") }
        var sessionResult: suspend () -> FerryDevice = { error("unexpected session") }
        var sendTextResult: suspend (String) -> FerryMessage = { error("unexpected send") }
        var sendFileResult: suspend (SelectedContent) -> FerryMessage = { error("unexpected file send") }
        var downloadResult: suspend () -> Unit = { }
        var attachmentResult: suspend () -> ByteArray = { error("unexpected attachment") }
        var attachmentCalls = 0
        val messageCursors = mutableListOf<Long>()
        var messagesResult: suspend (Long, Long) -> MessagesPage = { after, retraction ->
            MessagesPage(emptyList(), after, nextRetractionCursor = retraction)
        }
        val retractCalls = mutableListOf<String>()
        var retractResult: suspend (String) -> Unit = { error("unexpected recall") }
        override suspend fun join(endpoint: ServerEndpoint, deviceName: String, password: String) = joinResult()
        override suspend fun session(endpoint: ServerEndpoint, token: String) = sessionResult()
        override suspend fun messages(endpoint: ServerEndpoint, token: String, after: Long, afterRetraction: Long): MessagesPage {
            messageCursors += after
            return messagesResult(after, afterRetraction)
        }
        override suspend fun retract(endpoint: ServerEndpoint, token: String, id: String) {
            retractCalls += id
            retractResult(id)
        }
        override suspend fun sendText(endpoint: ServerEndpoint, token: String, text: String) = sendTextResult(text)
        override suspend fun sendFile(endpoint: ServerEndpoint, token: String, file: SelectedContent) = sendFileResult(file)
        override suspend fun download(endpoint: ServerEndpoint, token: String, file: FerryFile, destinationUri: String) =
            downloadResult()
        override suspend fun attachment(endpoint: ServerEndpoint, token: String, file: FerryFile): ByteArray {
            attachmentCalls++
            return attachmentResult()
        }
    }

    private class MemoryCredentials : CredentialStore {
        val values = mutableMapOf<String, String>()
        var removeError: Exception? = null
        override fun token(origin: String) = values[origin]
        override fun save(origin: String, token: String) { values[origin] = token }
        override fun remove(origin: String) {
            removeError?.let { throw it }
            values.remove(origin)
        }
    }

    private class MemorySettings(
        override var origin: String? = null,
        override var deviceName: String? = null,
    ) : SettingsStore

    private class MemoryContentStore : ContentStore {
        val deleted = mutableListOf<String>()
        override suspend fun describe(uri: String) = SelectedContent(uri, "file", "application/octet-stream", 0)
        override fun open(uri: String) = ByteArrayInputStream(ByteArray(0))
        override fun create(uri: String) = ByteArrayOutputStream()
        override fun delete(uri: String): Boolean { deleted += uri; return true }
    }

    private class DeferredContentStore(
        private val results: Map<String, CompletableDeferred<SelectedContent>>,
    ) : ContentStore {
        override suspend fun describe(uri: String) = results.getValue(uri).await()
        override fun open(uri: String) = ByteArrayInputStream(ByteArray(0))
        override fun create(uri: String) = ByteArrayOutputStream()
        override fun delete(uri: String) = true
    }
}
