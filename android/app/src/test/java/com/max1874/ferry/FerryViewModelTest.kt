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
import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test fun storageUsesOneReadBudgetAcrossHeaderMountsAndKeepsFailuresLocalToTheMeter() = runTest {
        val sample = ServerStorage(3, 8)
        val peer = FakeService().apply { storageResult = { sample } }
        val model = connectedTimeline(peer)
        advanceTimeBy(60_000); runCurrent(); assertEquals(0, peer.storageCalls)
        model.setStorageHeaderVisible(true); runCurrent(); assertEquals(sample, model.state.value.serverStorage)
        repeat(3) { model.setStorageHeaderVisible(false); model.setStorageHeaderVisible(true); runCurrent() }
        peer.storageResult = { throw FerryApiException(404, "not_found", "old server") }
        advanceTimeBy(59_999); runCurrent(); assertEquals(1, peer.storageCalls)
        advanceTimeBy(1); runCurrent(); assertEquals(2, peer.storageCalls); assertNull(model.state.value.serverStorage)
        assertEquals(ConnectionPhase.CONNECTED, model.state.value.phase); assertNull(model.state.value.statusMessage)
        peer.storageResult = { sample }; advanceTimeBy(60_000); runCurrent(); assertEquals(sample, model.state.value.serverStorage)
        peer.messagesResult = { _, _, _ -> error("offline") }; advanceTimeBy(2_000); runCurrent()
        assertEquals(ConnectionPhase.OFFLINE, model.state.value.phase); assertNull(model.state.value.serverStorage)
        advanceTimeBy(120_000); runCurrent(); assertEquals(3, peer.storageCalls)
        model.disconnect()
    }

    @Test fun storageNeverReadsBeforeJoinBehindCoveredChatDuringLockOrWhenDisabled() = runTest {
        val peer = FakeService().apply { joinResult = { AccessClaim(device(), "token") }; storageResult = { ServerStorage(1, 4) } }
        val model = model(peer, this)
        fun minute() { advanceTimeBy(60_000); runCurrent() }
        model.start(); model.setStorageHeaderVisible(true); minute(); assertEquals(0, peer.storageCalls)
        model.openSettings(); model.updateDisplay(DisplayOptions(showStorageIndicator = false, storageStyle = StorageStyle.Line)); model.closeSettings()
        model.updateServerAddress("http://ferry.local"); model.connect(); minute(); assertEquals(0, peer.storageCalls)
        model.openSettings(); model.updateDisplay(model.state.value.display.copy(showStorageIndicator = true)); minute()
        assertEquals(StorageStyle.Line, model.state.value.display.storageStyle); assertEquals(0, peer.storageCalls)
        model.changeLock("", "local"); runCurrent(); model.closeSettings(); model.openFavorites(); minute()
        model.closeFavorites(); model.openSearch(); minute(); model.closeSearch(); model.openExport(); minute()
        assertEquals(0, peer.storageCalls); model.closeExport(); model.setStorageHeaderVisible(true); runCurrent()
        assertEquals(1, peer.storageCalls); model.setActive(false); minute(); assertNull(model.state.value.serverStorage)
        model.setActive(true); minute(); assertTrue(model.state.value.locked); assertEquals(1, peer.storageCalls)
        model.unlock("local"); runCurrent(); assertEquals(2, peer.storageCalls); model.disconnect()
    }

    @Test fun canceledStorageResponseCannotPublishAfterPauseDisableOrRejoin() = runTest {
        lateinit var held: Continuation<ServerStorage>
        lateinit var request: kotlinx.coroutines.Job
        val peer = FakeService().apply { storageResult = {
            request = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]!!
            suspendCoroutine { held = it }
        } }
        val model = connectedTimeline(peer)
        model.setStorageHeaderVisible(true); runCurrent()
        model.setStorageHeaderVisible(false); assertTrue(request.isCancelled)
        model.setStorageHeaderVisible(true); held.resume(ServerStorage(2, 8)); runCurrent()
        assertNull(model.state.value.serverStorage); assertEquals(1, peer.storageCalls)
        advanceTimeBy(60_000); runCurrent(); val disabled = held
        model.openSettings(); model.updateDisplay(model.state.value.display.copy(showStorageIndicator = false)); model.closeSettings()
        assertTrue(request.isCancelled); advanceTimeBy(120_000); runCurrent(); assertEquals(2, peer.storageCalls)
        model.openSettings(); model.updateDisplay(model.state.value.display.copy(showStorageIndicator = true)); model.closeSettings()
        model.setStorageHeaderVisible(true); runCurrent(); disabled.resume(ServerStorage(0, 8)); runCurrent()
        assertNull(model.state.value.serverStorage); val oldServer = held
        model.disconnect(); assertTrue(request.isCancelled); peer.storageResult = { ServerStorage(7, 8) }
        model.updateServerAddress("https://second.local"); model.connect(); runCurrent()
        oldServer.resume(ServerStorage(0, 100)); runCurrent(); assertEquals(ServerStorage(7, 8), model.state.value.serverStorage)
        model.disconnect()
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

    @Test fun pickerAddsValidItemsInOrderAndReportsOversizeAndDirectoryWithoutDiscardingDraft() = runTest {
        val content = object : ContentStore by MemoryContentStore() {
            override suspend fun describe(uri: String) = SelectedContent(uri, uri,
                if (uri == "dir") "inode/directory" else "text/plain", if (uri == "big") FerryJson.MAX_FILE_BYTES + 1 else null)
        }
        val model = connectedComposer(content)
        model.updateDraft("keep me")
        model.pick("old")
        runCurrent()
        model.pick("a", "dir", "big", "b")
        runCurrent()
        model.pick() // Canceled picker.
        assertEquals(listOf("old", "a", "b"), model.state.value.files.map { it.file.uri })
        assertTrue(model.state.value.sendError!!.contains("big:"))
        assertTrue(model.state.value.sendError!!.contains("dir:"))
        assertEquals("keep me", model.state.value.draft)
        model.pick(*Array(MAX_QUEUED_FILES) { "over-cap" })
        assertTrue(model.state.value.sendError!!.contains("No files added"))
        assertEquals(3, model.state.value.files.size)
        val staleTicket = model.beginFilePick()
        model.disconnect()
        model.connect()
        runCurrent()
        model.finishFilePick(staleTicket, listOf("stale"))
        runCurrent()
        assertTrue(model.state.value.files.isEmpty())
        model.disconnect()
    }

    @Test fun multiDropUsesOneGrantAndRetriesOnlyUnacknowledgedQueueEntries() = runTest {
        var releases = 0
        var opens = 0
        val content = object : ContentStore by MemoryContentStore() {
            override suspend fun describe(uri: String) = SelectedContent(uri, "sample.txt", "text/plain", null)
            override suspend fun openForDrop(uri: String): ByteArrayInputStream {
                assertEquals(0, releases)
                opens++
                return uri.byteInputStream()
            }
        }
        val uploads = mutableListOf<String>()
        val service = FakeService().apply {
            joinResult = { AccessClaim(device(), "token") }
            sendFileResult = { file ->
                uploads += file.open(content).bufferedReader().use { it.readText() }
                if (uploads.size == 2) throw FerryProtocolException("offline")
                textMessage(uploads.size)
            }
        }
        val model = model(service, this, content)
        model.updateServerAddress("http://10.0.0.2:42817")
        model.connect()
        runCurrent()
        model.updateDraft("keep my draft")
        val uris = listOf("content://documents/1", "content://documents/2", "content://documents/3")
        assertTrue(model.dropContent(uris, temp.root) { Closeable { releases++ } })
        assertTrue(!model.dropContent(uris, temp.root) { error("must not acquire another grant") })
        model.send() // Preparing is not ready to send, even with a draft.
        runCurrent()
        assertEquals(1, releases)
        assertEquals(3, opens)
        assertTrue(uploads.isEmpty())
        val staged = model.state.value.files.map { it.file }
        assertEquals(uris, staged.map { it.uri })
        assertTrue(staged.all { it.bytes == null })
        model.send()
        runCurrent()
        assertEquals(staged.drop(1), model.state.value.files.map { it.file })
        assertEquals("offline", model.state.value.files.first().error)
        assertTrue(model.state.value.sendError!!.contains("1 of 3 sent"))
        assertTrue(runCatching { staged.first().open(content) }.exceptionOrNull() is ClosedChannelException)
        model.send()
        runCurrent()
        assertTrue(service.batches.first()!!.matches(Regex("[0-9a-f]{32}")))
        assertEquals(1, service.batches.distinct().size)
        assertEquals(listOf(uris[0], uris[1], uris[1], uris[2]), uploads)
        assertEquals(3, opens)
        assertEquals(3, model.state.value.messages.size)
        assertEquals("keep my draft", model.state.value.draft)
        assertTrue(model.state.value.files.isEmpty())
        assertTrue(staged.all { runCatching { it.open(content) }.exceptionOrNull() is ClosedChannelException })
        model.disconnect()
    }

    @Test fun interruptedPreparationReleasesGrantImmediatelyAndCannotReplaceTheNextSelection() = runTest {
        val late = CompletableDeferred<SelectedContent>()
        val uri = "content://documents/1"
        val prefix = "content://documents/already-ready"
        val content = DeferredContentStore(mapOf(uri to late, prefix to CompletableDeferred(SelectedContent(prefix, "ready", "text/plain", 0))))
        val model = model(FakeService().apply { joinResult = { AccessClaim(device(), "token") } }, this, content)
        model.updateServerAddress("http://10.0.0.2:42817")
        model.connect()
        runCurrent()
        var releases = 0
        assertTrue(model.dropContent(listOf(prefix, uri), temp.root) { Closeable { releases++ } })
        runCurrent()
        model.cancelPendingDrop() // Activity stopped/destroyed while the provider was still being queried.
        assertEquals(1, releases)
        assertTrue(!model.state.value.preparingFile)
        assertEquals(prefix, model.state.value.files.single().file.uri)
        assertTrue(!model.dropContent(listOf(uri), temp.root) { null })
        assertTrue(model.state.value.sendError!!.contains("permission"))
        model.pick(uri)
        assertTrue(!model.dropContent(listOf(uri), temp.root) { error("picker lookup owns the slot") })
        late.complete(SelectedContent(uri, "picked.txt", "text/plain", 0))
        runCurrent()
        assertEquals(listOf("ready", "picked.txt"), model.state.value.files.map { it.file.name })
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
            assertTrue(model.dropContent(listOf("content://documents/1", "content://documents/1"), temp.root) { Closeable {} })
            runCurrent()
            val (first, second) = model.state.value.files
            model.removeFile(first.id)
            assertTrue(runCatching { first.file.open(content) }.exceptionOrNull() is ClosedChannelException)
            assertEquals(second, model.state.value.files.single())
            second.file.open(content).use { assertEquals(-1, it.read()) }
            if (disconnect) model.disconnect() else model.clearFiles()
            assertTrue(model.state.value.files.isEmpty())
            assertTrue(runCatching { second.file.open(content) }.exceptionOrNull() is ClosedChannelException)
        }
    }

    @Test fun mixedSourcesAndStopKeepTheUnattemptedSuffixForExplicitSend() = runTest {
        val inFlight = CompletableDeferred<Unit>()
        val sent = mutableListOf<String>()
        val service = FakeService().apply {
            sendFileResult = { file ->
                sent += file.uri
                if (file.uri == "b") inFlight.await()
                textMessage(sent.size)
            }
        }
        val model = connectedComposer(MemoryContentStore(), service)
        model.pick("a", "b")
        runCurrent()
        var releases = 0
        assertTrue(model.dropContent(listOf("c", null, "d"), temp.root) { Closeable { releases++ } })
        runCurrent()
        assertEquals(1, releases)
        assertTrue(model.state.value.sendError!!.contains("Item 2"))
        assertEquals(listOf("a", "b", "c", "d"), model.state.value.files.map { it.file.uri })
        model.send()
        model.send()
        runCurrent()
        model.stopUploads()
        model.clearFiles() // Cannot close the in-flight snapshot.
        assertTrue(model.state.value.stoppingUploads)
        inFlight.complete(Unit)
        runCurrent()
        assertEquals(listOf("a", "b"), sent)
        assertEquals(listOf("c", "d"), model.state.value.files.map { it.file.uri })
        assertTrue(!model.state.value.isSending)
        model.send()
        runCurrent()
        assertEquals(listOf("a", "b", "c", "d"), sent)
        assertTrue(model.state.value.files.isEmpty())
        model.disconnect()
    }

    @Test fun revokedDuringUploadClosesEverySnapshotAndDoesNotSendLaterEntries() = runTest {
        val sent = mutableListOf<String>()
        val content = MemoryContentStore()
        val service = FakeService().apply {
            sendFileResult = { file ->
                sent += file.uri
                if (file.uri == "b") throw FerryApiException(401, "invalid_token", "expired")
                textMessage(sent.size)
            }
        }
        val model = connectedComposer(content, service)
        model.dropContent(listOf("a", "b", "c"), temp.root) { Closeable {} }
        runCurrent()
        val files = model.state.value.files
        model.send()
        runCurrent()
        assertEquals(listOf("a", "b"), sent)
        assertEquals(ConnectionPhase.SETUP, model.state.value.phase)
        assertTrue(model.state.value.files.isEmpty())
        assertTrue(!model.state.value.isSending)
        assertTrue(model.state.value.statusMessage!!.contains("unsent file queue was cleared"))
        assertTrue(files.all { runCatching { it.file.open(content) }.exceptionOrNull() is ClosedChannelException })
    }

    @Test fun lateUploadResponseCannotDequeueOrAppendInAnotherSession() = runTest {
        lateinit var late: Continuation<FerryMessage>
        val sent = mutableListOf<String>()
        val service = FakeService().apply { sendFileResult = { file ->
            sent += file.uri
            suspendCoroutine { late = it }
        } }
        val model = connectedComposer(MemoryContentStore(), service)
        model.pick("old1", "old2")
        runCurrent()
        model.send()
        runCurrent()
        model.disconnect()
        model.connect()
        runCurrent()
        model.pick("new")
        runCurrent()
        late.resume(textMessage(1))
        runCurrent()
        assertEquals(listOf("old1"), sent)
        assertTrue(model.state.value.messages.isEmpty())
        assertEquals("new", model.state.value.files.single().file.uri)
        model.disconnect()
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

        assertEquals(SavedDownload("file.txt", "destination"), model.state.value.downloads.saved["0123456789abcdef0123456789abcdef"])
        assertEquals("Download complete · 1 B", model.state.value.downloads.banner?.title)
        model.disconnect()
    }

    private fun TestScope.connectedForDownloads(service: FakeService, downloads: FakeDownloads, content: ContentStore = MemoryContentStore()): FerryViewModel {
        service.joinResult = { AccessClaim(device(), "token") }
        val model = model(service, this, content, downloads)
        model.updateServerAddress("http://10.0.0.2:42817")
        model.updateDeviceName("Pixel")
        model.connect()
        runCurrent()
        return model
    }

    private val savedFile = FerryMessage.File("0123456789abcdef0123456789abcdef", 1, "Pixel", DeviceKind.ANDROID, "2026-08-30T10:00:00Z",
        FerryFile("file.txt", "text/plain", 400, "/api/v1/files/0123456789abcdef0123456789abcdef"))

    @Test fun downloadProgressStepsOnlyWhenTheVisibleValueChanges() {
        assertEquals(0, downloadStep(0, 400))
        assertEquals(50, downloadStep(200, 400))
        assertEquals(100, downloadStep(400, 400))
        assertEquals(100, downloadStep(0, 0))
        assertEquals(0, downloadStep(1_048_575, null))
        assertEquals(1, downloadStep(1_048_576, null))
    }

    @Test fun theDownloadNotificationOpensTheFileByTypeAndFallsBackToDownloads() {
        val types = mapOf("pdf" to "application/pdf", "png" to "image/png")
        val lookup: (String) -> String? = { types[it] }
        assertEquals(APK_MIME, downloadMimeType("Ferry-1.2.APK", lookup))
        assertEquals("application/pdf", downloadMimeType("report.final.pdf", lookup))
        assertNull(downloadMimeType("notes.unknownext", lookup))
        assertNull(downloadMimeType("README", lookup))
        assertNull(downloadMimeType("trailing.", lookup))

        val all: (String) -> Boolean = { true }
        assertEquals(DownloadOpen.View(APK_MIME), downloadOpen("app.apk", lookup, all))
        assertEquals(DownloadOpen.View("image/png"), downloadOpen("a.png", lookup, all))
        assertEquals(DownloadOpen.Choose, downloadOpen("data.xyz", lookup, all))
        assertEquals(DownloadOpen.Downloads, downloadOpen("a.png", lookup) { it != "image/png" })
        assertEquals(DownloadOpen.Downloads, downloadOpen("data.xyz", lookup) { false })
    }

    @Test fun saveToDownloadsPublishesTheEntryAndLeavesFeedbackToTheSystemNotification() = runTest {
        val downloads = FakeDownloads()
        val service = FakeService().apply { downloadProgress = listOf(1, 2, 200, 201, 400) }
        val model = connectedForDownloads(service, downloads)
        assertTrue(model.systemDownloads)

        model.saveToDownloads(savedFile)
        runCurrent()

        val key = "download:${savedFile.id}"
        assertEquals(listOf("create file.txt", "progress $key 0/400", "progress $key 200/400",
            "progress $key 400/400", "publish content://media/downloads/1", "finished $key file.txt content://media/downloads/1"), downloads.events)
        assertTrue(model.state.value.statusMessage?.startsWith("Saved") != true)
        assertNull(model.state.value.sendError)
        assertNull(model.state.value.downloadingMessageId)
        model.disconnect()
    }

    @Test fun saveToDownloadsReportsInTheAppWhenNotificationsAreOff() = runTest {
        val downloads = FakeDownloads(notifications = false)
        val model = connectedForDownloads(FakeService(), downloads)

        model.saveToDownloads(savedFile)
        runCurrent()

        assertTrue("dismiss download:${savedFile.id}" in downloads.events)
        val saved = SavedDownload("file.txt", "content://media/downloads/1")
        assertEquals(saved, (model.state.value.downloads.outcome as DownloadOutcome.Done).saved)
        model.openDownload(saved)
        assertEquals("open file.txt content://media/downloads/1", downloads.events.last())
        assertNull(model.state.value.downloads.outcome) // Open hides the banner; the row keeps its mark.
        assertEquals(saved, model.state.value.downloads.saved[savedFile.id])

        // A viewer that cannot be started is reported, not swallowed; the next save clears the old offer.
        downloads.openError = IllegalStateException("No viewer")
        model.saveToDownloads(savedFile); runCurrent()
        model.openDownload(saved)
        assertEquals("Could not open file.txt: No viewer", model.state.value.sendError)
        model.disconnect()
    }

    @Test fun saveToDownloadsAsksForTheNotificationPermissionOnlyWhenItIsMissing() = runTest {
        val downloads = FakeDownloads(canAsk = true)
        val model = connectedForDownloads(FakeService(), downloads)
        var prompts = 0
        model.notificationPrompt = { prompts++ }

        model.saveToDownloads(savedFile); runCurrent()
        assertEquals(0, prompts) // A prompt launched without focus would never be seen.
        model.setWindowFocused(true)
        model.saveToDownloads(savedFile); runCurrent()
        assertEquals(1, prompts)
        assertEquals(2, downloads.events.count { it.startsWith("publish") }) // The save never waits for the answer.
        downloads.canAsk = false // Granted, or the system no longer shows the prompt.
        model.saveToDownloads(savedFile); runCurrent()
        assertEquals(1, prompts)
        model.disconnect()
    }

    @Test fun theDownloadResultAlertsWithAnOpenActionWhileProgressStaysQuiet() {
        val running = downloadNotice(DownloadStage.Running)
        assertEquals(DOWNLOAD_PROGRESS_CHANNEL, running.channel)
        assertTrue(running.ongoing); assertFalse(running.opens); assertTrue(running.actions.isEmpty())
        val done = downloadNotice(DownloadStage.Done)
        assertEquals(DownloadNotice(DOWNLOAD_RESULT_CHANNEL, "Download complete", ongoing = false, opens = true, actions = listOf("Open")), done)
        val failed = downloadNotice(DownloadStage.Failed)
        assertEquals(DOWNLOAD_RESULT_CHANNEL, failed.channel)
        assertEquals("Download failed", failed.text); assertFalse(failed.opens)
    }

    @Test fun aFailedSaveToDownloadsIsReportedAndNeverPublished() = runTest {
        val downloads = FakeDownloads()
        val service = FakeService().apply { downloadResult = { throw FerryProtocolException("Downloaded file size does not match the message.") } }
        val model = connectedForDownloads(service, downloads)

        model.saveToDownloads(savedFile)
        runCurrent()

        assertTrue(downloads.events.none { it.startsWith("publish") || it.startsWith("finished") })
        assertTrue(downloads.events.last().startsWith("failed download:${savedFile.id}"))
        val banner = model.state.value.downloads.banner!!
        assertEquals("Download failed", banner.title)
        assertEquals("file.txt: Downloaded file size does not match the message.", banner.detail)
        assertTrue(model.state.value.downloads.saved.isEmpty())
        model.disconnect()
    }

    @Test fun aSaveThatCannotBePublishedRemovesThePendingEntry() = runTest {
        val content = MemoryContentStore()
        val downloads = FakeDownloads().apply { publishError = IllegalStateException("The file could not be published to Downloads.") }
        val model = connectedForDownloads(FakeService(), downloads, content)

        model.saveToDownloads(savedFile)
        runCurrent()

        assertEquals(listOf("content://media/downloads/1"), content.deleted)
        assertTrue(downloads.events.last().startsWith("failed"))
        assertTrue(model.state.value.downloads.outcome is DownloadOutcome.Failed)
        assertTrue(model.state.value.downloads.saved.isEmpty())
        model.disconnect()
    }

    @Test fun aSaveShowsItsProgressOnTheRowThenMarksItSaved() = runTest {
        val pending = CompletableDeferred<Unit>()
        val work = TimelineInfo("11".repeat(16), "Work")
        val service = FakeService().apply { downloadProgress = listOf(100, 200); downloadResult = { pending.await() }
            timelinesResult = { listOf(TimelineInfo("default", "Default"), work) } }
        val model = connectedForDownloads(service, FakeDownloads(notifications = true))

        model.saveToDownloads(savedFile)
        runCurrent()
        val running = model.state.value.downloads
        assertEquals(DownloadTransfer("file.txt", 200, 400, running.active.getValue(savedFile.id).token), running.active[savedFile.id])
        assertEquals(DownloadBanner("Downloading file.txt…", "50%", 50, running = true), running.banner)
        assertEquals(savedFile.id, model.state.value.downloadingMessageId)
        pending.complete(Unit); runCurrent()

        val done = model.state.value.downloads
        assertTrue(done.active.isEmpty())
        assertEquals(SavedDownload("file.txt", "content://media/downloads/1"), done.saved[savedFile.id])
        assertEquals("Download complete · 400 B", done.banner?.title)
        model.dismissDownload(done.outcome!!.token - 1) // A stale timer.
        assertTrue(model.state.value.downloads.outcome != null)
        model.dismissDownload(done.outcome!!.token)
        assertNull(model.state.value.downloads.banner)
        assertTrue(savedFile.id in model.state.value.downloads.saved) // The mark stays for the session.
        model.loadTimelines(); runCurrent(); model.requestTimeline(work); runCurrent()
        assertEquals(work.id, model.state.value.timelineId)
        assertEquals(Downloads(), model.state.value.downloads) // Marks belong to the timeline left.
        model.disconnect()
    }

    @Test fun aCancelledSaveNeverMarksTheRowEvenIfItsTransferReturnsLate() = runTest {
        val gate = CompletableDeferred<Unit>()
        val fake = FakeService().apply { downloadResult = { gate.await() } }
        val downloads = FakeDownloads()
        val model = connectedForDownloads(fake, downloads)

        model.saveToDownloads(savedFile); runCurrent()
        model.cancelDownload(savedFile.id)
        assertTrue(model.state.value.downloads.active.isEmpty())
        runCurrent()
        gate.complete(Unit); runCurrent()
        assertTrue(model.state.value.downloads.saved.isEmpty())
        assertNull(model.state.value.downloads.outcome)
        assertEquals("dismiss download:${savedFile.id}", downloads.events.last())
        model.disconnect()
    }

    @Test fun theUploadBarCountsTheWholeQueueAndCancelKeepsTheRestQueued() = runTest {
        val gate = CompletableDeferred<Unit>()
        val sent = mutableListOf<String>()
        val service = FakeService().apply {
            uploadSteps = mapOf("a" to listOf(50, 100), "b" to listOf(150), "c" to listOf(100))
            var blocked = true
            sendFileResult = { file -> if (file.uri == "b" && blocked) { blocked = false; gate.await() }; sent += file.uri; textMessage(sent.size) }
        }
        val model = connectedComposer(MemoryContentStore(mapOf("a" to 100, "b" to 300, "c" to 100)), service)
        model.pick("a", "b", "c"); runCurrent()

        model.send(); runCurrent()
        val bar = model.state.value.upload!!
        assertEquals("Sending 2 of 3: b", bar.label)
        assertEquals(500L, bar.total); assertEquals(100L, bar.done); assertEquals(150L, bar.written)
        assertEquals(50, bar.percent)
        assertEquals(listOf("b", "c"), model.state.value.files.map { it.file.uri })

        model.cancelUploads()
        assertNull(model.state.value.upload)
        assertFalse(model.state.value.isSending)
        assertEquals("Upload cancelled. 1 of 3 sent; 2 still queued.", model.state.value.sendError)
        assertNull(model.state.value.files.first().error) // Half its body was out: nothing to check.
        gate.complete(Unit); runCurrent()
        assertEquals(listOf("b", "c"), model.state.value.files.map { it.file.uri }) // The cancelled answer is dropped.

        model.send(); runCurrent()
        assertTrue(model.state.value.files.isEmpty())
        assertNull(model.state.value.upload)
        assertEquals(listOf("a", "b", "c"), sent)
        model.disconnect()
    }

    @Test fun aTextSendShowsNoUploadBar() = runTest {
        val pending = CompletableDeferred<FerryMessage>()
        val model = connectedComposer(MemoryContentStore(), FakeService().apply { sendTextResult = { pending.await() } })
        model.updateDraft("hello"); model.send(); runCurrent()
        assertTrue(model.state.value.isSending)
        assertNull(model.state.value.upload)
        model.disconnect()
    }

    @Test fun aSecondSaveWhileOneRunsCreatesNoEntry() = runTest {
        val pending = CompletableDeferred<Unit>()
        val downloads = FakeDownloads()
        val model = connectedForDownloads(FakeService().apply { downloadResult = { pending.await() } }, downloads)

        model.saveToDownloads(savedFile)
        runCurrent()
        model.saveToDownloads(savedFile)

        assertEquals(1, downloads.events.count { it.startsWith("create") })
        assertEquals("Wait for the current download to finish.", model.state.value.sendError)
        model.disconnect()
        runCurrent()
        assertEquals("dismiss download:${savedFile.id}", downloads.events.last())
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
        val model = connectedTimeline(service, imageMessage())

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
        val model = connectedTimeline(service, imageMessage())

        val read = async { model.loadImage(imageMessage()) }
        runCurrent()
        assertEquals(1, service.attachmentCalls)
        model.disconnect()
        pending.complete(ByteArray(4))
        read.await()

        assertTrue(model.state.value.images.isEmpty())
    }

    @Test fun oversizedImagesUseSaveableFileCardsWithoutFetchingPreviewBytes() = runTest {
        val service = FakeService().apply { joinResult = { AccessClaim(device(), "token") } }
        val image = imageMessage()
        val sizes = listOf(FerryFile.MAX_INLINE_IMAGE_BYTES + 1, FerryFileLimit.MAX_BYTES)
        val images = sizes.filter { it > FerryFile.MAX_INLINE_IMAGE_BYTES }.mapIndexed { i, size ->
            image.copy(id = "large$i", sequence = i + 1L, file = image.file.copy(size = size))
        }
        val model = connectedTimeline(service, *images.toTypedArray())
        assertTrue(image.file.copy(size = FerryFile.MAX_INLINE_IMAGE_BYTES).canPreviewInline)
        for (large in images) {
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

    @Test fun exifOrientationMapsToRotationThenMirror() {
        // Values are the EXIF TIFF tag 0x0112; 6 is a phone held upright with the sensor sideways.
        assertEquals(ExifTransform(0, false), exifTransform(1))
        assertEquals(ExifTransform(0, true), exifTransform(2))
        assertEquals(ExifTransform(180, false), exifTransform(3))
        assertEquals(ExifTransform(180, true), exifTransform(4))
        assertEquals(ExifTransform(90, true), exifTransform(5))
        assertEquals(ExifTransform(90, false), exifTransform(6))
        assertEquals(ExifTransform(270, true), exifTransform(7))
        assertEquals(ExifTransform(270, false), exifTransform(8))
        assertEquals(ExifTransform(0, false), exifTransform(0))
        assertEquals(ExifTransform(0, false), exifTransform(9))
    }

    @Test fun playbackIsTapOnlyExclusiveAndStaleTicketsCannotStartAPlayer() = runTest {
        val a = imageMessage().copy(file = FerryFile("voice.mp3", "audio/mpeg", 4, "/api/v1/files/m1"))
        val b = a.copy(id = "m2", sequence = 2, file = FerryFile("clip.webm", "video/webm", 8, "/api/v1/files/m2"))
        var late: Continuation<String>? = null
        val posts = mutableListOf<String>(); val played = mutableListOf<String>()
        val peer = FakeService().apply { playbackResult = { m -> posts += m.id; if (m == a) suspendCoroutine { late = it } else "second" } }
        val model = connectedTimeline(peer, a, b)
        val surface = PreviewSurface.Timeline
        model.loadImage(a); model.loadImage(b); assertEquals(0, peer.attachmentCalls)
        model.playAttachment(a, PreviewSurface.Search, { true }, played::add)
        model.playAttachment(a, surface, { false }, played::add)
        model.startRecallSelection(); model.playAttachment(a, surface, { true }, played::add)
        assertTrue(posts.isEmpty() && played.isEmpty()); model.cancelBulkRecall()
        val first = async { runCatching { model.playAttachment(a, surface, { true }, played::add) } }; runCurrent()
        var released = false
        val second = async { runCatching { model.playAttachment(b, surface, { true }) {
            played += it; try { kotlinx.coroutines.awaitCancellation() } finally { released = true }
        } } }; runCurrent()
        late!!.resume("obsolete"); runCurrent(); assertTrue(first.await().isFailure)
        assertEquals(listOf(a.id, b.id), posts); assertEquals(listOf("second"), played)
        // Selecting messages no longer ends it: the play bar carries the controls. A new session does.
        model.startRecallSelection(); runCurrent(); assertTrue(second.isActive && !released); model.cancelBulkRecall()
        model.disconnect(); runCurrent(); assertTrue(second.await().isFailure && released)
        assertEquals(2, posts.size) // nothing replays on its own
        model.disconnect()
    }

    @Test fun playbackOutlivesFavoritesSearchAndSettingsButNotBackgroundLockRecallOrTimeline() = runTest {
        val row = imageMessage().copy(file = FerryFile("clip", "video/mp4", 8, "/api/v1/files/m1"))
        val peer = FakeService().apply {
            playbackResult = { "stream" }; savedStars[row.id] = FavoriteChange(row.id, true, 1)
            searchResult = { _, _ -> SearchPage(listOf(row), 0) }
            historyRows = listOf(row); joinResult = { AccessClaim(device(), "token") }
        }
        val model = model(peer, this)
        model.start() // As in MainActivity, first opening precedes join, not the next unlock.
        model.updateServerAddress("http://ferry.local"); model.connect(); runCurrent()
        var started = 0; var released = 0
        fun play(surface: PreviewSurface) = async { runCatching { model.playAttachment(row, surface, { true }) {
            started++; try { kotlinx.coroutines.awaitCancellation() } finally { released++ }
        } } }
        // Moving between screens keeps the player: the play bar sits above all of them.
        val chat = play(PreviewSurface.Timeline); runCurrent()
        model.openFavorites(); runCurrent(); model.closeFavorites(); model.openSearch(); runCurrent(); model.closeSearch()
        model.openSettings(); runCurrent(); model.closeSettings(); runCurrent()
        assertTrue(chat.isActive); assertEquals(1, started)
        // Leaving the foreground ends it.
        model.setActive(false); runCurrent(); assertTrue(chat.await().isFailure)
        model.setActive(true); runCurrent()
        // A row on a screen that isn't shown cannot start one.
        play(PreviewSurface.Favorites).await(); play(PreviewSurface.Search).await(); assertEquals(1, started)
        model.openFavorites(); runCurrent()
        val star = play(PreviewSurface.Favorites); runCurrent(); model.closeFavorites(); runCurrent(); assertTrue(star.isActive)
        // Setting the opening lock and the lock itself end it.
        model.openSettings(); model.changeLock("", "local"); runCurrent(); model.closeSettings(); runCurrent()
        val playing = play(PreviewSurface.Timeline); runCurrent(); model.setActive(false); runCurrent()
        assertTrue(star.await().isFailure && playing.await().isFailure)
        model.setActive(true); runCurrent(); assertTrue(model.state.value.locked)
        play(PreviewSurface.Timeline).await(); model.unlock("local"); runCurrent(); assertEquals(3, started)
        // So does the message's recall, without resuming.
        val recalled = play(PreviewSurface.Timeline); runCurrent(); peer.messagesResult = { after, _, _ -> MessagesPage(emptyList(), after, listOf(row.id), 1) }
        advanceTimeBy(2_000); runCurrent(); assertTrue(recalled.await().isFailure)
        play(PreviewSurface.Timeline).await(); assertEquals(4, started); assertEquals(started, released)
        model.disconnect()
    }

    @Test fun theBarsPlayerOutlivesItsRowAndScreensAndEndsOnCloseEndTimelineFailureOrBackground() = runTest {
        val a = imageMessage().copy(file = FerryFile("song.mp3", "audio/mpeg", 8, "/api/v1/files/m1"))
        val b = a.copy(id = "m2", sequence = 2, file = FerryFile("clip.webm", "video/webm", 8, "/api/v1/files/m2"))
        val peer = FakeService().apply { playbackResult = { "stream-" + it.id }; timelinesResult = { listOf(TimelineInfo("default", "Default"), work) } }
        val model = connectedTimeline(peer, a, b)
        val timeline = PreviewSurface.Timeline
        val streams = mutableListOf<String>(); var released = 0; var end: CompletableDeferred<Unit>? = null
        // No row is composed here: the session belongs to the controller, so a row scrolling away cannot end it.
        val bar = InlinePlaybackController(this) { _, url ->
            streams += url; val done = CompletableDeferred<Unit>(); end = done
            try { done.await() } finally { released++ }
        }
        fun play(message: FerryMessage.File, surface: PreviewSurface = timeline) { bar.start(message, message.file.playbackKind!!, surface, model) { true }; runCurrent() }
        play(a); assertEquals(listOf("stream-m1"), streams); assertEquals(a, bar.session(a, PreviewSurface.Search)?.message)
        play(a, PreviewSurface.Search); assertEquals(1, streams.size) // any row of the playing message shows it
        play(b); assertEquals(1, released); assertEquals(b, bar.current?.message) // one player at a time
        end!!.complete(Unit); runCurrent(); assertNull(bar.current); assertEquals(2, released) // finished: the bar goes
        play(a); bar.stop(); runCurrent(); assertNull(bar.current); assertEquals(3, released) // Close
        play(a); model.openFavorites(); runCurrent(); model.openSettings(); runCurrent()
        assertEquals(a, bar.current?.message); assertEquals(3, released) // other screens keep it
        model.closeSettings(); model.closeFavorites(); runCurrent()
        model.loadTimelines(); runCurrent(); model.requestTimeline(work); runCurrent(); assertEquals(work.id, model.state.value.timelineId)
        assertNull(bar.current); assertEquals(4, released) // another timeline ends it
        peer.historyRows = listOf(a, b); model.requestTimeline(TimelineInfo("default", "Default")); runCurrent()
        bar.start(a, PlaybackKind.Audio, timeline, model) { false }; runCurrent(); assertNull(bar.current) // not in the foreground
        peer.playbackResult = { throw java.io.IOException("no ticket") }
        play(b); assertNull(bar.current); assertEquals(b.id to timeline, bar.failed) // the row shows its error, not the bar
        peer.playbackResult = { "stream-" + it.id }
        play(a); assertNull(bar.failed); model.setActive(false); runCurrent(); assertNull(bar.current); assertEquals(5, released)
        assertEquals(listOf("stream-m1", "stream-m2", "stream-m1", "stream-m1", "stream-m1"), streams)
        // With the bar turned off in Settings: the playback it carried ends, and a session belongs to its own surface.
        model.setActive(true); runCurrent(); play(a); assertEquals(a, bar.current?.message)
        bar.showBar(false); runCurrent(); assertNull(bar.current); assertEquals(6, released)
        play(a); assertEquals(a, bar.session(a, timeline)?.message); assertNull(bar.session(a, PreviewSurface.Search))
        bar.showBar(true); assertEquals(a, bar.session(a, PreviewSurface.Search)?.message) // turning it on keeps playback
        model.disconnect()
    }

    @Test fun menusDialogsOtherScreensAndSelectionKeepPlaybackUntilRecallOrSessionChanges() = runTest {
        val row = imageMessage().copy(file = FerryFile("song.mp3", "audio/mpeg", 8, "/api/v1/files/m1"))
        var retract: Continuation<Unit>? = null
        val peer = FakeService().apply {
            playbackResult = { "stream" }; storageResult = { ServerStorage(1, 4) }
            timelinesResult = { listOf(TimelineInfo(ServerEndpoint.DEFAULT_TIMELINE, "Default")) }
            detailResult = { TimelineDetail(it, "Default", "c".repeat(32), 1, false) }
            retractResult = { suspendCoroutine<Unit> { retract = it } }
        }
        val model = connectedTimeline(peer, row)
        val surface = PreviewSurface.Timeline
        fun rowActive() = model.state.value.playbackRowActive(row.id, surface)
        var started = 0; var released = 0
        fun play() = async { runCatching { model.playAttachment(row, surface, { true }) {
            started++; try { kotlinx.coroutines.awaitCancellation() } finally { released++ }
        } } }
        val music = play(); runCurrent(); assertTrue(rowActive()); assertEquals(1, started)
        // What opening a menu, the drawer or an in-app dialog does to the model: the header pauses its
        // storage reads while another window has focus, the drawer reloads timelines, Clear history
        // opens a review. None of it ends the music.
        model.setStorageHeaderVisible(true); runCurrent(); model.setStorageHeaderVisible(false)
        model.loadTimelines(); model.openClearHistory(); runCurrent()
        assertTrue(model.state.value.clear?.detail != null && rowActive() && music.isActive)
        model.closeClearHistory(); model.setStorageHeaderVisible(true); advanceTimeBy(60_000); runCurrent()
        assertTrue(rowActive() && music.isActive); assertEquals(0, released); assertEquals(2, peer.storageCalls)
        music.cancel(); runCurrent(); assertEquals(1, released) // the row left composition
        // Leaving the surface, selecting, recalling or ending the session revokes the row and its player.
        suspend fun revokes(change: () -> Unit, restore: (() -> Unit)?) {
            val playing = play(); runCurrent(); assertTrue(rowActive() && playing.isActive)
            change(); runCurrent(); assertTrue(!rowActive()); assertTrue(playing.await().isFailure)
            if (restore != null) { restore(); runCurrent(); assertTrue(rowActive()) }
        }
        // Other screens and selection only pause the row's own gate: the same player keeps going in the play bar.
        val bar = play(); runCurrent()
        for ((open, close) in listOf<Pair<() -> Unit, () -> Unit>>(model::openFavorites to model::closeFavorites,
            model::openSearch to model::closeSearch, { model.startRecallSelection() } to { model.cancelBulkRecall() })) {
            open(); runCurrent(); assertTrue(!rowActive() && bar.isActive); close(); runCurrent(); assertTrue(rowActive())
        }
        bar.cancel(); runCurrent() // Close in the bar
        revokes({ model.recall(row) }, { retract!!.resumeWith(Result.failure(IllegalStateException("offline"))) })
        revokes(model::disconnect, null)
        assertEquals(4, started); assertEquals(started, released)
        // Lifecycle, not window focus, is the foreground signal.
        val lifecycle = androidx.lifecycle.Lifecycle.State.entries
        assertEquals(listOf(androidx.lifecycle.Lifecycle.State.RESUMED), lifecycle.filter(::playbackForeground))
    }

    @Test fun aNonImageAttachmentIsNeverFetchedForDisplay() = runTest {
        val service = FakeService().apply { joinResult = { AccessClaim(device(), "token") } }
        val document = imageMessage().copy(file = FerryFile("notes.txt", "text/plain", 4, "/api/v1/files/m1"))
        val model = connectedTimeline(service, document)
        model.loadImage(document)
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
        service.messagesResult = { after, _, _ -> MessagesPage(listOf(imageMessage()), after, listOf("m1"), 1) }
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(setOf("m2", "m3"), model.state.value.bulkRecall?.selectedIds)
        model.confirmBulkRecall()
        runCurrent()
        service.messagesResult = { after, _, _ -> MessagesPage(listOf(textMessage(3)), after, listOf("m3"), 2) }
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

    @Test fun editAnyTextButNotFilesAndCancelLeavesComposerAndAttachmentQueueAlone() = runTest {
        val service = FakeService()
        val peer = textMessage(2).copy(isCurrentDevice = false)
        val model = connectedTimeline(service, imageMessage(), peer)
        model.updateDraft("unsent draft")
        model.pick("attachment")
        runCurrent()
        val files = model.state.value.files
        model.beginEdit("m1")
        assertNull(model.state.value.edit)
        model.beginEdit(peer.id)
        assertEquals(peer.text, model.state.value.edit?.draft)
        model.updateEditDraft("not saved")
        model.cancelEdit()
        model.saveEdit()
        runCurrent()
        assertNull(model.state.value.edit)
        assertEquals(peer, model.state.value.messages.last())
        assertEquals("unsent draft", model.state.value.draft)
        assertEquals(files, model.state.value.files)
        model.disconnect()
    }

    @Test fun saveValidatesUtf8AndChangesTheTextUsedForCopyAndLinkPreviewsOnlyOnAcknowledgment() = runTest {
        val peer = textMessage(1).copy(text = "https://github.com/a/r", isCurrentDevice = false)
        val response = CompletableDeferred<FerryMessage.Text>()
        val calls = mutableListOf<Triple<String, String, Long>>()
        val service = FakeService().apply { editResult = { id, text, base -> calls += Triple(id, text, base); response.await() } }
        val model = connectedTimeline(service, peer)
        model.updateDraft("keep")
        model.beginEdit(peer.id)
        model.saveEdit() // unchanged
        val limit = "🤖".repeat(FerryJson.MAX_TEXT_BYTES / 4)
        for (invalid in listOf(" \n\t", limit + "!", "\uD800")) {
            model.updateEditDraft(invalid)
            assertTrue(model.state.value.edit!!.validation != null)
            model.saveEdit()
        }
        model.updateEditDraft(limit)
        assertTrue(model.state.value.edit!!.canSave(peer))
        val replacement = "  https://youtu.be/jNQXAC9IVRw  "
        model.updateEditDraft(replacement)
        model.saveEdit()
        model.saveEdit()
        runCurrent()
        assertEquals(listOf(Triple(peer.id, replacement, 0L)), calls)
        assertEquals(peer, model.state.value.messages.single())
        response.complete(peer.copy(text = replacement, editSequence = 10, editedBy = "Pixel"))
        runCurrent()
        assertNull(model.state.value.edit)
        val row = model.state.value.messages.single() as FerryMessage.Text
        assertEquals(replacement, row.text)
        assertEquals("Edited by Pixel", row.editLabel)
        assertEquals(YouTubeVideo("jNQXAC9IVRw"), messageLinks(row.text).single().video)
        service.messagesResult = { after, _, _ -> MessagesPage(listOf(peer), after) }
        advanceTimeBy(2_000); runCurrent()
        assertEquals(0L, service.editCursors.last()) // PUT doesn't skip intervening edits to other rows.
        assertEquals(row, model.state.value.messages.single())
        assertEquals("keep", model.state.value.draft)
        model.disconnect()
    }

    @Test fun conflictPreservesDraftAndRequiresReviewOfTheExactDisplayedVersionBeforeRetry() = runTest {
        val peer = textMessage(1)
        val attempts = mutableListOf<Long>()
        val service = FakeService().apply { editResult = { _, text, base ->
            attempts += base
            if (base == 0L) throw FerryApiException(409, "edit_conflict", "stale")
            peer.copy(text = text, editSequence = 7, editedBy = "Pixel")
        } }
        val model = connectedTimeline(service, peer)
        model.beginEdit(peer.id)
        model.updateEditDraft("my revision")
        model.saveEdit()
        runCurrent()
        assertTrue(model.state.value.edit!!.conflict)
        model.saveEdit()
        service.messagesResult = { after, _, _ -> MessagesPage(emptyList(), after,
            editedMessages = listOf(peer.copy(text = "their revision", editSequence = 6, editedBy = "Web")), nextEditCursor = 6) }
        advanceTimeBy(2_000); runCurrent()
        model.reviewLatestEdit(5) // stale review control
        model.saveEdit()
        assertEquals(listOf(0L), attempts)
        assertEquals("my revision", model.state.value.edit!!.draft)
        assertEquals("their revision", model.state.value.editTarget!!.text)
        model.reviewLatestEdit(6)
        assertEquals("my revision", model.state.value.edit!!.draft)
        model.saveEdit(); runCurrent()
        assertEquals(listOf(0L, 6L), attempts)
        assertNull(model.state.value.edit)
        assertEquals("my revision", (model.state.value.messages.single() as FerryMessage.Text).text)
        model.disconnect()
    }

    @Test fun drainsEditPagesIndependentlyInCreationOrderAndTombstonesBeatEveryStream() = runTest {
        val a = textMessage(1)
        val b = textMessage(2)
        val c = textMessage(3)
        val latest = a.copy(text = "latest", editSequence = 7, editedBy = "Web")
        val service = FakeService()
        val model = connectedTimeline(service, a)
        model.beginEdit(a.id)
        model.updateEditDraft("local")
        service.messagesResult = { after, _, afterEdit -> when (afterEdit) {
            0L -> MessagesPage(emptyList(), after, editedMessages = listOf(b.copy(editSequence = 3), c.copy(editSequence = 4)), nextEditCursor = 4)
            4L -> MessagesPage(listOf(b, c), 3, listOf(c.id), 1, listOf(c.copy(editSequence = 5), latest), 7)
            else -> MessagesPage(listOf(a, c), 3, editedMessages = listOf(a.copy(editSequence = 2)), nextEditCursor = 2)
        } }
        advanceTimeBy(2_000); runCurrent()
        assertEquals(listOf(0L, 4L, 7L), service.editCursors.takeLast(3))
        assertEquals(listOf(1L, 1L, 3L), service.messageCursors.takeLast(3))
        assertEquals(listOf(latest, b.copy(editSequence = 3)), model.state.value.messages)
        assertEquals("local", model.state.value.edit?.draft)
        assertTrue(!model.state.value.edit!!.canSave(latest))
        advanceTimeBy(2_000); runCurrent()
        assertEquals(7L, service.editCursors.last())
        model.disconnect()
    }

    @Test fun newerPollBeatsLatePutAndRecallBeatsLateSuccess() = runTest {
        val row = textMessage(1)
        lateinit var late: Continuation<FerryMessage.Text>
        val service = FakeService().apply { editResult = { _, _, _ -> suspendCoroutine { late = it } } }
        val model = connectedTimeline(service, row)
        model.beginEdit(row.id); model.updateEditDraft("mine"); model.saveEdit(); runCurrent()
        val newer = row.copy(text = "newer", editSequence = 5)
        service.messagesResult = { after, _, _ -> MessagesPage(emptyList(), after, editedMessages = listOf(newer), nextEditCursor = 5) }
        advanceTimeBy(2_000); runCurrent()
        late.resume(row.copy(text = "mine", editSequence = 4)); runCurrent()
        assertEquals(newer, model.state.value.messages.single())
        assertEquals("mine", model.state.value.edit?.draft)
        model.reviewLatestEdit(5); model.saveEdit(); runCurrent()
        service.messagesResult = { after, _, _ -> MessagesPage(listOf(row), after, listOf(row.id), 1, listOf(newer), 5) }
        advanceTimeBy(2_000); runCurrent()
        late.resume(row.copy(text = "mine", editSequence = 6)); runCurrent()
        assertTrue(model.state.value.messages.isEmpty())
        assertNull(model.state.value.edit)
        model.disconnect()
    }

    @Test fun editFailureDoesNotClearDraftAndOnlyLiveSessionsCanBeRevoked() = runTest {
        val row = textMessage(1)
        val service = FakeService().apply { editResult = { _, _, _ -> throw FerryApiException(405, "http_error", "unsupported") } }
        val model = connectedTimeline(service, row)
        model.beginEdit(row.id); model.updateEditDraft("mine"); model.saveEdit(); runCurrent()
        assertEquals("mine", model.state.value.edit?.draft)
        assertEquals("unsupported", model.state.value.edit?.error)
        lateinit var late: Continuation<FerryMessage.Text>
        service.editResult = { _, _, _ -> suspendCoroutine { late = it } }
        model.saveEdit(); runCurrent()
        model.disconnect(); model.connect(); runCurrent()
        late.resumeWith(Result.failure(FerryApiException(401, "invalid_token", "old"))); runCurrent()
        assertEquals(ConnectionPhase.CONNECTED, model.state.value.phase)
        assertEquals(row, model.state.value.messages.single())
        assertNull(model.state.value.edit)
        service.editResult = { _, _, _ -> throw FerryApiException(401, "invalid_token", "expired") }
        model.beginEdit(row.id); model.updateEditDraft("new session"); model.saveEdit(); runCurrent()
        assertEquals(ConnectionPhase.SETUP, model.state.value.phase)
        assertTrue(model.state.value.messages.isEmpty())
        assertNull(model.state.value.edit)
    }

    @Test fun exportPickerGrantSessionAndForegroundGateDuplicatePressesAndAllowExplicitRetry() = runTest {
        var calls = 0
        val dest = object : ExportDestination {
            var chosen: String? = null
            override fun selected(origin: String) = chosen
            override fun select(origin: String, tree: String) {
                if (tree == "denied") throw SecurityException()
                chosen = tree
            }
            override suspend fun export(tree: String, endpoint: ServerEndpoint, token: String, progress: (String) -> Unit): String {
                assertEquals("picked", tree); assertEquals("token", token); calls++
                progress("saving")
                if (calls == 1) kotlinx.coroutines.awaitCancellation()
                return "complete"
            }
        }
        val service = FakeService().apply { joinResult = { AccessClaim(device(), "token") } }
        val model = FerryViewModel(service, MemoryCredentials(), MemorySettings(), MemoryContentStore(), "Android", this,
            StandardTestDispatcher(testScheduler), dest)
        model.updateServerAddress("http://ferry.local"); model.connect(); runCurrent(); model.openExport()
        model.finishExportPick(model.beginExportPick(), "denied"); assertNull(dest.chosen)
        assertTrue(model.state.value.export!!.message!!.contains("writable"))
        val ticket = model.beginExportPick(); assertNull(model.beginExportPick()); model.finishExportPick(ticket, "picked")
        model.exportChat(); model.exportChat(); runCurrent(); assertEquals(1, calls)
        model.closeExport(); assertEquals("saving", model.state.value.export!!.message)
        model.setActive(false); runCurrent(); assertTrue(!model.state.value.export!!.busy)
        assertTrue(model.state.value.export!!.message!!.contains("interrupted"))
        model.exportChat(); runCurrent(); model.setActive(true); runCurrent(); assertEquals(1, calls)
        model.exportChat(); runCurrent(); assertEquals("complete", model.state.value.export!!.message)
        val stale = model.beginExportPick(); model.disconnect(); model.connect(); runCurrent(); model.openExport()
        model.finishExportPick(stale, "wrong session"); assertEquals("picked", dest.chosen); model.disconnect()
    }

    @Test fun historyPreviewsUseOnlyTheActiveFilteredMembersAndDiscardLateResults() = runTest {
        val photo = imageMessage().let { it.copy(batchId = "a".repeat(32), file = it.file.copy(name = "schedule.png")) }
        val document = photo.copy(id = "m2", sequence = 2, file = FerryFile("schedule.txt", "text/plain", 4, "/api/v1/files/m2"))
        val hidden = photo.copy(id = "m3", sequence = 3, file = photo.file.copy(name = "other.png", downloadUrl = "/api/v1/files/m3"))
        val url = "https://example.org/schedule"
        val old = textMessage(20).copy(text = "x".repeat(200) + " $url", editSequence = 3, editedBy = "Tablet")
        val peer = FakeService().apply {
            withFavorites = { p, cursor -> p.copy(nextFavoriteCursor = cursor) }
            favoriteResult = { id, value -> FavoriteChange(id, value, if (value) 1 else 2) }
            searchResult = { query, cursor ->
                assertEquals("schedule", query.term)
                if (cursor == 0L) SearchPage(listOf(old, document), document.sequence) else SearchPage(listOf(photo), 0)
            }
        }
        val model = connectedTimeline(peer, photo, document, hidden)
        model.setFavorite(photo.id, true); model.setFavorite(document.id, true); runCurrent(); model.openFavorites(); runCurrent()
        val grouped = timelineEntries(model.state.value.favoriteRows, group = true).single() as TimelineEntry.Batch
        assertEquals(listOf(document, photo), grouped.members)
        val bytes = CompletableDeferred<ByteArray>(); peer.attachmentResult = { bytes.await() }
        model.loadImage(hidden, PreviewSurface.Favorites); model.loadImage(photo, PreviewSurface.Timeline)
        assertEquals(0, peer.attachmentCalls)
        val reading = async { model.loadImage(photo, PreviewSurface.Favorites) }; runCurrent()
        model.setFavorite(photo.id, false); runCurrent(); bytes.complete(byteArrayOf()); reading.await()
        assertEquals(1, peer.attachmentCalls); assertTrue(model.state.value.images.isEmpty()); assertTrue(peer.retractCalls.isEmpty())
        model.closeFavorites(); model.openSearch(); model.updateSearch(SearchQuery(kind = SearchKind.ALL, text = "schedule"))
        model.search(); runCurrent(); model.search(more = true); runCurrent()
        assertEquals(listOf(old, document, photo), model.state.value.search!!.hits)
        assertTrue(old !in model.state.value.messages)
        model.loadImage(hidden, PreviewSurface.Search); assertEquals(1, peer.attachmentCalls)
        val pending = CompletableDeferred<LinkPreview>(); var calls = 0
        peer.previewResult = { id, token -> assertEquals(old.id, id); assertEquals(url, token); calls++; pending.await() }
        assertTrue(runCatching { model.loadLinkPreview(old, url) }.isFailure)
        assertTrue(runCatching { model.loadLinkPreview(old.copy(text = url), url, PreviewSurface.Search) }.isFailure)
        val preview = async { runCatching { model.loadLinkPreview(old, url, PreviewSurface.Search) } }; runCurrent()
        assertEquals(1, calls); model.closeSearch(); pending.complete(LinkPreview("Old title", null, null))
        assertTrue(preview.await().isFailure); model.disconnect()
    }

    @Test fun searchPagesAndRetriesUseTheirOwnCursorAndOpenAnUnloadedOriginalWithoutLosingTheDraft() = runTest {
        val calls = mutableListOf<Long>()
        val service = FakeService().apply { searchResult = { query, before ->
            assertEquals(SearchQuery("", SearchKind.TEXT), query)
            calls += before
            when {
                before == 0L -> SearchPage(listOf(textMessage(10), textMessage(8)), 8)
                calls.size == 2 -> throw FerryApiException(503, "offline", "Try later")
                else -> SearchPage(listOf(textMessage(6)), 0)
            }
        } }
        val model = connectedTimeline(service, textMessage(1), textMessage(2))
        model.updateDraft("unsent"); model.pick("attachment"); runCurrent()
        val files = model.state.value.files
        model.openSearch(); model.search(); runCurrent(); assertTrue(calls.isEmpty())
        model.updateSearch(SearchQuery(kind = SearchKind.TEXT)); model.search(); model.search(); runCurrent()
        model.search(more = true); runCurrent()
        assertEquals("Try later", model.state.value.search?.error)
        assertEquals(listOf("m10", "m8"), model.state.value.search!!.hits.map { it.id })
        model.search(more = true); runCurrent(); model.search(more = true); runCurrent()
        assertEquals(listOf(0L, 8L, 8L), calls)
        val hits = model.state.value.search!!.hits
        assertEquals(listOf("m10", "m8", "m6"), hits.map { it.id })
        assertEquals(listOf("m1", "m2"), model.state.value.messages.map { it.id })
        val current = textMessage(6).copy(text = "updated original", editSequence = 4)
        service.liveResult = { id, sequence, afterRetraction ->
            assertEquals("m6", id); assertEquals(6L, sequence); assertEquals(0L, afterRetraction); current
        }
        model.goToSearchHit(hits.last()); runCurrent()
        val jump = model.state.value.search!!.jump!!
        assertEquals(current, model.state.value.messages.single { it.id == jump.id })
        model.finishSearchJump(jump); assertNull(model.state.value.search)
        advanceTimeBy(2_000); runCurrent(); assertEquals(listOf(2L, 2L), service.messageCursors)
        assertEquals(listOf("m1", "m2", "m6"), model.state.value.messages.map { it.id })
        assertEquals("unsent", model.state.value.draft); assertEquals(files, model.state.value.files)
        model.disconnect()
    }

    @Test fun obsoleteQueryClosedPanelAndLateNavigationCannotChangeTheNextSearch() = runTest {
        lateinit var late: Continuation<SearchPage>
        val service = FakeService().apply { searchResult = { _, _ -> suspendCoroutine { late = it } } }
        val model = connectedTimeline(service)
        model.openSearch(); model.updateSearch(SearchQuery("old")); model.search(); runCurrent()
        val oldQuery = late
        model.updateSearch(SearchQuery(kind = SearchKind.IMAGE)); model.search(); runCurrent()
        val closed = late
        model.closeSearch(); model.openSearch(); model.updateSearch(SearchQuery("new"))
        service.searchResult = { _, _ -> SearchPage(listOf(textMessage(9)), 0) }
        model.search(); runCurrent()
        val live = model.state.value.search!!
        oldQuery.resume(SearchPage(listOf(textMessage(2)), 0)); closed.resumeWith(Result.failure(Exception("late"))); runCurrent()
        assertEquals(live, model.state.value.search)
        lateinit var locate: Continuation<FerryMessage?>
        service.liveResult = { _, _, _ -> suspendCoroutine { locate = it } }
        model.goToSearchHit(live.hits.single()); runCurrent(); model.updateSearch(SearchQuery("different"))
        locate.resume(textMessage(9)); runCurrent()
        assertTrue(model.state.value.messages.isEmpty()); assertEquals(ChatSearch(SearchQuery("different")), model.state.value.search)
        model.disconnect()
    }

    @Test fun editsAndRecallsBeatSearchResponsesAndMissingOriginalDoesNotJump() = runTest {
        val service = FakeService()
        val model = connectedTimeline(service)
        val stale = textMessage(2)
        val current = stale.copy(text = "does not match", editSequence = 7)
        val response = CompletableDeferred<SearchPage>()
        service.searchResult = { _, _ -> response.await() }
        model.openSearch(); model.updateSearch(SearchQuery("Text")); model.search(); runCurrent()
        service.messagesResult = { after, _, _ -> MessagesPage(emptyList(), after, listOf("m3"), 1, listOf(current), 7) }
        advanceTimeBy(2_000); runCurrent()
        response.complete(SearchPage(listOf(textMessage(3), stale), 2)); runCurrent()
        assertTrue(model.state.value.search!!.hits.isEmpty()); assertTrue(model.state.value.search!!.changed)
        service.searchResult = { _, _ -> SearchPage(listOf(textMessage(1)), 0) }
        model.search(more = true); runCurrent()
        model.goToSearchHit(model.state.value.search!!.hits.single()); runCurrent()
        assertNull(model.state.value.search!!.jump); assertTrue(model.state.value.search!!.hits.isEmpty())
        assertTrue(model.state.value.search!!.error!!.contains("no longer available"))
        model.disconnect()
    }

    @Test fun backgroundedPaginationIgnoresLateCompletionAndKeepsTheCursorForForegroundRetry() = runTest {
        lateinit var late: Continuation<SearchPage>
        val service = FakeService().apply { searchResult = { _, before ->
            if (before == 0L) SearchPage(listOf(textMessage(4), textMessage(3)), 3)
            else suspendCoroutine { late = it }
        } }
        val model = connectedTimeline(service)
        model.openSearch(); model.updateSearch(SearchQuery("text")); model.search(); runCurrent()
        model.search(more = true); runCurrent(); model.setActive(false)
        late.resume(SearchPage(listOf(textMessage(2)), 0)); runCurrent()
        val paused = model.state.value.search!!
        assertEquals(listOf("m4", "m3"), paused.hits.map { it.id }); assertEquals(3L, paused.nextBefore)
        assertTrue(!paused.busy && paused.error != null)
        service.messagesResult = { after, _, _ -> MessagesPage(emptyList(), after, listOf("m4"), 1,
            listOf(textMessage(3).copy(text = "replacement", editSequence = 8)), 8) }
        model.setActive(true); runCurrent(); assertTrue(model.state.value.search!!.hits.isEmpty())
        service.searchResult = { _, before -> assertEquals(3L, before); SearchPage(emptyList(), 0) }
        model.search(more = true); runCurrent()
        assertNull(model.state.value.search!!.error); assertEquals(0L, model.state.value.search!!.nextBefore)
        model.disconnect()
    }

    @Test fun searchRevocationClearsSessionButLate401FromPreviousSessionCannotRevokeNewCredential() = runTest {
        lateinit var late: Continuation<SearchPage>
        val service = FakeService().apply { searchResult = { _, _ -> suspendCoroutine { late = it } } }
        val model = connectedTimeline(service, textMessage(1))
        model.openSearch(); model.updateSearch(SearchQuery("private")); model.search(); runCurrent()
        model.disconnect(); model.connect(); runCurrent(); model.openSearch()
        val expired = FerryApiException(401, "invalid_token", "expired")
        late.resumeWith(Result.failure(expired)); runCurrent()
        assertEquals(ConnectionPhase.CONNECTED, model.state.value.phase); assertEquals(ChatSearch(), model.state.value.search)
        model.updateSearch(SearchQuery("new")); model.search(); runCurrent()
        late.resumeWith(Result.failure(expired)); runCurrent()
        assertEquals(ConnectionPhase.SETUP, model.state.value.phase); assertNull(model.state.value.search)
        assertTrue(model.state.value.messages.isEmpty())
    }

    @Test fun unsupportedHistoryIsNotEmptyOrRetriedAsAForwardReplay() = runTest {
        val service = FakeService().apply { historyResult = { _, _ -> throw PagingUnavailable() } }
        val model = connectedTimeline(service, imageMessage())
        assertTrue(model.state.value.incompatible); assertNull(model.state.value.timelinePage.before)
        assertTrue(model.state.value.statusMessage!!.contains("Update your Ferry server"))
        model.openFavorites(); model.openSearch(); model.loadEarlier(); advanceTimeBy(6_000); runCurrent()
        assertNull(model.state.value.search); assertTrue(!model.state.value.viewingFavorites)
        assertEquals(listOf(History.TIMELINE to 0L), service.historyCalls); assertTrue(service.messageCursors.isEmpty())
        model.disconnect()
    }

    @Test fun fiftyRecentMessagesAndFiftyIndependentFavoritesWithExclusiveContinuationAndNoReplay() = runTest {
        val all = (1..121).map(::textMessage)
        val service = FakeService().apply {
            for (i in 1..51) savedStars["m$i"] = FavoriteChange("m$i", true, i.toLong())
        }
        val model = connectedTimeline(service, *all.toTypedArray())
        assertEquals(all.takeLast(50), model.state.value.messages)
        assertEquals(listOf(121L), service.messageCursors); assertEquals(listOf(51L), service.favoriteCursors)
        assertEquals(72L, model.state.value.timelinePage.before); assertEquals(1, service.historyCalls.size)
        model.openFavorites(); runCurrent(); assertEquals(all.subList(1, 51).reversed(), model.state.value.favoriteRows)
        model.loadMoreFavorites(); model.loadMoreFavorites(); runCurrent(); model.loadMoreFavorites(); runCurrent()
        assertEquals(all.take(51).reversed(), model.state.value.favoriteRows); assertEquals(0L, model.state.value.favoritePage.before)
        val member = model.state.value.favoriteRows.last()
        assertTrue(model.revealFavorite(member)); model.closeFavorites()
        assertEquals(listOf(member) + all.takeLast(50), model.state.value.messages)
        model.loadEarlier(); model.loadEarlier(); runCurrent(); model.loadEarlier(); runCurrent(); model.loadEarlier(); runCurrent()
        assertEquals(all, model.state.value.messages); assertEquals(0L, model.state.value.timelinePage.before)
        assertEquals(listOf(History.TIMELINE to 0L, History.FAVORITES to 0L, History.FAVORITES to 2L,
            History.TIMELINE to 72L, History.TIMELINE to 22L), service.historyCalls)
        advanceTimeBy(2_000); runCurrent(); assertEquals(listOf(121L, 121L), service.messageCursors)
        model.disconnect()
    }

    @Test fun olderSnapshotCannotMoveFeedCursorsUndoStarsOrResurrectEditsAndRecalls() = runTest {
        val all = (1..100).map(::textMessage)
        val older = CompletableDeferred<HistoryPage>()
        val service = FakeService().apply { historyResult = { _, before ->
            if (before == 0L) HistoryPage(SearchPage(all.takeLast(50).reversed(), 51), 100, 11, 18, 23) else older.await()
        } }
        val model = connectedTimeline(service)
        model.loadEarlier(); runCurrent()
        val updated = textMessage(42).copy(text = "updated", editSequence = 19)
        service.messagesResult = { _, _, _ -> MessagesPage(listOf(textMessage(101)), 101, listOf("m49"), 12, listOf(updated), 19) }
        service.withFavorites = { page, _ -> page.copy(favoriteChanges = listOf(FavoriteChange("m48", false, 24)), nextFavoriteCursor = 24) }
        advanceTimeBy(2_000); runCurrent()
        assertEquals((51L..101L).toList(), model.state.value.messages.map { it.sequence }) // unloaded edit stays out
        older.complete(HistoryPage(SearchPage(all.take(50).reversed(), 0, listOf(FavoriteChange("m48", true, 9))), 500, 510, 540, 600)); runCurrent()
        val s = model.state.value
        assertEquals(((1L..101L) - 49L), s.messages.map { it.sequence }); assertEquals(updated, s.messages.single { it.id == updated.id })
        assertEquals(FavoriteChange("m48", false, 24), s.favorites.versions["m48"])
        advanceTimeBy(2_000); runCurrent()
        assertEquals(listOf(100L,100L,101L), service.messageCursors); assertEquals(listOf(11L,11L,12L), service.retractionCursors)
        assertEquals(listOf(18L,18L,19L), service.editCursors); assertEquals(listOf(23L,23L,24L), service.favoriteCursors)
        model.disconnect()
    }

    @Test fun closedFavoritePagesAndOldSessionSnapshotsCannotPublishOrRevoke() = runTest {
        lateinit var late: Continuation<HistoryPage>
        val peer = FakeService()
        val model = connectedTimeline(peer, textMessage(100))
        val initial = peer.historyResult
        peer.historyResult = { _, _ -> suspendCoroutine { late = it } }
        model.openFavorites(); runCurrent(); model.closeFavorites()
        late.resumeWith(Result.failure(FerryApiException(401, "old", "obsolete"))); runCurrent()
        assertEquals(ConnectionPhase.CONNECTED, model.state.value.phase); assertTrue(model.state.value.favoriteRows.isEmpty())
        model.disconnect(); model.connect(); runCurrent(); val old = late
        model.disconnect(); peer.historyResult = initial; model.connect(); runCurrent()
        old.resume(HistoryPage(SearchPage(listOf(textMessage(1)), 0), 10, 10, 10, 10)); runCurrent()
        assertEquals(listOf(textMessage(100)), model.state.value.messages); assertEquals(listOf(100L,100L), peer.messageCursors)
        model.disconnect()
    }

    @Test fun thePlayBarsGoToMessageLeavesOtherScreensAndRevealsTheOriginalInTheChat() = runTest {
        val song = imageMessage().copy(file = FerryFile("song.mp3", "audio/mpeg", 8, "/api/v1/files/m1"))
        val rows = listOf<FerryMessage>(song) + (2..60).map(::textMessage)
        val peer = FakeService().apply { savedStars[song.id] = FavoriteChange(song.id, true, 2) }
        val model = connectedTimeline(peer, *rows.toTypedArray())
        assertTrue(model.state.value.messages.none { it.id == song.id }) // older than the chat has loaded
        // Played from Favorites, then Go to message: read at its position, back to the chat, revealed there.
        model.openFavorites(); runCurrent()
        assertTrue(model.revealMessage(song)); runCurrent()
        val first = model.state.value.reveal!!
        assertEquals(song.id, first.id); assertTrue(!model.state.value.viewingFavorites)
        assertTrue(model.state.value.messages.any { it.id == song.id })
        model.finishReveal(first); assertNull(model.state.value.reveal)
        // From Settings, with the message already in the chat: no read, a new request.
        peer.liveResult = { _, _, _ -> error("already loaded") }
        model.openSettings(); runCurrent(); assertTrue(model.state.value.access != null)
        assertTrue(model.revealMessage(song)); assertNull(model.state.value.access)
        assertEquals(song.id, model.state.value.reveal?.id); assertTrue(model.state.value.reveal != first)
        // A selection refuses it; a message that is gone is reported, not revealed.
        model.finishReveal(model.state.value.reveal!!); model.startRecallSelection()
        assertTrue(!model.revealMessage(song)); model.cancelBulkRecall()
        val gone = song.copy(id = "m99", sequence = 99); peer.liveResult = { _, _, _ -> null }
        assertTrue(runCatching { model.revealMessage(gone) }.exceptionOrNull() is FerryProtocolException)
        assertNull(model.state.value.reveal)
        model.disconnect()
    }

    @Test fun targetedFavoriteJumpDoesNotUseCachedPendingContentOrAcceptALateLookup() = runTest {
        val all = (1..60).map(::textMessage)
        val peer = FakeService().apply { savedStars["m1"] = FavoriteChange("m1", true, 2) }
        val model = connectedTimeline(peer, *all.toTypedArray()); model.openFavorites(); runCurrent()
        val member = model.state.value.favoriteRows.single()
        lateinit var held: Continuation<FerryMessage?>
        peer.liveResult = { _, _, _ -> suspendCoroutine { held = it } }
        val delayed = async { runCatching { model.revealFavorite(member) } }; runCurrent()
        model.closeFavorites(); model.openFavorites(); runCurrent(); held.resume(member); runCurrent()
        assertTrue(delayed.await().isFailure); assertTrue(member !in model.state.value.messages)
        peer.liveResult = { id, seq, _ -> assertEquals(member.id, id); assertEquals(member.sequence, seq); textMessage(2) }
        assertTrue(runCatching { model.revealFavorite(member) }.exceptionOrNull() is FerryProtocolException)
        assertEquals(all.takeLast(50), model.state.value.messages); assertTrue(model.state.value.favoriteRows.isEmpty())
        assertEquals(listOf(60L), peer.messageCursors); model.disconnect()
    }

    @Test fun searchFiftyLoadsOnlyOnDemandAndUnloadedFavoriteWritesRespectVersions() = runTest {
        val all = (1..101).map(::textMessage)
        val calls = mutableListOf<Long>()
        val peer = FakeService().apply {
            searchResult = { _, before ->
                calls += before
                val matching = all.reversed().filter { before == 0L || it.sequence < before }
                val rows = matching.take(50)
                SearchPage(rows, if (matching.size > 50) rows.last().sequence else 0L,
                    rows.map { FavoriteChange(it.id, it.id == "m1", if (it.id == "m1") 7L else 0L) })
            }
            favoriteResult = { id, value -> FavoriteChange(id, value, 9) }
        }
        val model = connectedTimeline(peer, *all.toTypedArray())
        model.openSearch(); model.updateSearch(SearchQuery(kind = SearchKind.TEXT)); model.search(); runCurrent()
        assertEquals(50, model.state.value.search!!.hits.size); assertEquals(listOf(0L), calls)
        model.search(more = true); model.search(more = true); runCurrent(); model.search(more = true); runCurrent(); model.search(more = true); runCurrent()
        assertEquals(listOf(0L, 52L, 2L), calls); assertEquals(all.reversed(), model.state.value.search!!.hits)
        assertEquals(50, model.state.value.messages.size); assertTrue(model.state.value.favorites.starred("m1"))
        model.setFavorite("m1", false); runCurrent(); assertEquals(FavoriteChange("m1", false, 9), model.state.value.favorites.versions["m1"])
        assertEquals(listOf(101L), peer.messageCursors); model.disconnect()
    }

    @Test fun favoritePutsAreAcknowledgedOnceAndDoNotSkipChangesOrDeleteMessages() = runTest {
        val service = FakeService().apply { withFavorites = { page, cursor -> page.copy(nextFavoriteCursor = cursor) } }
        val model = connectedTimeline(service, imageMessage(), textMessage(2))
        model.updateDraft("keep"); model.pick("queued"); runCurrent()
        val pending = CompletableDeferred<FavoriteChange>()
        service.favoriteResult = { _, _ -> pending.await() }
        model.setFavorite("m1", true); model.setFavorite("m1", true); runCurrent()
        assertEquals(listOf("m1" to true), service.favoriteWrites)
        assertEquals(setOf("m1"), model.state.value.favorites.pending); assertTrue(!model.state.value.favorites.starred("m1"))
        pending.complete(FavoriteChange("m1", true, 5)); runCurrent()
        assertTrue(model.state.value.favorites.starred("m1")); assertTrue(model.state.value.favorites.pending.isEmpty())
        assertEquals(0L, model.state.value.favorites.pollCursor)
        service.withFavorites = { p, _ -> p.copy(favoriteChanges = listOf(FavoriteChange("m2", true, 2), FavoriteChange("m1", false, 3)), nextFavoriteCursor = 3) }
        advanceTimeBy(2_000); runCurrent()
        model.openFavorites(); runCurrent(); assertTrue(model.state.value.viewingFavorites)
        assertEquals(listOf(textMessage(2), imageMessage()), model.state.value.favoriteRows)
        assertTrue(!model.dropContent(listOf("unexpected"), temp.root) { error("Not over the timeline") })
        service.favoriteResult = { id, value -> FavoriteChange(id, value, 8) }
        model.setFavorite("m1", false); runCurrent(); advanceTimeBy(2_000); runCurrent()
        assertTrue(!model.state.value.favorites.starred("m1")); assertEquals(8L, model.state.value.favorites.versions["m1"]?.sequence)
        assertEquals(listOf(imageMessage(), textMessage(2)), model.state.value.messages)
        assertEquals(3L, model.state.value.favorites.pollCursor); assertTrue(service.retractCalls.isEmpty())
        model.closeFavorites(); assertTrue(!model.state.value.viewingFavorites)
        assertEquals("keep", model.state.value.draft); assertEquals("queued", model.state.value.files.single().file.uri); model.disconnect()
    }

    @Test fun confirmedUnstarActsOnlyOnTheAskedStarVersionStillShownWhereItWasAsked() = runTest {
        val service = FakeService().apply {
            listOf(FavoriteChange("m1", true, 4), FavoriteChange("m2", true, 5), FavoriteChange("m3", true, 6)).forEach { savedStars[it.id] = it }
            favoriteResult = { id, value -> FavoriteChange(id, value, 20) }
        }
        val model = connectedTimeline(service, textMessage(1), textMessage(2), textMessage(3))
        fun poll(change: FavoriteChange) {
            service.withFavorites = { p, _ -> p.copy(favoriteChanges = listOf(change), nextFavoriteCursor = change.sequence) }
            advanceTimeBy(2_000); runCurrent()
        }
        val stars = { model.state.value.favorites }
        val (first, second, third) = listOf("m1", "m2", "m3").map { stars().versions.getValue(it) }
        // Another device removed and restored m1's star while the dialog was open: a new version, not the asked one.
        poll(FavoriteChange("m1", false, 7)); poll(FavoriteChange("m1", true, 8))
        model.removeFavorite("m1", PreviewSurface.Timeline, first); runCurrent()
        assertTrue(stars().starred("m1")); assertEquals(8L, stars().versions["m1"]?.sequence)
        // Wrong message, a star that was not set, or another view than the one asked from.
        model.removeFavorite("m1", PreviewSurface.Timeline, second); model.removeFavorite("m2", PreviewSurface.Timeline, second.copy(favorite = false))
        model.removeFavorite("m2", PreviewSurface.Favorites, second); runCurrent()
        // Recalled before confirming.
        service.messagesResult = { after, _, _ -> MessagesPage(emptyList(), after, listOf("m3"), 1) }
        service.historyRows = service.historyRows.filterNot { it.id == "m3" }
        advanceTimeBy(2_000); runCurrent(); assertTrue(model.state.value.messages.none { it.id == "m3" })
        service.messagesResult = { after, retraction, _ -> MessagesPage(emptyList(), after, nextRetractionCursor = retraction) }
        model.removeFavorite("m3", PreviewSurface.Timeline, third); runCurrent()
        assertTrue(service.favoriteWrites.isEmpty())
        // The asked version, still shown where it was asked: on the Favorites view, then on the timeline.
        model.openFavorites(); runCurrent(); assertEquals(listOf("m2", "m1"), model.state.value.favoriteRows.map { it.id })
        model.removeFavorite("m2", PreviewSurface.Timeline, second); runCurrent(); assertTrue(service.favoriteWrites.isEmpty())
        model.removeFavorite("m2", PreviewSurface.Favorites, second); runCurrent()
        assertEquals(listOf("m2" to false), service.favoriteWrites); assertEquals(FavoriteChange("m2", false, 20), stars().versions["m2"])
        model.closeFavorites(); model.removeFavorite("m1", PreviewSurface.Timeline, stars().versions.getValue("m1")); runCurrent()
        assertEquals(listOf("m2" to false, "m1" to false), service.favoriteWrites); assertTrue(!stars().starred("m1"))
        model.disconnect()
    }

    @Test fun newerPollBeatsLateFavoriteSuccessAndFailureAndRecallBeatsBothStreams() = runTest {
        lateinit var late: Continuation<FavoriteChange>
        val service = FakeService().apply {
            withFavorites = { p, cursor -> p.copy(nextFavoriteCursor = cursor) }
            favoriteResult = { _, _ -> suspendCoroutine { late = it } }
        }
        val model = connectedTimeline(service, textMessage(1))
        fun poll(value: Boolean, version: Long) {
            service.withFavorites = { p, _ -> p.copy(favoriteChanges = listOf(FavoriteChange("m1", value, version)), nextFavoriteCursor = version) }
            advanceTimeBy(2_000); runCurrent()
        }
        model.setFavorite("m1", true); runCurrent(); poll(false, 7)
        late.resume(FavoriteChange("m1", true, 4)); runCurrent()
        assertEquals(FavoriteChange("m1", false, 7), model.state.value.favorites.versions["m1"])
        model.setFavorite("m1", true); runCurrent(); poll(true, 8)
        late.resumeWith(Result.failure(Exception("obsolete"))); runCurrent(); assertTrue(model.state.value.favorites.errors.isEmpty())
        model.setFavorite("m1", false); runCurrent(); late.resumeWith(Result.failure(Exception("offline"))); runCurrent()
        assertTrue(model.state.value.favorites.errors.getValue("m1").contains("offline")); assertTrue(model.state.value.favorites.starred("m1"))
        model.setFavorite("m1", false); runCurrent()
        service.messagesResult = { after, _, _ -> MessagesPage(listOf(textMessage(1)), after, listOf("m1"), 1) }
        poll(true, 11); late.resume(FavoriteChange("m1", false, 12)); runCurrent()
        assertTrue(model.state.value.messages.isEmpty()); assertTrue(model.state.value.favorites.versions.isEmpty())
        assertTrue(model.state.value.favorites.errors.isEmpty()); assertTrue(model.state.value.favorites.pending.isEmpty()); model.disconnect()
    }

    @Test fun favoriteRevocationOnlyAppliesToTheLiveSession() = runTest {
        lateinit var late: Continuation<FavoriteChange>
        val service = FakeService().apply {
            withFavorites = { p, cursor -> p.copy(nextFavoriteCursor = cursor) }
            favoriteResult = { _, _ -> suspendCoroutine { late = it } }
        }
        val model = connectedTimeline(service, textMessage(1))
        model.setFavorite("m1", true); runCurrent(); model.disconnect(); model.connect(); runCurrent()
        val revoked = Result.failure<FavoriteChange>(FerryApiException(401, "invalid_token", "expired"))
        model.setFavorite("m1", true); val old = late; runCurrent()
        old.resumeWith(revoked); runCurrent(); assertEquals(ConnectionPhase.CONNECTED, model.state.value.phase)
        assertEquals(setOf("m1"), model.state.value.favorites.pending)
        model.openFavorites(); late.resumeWith(revoked); runCurrent(); assertEquals(ConnectionPhase.SETUP, model.state.value.phase)
        assertTrue(!model.state.value.viewingFavorites); assertEquals(Favorites(), model.state.value.favorites); assertTrue(model.state.value.messages.isEmpty())
    }

    @Test fun openingGatePrecedesCredentialRestoreAndPickerResultSurvivesOnlyInMemory() = runTest {
        val server = "http://ferry.local"
        val settings = MemorySettings(origin = server, record = OpeningPassword.create("local"))
        var sessions = 0; var reads = 0
        val credentials = object : CredentialStore by MemoryCredentials() { override fun token(origin: String): String { reads++; return "device-token" } }
        val peer = FakeService().apply { sessionResult = { sessions++; device() } }
        fun fresh() = FerryViewModel(peer, credentials, settings, MemoryContentStore(), "Android", this, StandardTestDispatcher(testScheduler))
        val model = fresh(); model.setActive(true); model.start(); model.connect(); runCurrent()
        model.unlock("wrong"); runCurrent(); assertTrue(model.state.value.locked); assertEquals(0, reads); assertTrue(peer.messageCursors.isEmpty())
        model.unlock("local"); runCurrent(); assertEquals(1, reads); assertEquals(1, sessions); assertEquals(device(), model.state.value.currentDevice)
        assertTrue(model.startPicker(PickKind.Files, null)); model.setActive(false); model.pickerResult(PickKind.Files, listOf("content://picked"))
        val requests = peer.messageCursors.toList(); model.setActive(true); model.start(); advanceTimeBy(5000); runCurrent()
        assertTrue(model.state.value.locked); assertTrue(model.state.value.files.isEmpty()); assertEquals(requests, peer.messageCursors)
        model.unlock("local"); runCurrent(); assertEquals("content://picked", model.state.value.files.single().file.uri)
        model.setActive(false, keepOpening = true); model.setActive(true); runCurrent() // same retained model across rotation
        assertTrue(!model.state.value.locked); model.setActive(false); assertTrue(model.state.value.locked)
        val cold = fresh(); cold.setActive(true); cold.start(); runCurrent(); assertTrue(cold.state.value.locked); assertEquals(1, reads)
        settings.record = "broken"; cold.unlock("local"); runCurrent(); assertTrue(cold.state.value.locked); assertEquals(1, reads)
        settings.record = null; cold.unlock("local"); runCurrent(); assertTrue(cold.state.value.locked); assertEquals(1, reads)
        model.disconnect(); cold.disconnect()
    }

    @Test fun changingAndDisablingRequireCurrentLocalPasswordAndNeverSendItToServer() = runTest {
        val peer = FakeService(); val model = model(peer, this)
        model.openSettings(); model.changeLock("", "first"); runCurrent(); assertTrue(model.state.value.lockConfigured)
        model.changeLock("wrong", "second"); runCurrent(); assertTrue(model.state.value.lockError != null)
        model.changeLock("wrong", null); runCurrent(); assertTrue(model.state.value.lockConfigured)
        model.changeLock("first", "second"); runCurrent(); model.setActive(false); model.setActive(true)
        model.unlock("first"); runCurrent(); assertTrue(model.state.value.locked)
        model.unlock("second"); runCurrent(); assertTrue(!model.state.value.locked)
        model.changeLock("second", null); runCurrent(); model.setActive(false); model.setActive(true)
        assertTrue(!model.state.value.locked && !model.state.value.lockConfigured); assertTrue(peer.messageCursors.isEmpty())
    }

    @Test fun sharedPasswordWritesRequireKnownStateAndOnlyRemoveCanDisable() = runTest {
        val calls = mutableListOf<String?>()
        val peer = FakeService().apply { accessResult = { calls += it; it != "" } }
        val model = connectedTimeline(peer)
        model.openSettings(); assertEquals(AccessPanel(busy = true), model.state.value.access)
        model.removeSharedPassword(); model.setSharedPassword("premature"); runCurrent()
        assertEquals(AccessPanel(true), model.state.value.access)
        model.changeLock("", "local only"); runCurrent()
        model.setSharedPassword(""); model.setSharedPassword(" "); runCurrent(); assertEquals(listOf<String?>(null), calls)
        model.setSharedPassword("new shared"); runCurrent(); model.removeSharedPassword(); runCurrent()
        assertEquals(AccessPanel(false), model.state.value.access); assertTrue(model.state.value.lockConfigured)
        model.removeSharedPassword(); model.setSharedPassword("set shared"); runCurrent()
        peer.accessResult = { calls += it; error("Unavailable") }
        model.requestAccess(); assertNull(model.state.value.access?.required); runCurrent()
        assertEquals(AccessPanel(error = "Unavailable"), model.state.value.access)
        model.removeSharedPassword(); model.setSharedPassword("unknown"); runCurrent()
        assertEquals(listOf(null, "new shared", "", "set shared", null), calls)
        model.disconnect()
    }

    @Test fun linkPreviewIsBoundToTheExactLiveMessageTokenAndRejectsLateEditsAndHiddenSurfaces() = runTest {
        val url = "HTTPS://Example.org/%6dap?q=%2F#top"
        val message = textMessage(1).copy(text = "See ($url).")
        val pending = CompletableDeferred<LinkPreview>()
        val calls = mutableListOf<Pair<String, String>>()
        val peer = FakeService().apply { previewResult = { id, raw -> calls += id to raw; pending.await() } }
        val model = connectedTimeline(peer, message)
        assertTrue(calls.isEmpty())
        assertTrue(runCatching { model.loadLinkPreview(message, url.lowercase()) }.isFailure)
        val tapped = async { runCatching { model.loadLinkPreview(message, url) } }
        runCurrent(); assertEquals(listOf(message.id to url), calls)
        val edited = message.copy(text = "Replaced", editSequence = 1)
        peer.messagesResult = { _, _, _ -> MessagesPage(emptyList(), 1, editedMessages = listOf(edited), nextEditCursor = 1) }
        advanceTimeBy(2001); runCurrent(); pending.complete(LinkPreview("Old", null, null))
        assertTrue(tapped.await().isFailure)
        assertTrue(runCatching { model.loadLinkPreview(message, url) }.isFailure)
        model.openSettings(); model.updateDisplay(DisplayOptions(linkCards = false)); model.closeSettings()
        assertTrue(runCatching { model.loadLinkPreview(edited, url) }.isFailure)
        assertEquals(1, calls.size); model.disconnect()
    }

    @Test fun metadataWaitersRecheckVisibilityAndRememberEachSuccessOrFailureInThisSessionOnly() = runTest {
        val a = "HTTPS://M.YOUTUBE.COM:443/shorts/aB_c-123456#original"
        val b = "https://github.com/example/project"
        val c = "https://example.org/empty"
        val row = textMessage(1).copy(text = "$a $b $c")
        val held = CompletableDeferred<LinkPreview>(); val calls = mutableListOf<String>()
        val peer = FakeService().apply { previewResult = { _, raw ->
            calls += raw; when (raw) { a -> held.await(); b -> error("no metadata"); else -> error("must not fetch") }
        } }
        val model = connectedTimeline(peer, row)
        var visible = true
        val first = async { model.loadLinkPreview(row, a) }
        val hidden = async { runCatching { model.loadLinkPreview(row, c) { visible } } }
        val canceled = async { model.loadLinkPreview(row, c) }
        val second = async { model.loadLinkPreview(row, b) }
        runCurrent(); assertEquals(listOf(a), calls); canceled.cancel(); visible = false
        held.complete(LinkPreview("Ferry landing", null, null)); assertEquals("Ferry landing", first.await()?.title)
        assertTrue(hidden.await().isFailure); assertNull(second.await()); assertEquals(listOf(a, b), calls)
        repeat(4) { assertNull(model.loadLinkPreview(row, b)); assertEquals("Ferry landing", model.loadLinkPreview(row, a)?.title) }
        model.openSettings(); model.updateDisplay(DisplayOptions(automaticYouTubeThumbnails = false)); model.closeSettings()
        assertTrue(runCatching { model.loadLinkPreview(row, a) }.isFailure); assertNull(model.loadLinkPreview(row, b))
        model.openSettings(); model.updateDisplay(DisplayOptions(linkCards = false)); model.closeSettings()
        assertTrue(runCatching { model.loadLinkPreview(row, b) }.isFailure); assertEquals(listOf(a,b), calls)
        model.openSettings(); model.updateDisplay(DisplayOptions()); model.closeSettings(); model.disconnect(); model.connect(); runCurrent()
        model.loadLinkPreview(row, a); assertEquals(listOf(a,b,a), calls); model.disconnect()
    }

    @Test fun oversizedPasteModesPreserveDraftBytesAndNeverPublish() = runTest {
        val sends = mutableListOf<String>(); val peer = FakeService().apply { sendTextResult = { sends += it; textMessage(1) } }
        val model = connectedComposer(MemoryContentStore(), peer)
        val exact = "é".repeat(32768); val long = exact + "!"; model.updateDraft("before")
        assertTrue(!model.longPaste(exact)); assertTrue(model.longPaste(long)); assertEquals(long, model.state.value.pasteOffer)
        model.finishPaste(false); assertEquals("before", model.state.value.draft); assertTrue(model.state.value.files.isEmpty())
        model.longPaste(long); model.finishPaste(true); assertTrue(model.state.value.files.single().file.bytes!!.contentEquals(long.toByteArray()))
        model.clearFiles(); model.openSettings(); model.updateDisplay(model.state.value.display.copy(paste = PasteChoice.Queue)); model.closeSettings()
        model.longPaste(long); assertNull(model.state.value.pasteOffer); assertEquals("Pasted text.txt", model.state.value.files.single().file.name)
        model.clearFiles(); model.openSettings(); model.updateDisplay(model.state.value.display.copy(offerTextFile = false)); model.closeSettings()
        assertTrue(!model.longPaste(long)); model.updateDraft(long); model.send(); runCurrent(); assertEquals(long, model.state.value.draft)
        assertTrue(model.state.value.sendError!!.contains("64 KiB")); assertTrue(sends.isEmpty()); assertTrue(peer.batches.isEmpty()); model.disconnect()
    }

    @Test fun newFilesAddedToRetryAreNotAdoptedByOldBatch() = runTest {
        var uploads = 0; val peer = FakeService().apply { sendFileResult = { if (++uploads == 2) error("offline"); textMessage(uploads) } }
        val model = connectedComposer(MemoryContentStore(), peer); model.pick("a", "b"); runCurrent(); model.send(); runCurrent()
        model.pick("c", "d"); runCurrent(); model.send(); runCurrent(); model.pick("e"); runCurrent(); model.send(); runCurrent()
        val ids = peer.batches; assertEquals(6, ids.size); assertTrue(ids[0] != null && ids[0] == ids[1] && ids[1] == ids[2]);
        assertTrue(ids[3] != null && ids[3] != ids[2] && ids[3] == ids[4]); assertNull(ids[5]); model.disconnect()
    }

    @Test fun recordingQueuesOnlyOnStopAndOnlyExplicitSendConsumesIt() = runTest {
        val content = MemoryContentStore()
        val attempts = mutableListOf<String>(); val payloads = mutableListOf<String>()
        val peer = FakeService().apply { sendFileResult = { selected ->
            attempts += selected.name
            if (selected.mediaType == "audio/mp4") {
                payloads += selected.open(content).bufferedReader().use { it.readText() }
                if (payloads.size == 1) error("unconfirmed")
            }
            textMessage(attempts.size)
        } }
        val model = connectedComposer(content, peer)
        model.updateDraft("keep text"); model.pick("old"); runCurrent()
        model.requestVoice(); val ticket = model.state.value.voice!!.ticket
        model.requestVoice(); model.send(); runCurrent()
        assertEquals(ticket, model.state.value.voice!!.ticket); assertTrue(attempts.isEmpty())
        val output = VoiceFile(temp.root)
        java.io.FileOutputStream(output.fd).use { stream ->
            stream.write("stand-in for encoded bytes".toByteArray())
            var closes = 0
            model.voicePermission(ticket, true) { object : VoiceCapture {
                override fun finish() = output.take()
                override fun close() { closes++; output.close() }
            } }
            model.voicePermission(ticket, true) { error("duplicate start") }
            model.send(); runCurrent(); assertTrue(attempts.isEmpty())
            assertTrue(temp.root.listFiles()!!.isEmpty()) // No named audio file, even while recording.
            model.finishVoice(ticket); model.finishVoice(ticket); runCurrent()
            assertEquals(1, closes); assertTrue(attempts.isEmpty()); assertNull(model.state.value.voice)
            val (original, voice) = model.state.value.files
            assertEquals("old", original.file.uri); assertTrue(voice.file.name.endsWith(".m4a"))
            assertEquals("audio/mp4", voice.file.mediaType); assertEquals("keep text", model.state.value.draft)
            model.send(); runCurrent(); assertEquals(voice.id, model.state.value.files.single().id)
            assertEquals("unconfirmed", model.state.value.files.single().error)
            model.send(); runCurrent(); assertTrue(model.state.value.files.isEmpty())
            assertEquals(listOf(original.file.name, voice.file.name, voice.file.name), attempts)
            assertEquals(List(2) { "stand-in for encoded bytes" }, payloads)
            assertTrue(runCatching { voice.file.open(content) }.exceptionOrNull() is ClosedChannelException)
            assertEquals("keep text", model.state.value.draft)
        }
        model.disconnect()
    }

    @Test fun permissionAndRecorderCallbacksCannotRestartOrAffectAnotherTake() = runTest {
        val model = connectedComposer(MemoryContentStore())
        model.requestVoice(); val stale = model.state.value.voice!!.ticket
        model.disconnect(); model.connect(); runCurrent()
        model.updateDraft("private"); model.pick("keep"); runCurrent()
        val files = model.state.value.files
        model.requestVoice(); val denied = model.state.value.voice!!.ticket
        var starts = 0; var releases = 0; var finishes = 0
        var lateError: (() -> Unit)? = null
        val open: (() -> Unit) -> VoiceCapture = { report ->
            starts++; lateError = report
            object : VoiceCapture {
                override fun finish(): SelectedContent { finishes++; error("no valid frames") }
                override fun close() { releases++ }
            }
        }
        model.voicePermission(stale, true, open); model.voicePermission(denied, false, open)
        assertEquals(0, starts); assertNull(model.state.value.voice); assertTrue(model.state.value.sendError!!.contains("permission"))
        fun begin(): Long {
            model.requestVoice(); val t = model.state.value.voice!!.ticket
            model.voicePermission(t, true, open); return t
        }
        val canceled = begin(); val oldCallback = lateError!!; model.discardVoice(canceled)
        val live = begin(); oldCallback(); model.finishVoice(canceled)
        assertEquals(live, model.state.value.voice!!.ticket)
        model.finishVoice(live); assertTrue(model.state.value.sendError!!.contains("No usable audio"))
        begin(); lateError!!(); assertNull(model.state.value.voice)
        begin(); model.openSearch(); assertNull(model.state.value.voice); model.closeSearch()
        begin(); model.setActive(false); model.setActive(true); runCurrent(); assertNull(model.state.value.voice)
        begin(); model.openSettings(); model.changeLock("", "secret"); runCurrent(); model.closeSettings()
        begin(); model.setActive(false); model.setActive(true); assertTrue(model.state.value.locked)
        lateError!!(); assertEquals(7, starts); assertEquals(starts, releases); assertEquals(1, finishes)
        assertEquals(files, model.state.value.files); assertEquals("private", model.state.value.draft)
        model.disconnect()
    }

    @Test fun durationLimitStagesOnceWithoutSendingAndFullQueueDoesNotRequestTheMic() = runTest {
        val peer = FakeService(); val model = connectedComposer(MemoryContentStore(), peer)
        model.pick(*Array(MAX_QUEUED_FILES - 1) { "queued$it" }); runCurrent()
        model.requestVoice(); val ticket = model.state.value.voice!!.ticket
        var closes = 0
        model.voicePermission(ticket, true) { object : VoiceCapture {
            override fun finish() = SelectedContent("", "Voice.m4a", "audio/mp4", 10)
            override fun close() { closes++ }
        } }
        advanceTimeBy(VOICE_LIMIT_MS - 1); runCurrent(); assertTrue(model.state.value.voice!!.recording)
        advanceTimeBy(1); runCurrent(); assertEquals(1, closes)
        assertEquals(MAX_QUEUED_FILES, model.state.value.files.size); assertEquals("Voice.m4a", model.state.value.files.last().file.name)
        model.requestVoice(); assertNull(model.state.value.voice); assertTrue(peer.batches.isEmpty()); model.disconnect()
    }

    @Test fun emptyVoiceFileCannotBeStagedAndClosingReclaimsItsDescriptor() {
        val output = VoiceFile(temp.root); val fd = output.fd
        assertTrue(runCatching { output.take() }.isFailure); output.close()
        assertTrue(!fd.valid()); assertTrue(temp.root.listFiles()!!.isEmpty())
    }

    @Test fun confirmedPhotoWaitsForForegroundAndExplicitSendRetriesOnlyTheImmutableSnapshot() = runTest {
        val content = MemoryContentStore()
        val jpeg = byteArrayOf(-1, -40, -1, 12, 34)
        val attempts = mutableListOf<String>()
        val peer = FakeService().apply { sendFileResult = { file ->
            attempts += file.mediaType
            if (file.mediaType == "image/jpeg") {
                assertTrue(file.open(content).use { it.readBytes() }.contentEquals(jpeg))
                if (attempts.size == 2) error("unconfirmed")
            }
            textMessage(attempts.size)
        } }
        val model = connectedComposer(content, peer)
        model.updateDraft("keep this"); model.pick("existing"); runCurrent()
        var revoked = 0
        val shot = model.startCamera { CameraFiles(temp.root).create(CameraKind.Photo) { revoked++ } }!!
        model.requestVoice(); model.send(); model.clearFiles(); runCurrent()
        assertNull(model.state.value.voice); assertTrue(attempts.isEmpty()); assertTrue(!model.state.value.canAddFiles)
        model.setActive(false)
        java.io.RandomAccessFile(shot.file, "rw").use { cameraFd ->
            cameraFd.write(jpeg)
            model.cameraResult(shot.ticket, true); model.cameraResult(shot.ticket, false)
            assertEquals(1, revoked); assertTrue(!shot.file.exists()); runCurrent()
            assertEquals("existing", model.state.value.files.single().file.uri)
            // An open camera FD outlives URI revocation. It must not edit either upload attempt.
            cameraFd.seek(0); cameraFd.write(ByteArray(jpeg.size))
            model.setActive(true); runCurrent()
            val queued = model.state.value.files.last()
            assertTrue(queued.file.name.endsWith(".jpg")); assertNull(model.state.value.cameraTicket)
            assertTrue(attempts.isEmpty()); model.send(); runCurrent()
            assertEquals(queued.id, model.state.value.files.single().id); assertEquals("unconfirmed", model.state.value.files.single().error)
            model.send(); runCurrent(); assertTrue(model.state.value.files.isEmpty())
            assertTrue(runCatching { queued.file.open(content) }.exceptionOrNull() is ClosedChannelException)
        }
        assertEquals(listOf("application/octet-stream", "image/jpeg", "image/jpeg"), attempts)
        assertEquals("keep this", model.state.value.draft); model.disconnect()
    }

    @Test fun cameraReturnKeepsOpeningLockAcrossPauseAndRebindAndQueuesOnlyAfterUnlock() = runTest {
        val peer = FakeService().apply { joinResult = { AccessClaim(device(), "token") } }
        val model = model(peer, this); model.start(); model.updateServerAddress("http://ferry.local"); model.connect(); runCurrent()
        model.openSettings(); model.changeLock("", "local"); runCurrent(); model.closeSettings()
        model.updateDraft("private"); model.pick("prior"); runCurrent()
        val shot = model.startCamera { CameraFiles(temp.root).create(CameraKind.Video) {} }!!
        model.cameraLaunched(shot.ticket); assertTrue(model.state.value.locked) // Even in multi-window without onStop.
        model.setActive(false, keepOpening = true)
        assertEquals(shot.ticket, model.awaitingCameraTicket) // New Activity rebinds this exact key; no relaunch.
        shot.file.writeBytes(byteArrayOf(0, 0, 0, 16) + "ftypiso6".toByteArray() + ByteArray(4))
        model.cameraResult(shot.ticket, true); assertNull(model.awaitingCameraTicket); runCurrent()
        model.setActive(true); model.unlock("wrong"); runCurrent()
        assertTrue(model.state.value.locked); assertEquals("prior", model.state.value.files.single().file.uri)
        model.unlock("local"); runCurrent(); model.cameraResult(shot.ticket, true)
        assertEquals(listOf("application/octet-stream", "video/mp4"), model.state.value.files.map { it.file.mediaType })
        assertTrue(model.state.value.files.last().file.name.endsWith(".mp4")); assertTrue(peer.batches.isEmpty())
        assertEquals("private", model.state.value.draft); model.disconnect()
    }

    @Test fun canceledLateAndInterruptedCameraRequestsCannotConsumeOrClearTheNextTicket() = runTest {
        val model = connectedComposer(MemoryContentStore()); model.updateDraft("keep"); model.pick("before"); runCurrent()
        val revoked = mutableListOf<java.io.File>()
        fun take() = model.startCamera { CameraFiles(temp.root).create(CameraKind.Photo, revoked::add) }!!
        val canceled = take(); canceled.file.writeText("partial"); model.cameraResult(canceled.ticket, false)
        assertTrue(!canceled.file.exists()); assertNull(model.state.value.sendError)
        val old = take(); model.openSearch(); model.closeSearch(); assertTrue(!old.file.exists())
        assertEquals("before", model.state.value.files.single().file.uri); assertEquals("keep", model.state.value.draft)
        val copying = take(); copying.file.writeBytes(byteArrayOf(-1, -40, -1, 0)); model.cameraResult(copying.ticket, true)
        model.disconnect(); model.connect(); runCurrent() // IO dispatched for the old session cannot append.
        model.updateDraft("new"); val live = take()
        for (stale in listOf(canceled, old, copying)) model.cameraResult(stale.ticket, true)
        assertEquals(live.ticket, model.awaitingCameraTicket); assertTrue(live.file.exists()); assertTrue(model.state.value.files.isEmpty())
        assertEquals("new", model.state.value.draft); model.disconnect()
        assertEquals(listOf(canceled.file, old.file, copying.file, live.file), revoked)
        assertTrue(temp.root.walk().none { it.isFile })
    }

    @Test fun cameraErrorsAreVisibleAndBusyOrFullComposerNeverAllocatesAnOutput() = runTest {
        val model = connectedComposer(MemoryContentStore()); model.updateDraft("keep")
        model.pick(*Array(MAX_QUEUED_FILES - 1) { "existing$it" })
        fun blocked() { assertNull(model.startCamera { throw AssertionError("must not allocate") }) }
        blocked(); runCurrent() // Picker preparation.
        val before = model.state.value.files
        model.requestVoice(); blocked(); model.discardVoice()
        assertTrue(model.startPicker(PickKind.Files, null)); blocked(); model.pickerResult(PickKind.Files, emptyList())
        fun take() = model.startCamera { CameraFiles(temp.root).create(CameraKind.Video) {} }!!
        val unavailable = take(); blocked(); model.cameraResult(unavailable.ticket, false, "No system camera")
        assertEquals("No system camera", model.state.value.sendError)
        val empty = take(); model.cameraResult(empty.ticket, true); runCurrent()
        assertTrue(model.state.value.sendError!!.contains("returned no video"))
        val large = take(); java.io.RandomAccessFile(large.file, "rw").use { it.setLength(FerryFileLimit.MAX_BYTES + 1) }
        model.cameraResult(large.ticket, true); runCurrent(); assertTrue(model.state.value.sendError!!.contains("512 MiB"))
        assertEquals(before, model.state.value.files); assertEquals("keep", model.state.value.draft)
        model.send(); blocked(); runCurrent(); model.pick("last"); runCurrent(); blocked()
        assertEquals(MAX_QUEUED_FILES, model.state.value.files.size); assertTrue(temp.root.walk().none { it.isFile })
        model.disconnect()
    }

    private fun FerryViewModel.pick(vararg uris: String) = finishFilePick(beginFilePick(), uris.toList())

    private fun TestScope.connectedComposer(content: ContentStore, service: FakeService = FakeService()): FerryViewModel {
        service.joinResult = { AccessClaim(device(), "token") }
        return model(service, this, content).also {
            it.updateServerAddress("http://10.0.0.2:42817")
            it.connect()
            runCurrent()
        }
    }

    private fun TestScope.connectedTimeline(service: FakeService, vararg rows: FerryMessage): FerryViewModel {
        service.joinResult = { AccessClaim(device(), "token") }
        service.historyRows = rows.toList()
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
        downloads: DownloadHost? = null,
    ): FerryViewModel {
        val dispatcher = StandardTestDispatcher(scope.testScheduler)
        return FerryViewModel(
            service, MemoryCredentials(), MemorySettings(), contentStore, "Android", scope, dispatcher,
            elapsedMillis = { scope.testScheduler.currentTime }, downloads = downloads,
        )
    }

    private fun device() = FerryDevice(
        "0123456789abcdef0123456789abcdef", "Pixel", DeviceKind.ANDROID, "2026-08-30T10:00:00Z",
    )

    private class FakeService : FerryService {
        var storageCalls = 0
        var storageResult: suspend () -> ServerStorage = { error("unexpected storage request") }
        override suspend fun serverStorage(endpoint: ServerEndpoint, token: String): ServerStorage {
            storageCalls++
            return storageResult()
        }
        var historyRows: List<FerryMessage> = emptyList()
        var liveResult: suspend (String, Long, Long) -> FerryMessage? = { id, seq, _ -> historyRows.singleOrNull { it.id == id && it.sequence == seq } }
        override suspend fun liveMessage(endpoint: ServerEndpoint, token: String, id: String, sequence: Long, afterRetraction: Long) =
            liveResult(id, sequence, afterRetraction)
        val savedStars = mutableMapOf<String, FavoriteChange>()
        val historyCalls = mutableListOf<Pair<History, Long>>()
        var historyResult: suspend (History, Long) -> HistoryPage = { kind, before ->
            val matches = historyRows.sortedByDescending { it.sequence }.filter { (before == 0L || it.sequence < before) &&
                (kind == History.TIMELINE || savedStars[it.id]?.favorite == true) }
            val rows = matches.take(FerryJson.HISTORY_LIMIT)
            HistoryPage(SearchPage(rows, if (rows.size < matches.size) rows.last().sequence else 0L, rows.mapNotNull { savedStars[it.id] }),
                historyRows.maxOfOrNull { it.sequence } ?: 0L, 0L, 0L, savedStars.values.maxOfOrNull { it.sequence } ?: 0L)
        }
        val scopes = mutableListOf<String>()
        override suspend fun history(endpoint: ServerEndpoint, token: String, kind: History, before: Long): HistoryPage {
            scopes += endpoint.timeline
            historyCalls += kind to before
            return historyResult(kind, before)
        }
        private fun record(change: FavoriteChange) {
            if (change.sequence > (savedStars[change.id]?.sequence ?: 0L)) savedStars[change.id] = change
        }
        var joinResult: suspend () -> AccessClaim = { error("unexpected join") }
        var sessionResult: suspend () -> FerryDevice = { error("unexpected session") }
        var sendTextResult: suspend (String) -> FerryMessage = { error("unexpected send") }
        var sendFileResult: suspend (SelectedContent) -> FerryMessage = { error("unexpected file send") }
        var downloadResult: suspend () -> Unit = { }
        var attachmentResult: suspend () -> ByteArray = { error("unexpected attachment") }
        var playbackResult: suspend (FerryMessage.File) -> String = { error("unexpected playback") }
        override suspend fun playbackUrl(endpoint: ServerEndpoint, token: String, message: FerryMessage.File) = playbackResult(message)
        var searchResult: suspend (SearchQuery, Long) -> SearchPage = { _, _ -> error("unexpected search") }
        override suspend fun search(endpoint: ServerEndpoint, token: String, query: SearchQuery, before: Long) = searchResult(query, before)
        var attachmentCalls = 0
        val messageCursors = mutableListOf<Long>()
        val editCursors = mutableListOf<Long>()
        val retractionCursors = mutableListOf<Long>()
        val favoriteCursors = mutableListOf<Long?>()
        val favoriteWrites = mutableListOf<Pair<String, Boolean>>()
        var favoriteResult: suspend (String, Boolean) -> FavoriteChange = { _, _ -> error("unexpected favorite") }
        var withFavorites: suspend (MessagesPage, Long?) -> MessagesPage = { page, cursor -> page.copy(nextFavoriteCursor = cursor) }
        override suspend fun setFavorite(endpoint: ServerEndpoint, token: String, id: String, favorite: Boolean): FavoriteChange {
            favoriteWrites += id to favorite
            return favoriteResult(id, favorite).also(::record)
        }
        var editResult: suspend (String, String, Long) -> FerryMessage.Text = { _, _, _ -> error("unexpected edit") }
        var messagesResult: suspend (Long, Long, Long) -> MessagesPage = { after, retraction, _ ->
            MessagesPage(emptyList(), after, nextRetractionCursor = retraction)
        }
        val retractCalls = mutableListOf<String>()
        var retractResult: suspend (String) -> Unit = { error("unexpected recall") }
        override suspend fun join(endpoint: ServerEndpoint, deviceName: String, password: String) = joinResult()
        override suspend fun session(endpoint: ServerEndpoint, token: String) = sessionResult()
        override suspend fun editText(endpoint: ServerEndpoint, token: String, id: String, text: String, expectedEditSequence: Long) =
            editResult(id, text, expectedEditSequence)
        override suspend fun messages(endpoint: ServerEndpoint, token: String, after: Long, afterRetraction: Long, afterEdit: Long, afterFavorite: Long?, afterTag: Long?): MessagesPage {
            messageCursors += after
            editCursors += afterEdit
            retractionCursors += afterRetraction
            favoriteCursors += afterFavorite
            return withFavorites(messagesResult(after, afterRetraction, afterEdit), afterFavorite).also { it.favoriteChanges.forEach(::record) }
        }
        override suspend fun retract(endpoint: ServerEndpoint, token: String, id: String) {
            retractCalls += id
            retractResult(id)
        }
        val sentTo = mutableListOf<String>()
        override suspend fun sendText(endpoint: ServerEndpoint, token: String, text: String): FerryMessage {
            sentTo += endpoint.timeline; return sendTextResult(text)
        }
        val replies = mutableListOf<String?>()
        override suspend fun sendText(endpoint: ServerEndpoint, token: String, text: String, expiresIn: Long?, replyTo: String?): FerryMessage {
            replies += replyTo; return if (replyTo == null) sendText(endpoint, token, text, expiresIn) else { sentTo += endpoint.timeline; sendTextResult(text) }
        }
        val groupReplies = mutableListOf<String>()
        override suspend fun sendText(endpoint: ServerEndpoint, token: String, text: String, expiresIn: Long?, replyTo: String?, replyGroup: Boolean): FerryMessage {
            if (replyGroup) groupReplies += replyTo!!
            return sendText(endpoint, token, text, expiresIn, replyTo)
        }
        var features: ServerFeatures? = null
        val progressCalls = mutableListOf<Pair<String?, Long?>>()
        var progressResult: suspend (String?, Long?) -> ProgressView = { _, _ -> throw FerryApiException(404, "timeline_not_found", "not managed") }
        override suspend fun aiProgress(endpoint: ServerEndpoint, token: String, timeline: String, epoch: String?, after: Long?): ProgressView {
            progressCalls += epoch to after; return progressResult(epoch, after)
        }
        var remotePhoto: DevicePhoto? = null
        var remoteName: String? = null
        val profileWrites = mutableListOf<String>()
        override suspend fun devicePhoto(endpoint: ServerEndpoint, token: String, id: String): DevicePhoto =
            remotePhoto ?: throw FerryApiException(404, "not_found", "no photo")
        override suspend fun setDevicePhoto(endpoint: ServerEndpoint, token: String, id: String, png: ByteArray): String {
            profileWrites += "photo:${png.joinToString(",")}"; remotePhoto = DevicePhoto(png, "00000000000000aa"); return "00000000000000aa"
        }
        override suspend fun removeDevicePhoto(endpoint: ServerEndpoint, token: String, id: String) { profileWrites += "photo:-"; remotePhoto = null }
        override suspend fun devices(endpoint: ServerEndpoint, token: String) =
            listOf(FerryDevice("0123456789abcdef0123456789abcdef", "Pixel", DeviceKind.ANDROID, "2026-08-30T10:00:00Z", displayName = remoteName))
        override suspend fun setDisplayName(endpoint: ServerEndpoint, token: String, id: String, name: String): String {
            profileWrites += "name:$name"; remoteName = name; return name
        }
        override suspend fun removeDisplayName(endpoint: ServerEndpoint, token: String, id: String) { profileWrites += "name:-"; remoteName = null }
        override suspend fun sessionInfo(endpoint: ServerEndpoint, token: String): SessionInfo =
            features?.let { SessionInfo(FerryDevice("0123456789abcdef0123456789abcdef", "Pixel", DeviceKind.ANDROID, "2026-08-30T10:00:00Z"), it) } ?: SessionInfo(session(endpoint, token))
        var timelinesResult: suspend () -> List<TimelineInfo> = { throw FerryApiException(404, "not_found", "old server") }
        override suspend fun timelines(endpoint: ServerEndpoint, token: String) = timelinesResult()
        var detailResult: suspend (String) -> TimelineDetail = { error("unexpected detail") }
        override suspend fun timelineDetail(endpoint: ServerEndpoint, token: String, id: String) = detailResult(id)
        val clearCalls = mutableListOf<Pair<String, String>>()
        var clearResult: suspend () -> Long = { 0L }
        override suspend fun clearTimeline(endpoint: ServerEndpoint, token: String, id: String, revision: String): Long {
            clearCalls += id to revision; return clearResult()
        }
        var aiResult: suspend (Boolean?, String?) -> LocalAiStatus = { _, _ -> throw FerryApiException(404, "not_found", "old server") }
        override suspend fun localAi(endpoint: ServerEndpoint, token: String, enabled: Boolean?, revision: String?) = aiResult(enabled, revision)
        val interactions = mutableListOf<org.json.JSONObject>()
        var interactionResult: suspend (org.json.JSONObject) -> AiReceipt = { AiReceipt(it.getString("id"), "queued") }
        override suspend fun submitInteraction(endpoint: ServerEndpoint, token: String, timeline: String, body: ByteArray, id: String): AiReceipt {
            val json = org.json.JSONObject(String(body)); interactions += json; return interactionResult(json)
        }
        var receiptResult: suspend (String) -> AiReceipt = { AiReceipt(it, "completed") }
        val receiptReads = mutableListOf<String>()
        override suspend fun interactionReceipt(endpoint: ServerEndpoint, token: String, timeline: String, id: String): AiReceipt {
            receiptReads += id; return receiptResult(id)
        }
        val timelineWrites = mutableListOf<String>()
        override suspend fun createTimeline(endpoint: ServerEndpoint, token: String, name: String): TimelineInfo {
            timelineWrites += "create:$name"; return TimelineInfo("11".repeat(16), name)
        }
        override suspend fun renameTimeline(endpoint: ServerEndpoint, token: String, id: String, name: String, expectedName: String): TimelineInfo {
            timelineWrites += "rename:$id:$expectedName->$name"; return TimelineInfo(id, name)
        }
        override suspend fun removeTimeline(endpoint: ServerEndpoint, token: String, id: String, revision: String): Long {
            timelineWrites += "remove:$id:$revision"; return 3
        }
        val tokens = mutableListOf<IntegrationToken>()
        val createCalls = mutableListOf<Pair<String, TokenScope>>()
        override suspend fun integrations(endpoint: ServerEndpoint, token: String) = tokens.toList()
        override suspend fun createIntegration(endpoint: ServerEndpoint, token: String, name: String, scope: TokenScope, timeline: String?): IssuedToken {
            createCalls += name to scope
            val row = IntegrationToken("ab".repeat(16), name, scope, "WXYZ", timeline)
            tokens += row
            return IssuedToken(row, "ferry_int_" + "A".repeat(39) + "WXYZ")
        }
        val batches = mutableListOf<String?>()
        override suspend fun sendFile(endpoint: ServerEndpoint, token: String, file: SelectedContent, batchId: String?): FerryMessage {
            batches += batchId; return sendFileResult(file)
        }
        /** Bytes each upload reports as written before [sendFileResult] decides its outcome. */
        var uploadSteps: Map<String, List<Long>> = emptyMap()
        override suspend fun sendFile(endpoint: ServerEndpoint, token: String, file: SelectedContent, batchId: String?, expiresIn: Long?,
                                      onProgress: (Long) -> Unit): FerryMessage {
            uploadSteps[file.uri]?.forEach(onProgress)
            return sendFile(endpoint, token, file, batchId, expiresIn)
        }
        var previewResult: suspend (String, String) -> LinkPreview = { _, _ -> error("unexpected preview") }
        override suspend fun linkPreview(endpoint: ServerEndpoint, token: String, id: String, url: String) = previewResult(id, url)
        var accessResult: suspend (String?) -> Boolean = { false }
        override suspend fun access(endpoint: ServerEndpoint, token: String, newPassword: String?) = accessResult(newPassword)
        var downloadProgress: List<Long> = emptyList()
        override suspend fun download(endpoint: ServerEndpoint, token: String, file: FerryFile, destinationUri: String, onProgress: (Long) -> Unit) {
            downloadProgress.forEach(onProgress)
            downloadResult()
        }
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
        override var display: DisplayOptions = DisplayOptions(),
        var record: String? = null,
    ) : SettingsStore {
        override fun read() = record
        override fun replace(record: String?) { this.record = record }
    }

    private class FakeDownloads(var notifications: Boolean = true, var canAsk: Boolean = false) : DownloadHost {
        val events = mutableListOf<String>()
        var publishError: Exception? = null
        var openError: Exception? = null
        override val available = true
        override fun create(name: String): String { events += "create $name"; return "content://media/downloads/1" }
        override fun publish(uri: String) { publishError?.let { throw it }; events += "publish $uri" }
        override fun notifies() = notifications
        override fun requestable() = canAsk
        override fun open(name: String, uri: String) { openError?.let { throw it }; events += "open $name $uri" }
        override fun progress(key: String, name: String, written: Long, total: Long?) { events += "progress $key $written/$total" }
        override fun finished(key: String, name: String, uri: String) { events += "finished $key $name $uri" }
        override fun failed(key: String, name: String, reason: String) { events += "failed $key $reason" }
        override fun dismiss(key: String) { events += "dismiss $key" }
    }

    /** [sizes]: items named after their URI with that size; any other is an empty "file". */
    private class MemoryContentStore(private val sizes: Map<String, Long> = emptyMap()) : ContentStore {
        val deleted = mutableListOf<String>()
        override suspend fun describe(uri: String) = SelectedContent(uri, if (uri in sizes) uri else "file", "application/octet-stream", sizes[uri] ?: 0)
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

    // ---- Native parity: timelines, clear history, group actions, filter and tokens ----------------

    private val work = TimelineInfo("0123456789abcdef0123456789abcdef", "Work")
    private val agent = TimelineInfo("fedcba9876543210fedcba9876543210", "Agent", protected = true)
    private fun fileMessage(n: Int, batch: String? = "b".repeat(32)) = FerryMessage.File(
        "f$n", n.toLong(), "Browser", DeviceKind.BROWSER, "2026-08-30T10:00:00Z",
        FerryFile("photo$n.jpg", "image/jpeg", 10, "/api/v1/files/f$n"), batchId = batch,
    )

    @Test fun timelineSwitchNeedsConsentForUnsentWorkAndScopesEveryLaterRequest() = runTest {
        val peer = FakeService().apply { timelinesResult = { listOf(TimelineInfo("default", "Default"), work, agent) } }
        val model = connectedTimeline(peer, textMessage(1))
        assertEquals(listOf("default"), peer.scopes.distinct())
        assertEquals(3, model.state.value.timelines.size)

        model.updateDraft("for Default only")
        model.requestTimeline(work); runCurrent()
        assertEquals(work, model.state.value.pendingTimeline)
        assertEquals("default", model.state.value.timelineId)
        model.cancelTimelineSwitch()
        assertEquals("for Default only", model.state.value.draft)

        peer.historyRows = emptyList() // The fake serves one history; Work has none.
        model.requestTimeline(work); model.confirmTimelineSwitch(); runCurrent()
        assertEquals(work.id, model.state.value.timelineId)
        assertEquals("", model.state.value.draft)
        assertTrue(model.state.value.messages.none { it.id == "m1" })
        assertEquals(work.id, peer.scopes.last())

        // The next send goes to the timeline now open, never to the one that was left.
        peer.sendTextResult = { text -> textMessage(9).copy(text = text) }
        model.updateDraft("for Work"); model.send(); runCurrent()
        assertEquals(listOf(work.id), peer.sentTo)
        model.disconnect()
    }

    @Test fun lateResponsesFromTheLeftTimelineNeverEnterTheNewOne() = runTest {
        val late = CompletableDeferred<HistoryPage>()
        val peer = FakeService().apply { timelinesResult = { listOf(TimelineInfo("default", "Default"), work) } }
        val model = connectedTimeline(peer, *(1..60).map(::textMessage).toTypedArray())
        val normal = peer.historyResult
        peer.historyResult = { kind, before -> if (before > 0) late.await() else normal(kind, before) }
        model.loadEarlier(); runCurrent()
        peer.historyRows = listOf(textMessage(100).copy(id = "w1"))
        model.requestTimeline(work); runCurrent()
        assertEquals(work.id, model.state.value.timelineId)
        late.complete(HistoryPage(SearchPage(listOf(textMessage(2)), 0, emptyList()), 60, 0, 0, 0)); runCurrent()
        assertEquals(listOf("w1"), model.state.value.messages.map { it.id })
        model.disconnect()
    }

    @Test fun switchingWaitsForASendInProgress() = runTest {
        val pending = CompletableDeferred<FerryMessage>()
        val peer = FakeService().apply { timelinesResult = { listOf(TimelineInfo("default", "Default"), work) }; sendTextResult = { pending.await() } }
        val model = connectedTimeline(peer, textMessage(1))
        model.updateDraft("sending"); model.send(); runCurrent()
        model.requestTimeline(work); runCurrent()
        assertEquals("default", model.state.value.timelineId)
        assertNull(model.state.value.pendingTimeline)
        assertTrue(model.state.value.timelineError!!.startsWith("Wait for the current transfer"))
        pending.complete(textMessage(2)); runCurrent()
        assertEquals(listOf("default"), peer.sentTo)
        model.disconnect()
    }

    @Test fun managedAgentTimelineIsReadOnlyAndAddressOnly() = runTest {
        val peer = FakeService().apply { timelinesResult = { listOf(TimelineInfo("default", "Default"), agent) } }
        val model = connectedTimeline(peer)
        model.requestTimeline(agent); runCurrent()
        assertTrue(model.state.value.timelineProtected)
        model.updateDraft("prompt")
        assertTrue(!model.state.value.canSend)
        model.send(); runCurrent()
        assertTrue(peer.sentTo.isEmpty())
        assertTrue(!model.state.value.contentDisplay.linkCards)
        model.disconnect()
    }

    @Test fun clearHistoryNeedsTheExactPhraseAndAFreshReviewAfterAConflict() = runTest {
        val peer = FakeService().apply { detailResult = { TimelineDetail(it, "Default", "c".repeat(32), 7, false) } }
        val model = connectedTimeline(peer, textMessage(1))
        model.openClearHistory(); runCurrent()
        assertEquals(7L, model.state.value.clear?.detail?.messageCount)
        for (wrong in listOf("delete all", "Delete all ", "Delete timeline", "")) model.confirmClearHistory(wrong)
        runCurrent(); assertTrue(peer.clearCalls.isEmpty())
        peer.clearResult = { throw FerryApiException(409, "timeline_changed", "changed") }
        model.confirmClearHistory("Delete all"); runCurrent()
        assertEquals(listOf("default" to "c".repeat(32)), peer.clearCalls)
        assertNull(model.state.value.clear?.detail)
        model.confirmClearHistory("Delete all"); runCurrent()
        assertEquals(1, peer.clearCalls.size) // No automatic retry against a newer revision.
        model.closeClearHistory(); model.openClearHistory(); runCurrent()
        peer.clearResult = { 7L }
        model.confirmClearHistory("Delete all"); runCurrent()
        assertNull(model.state.value.clear)
        assertEquals("Cleared 7 messages from “Default”.", model.state.value.statusMessage)
        assertEquals("draft kept", model.state.value.draft.ifEmpty { "draft kept" })
        model.disconnect()
    }

    @Test fun groupDeleteActsOnRepresentedFilesAndReportsPartialFailure() = runTest {
        val peer = FakeService().apply { retractResult = { id -> if (id == "f2") error("disk busy") } }
        val model = connectedTimeline(peer, fileMessage(1), fileMessage(2), fileMessage(3))
        val shown = model.state.value.messages.filterIsInstance<FerryMessage.File>().take(2) // f3 is a hidden sibling.
        model.startGroupAction(GroupMode.Delete, shown, PreviewSurface.Timeline)
        assertEquals(GroupPhase.Confirming, model.state.value.group?.phase)
        assertEquals("2 files", model.state.value.group?.scope)
        assertTrue(peer.retractCalls.isEmpty())
        model.confirmGroupAction(); runCurrent()
        val result = model.state.value.group!!
        assertEquals(listOf("f1", "f2"), peer.retractCalls)
        assertEquals(GroupPhase.Done, result.phase)
        assertEquals(1, result.confirmed)
        assertEquals(setOf("f2"), result.failures.keys)
        assertEquals("Recalled 1 of 2 files. 1 not confirmed.", result.message)
        assertEquals(listOf("f2", "f3"), model.state.value.messages.map { it.id })
        model.disconnect()
    }

    @Test fun groupDeleteCancelledOrChangedBeforeConfirmationChangesNothing() = runTest {
        val peer = FakeService().apply { retractResult = { } }
        val model = connectedTimeline(peer, fileMessage(1), fileMessage(2))
        val shown = model.state.value.messages.filterIsInstance<FerryMessage.File>()
        model.startGroupAction(GroupMode.Delete, shown, PreviewSurface.Timeline)
        model.dismissGroup(); runCurrent()
        assertNull(model.state.value.group); assertTrue(peer.retractCalls.isEmpty())
        model.startGroupAction(GroupMode.Delete, shown, PreviewSurface.Timeline)
        model.recall(shown[0]); runCurrent() // Another path removed a member before confirmation.
        peer.retractCalls.clear()
        model.confirmGroupAction(); runCurrent()
        assertTrue(peer.retractCalls.isEmpty())
        assertEquals("The group changed. Review the remaining files before trying again.", model.state.value.group?.message)
        model.disconnect()
    }

    @Test fun groupUnfavoriteConfirmsOnlyTheStarredMembers() = runTest {
        val peer = FakeService().apply {
            savedStars["f1"] = FavoriteChange("f1", true, 1)
            favoriteResult = { id, value -> FavoriteChange(id, value, 5) }
        }
        val model = connectedTimeline(peer, fileMessage(1), fileMessage(2))
        val shown = model.state.value.messages.filterIsInstance<FerryMessage.File>()
        model.startGroupAction(GroupMode.Unfavorite, shown, PreviewSurface.Timeline)
        assertEquals(listOf("f1"), model.state.value.group?.targets?.map { it.id })
        model.confirmGroupAction(); runCurrent()
        assertEquals(listOf("f1" to false), peer.favoriteWrites)
        assertEquals("Updated 1 of 1 file.", model.state.value.group?.message)
        model.disconnect()
    }

    @Test fun contentFilterReadsTheServerAndNeverSendsOrClearsTheDraft() = runTest {
        val kinds = mutableListOf<SearchKind>()
        val peer = FakeService().apply { searchResult = { query, _ -> kinds += query.kind; SearchPage(listOf(fileMessage(1, null)), 0) } }
        val model = connectedTimeline(peer, textMessage(2))
        model.updateDraft("keep me")
        model.toggleTypeFilter(SearchKind.MEDIA); runCurrent()
        assertEquals(listOf(SearchKind.MEDIA), kinds)
        assertTrue(model.state.value.search!!.filter)
        assertEquals(listOf("f1"), model.state.value.search!!.hits.map { it.id })
        model.clearTypeFilter(); runCurrent()
        assertNull(model.state.value.search)
        assertEquals("keep me", model.state.value.draft)
        assertTrue(peer.sentTo.isEmpty())
        model.disconnect()
    }

    @Test fun typeFilterSelectsSeveralKindsAndNeverRendersAStaleResponse() = runTest {
        val queries = mutableListOf<SearchQuery>()
        val replies = mutableListOf<CompletableDeferred<SearchPage>>()
        val peer = FakeService().apply { searchResult = { query, _ -> queries += query; CompletableDeferred<SearchPage>().also { replies += it }.await() } }
        val model = connectedTimeline(peer, textMessage(2))
        model.toggleTypeFilter(SearchKind.GIF); runCurrent()
        model.toggleTypeFilter(SearchKind.MEDIA); runCurrent() // menu order, not tap order
        assertEquals(listOf(SearchKind.MEDIA, SearchKind.GIF), queries.last().kinds)
        replies[0].complete(SearchPage(listOf(fileMessage(9, null)), 0)); runCurrent() // superseded: never shown
        assertTrue(model.state.value.search!!.hits.isEmpty())
        replies[1].complete(SearchPage(listOf(fileMessage(1, null)), 0)); runCurrent()
        assertEquals(listOf("f1"), model.state.value.search!!.hits.map { it.id })
        model.toggleTypeFilter(SearchKind.GIF); runCurrent()
        assertEquals(listOf(SearchKind.MEDIA), queries.last().kinds)
        model.resetFilters(); runCurrent()
        assertNull(model.state.value.search)
        model.toggleTypeFilter(SearchKind.LINK); runCurrent()
        assertEquals(listOf(SearchKind.LINK), model.state.value.search?.query?.kinds)
        model.disconnect(); runCurrent()
        assertNull(model.state.value.search)
    }

    @Test fun issuedTokenNeedsAFreshLocalPasswordAndIsShownOnlyOnce() = runTest {
        val settings = MemorySettings().apply { record = OpeningPassword.create("local secret") }
        val peer = FakeService().apply { joinResult = { AccessClaim(device(), "token") } }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val model = FerryViewModel(peer, MemoryCredentials(), settings, MemoryContentStore(), "Android", this, dispatcher)
        model.unlock("local secret"); runCurrent()
        model.updateServerAddress("http://10.0.0.2:42817"); model.connect(); runCurrent()
        model.openSettings(); runCurrent()
        model.openTokens(); runCurrent()
        assertEquals(emptyList<IntegrationToken>(), model.state.value.integrations.manager?.rows)
        model.reviewToken(TokenAction.Create)
        model.applyToken("Reader", TokenScope.Read, "wrong"); runCurrent()
        assertTrue(peer.createCalls.isEmpty())
        assertEquals("Could not verify the local password. Nothing was sent.", model.state.value.integrations.manager?.status)
        model.applyToken("Reader", TokenScope.Read, "local secret"); runCurrent()
        assertEquals(listOf("Reader" to TokenScope.Read), peer.createCalls)
        val issued = model.state.value.integrations.manager?.issued!!
        assertTrue(issued.secret.startsWith("ferry_int_"))
        assertTrue(!model.state.value.toString().contains(issued.secret))
        assertTrue(settings.display.encode().contains("ferry_int_").not())
        model.finishTokenReveal()
        assertNull(model.state.value.integrations.manager?.issued)
        model.closeTokens(); model.openTokens(); runCurrent()
        assertNull(model.state.value.integrations.manager?.issued) // Never shown again.
        model.disconnect()
    }

    @Test fun galleryWrapsBothWaysAndASingleImageStays() {
        assertEquals(0, galleryStep(3, 2, 1)); assertEquals(2, galleryStep(3, 0, -1)); assertEquals(1, galleryStep(3, 0, 1))
        assertEquals(0, galleryStep(1, 0, 1)); assertEquals(0, galleryStep(1, 0, -1))
    }

    // ---- Agent turns and timeline management ------------------------------------------------------

    private val ready = LocalAiStatus(true, agent.id, "Agent", "d".repeat(32), canOperate = true, online = true,
        commands = listOf(AiCommand("/status", "Show status"), AiCommand("/queue", "Inspect waiting turns"), AiCommand("/next", "Run next")),
        mediaVersion = 1)

    private fun TestScope.agentTimeline(peer: FakeService, vararg rows: FerryMessage): FerryViewModel {
        peer.timelinesResult = { listOf(TimelineInfo("default", "Default"), agent, work) }
        peer.aiResult = { _, _ -> ready }
        val model = connectedTimeline(peer)
        peer.historyRows = rows.toList()
        model.requestTimeline(agent); runCurrent()
        assertEquals(agent.id, model.state.value.timelineId)
        assertTrue(model.state.value.agentReady)
        return model
    }

    @Test fun agentPromptsCommandsAndLiteralSlashTextAreDistinctTurns() = runTest {
        val peer = FakeService()
        val model = agentTimeline(peer)
        for (draft in listOf("Summarize the week", "/status", "/nope please", "/queue clear")) {
            model.updateDraft(draft); model.send(); runCurrent()
            assertEquals("", model.state.value.draft)
        }
        assertEquals(listOf("prompt", "command", "prompt", "command"), peer.interactions.map { it.getString("kind") })
        assertEquals(listOf("Summarize the week", "/status", "/nope please", "/queue clear"), peer.interactions.map { it.getString("text") })
        assertTrue(peer.interactions.all { it.getString("revision") == ready.revision && it.getString("id").matches(Regex("[0-9a-f]{32}")) })
        assertEquals(4, peer.interactions.map { it.getString("id") }.distinct().size)
        assertTrue(peer.sentTo.isEmpty()) // Never an ordinary text send in the managed timeline.
        assertEquals(4, model.state.value.agent.receipts.first().number)
        model.disconnect()
    }

    @Test fun replyQuotesAChatRowSendsItsIdAndClearsOnSend() = runTest {
        val peer = FakeService().apply { features = ServerFeatures(replies = true); sendTextResult = { textMessage(9) } }
        val model = connectedTimeline(peer, textMessage(1), textMessage(2))
        val original = model.state.value.messages.first { it.id == "m2" }
        model.updateDraft("draft kept")
        model.beginReply(original)
        assertEquals("m2", model.state.value.reply?.id)
        assertEquals("draft kept", model.state.value.draft)
        assertEquals("Replying to Browser" to "Text 2", model.state.value.replyPreview())
        assertTrue(!model.state.value.canAddFiles) // A reply carries no files.
        model.send(); runCurrent()
        assertEquals(listOf<String?>("m2"), peer.replies)
        assertNull(model.state.value.reply)
        // Cancel, and every reset, drops a pending reply.
        model.beginReply(original); model.cancelReply(); assertNull(model.state.value.reply)
        model.beginReply(original); model.disconnect(); assertNull(model.state.value.reply)
    }

    @Test fun replyIsHiddenOnAnOlderServerAndARemovedOriginalBlocksSend() = runTest {
        val old = FakeService()
        val legacy = connectedTimeline(old, textMessage(1))
        assertTrue(!legacy.canReply(legacy.state.value.messages.single()))
        legacy.beginReply(legacy.state.value.messages.single()); assertNull(legacy.state.value.reply)
        legacy.disconnect()

        val reply = PendingReply("m1", textMessage(1), agent = false, timeline = "default")
        assertNull(pendingReplyProblem(reply, listOf(textMessage(1).copy(text = "edited")))) // an ordinary edit is a newer excerpt
        assertEquals("The original message was removed. Choose “Reply” again or cancel the reply.", pendingReplyProblem(reply, emptyList()))
        val agentReply = reply.copy(agent = true)
        assertEquals("The original changed or was removed. Choose “Reply” again or cancel the reply.",
            pendingReplyProblem(agentReply, listOf(textMessage(1).copy(text = "edited", editSequence = 1))))
    }

    @Test fun groupReplyQuotesTheFirstFileAsTheWholeSend() = runTest {
        assertNull(groupReplyTarget(listOf(fileMessage(1))))
        assertEquals("f2", groupReplyTarget(listOf(fileMessage(3), fileMessage(2)))?.id)
        val peer = FakeService().apply { features = ServerFeatures(replies = true, replyGroups = true); sendTextResult = { textMessage(9) } }
        val model = connectedTimeline(peer, fileMessage(1), fileMessage(2), fileMessage(3))
        val members = model.state.value.messages.filterIsInstance<FerryMessage.File>().reversed()
        assertTrue(model.canReplyGroup(members))
        model.beginGroupReply(members)
        assertEquals("f1", model.state.value.reply?.id)
        assertEquals(3, model.state.value.reply?.group)
        assertEquals("Replying to Browser" to "3 files · photo1.jpg", model.state.value.replyPreview())
        model.updateDraft("All of these?")
        model.send(); runCurrent()
        assertEquals(listOf("f1"), peer.groupReplies)
        assertNull(model.state.value.reply)
        // A file's own Reply still quotes that file alone.
        model.beginReply(members.first { it.id == "f2" })
        assertEquals("Replying to Browser" to "photo2.jpg · image/jpeg", model.state.value.replyPreview())
        model.disconnect()

        // A server without reply_to_group offers Reply on single messages only.
        val single = FakeService().apply { features = ServerFeatures(replies = true) }
        val plain = connectedTimeline(single, fileMessage(1), fileMessage(2))
        val pair = plain.state.value.messages.filterIsInstance<FerryMessage.File>()
        assertTrue(!plain.canReplyGroup(pair)); plain.beginGroupReply(pair); assertNull(plain.state.value.reply)
        assertTrue(plain.canReply(pair.first()))
        plain.disconnect()
    }

    @Test fun agentGroupReplyIsAPromptFlaggingTheWholeSend() = runTest {
        val peer = FakeService().apply { features = ServerFeatures(replies = true, replyGroups = true) }
        val model = agentTimeline(peer, fileMessage(4).copy(id = "4".repeat(32)), fileMessage(5).copy(id = "5".repeat(32)))
        model.beginGroupReply(model.state.value.messages.filterIsInstance<FerryMessage.File>())
        model.updateDraft("Compare them")
        model.send(); runCurrent()
        val body = peer.interactions.single()
        assertEquals("prompt", body.getString("kind")); assertEquals("4".repeat(32), body.getString("reply_to")); assertTrue(body.getBoolean("reply_to_group"))
        model.disconnect()
    }

    @Test fun agentReplyIsAPromptWithReplyTo() = runTest {
        val peer = FakeService().apply { features = ServerFeatures(replies = true) }
        val source = FerryMessage.Text("a".repeat(32), 3, "Agent", DeviceKind.BROWSER, "2026-08-30T10:00:00Z", "Result", agent = true)
        val model = agentTimeline(peer, source)
        model.beginReply(model.state.value.messages.single())
        model.updateDraft("/status") // a reply is never a command
        model.send(); runCurrent()
        assertEquals("prompt", peer.interactions.single().getString("kind"))
        assertEquals(source.id, peer.interactions.single().getString("reply_to"))
        assertNull(model.state.value.reply)
        model.disconnect()
    }

    @Test fun profileIsSharedOnlyWhereItDiffersAndOnlyOnACapableServer() = runTest {
        val own = "0123456789abcdef0123456789abcdef"
        val legacy = FakeService().apply { remoteName = "Old" }
        val plain = connectedTimeline(legacy)
        plain.openSettings(); plain.updateDisplay(plain.state.value.display.copy(alias = "Ana")); runCurrent()
        assertEquals(emptyList<String>(), legacy.profileWrites) // no capability: nothing is uploaded
        plain.disconnect()

        val peer = FakeService().apply { features = ServerFeatures(senderPhotos = true, senderNames = true) }
        val model = connectedTimeline(peer); runCurrent()
        assertEquals(emptyList<String>(), peer.profileWrites) // empty locally and on the server: nothing to write
        assertEquals(SenderSeen(), model.state.value.senders[own])
        model.openSettings()
        model.updateDisplay(model.state.value.display.copy(alias = " Ana ")); runCurrent()
        assertEquals(listOf("name:Ana"), peer.profileWrites)
        assertEquals("Ana", model.state.value.senders[own]?.name)
        model.updateDisplay(model.state.value.display.copy(photo = java.util.Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3)))); runCurrent()
        assertEquals(listOf("name:Ana", "photo:1,2,3"), peer.profileWrites) // the unchanged name is not written again
        assertEquals("00000000000000aa", model.state.value.senders[own]?.photo)
        model.removeHeaderPhoto(); model.updateDisplay(model.state.value.display.copy(alias = "")); runCurrent()
        assertEquals(listOf("name:Ana", "photo:1,2,3", "photo:-", "name:-"), peer.profileWrites)
        model.disconnect()
        assertTrue(model.state.value.senders.isEmpty())
    }

    @Test fun senderProfilesFollowTheNewestReadAndClearWithTheTimeline() = runTest {
        val own = "0123456789abcdef0123456789abcdef"
        val peer = FakeService()
        val row = textMessage(1).copy(profile = SenderProfile(own, "00000000000000bb", "Ana"))
        val model = connectedTimeline(peer, row)
        assertEquals(SenderSeen("00000000000000bb", "Ana"), model.state.value.senders[own])
        model.disconnect()
        assertTrue(model.state.value.senders.isEmpty())
    }

    @Test fun agentProgressFollowsTheCursorClearsOnFailureAndHaltsOn403() = runTest {
        val peer = FakeService()
        val answers = kotlinx.coroutines.channels.Channel<suspend () -> ProgressView>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        peer.progressResult = { _, _ -> answers.receive()() }
        val model = agentTimeline(peer)
        val epoch = "e".repeat(32); val source = "a".repeat(32); val reply = "b".repeat(32)
        val tool = ProgressBlock.Tool("bash", "ls\n -la", null, "running")
        answers.send { ProgressView(epoch, 3, listOf(ProgressTurn(source, true, null, 1, listOf(ProgressBlock.Thinking("hm"), tool)))) }
        runCurrent()
        assertEquals(listOf<Pair<String?, Long?>>(null to null), peer.progressCalls) // the first read has no cursor
        assertEquals(listOf(source), model.state.value.agent.progress.working.map { it.source })
        advanceTimeBy(300)
        assertEquals(epoch to 3L, peer.progressCalls.last()) // then the previous epoch and revision
        // Completed: the bubble leaves and the Activity waits under the reply.
        answers.send { ProgressView(epoch, 4, listOf(ProgressTurn(source, false, reply, 2, listOf(tool.copy(status = "done"), ProgressBlock.Prose("ok"))))) }
        runCurrent()
        assertTrue(model.state.value.agent.progress.working.isEmpty())
        assertEquals("Activity · 1 tool", model.state.value.agent.progress.activity[reply]?.label)
        advanceTimeBy(300)
        // A failure drops any Working… bubble and the cursor, then backs off 2 s.
        answers.send { ProgressView(epoch, 5, listOf(ProgressTurn(source, true, null, 3, emptyList()))) }
        runCurrent(); advanceTimeBy(300)
        assertEquals(1, model.state.value.agent.progress.working.size)
        val before = peer.progressCalls.size
        answers.send { throw FerryProtocolException("Invalid progress response.") }
        runCurrent()
        assertTrue(model.state.value.agent.progress.working.isEmpty())
        advanceTimeBy(1_900); assertEquals(before, peer.progressCalls.size)
        answers.send { throw FerryApiException(403, "ai_forbidden", "no") }
        advanceTimeBy(200)
        assertEquals(null to null, peer.progressCalls.last())
        val halted = peer.progressCalls.size
        advanceTimeBy(20_000)
        assertEquals(halted, peer.progressCalls.size) // 403 stops watching while this timeline stays open
        assertEquals("Activity · 1 tool", model.state.value.agent.progress.activity[reply]?.label)
        model.requestTimeline(work); runCurrent()
        assertEquals(AgentProgress(), model.state.value.agent.progress)
        model.disconnect()
    }

    @Test fun aCompletedTurnReadsTheTimelineNowAndAnActivityWithoutItsReplyLeavesAfterSixtySeconds() = runTest {
        val peer = FakeService()
        val answers = kotlinx.coroutines.channels.Channel<suspend () -> ProgressView>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        peer.progressResult = { _, _ -> answers.receive()() }
        val model = agentTimeline(peer)
        val epoch = "e".repeat(32); val source = "a".repeat(32); val reply = "b".repeat(32)
        val tool = ProgressBlock.Tool("bash", "ls", null, "done")
        answers.send { ProgressView(epoch, 1, listOf(ProgressTurn(source, true, null, 1, listOf(tool)))) }
        runCurrent(); advanceTimeBy(300)
        val reads = peer.messageCursors.size
        answers.send { ProgressView(epoch, 2, listOf(ProgressTurn(source, false, reply, 2, listOf(tool, ProgressBlock.Prose("ok"))))) }
        runCurrent()
        assertEquals(reads + 1, peer.messageCursors.size) // The forward read ran now, not after the 2 s wait.
        assertEquals("Activity · 1 tool", model.state.value.agent.progress.activity[reply]?.label)
        advanceTimeBy(59_000)
        assertTrue(reply in model.state.value.agent.progress.activity)
        advanceTimeBy(1_100)
        assertTrue(reply !in model.state.value.agent.progress.activity) // The reply never arrived.
        assertTrue(model.state.value.agent.progress.waiting.isEmpty())

        // A reply that does arrive keeps its Activity past the deadline.
        val second = "c".repeat(32)
        answers.send { ProgressView(epoch, 3, listOf(ProgressTurn(source, false, second, 3, listOf(tool, ProgressBlock.Prose("ok"))))) }
        runCurrent()
        peer.messagesResult = { after, retraction, _ -> MessagesPage(listOf(FerryMessage.Text(second, 50, "Agent", DeviceKind.BROWSER,
            "2026-08-30T10:00:00Z", "ok", agent = true)), after + 1, nextRetractionCursor = retraction) }
        advanceTimeBy(2_100)
        peer.messagesResult = { after, retraction, _ -> MessagesPage(emptyList(), after, nextRetractionCursor = retraction) }
        assertTrue(model.state.value.messages.any { it.id == second })
        advanceTimeBy(61_000)
        assertTrue(second in model.state.value.agent.progress.activity)
        // A timeline switch resets it all and leaves no timer behind.
        answers.send { ProgressView(epoch, 4, listOf(ProgressTurn(source, false, "d".repeat(32), 4, listOf(tool)))) }
        runCurrent()
        assertEquals(1, model.state.value.agent.progress.waiting.size)
        model.requestTimeline(work); runCurrent()
        assertEquals(AgentProgress(), model.state.value.agent.progress)
        advanceTimeBy(61_000)
        assertEquals(AgentProgress(), model.state.value.agent.progress)
        model.disconnect()
    }

    @Test fun choosingACommandOnlyFillsTheDraft() = runTest {
        val peer = FakeService()
        val model = agentTimeline(peer)
        model.updateDraft("/st")
        assertEquals(listOf("/status"), AgentCommands.matches(model.state.value.agentStatus, "/st").map { it.command })
        model.chooseCommand(AiCommand("/status", "Show status")); runCurrent()
        assertEquals("/status", model.state.value.draft)
        assertTrue(peer.interactions.isEmpty())
        model.disconnect()
    }

    @Test fun agentRejectionKeepsTheDraftAndAnUnknownOutcomeIsReconciledNotResent() = runTest {
        val peer = FakeService().apply { interactionResult = { throw FerryApiException(409, "ai_offline", "connector offline") } }
        val model = agentTimeline(peer)
        model.updateDraft("hello"); model.send(); runCurrent()
        assertEquals("hello", model.state.value.draft)
        assertEquals("Not submitted: connector offline", model.state.value.agent.feedback)
        assertNull(model.state.value.agent.pending)

        peer.interactionResult = { throw java.io.IOException("connection reset") }
        model.send(); runCurrent()
        val pending = model.state.value.agent.pending!!
        assertTrue(pending.unknown)
        assertTrue(!model.state.value.canSend)
        model.send(); runCurrent()
        assertEquals(2, peer.interactions.size) // No second POST while the first is unresolved.
        model.requestTimeline(work); runCurrent() // Switching would drop the unresolved turn: ask first.
        assertEquals(work, model.state.value.pendingTimeline)
        model.cancelTimelineSwitch()
        model.checkAgentOutcome(); runCurrent()
        assertEquals(listOf(pending.id), peer.receiptReads)
        assertNull(model.state.value.agent.pending)
        assertEquals("completed", model.state.value.agent.receipts.first().state)
        assertEquals("", model.state.value.draft)
        model.disconnect()
    }

    @Test fun replyChoiceIsOneShotAndOnlyABusySessionReleasesIt() = runTest {
        val choice = ReplyChoice("Yes", "e".repeat(32))
        val reply = FerryMessage.Text("r1", 5, "Agent", DeviceKind.BROWSER, "2026-08-30T10:00:00Z", "Continue?", agent = true,
            replyMarkup = listOf(listOf(choice, ReplyChoice("No", "f".repeat(32)))))
        val peer = FakeService().apply { interactionResult = { throw FerryApiException(409, "ai_session_busy", "busy") } }
        val model = agentTimeline(peer, reply)
        val shown = model.state.value.messages.single()
        assertTrue(model.state.value.menuLive(shown))
        model.chooseReply(shown, choice); runCurrent()
        assertEquals(listOf("action"), peer.interactions.map { it.getString("kind") })
        assertEquals(choice.callbackData, peer.interactions.single().getString("callback_data"))
        assertTrue(!peer.interactions.single().has("text"))
        assertTrue("r1" !in model.state.value.agent.used) // Busy: the menu was not consumed.
        peer.interactionResult = { AiReceipt(it.getString("id"), "queued") }
        model.chooseReply(shown, choice); runCurrent()
        model.chooseReply(shown, choice); runCurrent()
        assertEquals(2, peer.interactions.size)
        assertTrue("r1" in model.state.value.agent.used)
        model.disconnect()
    }

    @Test fun agentFileTurnSharesEveryFileThenSubmitsTheirIdsInOrder() = runTest {
        val store = MemoryContentStore()
        val peer = FakeService().apply { sendFileResult = { file -> fileMessage(if (file.uri == "a.jpg") 11 else 12, null) } }
        val model = agentTimeline(peer)
        model.finishFilePick(model.beginFilePick(), listOf("a.jpg", "b.jpg")); runCurrent()
        assertEquals(2, model.state.value.files.size)
        model.updateDraft("What is in these?"); model.send(); runCurrent()
        assertEquals(1, peer.batches.distinct().size)
        assertTrue(peer.batches.first() != null)
        val turn = peer.interactions.single()
        assertEquals("prompt", turn.getString("kind"))
        assertEquals("What is in these?", turn.getString("text"))
        assertEquals(listOf("f11", "f12"), List(turn.getJSONArray("file_ids").length()) { turn.getJSONArray("file_ids").getString(it) })
        assertNull(model.state.value.agent.media)
        assertTrue(model.state.value.files.isEmpty())
        model.disconnect()
    }

    @Test fun timelinesCanBeAddedRenamedAndRemovedOnlyWithTheirSafeguards() = runTest {
        val peer = FakeService().apply {
            timelinesResult = { listOf(TimelineInfo("default", "Default"), work, agent) }
            detailResult = { TimelineDetail(it, "Work", "a".repeat(32), 4, false) }
        }
        val model = connectedTimeline(peer)
        model.openTimelineEditor(TimelineEdit.Rename) // Default cannot be renamed.
        assertNull(model.state.value.timelineEditor)
        model.openTimelineEditor(TimelineEdit.Add)
        model.saveTimelineName("  Trips  "); runCurrent()
        assertEquals("create:Trips", peer.timelineWrites.last())
        assertEquals("Trips", model.state.value.currentTimeline.name)

        model.requestTimeline(work); runCurrent()
        model.openTimelineEditor(TimelineEdit.Rename)
        model.saveTimelineName("Office"); runCurrent()
        assertEquals("rename:${work.id}:Work->Office", peer.timelineWrites.last())
        assertEquals("Office", model.state.value.currentTimeline.name)

        model.updateDraft("unsent")
        model.openTimelineEditor(TimelineEdit.Remove)
        assertTrue(model.state.value.timelineEditor!!.error!!.startsWith("Send or discard"))
        model.closeTimelineEditor(); model.updateDraft("")
        model.openTimelineEditor(TimelineEdit.Remove); runCurrent()
        model.confirmRemoveTimeline("Delete all"); runCurrent()
        assertTrue(peer.timelineWrites.none { it.startsWith("remove") })
        model.confirmRemoveTimeline("Delete timeline"); runCurrent()
        assertEquals("remove:${work.id}:${"a".repeat(32)}", peer.timelineWrites.last())
        assertEquals("default", model.state.value.timelineId)
        assertTrue(model.state.value.timelines.none { it.id == work.id })
        model.disconnect()
    }

    // ---- Change server ---------------------------------------------------------------------------

    @Test fun changeServerCanBeCancelledBeforeOrAfterAFailedJoin() = runTest {
        val credentials = MemoryCredentials()
        val settings = MemorySettings()
        val peer = FakeService().apply { joinResult = { AccessClaim(device(), "token") }; sessionResult = { device() } }
        val model = FerryViewModel(peer, credentials, settings, MemoryContentStore(), "Android", this, StandardTestDispatcher(testScheduler),
            elapsedMillis = { testScheduler.currentTime })
        model.updateServerAddress("http://10.0.0.2:42817"); model.connect(); runCurrent()
        model.updateDraft("keep me")

        model.beginServerChange()
        assertTrue(model.state.value.changingServer)
        model.updateServerAddress("http://10.0.0.9:42817") // Typing over a live session doesn't end it.
        assertEquals(ConnectionPhase.CONNECTED, model.state.value.phase)
        model.cancelServerChange()
        assertTrue(!model.state.value.changingServer)
        assertEquals("http://10.0.0.2:42817", model.state.value.serverAddress)
        assertEquals("keep me", model.state.value.draft)
        assertEquals("token", credentials.values["http://10.0.0.2:42817"])

        model.beginServerChange()
        model.updateServerAddress("http://10.0.0.9:42817")
        peer.joinResult = { throw java.io.IOException("unreachable") }
        model.connect(); runCurrent()
        assertTrue(model.state.value.changingServer)
        assertEquals(ConnectionPhase.SETUP, model.state.value.phase)
        assertEquals("token", credentials.values["http://10.0.0.2:42817"]) // A failed join forgets nothing.
        model.cancelServerChange(); runCurrent()
        assertEquals(ConnectionPhase.CONNECTED, model.state.value.phase) // The saved session reopens.
        assertEquals("http://10.0.0.2:42817", model.state.value.serverAddress)
        model.disconnect()
    }

    @Test fun joiningAnotherServerForgetsThePreviousCredential() = runTest {
        val credentials = MemoryCredentials()
        val peer = FakeService().apply { joinResult = { AccessClaim(device(), "first") } }
        val model = FerryViewModel(peer, credentials, MemorySettings(), MemoryContentStore(), "Android", this, StandardTestDispatcher(testScheduler),
            elapsedMillis = { testScheduler.currentTime })
        model.updateServerAddress("http://10.0.0.2:42817"); model.connect(); runCurrent()
        model.beginServerChange()
        model.updateServerAddress("http://10.0.0.3:42817")
        peer.joinResult = { AccessClaim(device(), "second") }
        model.connect(); runCurrent()
        assertTrue(!model.state.value.changingServer)
        assertEquals(ConnectionPhase.CONNECTED, model.state.value.phase)
        assertEquals(mapOf("http://10.0.0.3:42817" to "second"), credentials.values)
        model.disconnect()
    }
}
