package com.max1874.ferry

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.nio.channels.ClosedChannelException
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class FerryViewModelTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun hidingTagsClosesTheManagerClearsSearchAndRejectsStaleActions() = runTest {
        val tag = TagInfo("a".repeat(32), "Work", TagColor.BLUE, TagScope.ALL)
        val revision = "b".repeat(32)
        val row = textMessage(1).copy(tags = listOf(tag.id))
        var assignments = 0
        val service = FakeService().apply {
            historyResult = { _, _ -> HistoryPage(SearchPage(listOf(row), 0), 1, 0, 0, 0, 1, revision) }
            tagsResult = { TagCatalog(revision, listOf(tag)) }
            taggedFeedResult = { after, retract, edit, favorite, mark -> MessagesPage(emptyList(), after,
                nextRetractionCursor = retract, nextEditCursor = edit, nextFavoriteCursor = favorite,
                nextTagCursor = mark, tagsRevision = revision) }
            searchResult = { _, _ -> SearchPage(listOf(row), 0) }
            tagWriteResult = { _, _, _ -> assignments++; emptyList() }
        }
        val model = connectedComposer(MemoryContentStore(), service)
        model.openSearch()
        model.updateSearch(SearchQuery(tag = tag.id))
        model.search(); runCurrent()
        model.openTags(); runCurrent()
        model.openTagEditor(null)
        model.updateTagDraft(TagDraft("Personal"))
        assertNotNull(model.state.value.tagsPanel?.editor)
        model.saveTag() // Queued but not started when this device hides tags.
        model.openSettings()
        model.updateDisplay(model.state.value.display.copy(tags = false))
        runCurrent()
        assertNull(model.state.value.tagsPanel)
        assertNull(model.state.value.search?.query?.tag)
        assertFalse(model.state.value.display.tags)
        model.saveTag(); model.confirmTagChange(); model.copyTags()
        model.closeSettings(); model.closeSearch()
        model.openTags()
        model.toggleTag(listOf(row), tag.id, PreviewSurface.Timeline, row.id)
        runCurrent()
        assertNull(model.state.value.tagsPanel)
        assertEquals(0, service.tagCreateCalls)
        assertEquals(0, assignments)
        assertEquals(listOf(tag.id), model.state.value.tags.ids(row))
        assertEquals(listOf(tag), model.state.value.tags.catalog!!.tags)
        model.disconnect()
    }

    @Test fun lateTagAssignmentCannotCrossAnEndedSession() = runTest {
        val tag = TagInfo("a".repeat(32), "Work", TagColor.BLUE, TagScope.ALL)
        val revision = "b".repeat(32)
        val row = textMessage(1)
        lateinit var reply: Continuation<List<TagChange>>
        val service = FakeService().apply {
            historyResult = { _, _ -> HistoryPage(SearchPage(listOf(row), 0), 1, 0, 0, 0, 1, revision) }
            tagsResult = { TagCatalog(revision, listOf(tag)) }
            taggedFeedResult = { after, retract, edit, favorite, mark -> MessagesPage(emptyList(), after,
                nextRetractionCursor = retract, nextEditCursor = edit, nextFavoriteCursor = favorite,
                nextTagCursor = mark, tagsRevision = revision) }
            tagWriteResult = { _, _, _ -> suspendCoroutine { reply = it } }
        }
        val model = connectedComposer(MemoryContentStore(), service)
        model.toggleTag(listOf(row), tag.id, PreviewSurface.Timeline, row.id); runCurrent()
        assertTrue(row.id in model.state.value.tags.pending)
        model.disconnect()
        reply.resume(listOf(TagChange(row.id, listOf(tag.id), 2))); runCurrent()
        assertEquals(Tags(), model.state.value.tags)
        assertNull(model.state.value.tagsPanel)
    }

    @Test fun aDelayedTagSearchCannotRestoreAMatchRemovedByTheLiveStream() = runTest {
        val tag = TagInfo("a".repeat(32), "Work", TagColor.BLUE, TagScope.ALL)
        val revision = "b".repeat(32)
        val row = textMessage(1).copy(tags = listOf(tag.id))
        var changed = false
        lateinit var reply: Continuation<SearchPage>
        val service = FakeService().apply {
            historyResult = { _, _ -> HistoryPage(SearchPage(listOf(row), 0), 1, 0, 0, 0, 1, revision) }
            tagsResult = { TagCatalog(revision, listOf(tag)) }
            taggedFeedResult = { after, retract, edit, favorite, mark -> MessagesPage(emptyList(), after,
                nextRetractionCursor = retract, nextEditCursor = edit, nextFavoriteCursor = favorite,
                nextTagCursor = if (changed) 2 else 1, tagsRevision = revision,
                tagChanges = if (changed && (mark ?: 0) < 2) listOf(TagChange(row.id, emptyList(), 2)) else emptyList()) }
            searchResult = { _, _ -> suspendCoroutine { reply = it } }
        }
        val model = connectedComposer(MemoryContentStore(), service)
        model.changeFilter(emptyList(), listOf(tag.id)); runCurrent()
        changed = true; advanceTimeBy(2_000); runCurrent()
        reply.resume(SearchPage(listOf(row), 0)); runCurrent()
        assertTrue(model.state.value.search!!.hits.isEmpty())
        assertTrue(model.state.value.search!!.changed)
        assertEquals(emptyList<String>(), model.state.value.tags.ids(row))
        model.disconnect()
    }

    @Test fun replacingAFilterDropsItsLateReplyAndPreservesTheComposer() = runTest {
        val head = textMessage(10)
        val requests = mutableListOf<Pair<SearchQuery, Continuation<SearchPage>>>()
        val service = FakeService().apply {
            historyResult = { _, _ -> HistoryPage(SearchPage(listOf(head), 0), 10, 0, 0, 0) }
            searchResult = { query, _ -> suspendCoroutine { requests += query to it } }
        }
        val model = connectedComposer(MemoryContentStore(mapOf("kept" to 5)), service)
        model.updateDraft("keep this draft")
        model.pick("kept"); runCurrent()
        val queue = model.state.value.files
        model.changeFilter(listOf(SearchKind.MEDIA), emptyList()); runCurrent()
        model.changeFilter(listOf(SearchKind.LINK, SearchKind.GIF), emptyList()); runCurrent()
        assertEquals(2, requests.size)
        requests[1].second.resume(SearchPage(listOf(textMessage(4)), 0)); runCurrent()
        requests[0].second.resume(SearchPage(listOf(textMessage(3)), 0)); runCurrent()
        assertEquals(listOf(SearchKind.LINK, SearchKind.GIF), model.state.value.search!!.query.kinds)
        assertEquals(listOf("m4"), model.state.value.search!!.hits.map { it.id })
        assertEquals(listOf(head), model.state.value.messages)
        model.resetFilters()
        assertNull(model.state.value.search)
        assertEquals("keep this draft", model.state.value.draft)
        assertEquals(queue, model.state.value.files)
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
        assertEquals("Sending 2 of 3: file", bar.label)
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

    @Test fun theTextFollowsItsFilesAndARetryAfterItsRefusalSendsOnlyTheText() = runTest {
        val order = mutableListOf<String>()
        var refuse = true
        val service = FakeService().apply {
            sendFileResult = { file -> order += file.uri; textMessage(order.size) }
            sendTextResult = { text -> order += text; if (refuse) { refuse = false; error("busy") }; textMessage(order.size) }
        }
        val model = connectedComposer(MemoryContentStore(), service)
        model.updateDraft("the words"); model.pick("a", "b"); runCurrent()
        model.send(); runCurrent()
        assertEquals(listOf("a", "b", "the words"), order)
        assertTrue(model.state.value.files.isEmpty()); assertNull(model.state.value.upload)
        assertEquals("the words", model.state.value.draft)
        assertTrue(model.state.value.sendError!!.startsWith("The files were sent, but not your text: busy"))
        model.send(); runCurrent()
        assertEquals(listOf("a", "b", "the words", "the words"), order)
        assertEquals("", model.state.value.draft); assertNull(model.state.value.sendError)
        model.disconnect()
    }

    @Test fun aPastedImageJoinsAQueueThatAlreadyHoldsAFile() = runTest {
        val content = object : ContentStore by MemoryContentStore() {
            override suspend fun snapshot(uri: String, cacheDir: java.io.File, limit: Long) = SelectedContent(uri, "pasted.png", "image/png", 4)
        }
        val model = connectedComposer(content)
        model.pick("a"); runCurrent()
        model.pasteContent("content://clip", "image/png"); runCurrent()
        assertEquals(listOf("file", "pasted.png"), model.state.value.files.map { it.file.name })
        model.disconnect()
    }

    @Test fun aStoppedOrRefusedSendHoldsTheTextBack() = runTest {
        val inFlight = CompletableDeferred<Unit>()
        val service = FakeService().apply { sendFileResult = { inFlight.await(); textMessage(1) } }
        val model = connectedComposer(MemoryContentStore(), service)
        model.pick("a"); runCurrent()
        model.updateDraft("x".repeat(64 * 1024 + 1)); model.send(); runCurrent()
        assertTrue(service.fileWrites.isEmpty()); assertTrue(model.state.value.sendError!!.contains("64 KiB"))
        model.updateDraft("the words"); model.send(); runCurrent()
        model.stopUploads(); inFlight.complete(Unit); runCurrent()
        assertTrue(model.state.value.files.isEmpty()); assertTrue(service.sentTexts.isEmpty())
        assertEquals("the words", model.state.value.draft)
        assertEquals("Stopped. The files were sent; your text was not.", model.state.value.sendError)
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




    @Test fun revocationRequiresConsentAndNeverTargetsTheCurrentDevice() = runTest {
        val me = device()
        val other = me.copy(id = "fedcba9876543210fedcba9876543210", name = "Other phone")
        var joined = listOf(me, other)
        val revoked = mutableListOf<String>()
        val service = FakeService().apply {
            devicesResult = { joined }
            revokeDeviceResult = { id -> revoked += id; joined = joined.filterNot { it.id == id } }
        }
        val model = connectedComposer(MemoryContentStore(), service)
        model.openDevices(); runCurrent()
        model.requestRevokeDevice(me); model.confirmRevokeDevice(); runCurrent()
        assertTrue(revoked.isEmpty())
        model.requestRevokeDevice(other)
        assertEquals(other, model.state.value.devices?.confirm)
        model.cancelRevokeDevice(); model.confirmRevokeDevice(); runCurrent()
        assertTrue(revoked.isEmpty())
        model.requestRevokeDevice(other); model.confirmRevokeDevice(); runCurrent()
        assertEquals(listOf(other.id), revoked)
        assertEquals(listOf(me), model.state.value.devices?.devices)
        model.disconnect()
    }

    @Test fun backgroundingDropsADeviceRevocationConfirmation() = runTest {
        val other = device().copy(id = "fedcba9876543210fedcba9876543210")
        val revoked = mutableListOf<String>()
        val service = FakeService().apply {
            devicesResult = { listOf(device(), other) }
            revokeDeviceResult = { revoked += it }
        }
        val model = connectedComposer(MemoryContentStore(), service)
        model.openDevices(); runCurrent(); model.requestRevokeDevice(other)
        model.setActive(false); model.setActive(true); runCurrent()
        model.confirmRevokeDevice(); runCurrent()
        assertTrue(revoked.isEmpty())
        assertNull(model.state.value.devices?.confirm)
        model.disconnect()
    }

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
        val device = device().copy(displayName = "Known name", photo = "0123456789abcdef")
        var sent: FerryMessage.Text? = null
        val service = FakeService().apply {
            joinResult = { AccessClaim(device, "token") }
            sessionInfoResult = { SessionInfo(device) }
            sendTextResult = {
                FerryMessage.Text(
                    "00000000000000000000000000000003", 3, "Pixel", DeviceKind.ANDROID,
                    "2026-08-30T10:00:03Z", it, isCurrentDevice = true,
                ).also { message -> sent = message }
            }
            messagesResult = { after, retraction ->
                val rows = sent?.takeIf { it.sequence > after }?.copy(text = "same-version poll must not replace text",
                    profile = SenderProfile(device.id, "fedcba9876543210", "Current server name"))?.let(::listOf) ?: emptyList()
                MessagesPage(rows, rows.lastOrNull()?.sequence ?: after, nextRetractionCursor = retraction)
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
        assertEquals(SenderProfile(device.id, device.photo, device.displayName), model.state.value.messages.single().profile)
        advanceTimeBy(2_000)
        runCurrent()

        assertEquals(0, service.messageCursors.last())
        val displayed = model.state.value.messages.single() as FerryMessage.Text
        assertEquals("mine", displayed.text)
        assertEquals(SenderProfile(device.id, "fedcba9876543210", "Current server name"), displayed.profile)
        model.disconnect()
    }

    @Test fun sendWaitsForTheSessionLimitsAfterConnecting() = runTest {
        val session = CompletableDeferred<SessionInfo>()
        val service = FakeService().apply { sessionInfoResult = { session.await() } }
        val model = connectedComposer(MemoryContentStore(), service)
        model.updateDraft("ready")
        assertTrue(!model.state.value.canSend)
        session.complete(SessionInfo(device(), maxFileBytes = 1024))
        runCurrent()
        assertTrue(model.state.value.canSend)
        assertEquals(1024L, model.state.value.maxFileBytes)
        model.disconnect()
    }

    @Test fun aRestoredStartReadsTheTimelineListForDefault() = runTest {
        val rows = listOf(TimelineInfo("default", "Default"), TimelineInfo("a".repeat(32), "Work"))
        val service = FakeService().apply { timelinesResult = { rows } }
        val credentials = MemoryCredentials().apply { values["http://10.0.0.2:42817"] = "token" }
        val model = FerryViewModel(service, credentials, MemorySettings("http://10.0.0.2:42817", "Pixel"), MemoryContentStore(),
            "Android", this, StandardTestDispatcher(testScheduler))
        model.start()
        runCurrent()
        assertEquals(rows, model.state.value.timelines)
        model.disconnect()
    }

    @Test fun returningToTheAppReadsLimitsChangedOnAnotherDevice() = runTest {
        var limit = 1024L
        val service = FakeService().apply { sessionInfoResult = { SessionInfo(device(), maxFileBytes = limit) } }
        val model = connectedComposer(MemoryContentStore(), service)
        assertEquals(1024L, model.state.value.maxFileBytes)
        limit = 4096
        model.setActive(false)
        model.setActive(true)
        runCurrent()
        assertEquals(4096L, model.state.value.maxFileBytes)
        model.disconnect()
    }

    @Test fun earlierRowsFollowASendersLatestProfile() = runTest {
        val other = "fedcba9876543210fedcba9876543210"
        fun row(sequence: Long, profile: SenderProfile) = FerryMessage.Text(
            "0000000000000000000000000000000$sequence", sequence, "Pixel", DeviceKind.ANDROID,
            "2026-08-30T10:00:0${sequence}Z", "hello", profile = profile,
        )
        val rows = mutableListOf(row(1, SenderProfile(other, null, "Old name")))
        val service = FakeService().apply {
            messagesResult = { after, retraction ->
                val page = rows.filter { it.sequence > after }
                MessagesPage(page, page.lastOrNull()?.sequence ?: after, nextRetractionCursor = retraction)
            }
        }
        val model = connectedComposer(MemoryContentStore(), service)
        assertEquals("Old name", model.state.value.messages.single().profile?.displayName)
        rows += row(2, SenderProfile(other, "fedcba9876543210", "New name"))
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(List(2) { SenderProfile(other, "fedcba9876543210", "New name") }, model.state.value.messages.map { it.profile })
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
            sendTextResult = { textMessage(9) }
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
        assertEquals(listOf(uris[0], uris[1], uris[1], uris[2]), uploads)
        assertEquals(3, opens)
        assertEquals(4, model.state.value.messages.size)
        assertEquals("", model.state.value.draft)
        assertEquals(listOf("default" to "keep my draft"), service.sentTexts) // Once, after the last file.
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
        model.cancelPendingDrop() // Activity stopped while the provider was still being queried.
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

    @Test fun mixedPhotoBatchCountsOnlyConfirmedFallbacksWithoutRepeatingSuccessfulUploads() = runTest {
        val metadata = linkedMapOf(
            "small" to SelectedContent("small", "small.png", "image/png", 2L shl 20),
            "large1" to SelectedContent("large1", "large-one.jpg", "image/jpeg", 17L shl 20),
            "large2" to SelectedContent("large2", "large-two.png", "image/png", 20L shl 20),
            "document" to SelectedContent("document", "notes.pdf", "application/pdf", 1024),
        )
        val content = object : ContentStore by MemoryContentStore() {
            override suspend fun describe(uri: String) = metadata.getValue(uri)
        }
        var failed = false
        var sequence = 0L
        val service = FakeService().apply {
            sendFileResult = { selected ->
                if (selected.uri == "large2" && !failed) {
                    failed = true
                    throw java.io.IOException("connection lost")
                }
                sequence++
                val presentation = when (selected.uri) {
                    "small" -> FilePresentation.Image
                    "large1", "large2" -> FilePresentation.File
                    else -> null
                }
                FerryMessage.File("receipt$sequence", sequence, "Pixel", DeviceKind.ANDROID, "2026-08-30T10:00:00Z",
                    FerryFile(selected.name, selected.mediaType, selected.size!!, "/api/v1/files/receipt$sequence", presentation))
            }
        }
        val model = connectedComposer(content, service)
        model.pick(*metadata.keys.toTypedArray()); runCurrent()
        assertEquals(metadata.values.toList(), model.state.value.files.map { it.file })
        model.send(); runCurrent()
        assertEquals(listOf("small", "large1", "large2"), service.fileWrites.map { it.uri })
        assertEquals(listOf("large2", "document"), model.state.value.files.map { it.file.uri })
        assertEquals(1, model.state.value.photoFallbackIds.size)
        assertTrue(model.state.value.photosAsFilesNotice!!.contains("1 photo sent as a file"))
        model.send(); runCurrent()
        assertEquals(listOf("small", "large1", "large2", "large2", "document"), service.fileWrites.map { it.uri })
        assertTrue(model.state.value.files.isEmpty())
        assertEquals(2, model.state.value.photoFallbackIds.size)
        assertTrue(model.state.value.photosAsFilesNotice!!.contains("2 photos sent as files"))
        assertTrue(model.state.value.photosAsFilesNotice!!.contains("Settings → Timeline & sending"))
        assertEquals(metadata.values.toList(), service.fileWrites.distinctBy { it.uri })
        assertTrue((model.state.value.messages.first() as FerryMessage.File).file.canPreviewInline)
        assertTrue(model.state.value.messages.drop(1).filterIsInstance<FerryMessage.File>().none { it.file.canPreviewInline })
        model.disconnect()
        assertNull(model.state.value.photosAsFilesNotice)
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

    @Test fun leavingTheForegroundStopsTheQueueAfterTheUploadInFlight() = runTest {
        val inFlight = CompletableDeferred<Unit>()
        val sent = mutableListOf<String>()
        val service = FakeService().apply {
            sendFileResult = { file ->
                sent += file.uri
                if (file.uri == "a") inFlight.await()
                textMessage(sent.size)
            }
        }
        val model = connectedComposer(MemoryContentStore(), service)
        model.pick("a", "b")
        runCurrent()
        model.send()
        runCurrent()
        model.setActive(false)
        inFlight.complete(Unit)
        runCurrent()
        assertEquals(listOf("a"), sent)
        assertEquals(listOf("b"), model.state.value.files.map { it.file.uri })
        assertTrue(model.state.value.sendError!!.contains("1 file(s) still queued"))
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

    private val systemDownloadFile = FerryMessage.File(
        "0123456789abcdef0123456789abcdef", 1, "Pixel", DeviceKind.ANDROID, "2026-08-30T10:00:00Z",
        FerryFile("notes.md", "text/plain", 400, "/api/v1/files/0123456789abcdef0123456789abcdef"),
    )

    private fun TestScope.systemDownloadModel(service: FakeService, host: TestDownloadHost, content: ContentStore = MemoryContentStore(),
        file: FerryMessage.File = systemDownloadFile): FerryViewModel {
        service.joinResult = { AccessClaim(device(), "token") }
        service.messagesResult = { after, retraction ->
            MessagesPage(if (after < 1) listOf(file) else emptyList(), maxOf(after, 1), nextRetractionCursor = retraction)
        }
        val model = FerryViewModel(service, MemoryCredentials(), MemorySettings(), content, "Android", this,
            StandardTestDispatcher(testScheduler), elapsedMillis = { 0L }, downloads = host)
        model.updateServerAddress("http://10.0.0.2:42817")
        model.connect()
        runCurrent()
        return model
    }

    @Test fun configuringALocalLockWithdrawsPriorDownloadPreviews() = runTest {
        val host = TestDownloadHost()
        val model = systemDownloadModel(FakeService(), host)
        model.openSettings()
        model.changeLock("", "new local password"); runCurrent()
        assertTrue(model.state.value.lockConfigured)
        assertTrue(host.events.contains("privacy changed"))
        model.disconnect()
    }

    @Test fun savingAsksBeforeCreatingAnyDestinationAndCancelStartsNothing() = runTest {
        val host = TestDownloadHost()
        val model = systemDownloadModel(FakeService(), host)
        model.askDownload(PickKind.Save, DownloadSelection(systemDownloadFile.id, systemDownloadFile.file), null, null)
        assertTrue(model.state.value.downloadAsk is DownloadAsk.File)
        assertEquals("Download file?", model.state.value.downloadAsk?.title)
        assertTrue(host.events.isEmpty())
        model.cancelDownloadAsk()
        assertNull(model.confirmDownload())
        assertTrue(host.events.isEmpty())
        model.disconnect()
    }

    @Test fun aConfirmationCannotOutliveItsSession() = runTest {
        val host = TestDownloadHost()
        val model = systemDownloadModel(FakeService(), host)
        model.askDownload(PickKind.Save, DownloadSelection(systemDownloadFile.id, systemDownloadFile.file), null, null)
        model.disconnect()
        assertNull(model.confirmDownload())
        assertTrue(host.events.isEmpty())
    }

    @Test fun confirmedDownloadsPublishOnlyAfterCompletionAndRetainAnOpenActionWhenNoticesAreOff() = runTest {
        val gate = CompletableDeferred<Unit>()
        val host = TestDownloadHost(notifications = false)
        val model = systemDownloadModel(FakeService().apply { downloadResult = { gate.await() } }, host)
        model.askDownload(PickKind.Save, DownloadSelection(systemDownloadFile.id, systemDownloadFile.file), null, null)
        val ask = model.confirmDownload() as DownloadAsk.File
        assertTrue(model.saveToDownloads(ask.message))
        runCurrent()
        assertFalse(host.events.any { it.startsWith("publish") || it.startsWith("finished") })
        assertNotNull(model.state.value.downloadProgress)
        gate.complete(Unit)
        runCurrent()
        val saved = model.state.value.savedDownload!!
        assertEquals("notes.md", saved.name)
        assertTrue(host.events.contains("publish ${saved.uri}"))
        assertNull(model.state.value.downloadProgress)
        model.openDownload(saved)
        assertTrue(host.events.contains("open notes.md ${saved.uri}"))
        model.disconnect()
    }

    @Test fun aPhotoIsPublishedInThePhotoCollectionWithoutNotifications() = runTest {
        val host = TestDownloadHost()
        val photo = systemDownloadFile.copy(file = systemDownloadFile.file.copy(name = "IMG_4821.HEIC", mediaType = "image/heic"))
        val model = systemDownloadModel(FakeService(), host, MemoryContentStore(), photo)
        assertTrue(model.saveToPhotos(photo))
        runCurrent()
        val uri = "content://media/images/1"
        assertEquals(listOf("create photo IMG_4821.HEIC image/heic $uri", "publish $uri"),
            host.events.filter { it.startsWith("create") || it.startsWith("publish") })
        assertFalse(host.events.any { it.startsWith("progress") || it.startsWith("finished") })
        assertEquals(SavedDownload("IMG_4821.HEIC", uri, photo = true), model.state.value.savedDownload)
        assertEquals(MessageSave(photo.id, photo = true), model.state.value.lastSave)
        model.disconnect()
    }

    @Test fun cancellationRemovesThePendingDownloadWithoutMarkingItSaved() = runTest {
        val gate = CompletableDeferred<Unit>()
        val content = MemoryContentStore()
        val host = TestDownloadHost()
        val model = systemDownloadModel(FakeService().apply { downloadResult = { gate.await() } }, host, content)
        assertTrue(model.saveToDownloads(systemDownloadFile))
        runCurrent()
        model.cancelDownload(systemDownloadFile.id)
        runCurrent()
        assertEquals(listOf("content://media/downloads/1"), content.deleted)
        assertFalse(host.events.any { it.startsWith("publish") || it.startsWith("finished") })
        assertNull(model.state.value.savedDownload)
        assertTrue(model.state.value.savedDownloads.isEmpty())
        assertNull(model.state.value.downloadProgress)
        model.disconnect()
    }

    @Test fun failedPublicationKeepsNoSavedResultAndRemovesThePendingEntry() = runTest {
        val content = MemoryContentStore()
        val host = TestDownloadHost().apply { publishError = IllegalStateException("could not publish") }
        val model = systemDownloadModel(FakeService(), host, content)
        assertTrue(model.saveToDownloads(systemDownloadFile))
        runCurrent()
        assertEquals(listOf("content://media/downloads/1"), content.deleted)
        assertNull(model.state.value.savedDownload)
        assertTrue(model.state.value.savedDownloads.isEmpty())
        assertTrue(model.state.value.downloadError!!.contains("could not publish"))
        assertFalse(host.events.any { it.startsWith("finished") })
        model.disconnect()
    }

    @Test fun disconnectCancelsThePendingDownloadAndDropsItsResult() = runTest {
        val gate = CompletableDeferred<Unit>()
        val content = MemoryContentStore()
        val host = TestDownloadHost()
        val model = systemDownloadModel(FakeService().apply { downloadResult = { gate.await() } }, host, content)
        assertTrue(model.saveToDownloads(systemDownloadFile))
        runCurrent()
        model.disconnect()
        gate.complete(Unit)
        runCurrent()
        assertTrue(content.deleted.contains("content://media/downloads/1"))
        assertFalse(host.events.any { it.startsWith("publish") || it.startsWith("finished") })
        assertNull(model.state.value.savedDownload)
    }

    @Test fun rowDownloadProgressAndOpenSurviveBannerDismissalUntilLock() = runTest {
        val gate = CompletableDeferred<Unit>()
        val host = TestDownloadHost(notifications = false)
        val service = FakeService().apply {
            downloadProgressResult = { progress -> progress(200); gate.await(); progress(400) }
        }
        val model = systemDownloadModel(service, host)
        model.saveToDownloads(systemDownloadFile)
        runCurrent()
        assertEquals(200L, model.state.value.downloadProgress?.written)
        assertTrue(model.state.value.savedDownloads.isEmpty())
        assertFalse(host.events.any { it.startsWith("publish") })
        gate.complete(Unit); runCurrent()
        val saved = model.state.value.savedDownloads[systemDownloadFile.id]!!
        model.dismissDownloadFeedback()
        assertNull(model.state.value.savedDownload)
        assertEquals(saved, model.state.value.savedDownloads[systemDownloadFile.id])
        model.openSavedDownload(systemDownloadFile.id)
        assertEquals(1, host.events.count { it == "open notes.md ${saved.uri}" })
        model.openSettings()
        model.changeLock("", "local password"); runCurrent()
        model.closeSettings(); model.lockNow()
        assertTrue(model.state.value.savedDownloads.isEmpty())
        model.openSavedDownload(systemDownloadFile.id)
        assertEquals(1, host.events.count { it.startsWith("open ") })
        model.disconnect()
    }

    @Test fun groupDownloadTracksTheZipWithoutMarkingIndividualMembersSaved() = runTest {
        val gate = CompletableDeferred<Unit>()
        val host = TestDownloadHost()
        val service = FakeService().apply {
            groupDownloadResult = { progress -> progress(2L shl 20); gate.await() }
        }
        val model = systemDownloadModel(service, host)
        val batch = "c".repeat(32)
        val request = GroupSave(listOf(systemDownloadFile.id, "b".repeat(32)), batch, 4L shl 20)
        assertTrue(model.saveGroupToDownloads(request)); runCurrent()
        assertEquals(groupDownloadKey(batch), model.state.value.downloadProgress?.id)
        assertEquals(2L shl 20, model.state.value.downloadProgress?.written)
        assertNull(model.state.value.downloadProgress?.total)
        assertTrue(model.state.value.savedDownloads.isEmpty())
        gate.complete(Unit); runCurrent()
        val saved = model.state.value.savedDownloads[groupDownloadKey(batch)]!!
        assertEquals(setOf(groupDownloadKey(batch)), model.state.value.savedDownloads.keys)
        model.dismissDownloadFeedback()
        model.openSavedDownload(groupDownloadKey(batch))
        assertTrue(host.events.contains("open ${saved.name} ${saved.uri}"))
        model.disconnect()
        assertTrue(model.state.value.savedDownloads.isEmpty())
        model.openSavedDownload(groupDownloadKey(batch))
        assertEquals(1, host.events.count { it.startsWith("open ") })
    }

    @Test fun changingTimelinesDropsSavedRowActionsFromThePreviousTimeline() = runTest {
        val next = TimelineInfo("a".repeat(32), "Work")
        val service = FakeService().apply { timelinesResult = { listOf(TimelineInfo("default", "Default"), next) } }
        val host = TestDownloadHost()
        val model = systemDownloadModel(service, host)
        model.saveToDownloads(systemDownloadFile); runCurrent()
        assertNotNull(model.state.value.savedDownloads[systemDownloadFile.id])
        model.requestTimeline(next); runCurrent()
        assertEquals(next.id, model.state.value.timelineId)
        assertTrue(model.state.value.savedDownloads.isEmpty())
        model.openSavedDownload(systemDownloadFile.id)
        assertFalse(host.events.any { it.startsWith("open ") })
        model.disconnect()
    }

    @Test fun documentPickerDownloadsKeepTheirRowOpenActionOnlyAfterCompletion() = runTest {
        val gate = CompletableDeferred<Unit>()
        val host = TestDownloadHost()
        val model = systemDownloadModel(FakeService().apply { downloadResult = { gate.await() } }, host)
        model.download(systemDownloadFile.file, systemDownloadFile.id, "content://documents/chosen")
        runCurrent()
        assertTrue(model.state.value.savedDownloads.isEmpty())
        gate.complete(Unit); runCurrent()
        assertNull(model.state.value.savedDownload) // The Downloads/Ferry banner is not for a picked destination.
        model.openSavedDownload(systemDownloadFile.id)
        assertTrue(host.events.contains("open notes.md content://documents/chosen"))
        model.disconnect()
    }

    @Test fun anUncooperativeOldDownloadCannotPublishOrRestoreRowActionsAfterDisconnect() = runTest {
        lateinit var late: Continuation<Unit>
        val host = TestDownloadHost()
        val content = MemoryContentStore()
        val model = systemDownloadModel(FakeService().apply { downloadResult = { suspendCoroutine { late = it } } }, host, content)
        model.saveToDownloads(systemDownloadFile); runCurrent()
        model.disconnect()
        late.resume(Unit); runCurrent()
        assertTrue(content.deleted.contains("content://media/downloads/1"))
        assertFalse(host.events.any { it.startsWith("publish") })
        assertTrue(model.state.value.savedDownloads.isEmpty())
        assertNull(model.state.value.downloadProgress)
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
    @Test fun aManualImagePreviewWorksWithAutomaticPreviewsOffAndDoesNotRetryFailure() = runTest {
        val service = FakeService().apply {
            joinResult = { AccessClaim(device(), "token") }
            attachmentResult = { throw FerryProtocolException("no bytes") }
        }
        val model = model(service, this)
        model.updateServerAddress("http://10.0.0.2:42817")
        model.connect()
        runCurrent()

        model.openSettings()
        model.updateDisplay(model.state.value.display.copy(automaticImages = false))
        model.closeSettings()
        model.loadImage(imageMessage())
        runCurrent()
        assertEquals(0, service.thumbnailCalls)
        model.loadImage(imageMessage(), explicitlyRequested = true)
        runCurrent()
        assertEquals(1, service.thumbnailCalls)
        assertTrue(model.state.value.images.containsKey("m1"))
        assertNull(model.state.value.images["m1"])

        model.loadImage(imageMessage(), explicitlyRequested = true)
        runCurrent()
        assertEquals(1, service.thumbnailCalls)
        model.disconnect()
    }

    @Test fun anOldImageCannotBlockOrPopulateTheNextSession() = runTest {
        lateinit var late: Continuation<ByteArray>
        var attempts = 0
        val service = FakeService().apply {
            joinResult = { AccessClaim(device(), "token") }
            attachmentResult = { if (attempts++ == 0) suspendCoroutine { late = it } else throw FerryProtocolException("no image") }
        }
        val model = model(service, this)
        model.updateServerAddress("http://10.0.0.2:42817")
        model.connect()
        runCurrent()
        model.loadImage(imageMessage())
        runCurrent()
        model.disconnect()
        model.connect()
        runCurrent()
        model.loadImage(imageMessage())
        runCurrent()
        assertEquals(2, service.thumbnailCalls)
        assertTrue(model.state.value.images.containsKey("m1"))
        late.resume(ByteArray(4))
        runCurrent()
        assertNull(model.state.value.images["m1"])
        model.disconnect()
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

        assertEquals(0, service.thumbnailCalls)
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
        assertEquals(BulkRecall(setOf("m2"), attemptSize = 3, failures = mapOf("m2" to "Disk unavailable"), context = partial.messageActionContext), partial.bulkRecall)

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
        assertEquals(BulkRecall(setOf("m3"), attemptSize = 3, context = model.state.value.messageActionContext), model.state.value.bulkRecall)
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
        assertEquals(BulkRecall(setOf("m2"), context = model.state.value.messageActionContext), model.state.value.bulkRecall)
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

    @Test fun localLockPreservesTheDraftAndPickerButWaitsForSharedPasswordWrites() = runTest {
        val write = CompletableDeferred<Boolean>()
        val service = FakeService().apply { accessResult = { if (it == null) false else write.await() } }
        var now = 0L
        val model = connectedComposer(MemoryContentStore(), service) { now }
        model.updateDraft("keep this draft")
        model.pick("queued")
        runCurrent()
        model.openSettings()
        runCurrent()
        model.changeLock("", "local secret")
        runCurrent()
        assertTrue(model.state.value.lockConfigured)
        assertTrue(!model.state.value.locked)
        assertTrue(protectsScreen(model.state.value)) // Also protected while the app is unlocked.
        model.setSharedPassword("shared secret")
        runCurrent()
        model.closeSettings()
        // Ferry's own picker covers it like an iOS sheet: a prompt return keeps it open.
        assertTrue(model.startPicker(PickKind.Files, null))
        model.setActive(false)
        now += PICKER_LOCK_GRACE_MS
        model.pickerResult(PickKind.Files, listOf("picked promptly"))
        model.setActive(true)
        runCurrent()
        assertTrue(!model.state.value.locked)
        assertEquals(listOf("queued", "picked promptly"), model.state.value.files.map { it.file.uri })
        // Left open longer, the picker may have been where someone walked away: returning locks.
        assertTrue(model.startPicker(PickKind.Files, null))
        model.setActive(false)
        now += PICKER_LOCK_GRACE_MS + 1
        model.pickerResult(PickKind.Files, listOf("picked while locked"))
        model.setActive(true)
        model.updateDraft("stale field callback")
        model.send()
        runCurrent()
        assertTrue(model.state.value.locked)
        assertEquals("keep this draft", model.state.value.draft)
        assertEquals(listOf("queued", "picked promptly"), model.state.value.files.map { it.file.uri })
        model.unlock("wrong")
        runCurrent()
        assertTrue(model.state.value.locked)
        model.unlock("local secret")
        runCurrent()
        assertTrue(!model.state.value.locked)
        assertEquals(listOf("queued", "picked promptly", "picked while locked"), model.state.value.files.map { it.file.uri })
        assertEquals("keep this draft", model.state.value.draft)
        model.openSettings()
        runCurrent()
        assertEquals(listOf(null, "shared secret"), service.accessCalls)
        assertTrue(model.state.value.access!!.busy)
        write.complete(true)
        runCurrent()
        assertEquals(listOf(null, "shared secret", null), service.accessCalls)
        model.disconnect()
    }

    @Test fun unreadableLocalLockDoesNotRestoreTheServerSession() = runTest {
        val service = FakeService().apply { sessionResult = { error("must not contact the server") } }
        val prefs = MemorySettings("http://10.0.0.2:42817", lockRecord = "damaged")
        val creds = MemoryCredentials().apply { values["http://10.0.0.2:42817"] = "token" }
        val model = FerryViewModel(service, creds, prefs, MemoryContentStore(), "Android", this, StandardTestDispatcher(testScheduler))
        model.start()
        assertTrue(model.state.value.locked)
        model.unlock("anything")
        runCurrent()
        assertTrue(model.state.value.locked)
        assertTrue(model.state.value.lockError != null)
        assertEquals("damaged", prefs.lockRecord)
        assertEquals(ConnectionPhase.SETUP, model.state.value.phase)
    }

    @Test fun onlyExplicitLongPasteOffersAFileAndNeverSendsOrReplacesTheDraft() = runTest {
        val model = connectedComposer(MemoryContentStore())
        val pasted = "é".repeat(32 * 1024 + 1)
        assertTrue(!exceedsMessageLimit("é".repeat(32 * 1024)))
        model.updateDraft(pasted)
        assertNull(model.state.value.pasteOffer)
        model.send()
        runCurrent()
        assertEquals(pasted, model.state.value.draft)
        assertTrue(model.state.value.sendError!!.contains("64 KiB"))
        model.updateDraft("keep this draft")
        assertTrue(model.longPaste(pasted, 5, 9))
        model.finishPaste(false)
        assertTrue(model.state.value.files.isEmpty())
        assertEquals("keep ${pasted} draft", model.state.value.draft)
        model.updateDraft("keep this draft")
        model.longPaste(pasted, 0, 0)
        model.finishPaste(true)
        val queued = model.state.value.files.single().file
        assertEquals("Pasted text.txt", queued.name)
        assertEquals(pasted, queued.bytes!!.toString(Charsets.UTF_8))
        assertEquals("keep this draft", model.state.value.draft)
        assertTrue(!model.state.value.isSending)
        model.disconnect()
        model.finishPaste(true)
        assertTrue(model.state.value.files.isEmpty())
    }

    @Test fun localPreferencesPersistAndProfileChangesAreSerializedToTheLatestName() = runTest {
        val first = CompletableDeferred<Unit>()
        var remoteName: String? = "Existing profile"
        val service = FakeService().apply {
            joinResult = { AccessClaim(device(), "token") }
            accessResult = { false }
            sessionInfoResult = { SessionInfo(device(), features = ServerFeatures(senderNames = true)) }
            profileResult = { id -> assertEquals(device().id, id); device().copy(displayName = remoteName) }
            nameResult = { name -> if (name == "First") first.await(); remoteName = name; name }
            removeNameResult = { remoteName = null }
        }
        val prefs = MemorySettings(display = DisplayOptions(theme = ThemeChoice.Dark))
        val model = FerryViewModel(service, MemoryCredentials(), prefs, MemoryContentStore(), "Android", this, StandardTestDispatcher(testScheduler))
        model.openSettings()
        assertNotNull(model.state.value.access)
        model.updateDisplay(model.state.value.display.copy(size = MessageSize.Large))
        runCurrent()
        assertEquals(MessageSize.Large, prefs.display.size)
        assertTrue(service.accessCalls.isEmpty())
        model.closeSettings()
        model.updateServerAddress("http://10.0.0.2:42817")
        model.connect()
        runCurrent()
        assertTrue(service.nameWrites.isEmpty()) // No local profile must not erase an existing server profile.
        assertEquals("Existing profile", remoteName)
        model.openSettings()
        runCurrent()
        model.updateDisplay(model.state.value.display.copy(alias = "First", aliasConfigured = true))
        runCurrent()
        model.updateDisplay(model.state.value.display.copy(alias = "Latest"))
        model.closeSettings()
        runCurrent()
        assertEquals(listOf("First"), service.nameWrites)
        first.complete(Unit)
        runCurrent()
        assertEquals(listOf("First", "Latest"), service.nameWrites)
        assertEquals("Latest", remoteName)
        assertEquals("Latest", prefs.display.alias)
        model.retryProfile()
        runCurrent()
        assertEquals(listOf("First", "Latest"), service.nameWrites)
        model.openSettings()
        runCurrent()
        model.updateDisplay(model.state.value.display.copy(alias = ""))
        runCurrent()
        assertEquals(listOf("First", "Latest", ""), service.nameWrites)
        assertNull(remoteName)
        assertNull(model.state.value.currentDevice?.displayName)
        assertEquals("", prefs.display.alias)
        model.disconnect()
        assertEquals(prefs.display, model.state.value.display)
        assertEquals(ThemeChoice.Dark, model.state.value.display.theme)
    }

    @Test fun fileLimitConflictsReadTheNewValueAndWritesSurviveClosingSettings() = runTest {
        var stored = 1024L
        val saves = mutableListOf<Pair<Long, Long>>()
        val service = FakeService().apply {
            accessResult = { false }
            fileLimitResult = { stored }
            setFileLimitResult = { value, expected ->
                saves += value to expected
                stored = 2048
                throw FerryApiException(409, "file_limit_changed", "changed")
            }
        }
        val model = connectedComposer(MemoryContentStore(), service)
        model.openSettings()
        runCurrent()
        model.saveFileLimit(4096)
        runCurrent()
        assertEquals(listOf(4096L to 1024L), saves)
        assertEquals(2048, model.state.value.maxFileBytes)
        assertTrue(model.state.value.fileLimit.notice!!.contains("another device"))
        val pending = CompletableDeferred<Long>()
        var reads = 0
        service.fileLimitResult = { reads++; stored }
        service.setFileLimitResult = { value, expected -> saves += value to expected; pending.await() }
        model.saveFileLimit(4096)
        runCurrent()
        model.closeSettings()
        model.openSettings()
        runCurrent()
        assertEquals(0, reads)
        assertTrue(model.state.value.fileLimit.busy)
        stored = 4096
        pending.complete(stored)
        runCurrent()
        assertEquals(1, reads)
        assertEquals(4096, model.state.value.maxFileBytes)
        assertEquals(listOf(4096L to 1024L, 4096L to 2048L), saves)
        model.disconnect()
    }

    @Test fun imageLimitConflictsRefreshTheExactValueAndPendingWritesSurviveSettingsReopening() = runTest {
        var stored = FerryImageLimit.DEFAULT_BYTES + 7
        val saves = mutableListOf<Pair<Long, Long>>()
        val service = FakeService().apply {
            sessionInfoResult = { SessionInfo(device(), features = ServerFeatures(imageLimit = true), maxImageBytes = stored) }
            imageLimitResult = { stored }
            setImageLimitResult = { value, expected ->
                saves += value to expected
                stored = 20L shl 20
                throw FerryApiException(409, "image_limit_changed", "changed")
            }
        }
        val model = connectedComposer(MemoryContentStore(), service)
        model.openSettings(); runCurrent()
        assertEquals(FerryImageLimit.DEFAULT_BYTES + 7, model.state.value.maxImageBytes)
        model.saveImageLimit(24L shl 20); runCurrent()
        assertEquals(listOf((24L shl 20) to (FerryImageLimit.DEFAULT_BYTES + 7)), saves)
        assertEquals(20L shl 20, model.state.value.maxImageBytes)
        assertTrue(model.state.value.imageLimit.notice!!.contains("another device"))
        val pending = CompletableDeferred<Long>()
        var reads = 0
        service.imageLimitResult = { reads++; stored }
        service.setImageLimitResult = { value, expected -> saves += value to expected; pending.await() }
        model.saveImageLimit(24L shl 20); runCurrent()
        model.closeSettings(); model.openSettings(); runCurrent()
        assertEquals(0, reads)
        assertTrue(model.state.value.imageLimit.busy)
        stored = 24L shl 20
        pending.complete(stored); runCurrent()
        assertEquals(1, reads)
        assertTrue(model.state.value.imageLimit.loaded)
        assertEquals(stored, model.state.value.maxImageBytes)
        assertEquals(listOf((24L shl 20) to (FerryImageLimit.DEFAULT_BYTES + 7), (24L shl 20) to (20L shl 20)), saves)
        model.disconnect()
    }

    @Test fun unavailableImageLimitCannotBeWrittenAndLateRepliesCannotCrossSessions() = runTest {
        var reads = 0
        var writes = 0
        val service = FakeService().apply {
            imageLimitResult = { reads++; FerryImageLimit.DEFAULT_BYTES }
            setImageLimitResult = { value, _ -> writes++; value }
        }
        val model = connectedComposer(MemoryContentStore(), service)
        model.openSettings(); model.requestImageLimit(); model.saveImageLimit(24L shl 20); runCurrent()
        assertEquals(0, reads)
        assertEquals(0, writes)
        model.disconnect()
        service.sessionInfoResult = { SessionInfo(device(), features = ServerFeatures(imageLimit = true)) }
        lateinit var late: Continuation<Long>
        service.imageLimitResult = { reads++; suspendCoroutine { late = it } }
        model.connect(); runCurrent(); model.openSettings(); runCurrent()
        model.saveImageLimit(24L shl 20); runCurrent() // A confirmed read is required.
        assertEquals(0, writes)
        model.disconnect()
        late.resume(32L shl 20); runCurrent()
        assertEquals(FerryImageLimit.DEFAULT_BYTES, model.state.value.maxImageBytes)
        assertFalse(model.state.value.imageLimit.loaded)
    }

    @Test fun previewSettingsRequireAConfirmedReadAndSerializeChanges() = runTest {
        val read = CompletableDeferred<Boolean>()
        val write = CompletableDeferred<Boolean>()
        val service = FakeService().apply { linkPreviewResult = { if (it == null) read.await() else write.await() } }
        val model = connectedComposer(MemoryContentStore(), service)
        model.openSettings(); runCurrent()
        model.linkPreviews(true); model.linkPreviews(); runCurrent()
        assertEquals(listOf<Boolean?>(null), service.linkPreviewCalls)
        assertTrue(model.state.value.linkPreviewPanel.busy)
        assertFalse(model.state.value.linkPreviewPanel.loaded)
        read.complete(false); runCurrent()
        assertTrue(model.state.value.linkPreviewPanel.loaded)
        model.linkPreviews(true); runCurrent()
        model.linkPreviews(false); model.linkPreviews(); runCurrent()
        assertEquals(listOf(null, true), service.linkPreviewCalls)
        assertTrue(model.state.value.linkPreviewPanel.busy)
        write.complete(true); runCurrent()
        assertTrue(model.state.value.display.linkCards)
        assertTrue(model.state.value.linkPreviewPanel.loaded)
        assertFalse(model.state.value.linkPreviewPanel.busy)
        model.disconnect()
    }

    @Test fun previewReadFailureRequiresRetryAndCannotBeTreatedAsAnOffValue() = runTest {
        val service = FakeService().apply {
            sessionInfoResult = { SessionInfo(device(), linkPreviews = true) }
            linkPreviewResult = { throw FerryApiException(404, "not_found", "missing") }
        }
        val model = connectedComposer(MemoryContentStore(), service)
        assertTrue(model.state.value.display.linkCards)
        model.openSettings(); runCurrent()
        assertFalse(model.state.value.linkPreviewPanel.loaded)
        assertTrue(model.state.value.linkPreviewPanel.error!!.contains("does not support"))
        assertFalse(model.state.value.display.linkCards)
        model.linkPreviews(true); runCurrent()
        assertEquals(listOf<Boolean?>(null), service.linkPreviewCalls)
        service.linkPreviewResult = { true }
        model.linkPreviews(); runCurrent()
        assertTrue(model.state.value.linkPreviewPanel.loaded)
        assertNull(model.state.value.linkPreviewPanel.error)
        assertTrue(model.state.value.display.linkCards)
        assertEquals(listOf<Boolean?>(null, null), service.linkPreviewCalls)
        model.disconnect()
    }

    @Test fun aLostPreviewWriteAckIsUncertainAndRetryReadsInsteadOfRepeatingTheWrite() = runTest {
        var stored = false
        val metadata = CompletableDeferred<SessionInfo>()
        val service = FakeService().apply {
            sessionInfoResult = { metadata.await() }
            linkPreviewResult = { value ->
                if (value != null) { stored = value; throw FerryProtocolException("response lost") }
                stored
            }
        }
        val model = connectedComposer(MemoryContentStore(), service)
        model.openSettings(); runCurrent()
        model.linkPreviews(true); runCurrent()
        assertTrue(stored) // The server committed, but the client did not receive its acknowledgement.
        assertFalse(model.state.value.linkPreviewPanel.loaded)
        assertFalse(model.state.value.display.linkCards)
        assertTrue(model.state.value.linkPreviewPanel.error!!.contains("Change not confirmed"))
        assertFalse(model.state.value.linkPreviewPanel.error!!.contains("were not changed"))
        metadata.complete(SessionInfo(device(), linkPreviews = true)); runCurrent()
        assertFalse(model.state.value.display.linkCards)
        assertFalse(model.state.value.linkPreviewPanel.loaded)
        model.linkPreviews(false); runCurrent()
        assertEquals(listOf(null, true), service.linkPreviewCalls)
        model.linkPreviews(); runCurrent()
        assertEquals(listOf(null, true, null), service.linkPreviewCalls)
        assertTrue(model.state.value.display.linkCards)
        assertTrue(model.state.value.linkPreviewPanel.loaded)
        assertNull(model.state.value.linkPreviewPanel.error)
        model.disconnect()
    }

    @Test fun reopeningPreviewSettingsWaitsForTheSubmittedWriteThenReadsFreshStatus() = runTest {
        val write = CompletableDeferred<Boolean>()
        var stored = false
        val service = FakeService().apply {
            linkPreviewResult = { value -> if (value == null) stored else write.await().also { stored = it } }
        }
        val model = connectedComposer(MemoryContentStore(), service)
        model.openSettings(); runCurrent()
        model.linkPreviews(true); runCurrent()
        model.closeSettings(); model.openSettings(); runCurrent()
        assertEquals(listOf(null, true), service.linkPreviewCalls)
        assertTrue(model.state.value.linkPreviewPanel.busy)
        assertFalse(model.state.value.linkPreviewPanel.loaded)
        write.complete(true); runCurrent()
        assertEquals(listOf(null, true, null), service.linkPreviewCalls)
        assertTrue(model.state.value.display.linkCards)
        assertTrue(model.state.value.linkPreviewPanel.loaded)
        model.disconnect()
    }

    @Test fun previewReadsFromAClosedOpeningCannotChangeTheReopenedPanel() = runTest {
        lateinit var late: Continuation<Boolean>
        val service = FakeService().apply { linkPreviewResult = { suspendCoroutine { late = it } } }
        val model = connectedComposer(MemoryContentStore(), service)
        model.openSettings(); runCurrent()
        model.closeSettings()
        service.linkPreviewResult = { false }
        model.openSettings(); runCurrent()
        late.resume(true); runCurrent()
        assertEquals(listOf<Boolean?>(null, null), service.linkPreviewCalls)
        assertFalse(model.state.value.display.linkCards)
        assertTrue(model.state.value.linkPreviewPanel.loaded)
        assertNull(model.state.value.linkPreviewPanel.error)
        model.disconnect()
    }

    @Test fun aPreviewWriteFromAnOldSessionCannotUpdateTheNewSession() = runTest {
        lateinit var late: Continuation<Boolean>
        val service = FakeService().apply { linkPreviewResult = { if (it == null) false else suspendCoroutine { late = it } } }
        val model = connectedComposer(MemoryContentStore(), service)
        model.openSettings(); runCurrent()
        model.linkPreviews(true); runCurrent()
        model.disconnect()
        service.linkPreviewResult = { false }
        model.connect(); runCurrent()
        model.openSettings(); runCurrent()
        late.resume(true); runCurrent()
        assertFalse(model.state.value.display.linkCards)
        assertTrue(model.state.value.linkPreviewPanel.loaded)
        assertFalse(model.state.value.linkPreviewPanel.busy)
        model.disconnect()
    }

    @Test fun backgroundPreviewReadsAreDroppedAndTheForegroundRetries() = runTest {
        lateinit var late: Continuation<Boolean>
        val service = FakeService().apply { linkPreviewResult = { suspendCoroutine { late = it } } }
        val model = connectedComposer(MemoryContentStore(), service)
        model.openSettings(); runCurrent()
        model.setActive(false)
        late.resume(true); runCurrent()
        assertFalse(model.state.value.display.linkCards)
        assertFalse(model.state.value.linkPreviewPanel.loaded)
        assertFalse(model.state.value.linkPreviewPanel.busy)
        service.linkPreviewResult = { false }
        model.setActive(true); runCurrent()
        assertEquals(listOf<Boolean?>(null, null), service.linkPreviewCalls)
        assertTrue(model.state.value.linkPreviewPanel.loaded)
        model.disconnect()
    }

    @Test fun anOldSessionInfoReadCannotUndoAConfirmedPreviewChange() = runTest {
        val metadata = CompletableDeferred<SessionInfo>()
        val service = FakeService().apply { sessionInfoResult = { metadata.await() } }
        val model = connectedComposer(MemoryContentStore(), service)
        model.openSettings(); runCurrent()
        model.linkPreviews(true); runCurrent()
        assertTrue(model.state.value.display.linkCards)
        metadata.complete(SessionInfo(device(), linkPreviews = false)); runCurrent()
        assertTrue(model.state.value.display.linkCards)
        assertTrue(model.state.value.linkPreviewPanel.loaded)
        model.disconnect()
    }

    @Test fun imagePreviewValidationFailureDoesNotStopNewMessagesOrRecalls() = runTest {
        val first = textMessage(1)
        val next = textMessage(2)
        var updated = false
        val fake = FakeService().apply {
            joinResult = { AccessClaim(device(), "token") }
            sessionInfoResult = { SessionInfo(device(), features = ServerFeatures(imagePreviews = true)) }
            messagesResult = { after, recall ->
                when {
                    !updated -> MessagesPage(if (after == 0L) listOf(first) else emptyList(), 1)
                    else -> MessagesPage(if (after < 2L) listOf(next) else emptyList(), 2,
                        retractedIds = if (recall == 0L) listOf(first.id) else emptyList(), nextRetractionCursor = 1)
                }
            }
        }
        val failValidation = CompletableDeferred<Unit>()
        var reconciliations = 0
        val service = object : FerryService by fake {
            override suspend fun reconcileImagePreviews(endpoint: ServerEndpoint, token: String, ids: Set<String>): Set<String> {
                reconciliations++
                failValidation.await()
                throw FerryApiException(503, "unavailable", "Preview validation unavailable")
            }
        }
        val model = model(service, this, elapsedMillis = { testScheduler.currentTime })
        try {
            model.updateServerAddress("http://10.0.0.2:42817")
            model.connect(); runCurrent()
            assertEquals(1, reconciliations)
            assertEquals(listOf(first.id), model.state.value.messages.map { it.id })

            updated = true
            failValidation.complete(Unit); runCurrent()
            advanceTimeBy(2_000); runCurrent()
            assertEquals(2, reconciliations)
            assertEquals(listOf(next.id), model.state.value.messages.map { it.id })
            assertEquals(ConnectionPhase.CONNECTED, model.state.value.phase)
            assertNull(model.state.value.statusMessage)
        } finally { model.disconnect() }
    }

    @Test fun manualLockForcesImagePreviewReconciliationBeforeTheMinuteBudgetExpires() = runTest {
        val fake = FakeService().apply {
            joinResult = { AccessClaim(device(), "token") }
            sessionInfoResult = { SessionInfo(device(), features = ServerFeatures(imagePreviews = true)) }
        }
        var pauses = 0
        var reconciliations = 0
        val service = object : FerryService by fake {
            override fun pauseImagePreviews() { pauses++ }
            override suspend fun reconcileImagePreviews(endpoint: ServerEndpoint, token: String, ids: Set<String>): Set<String> {
                reconciliations++
                return emptySet()
            }
        }
        // The monotonic clock never advances: unlocking must bypass the existing one-minute budget.
        val model = model(service, this, elapsedMillis = { 0L })
        model.updateServerAddress("http://10.0.0.2:42817")
        model.connect(); runCurrent()
        model.openSettings()
        model.changeLock("", "local password"); runCurrent()
        model.closeSettings()
        assertEquals(1, reconciliations)
        val beforeLock = pauses
        model.lockNow()
        assertTrue(model.state.value.locked)
        assertEquals(beforeLock + 1, pauses)
        model.unlock("local password"); runCurrent()
        assertFalse(model.state.value.locked)
        assertEquals(2, reconciliations)
        model.disconnect()
    }

    @Test fun sessionInfoStartedDuringAPreviewWriteCannotOverwriteItsCompletionAfterUnlock() = runTest {
        val write = CompletableDeferred<Boolean>()
        val metadata = CompletableDeferred<SessionInfo>()
        var stored = false
        val service = FakeService().apply { linkPreviewResult = { if (it == null) stored else write.await().also { stored = it } } }
        val model = connectedComposer(MemoryContentStore(), service)
        model.openSettings()
        model.changeLock("", "local password"); runCurrent()
        model.linkPreviews(true); runCurrent()
        model.lockNow()
        service.sessionInfoResult = { metadata.await() }
        model.unlock("local password"); runCurrent()
        assertFalse(model.state.value.locked)
        assertTrue(model.state.value.linkPreviewPanel.busy)
        write.complete(true); runCurrent()
        assertTrue(model.state.value.display.linkCards)
        metadata.complete(SessionInfo(device(), linkPreviews = false)); runCurrent()
        assertTrue(model.state.value.display.linkCards)
        assertTrue(model.state.value.linkPreviewPanel.loaded)
        assertEquals(listOf(null, true, null), service.linkPreviewCalls)
        model.disconnect()
    }

    @Test fun accessSettingsRequireALoadedStateAndExplicitRemovalConfirmation() = runTest {
        val read = CompletableDeferred<Boolean>()
        val service = FakeService().apply { accessResult = { if (it == null) read.await() else it.isNotEmpty() } }
        val model = connectedComposer(MemoryContentStore(), service)
        model.updateDraft("keep this draft")
        model.openSettings()
        runCurrent()
        model.setSharedPassword("too soon")
        model.removeSharedPassword()
        runCurrent()
        assertEquals(listOf<String?>(null), service.accessCalls)
        read.complete(false)
        runCurrent()
        model.setSharedPassword("   ")
        model.setSharedPassword(" secret ")
        runCurrent()
        assertEquals(listOf(null, " secret "), service.accessCalls)
        assertEquals(true, model.state.value.access?.required)
        model.removeSharedPassword()
        model.requestSharedPasswordRemoval()
        model.cancelSharedPasswordRemoval()
        model.removeSharedPassword()
        runCurrent()
        assertEquals(2, service.accessCalls.size)
        model.requestSharedPasswordRemoval()
        model.removeSharedPassword()
        runCurrent()
        assertEquals(listOf(null, " secret ", ""), service.accessCalls)
        assertEquals(false, model.state.value.access?.required)
        assertEquals("keep this draft", model.state.value.draft)
        model.disconnect()
    }

    @Test fun reopeningSettingsWaitsForTheSubmittedWriteBeforeReadingAgain() = runTest {
        val write = CompletableDeferred<Boolean>()
        var required = false
        val service = FakeService().apply { accessResult = { if (it == null) required else write.await() } }
        val model = connectedComposer(MemoryContentStore(), service)
        model.openSettings()
        runCurrent()
        model.setSharedPassword("secret")
        runCurrent()
        model.closeSettings()
        model.openSettings()
        runCurrent()
        assertEquals(listOf(null, "secret"), service.accessCalls)
        assertTrue(model.state.value.access!!.busy)
        required = true
        write.complete(true)
        runCurrent()
        assertEquals(listOf(null, "secret", null), service.accessCalls)
        assertEquals(true, model.state.value.access?.required)
        service.accessResult = { throw FerryProtocolException("response lost") }
        model.setSharedPassword("changed")
        runCurrent()
        assertNull(model.state.value.access?.required)
        assertEquals("response lost", model.state.value.access?.error)
        assertEquals(listOf(null, "secret", null, "changed"), service.accessCalls)
        model.disconnect()
    }

    @Test fun accessResponsesCannotUpdateAReopenedPanelOrAnotherSession() = runTest {
        lateinit var late: Continuation<Boolean>
        val service = FakeService().apply { accessResult = { suspendCoroutine { late = it } } }
        val model = connectedComposer(MemoryContentStore(), service)
        model.openSettings()
        runCurrent()
        model.closeSettings()
        service.accessResult = { false }
        model.openSettings()
        runCurrent()
        late.resume(true)
        runCurrent()
        assertEquals(false, model.state.value.access?.required)
        service.accessResult = { suspendCoroutine { late = it } }
        model.requestAccess()
        runCurrent()
        model.disconnect()
        model.connect()
        runCurrent()
        service.accessResult = { false }
        model.openSettings()
        runCurrent()
        late.resume(true)
        runCurrent()
        assertEquals(false, model.state.value.access?.required)
        service.accessResult = { throw FerryApiException(401, "invalid_token", "expired") }
        model.requestAccess()
        runCurrent()
        assertNull(model.state.value.access)
        assertEquals(ConnectionPhase.SETUP, model.state.value.phase)
    }

    @Test fun devicesIgnoreAResponseFromThePreviousOpeningAndHideAtLock() = runTest {
        lateinit var late: Continuation<List<FerryDevice>>
        val service = FakeService().apply { devicesResult = { suspendCoroutine { late = it } } }
        val model = connectedComposer(MemoryContentStore(), service)
        model.openDevices()
        runCurrent()
        model.closeDevices()
        service.devicesResult = { listOf(device().copy(name = "Current list")) }
        model.openDevices()
        runCurrent()
        late.resume(listOf(device().copy(name = "Stale list")))
        runCurrent()
        assertEquals("Current list", model.state.value.devices?.devices?.single()?.name)
        model.openSettings()
        model.changeLock("", "local secret")
        runCurrent()
        model.closeSettings()
        model.openDevices()
        runCurrent()
        model.lockNow()
        assertNull(model.state.value.devices)
        model.disconnect()
    }

    @Test fun storageReadsHaveOneBudgetAcrossVisibilityFailuresAndCancellation() = runTest {
        val service = FakeService().apply {
            joinResult = { AccessClaim(device(), "token") }
            storageResult = { ServerStorage(25, 100) }
        }
        val model = FerryViewModel(service, MemoryCredentials(), MemorySettings(), MemoryContentStore(), "Android", this,
            StandardTestDispatcher(testScheduler), elapsedMillis = { testScheduler.currentTime })
        model.updateServerAddress("http://10.0.0.2:42817")
        model.connect()
        runCurrent()
        assertEquals(0, service.storageCalls)
        model.setStorageHeaderVisible(true)
        runCurrent()
        assertEquals(ServerStorage(25, 100), model.state.value.serverStorage)
        model.setStorageHeaderVisible(false)
        model.setStorageHeaderVisible(true)
        runCurrent()
        assertEquals(1, service.storageCalls)
        model.openDevices()
        runCurrent()
        model.closeDevices()
        assertEquals("a visit to another page keeps the reading", ServerStorage(25, 100), model.state.value.serverStorage)
        service.storageResult = { throw FerryApiException(404, "not_found", "optional endpoint") }
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(2, service.storageCalls)
        assertNull(model.state.value.serverStorage)
        assertEquals(ConnectionPhase.CONNECTED, model.state.value.phase)
        model.openSettings()
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(2, service.storageCalls)
        model.closeSettings()
        lateinit var late: Continuation<ServerStorage>
        service.storageResult = { suspendCoroutine { late = it } }
        model.setStorageHeaderVisible(true)
        runCurrent()
        assertEquals(3, service.storageCalls)
        model.setActive(false)
        model.setActive(true)
        late.resume(ServerStorage(1, 100))
        runCurrent()
        assertNull(model.state.value.serverStorage)
        model.setStorageHeaderVisible(false)
        model.setStorageHeaderVisible(true)
        assertTrue("no read runs within the minute, so none is announced", model.state.value.storageMissing)
        assertEquals(3, service.storageCalls)
        model.disconnect()
    }

    @Test fun anUnreachableStoredServerCanBeChangedAndLeavingKeepsTheEntry() = runTest {
        val service = FakeService().apply { sessionResult = { throw FerryApiException(503, "unavailable", "offline") } }
        val credentials = MemoryCredentials().apply { values["http://10.0.0.2:42817"] = "token" }
        val model = FerryViewModel(service, credentials, MemorySettings("http://10.0.0.2:42817", "Pixel"),
            MemoryContentStore(), "Android", this, StandardTestDispatcher(testScheduler))
        model.start()
        runCurrent()
        assertEquals(ConnectionPhase.OFFLINE, model.state.value.phase)
        assertNull(model.state.value.currentDevice)
        model.beginServerChange()
        model.updateChangeServerAddress("http://10.0.0.3:42817")
        model.updateChangePassword("secret")
        model.setActive(false)
        assertEquals("http://10.0.0.3:42817", model.state.value.serverChange?.address)
        assertEquals("", model.state.value.serverChange?.password)
        model.disconnect()
    }

    @Test fun changeServerKeepsTheOldSessionUntilSuccessAndRejectsLateClaims() = runTest {
        val old = "http://10.0.0.2:42817"
        val target = "http://10.0.0.3:42817"
        val credentials = MemoryCredentials()
        val settings = MemorySettings()
        val service = FakeService().apply { joinResult = { AccessClaim(device(), "original") } }
        val model = FerryViewModel(service, credentials, settings, MemoryContentStore(), "Android", this, StandardTestDispatcher(testScheduler))
        model.updateServerAddress(old)
        model.connect()
        runCurrent()
        model.updateDraft("keep draft")
        model.pick("queued")
        runCurrent()
        val position = ReadingPosition(3, 24, false)
        model.rememberReadingPosition(device().id, old, position)
        lateinit var late: Continuation<AccessClaim>
        service.joinResult = { suspendCoroutine { late = it } }
        model.beginServerChange()
        model.updateChangeServerAddress(target)
        model.confirmServerChange()
        runCurrent()
        assertEquals(old, model.state.value.serverAddress)
        assertEquals("original", credentials.values[old])
        model.cancelServerChange()
        late.resume(AccessClaim(device().copy(name = "Abandoned"), "abandoned"))
        runCurrent()
        assertEquals(old, model.state.value.serverAddress)
        assertEquals("keep draft", model.state.value.draft)
        assertEquals(listOf("queued"), model.state.value.files.map { it.file.uri })
        assertEquals(position, model.readingPosition)
        assertNull(credentials.values[target])
        service.joinResult = { throw FerryApiException(401, "invalid_password", "Wrong password") }
        model.beginServerChange()
        model.updateChangeServerAddress(target)
        model.confirmServerChange()
        runCurrent()
        assertEquals("Wrong password", model.state.value.serverChange?.error)
        assertEquals(ConnectionPhase.CONNECTED, model.state.value.phase)
        assertEquals("original", credentials.values[old])
        model.cancelServerChange()
        service.joinResult = { AccessClaim(device().copy(name = "New device"), "replacement") }
        model.beginServerChange()
        model.updateChangeServerAddress(target)
        model.confirmServerChange()
        runCurrent()
        assertNull(model.state.value.serverChange)
        assertEquals(target, settings.origin)
        assertEquals("replacement", credentials.values[target])
        assertNull(credentials.values[old])
        assertEquals("", model.state.value.draft)
        assertTrue(model.state.value.files.isEmpty())
        assertNull(model.readingPosition)
        advanceTimeBy(4_000)
        runCurrent()
        assertEquals(4, service.joins) // Session reads can fail and retry without repeating the confirmed join.
        model.disconnect()
    }

    @Test fun previewRemovalIsSavedWithoutChangingTextAndCancelKeepsTheMessage() = runTest {
        val url = "https://github.com/max1874/ferry/issues/5"
        val original = textMessage(1).copy(text = url)
        val service = FakeService().apply {
            sessionInfoResult = { SessionInfo(device(), features = ServerFeatures(previewDismissal = true)) }
            historyResult = { _, _ -> HistoryPage(SearchPage(listOf(original), 0), 1, 0, 0, 0) }
            messagesWithEditsResult = { after, retraction, edit ->
                MessagesPage(emptyList(), after, nextRetractionCursor = retraction, nextEditCursor = edit)
            }
            editPreviewResult = { _, text, version, dismissed -> original.copy(text = text, editSequence = version + 1, dismissedPreviews = dismissed) }
        }
        val model = connectedComposer(MemoryContentStore(), service)
        model.beginEdit(original.id)
        model.dismissEditPreview(url)
        model.cancelEdit()
        assertTrue(service.previewWrites.isEmpty())
        model.beginEdit(original.id)
        assertTrue(model.state.value.edit!!.dismissedPreviews.isEmpty())
        model.dismissEditPreview(url)
        model.saveEdit(); runCurrent()
        assertEquals(listOf(setOf(url)), service.previewWrites)
        assertEquals(url, (model.state.value.messages.single() as FerryMessage.Text).text)
        assertEquals(setOf(url), (model.state.value.messages.single() as FerryMessage.Text).dismissedPreviews)
        model.disconnect()
    }

    @Test fun restoringHistoryOnlyFillsTheCurrentDraftUntilSave() = runTest {
        val original = textMessage(1).copy(text = "Current saved text", editSequence = 9)
        val service = FakeService().apply {
            sessionInfoResult = { SessionInfo(device(), features = ServerFeatures(textHistory = true)) }
            historyResult = { _, _ -> HistoryPage(SearchPage(listOf(original), 0), 1, 0, 9, 0) }
            messagesWithEditsResult = { after, retraction, edit ->
                MessagesPage(emptyList(), after, nextRetractionCursor = retraction, nextEditCursor = edit)
            }
            textHistoryResult = { _, _ -> TextHistoryPage(9,
                listOf(TextRevision(9, original.text, null, "Browser"), TextRevision(0, "Original text", null, "Browser")), false, 0) }
            editTextResult = { _, text, version -> original.copy(text = text, editSequence = version + 1) }
        }
        val model = connectedComposer(MemoryContentStore(), service)
        model.beginEdit(original.id)
        model.loadEditHistory(); runCurrent()
        model.restoreEditRevision(0)
        assertEquals("Original text", model.state.value.edit?.draft)
        assertEquals(9L, model.state.value.edit?.base)
        assertEquals(original.text, (model.state.value.messages.single() as FerryMessage.Text).text)
        assertTrue(service.editWrites.isEmpty())
        model.saveEdit(); runCurrent()
        assertEquals(listOf("Original text" to 9L), service.editWrites)
        assertEquals("Original text", (model.state.value.messages.single() as FerryMessage.Text).text)
        model.disconnect()
    }

    @Test fun aLateHistoryReadCannotReplaceAnEditThatIsBeingSaved() = runTest {
        val original = textMessage(1)
        lateinit var historyReply: Continuation<TextHistoryPage>
        val saveReply = CompletableDeferred<FerryMessage.Text>()
        val service = FakeService().apply {
            sessionInfoResult = { SessionInfo(device(), features = ServerFeatures(textHistory = true)) }
            historyResult = { _, _ -> HistoryPage(SearchPage(listOf(original), 0), 1, 0, 0, 0) }
            messagesWithEditsResult = { after, retraction, edit ->
                MessagesPage(emptyList(), after, nextRetractionCursor = retraction, nextEditCursor = edit)
            }
            textHistoryResult = { _, _ -> suspendCoroutine { historyReply = it } }
            editTextResult = { _, _, _ -> saveReply.await() }
        }
        val model = connectedComposer(MemoryContentStore(), service)
        model.beginEdit(original.id)
        model.updateEditDraft("saved text")
        model.loadEditHistory(); runCurrent()
        model.saveEdit(); runCurrent()
        assertTrue(model.state.value.edit!!.saving)
        historyReply.resume(TextHistoryPage(0, listOf(TextRevision(0, original.text, null, "Browser")), false, 0))
        runCurrent()
        saveReply.complete(original.copy(text = "saved text", editSequence = 1))
        runCurrent()
        assertNull(model.state.value.edit)
        assertEquals("saved text", (model.state.value.messages.single() as FerryMessage.Text).text)
        model.disconnect()
    }

    @Test fun forwardingKeepsTheSourceAndDraftAndNeverResendsAnUnknownAgentTurn() = runTest {
        val original = textMessage(1)
        val work = TimelineInfo("c".repeat(32), "Work")
        val agent = TimelineInfo("b".repeat(32), "Agent", protected = true)
        val service = FakeService().apply {
            timelinesResult = { listOf(TimelineInfo("default", "Default"), work, agent) }
            historyResult = { _, _ -> HistoryPage(SearchPage(listOf(original), 0), 1, 0, 0, 0) }
            sendTextResult = { text -> textMessage(2).copy(text = text) }
            aiResult = { _, _ -> LocalAiStatus(true, agent.id, agent.name, "d".repeat(32), true, true) }
        }
        val model = connectedComposer(MemoryContentStore(), service)
        model.updateDraft("keep my draft")
        model.beginForward(original)
        model.chooseForwardTarget(work.id)
        model.forwardMessage(); runCurrent()
        assertEquals(listOf(work.id to original.text), service.sentTexts)
        assertEquals("keep my draft", model.state.value.draft)
        assertEquals(listOf(original), model.state.value.messages)
        assertTrue(model.state.value.forward!!.complete)
        model.cancelForward()
        service.interactionResult = { throw java.io.IOException("lost reply") }
        model.beginForward(original)
        model.chooseForwardTarget(agent.id)
        model.forwardMessage(); runCurrent()
        assertTrue(model.state.value.forward!!.unknown)
        assertEquals(1, service.interactions.size)
        model.forwardMessage(); runCurrent()
        assertEquals(1, service.interactions.size)
        assertEquals("prompt", service.interactions.single().getString("kind"))
        assertEquals(original.text, service.interactions.single().getString("text"))
        model.checkForwardOutcome(); runCurrent()
        assertTrue(model.state.value.forward!!.complete)
        assertEquals(1, service.interactions.size)
        assertEquals("keep my draft", model.state.value.draft)
        model.disconnect()
    }


    @Test fun aDestinationRemovedDuringForwardSelectionDoesNotReceiveText() = runTest {
        val original = textMessage(1)
        val default = TimelineInfo("default", "Default")
        val work = TimelineInfo("c".repeat(32), "Work")
        var catalog = listOf(default, work)
        val service = FakeService().apply {
            timelinesResult = { catalog }
            historyResult = { _, _ -> HistoryPage(SearchPage(listOf(original), 0), 1, 0, 0, 0) }
        }
        val model = connectedComposer(MemoryContentStore(), service)
        model.beginForward(original); runCurrent()
        model.chooseForwardTarget(work.id)
        catalog = listOf(default)
        model.forwardMessage(); runCurrent()
        assertTrue(service.sentTexts.isEmpty())
        assertFalse(model.state.value.forward!!.busy)
        assertFalse(model.state.value.forward!!.unknown)
        assertTrue(model.state.value.forward!!.message!!.contains("no longer active"))
        model.disconnect()
    }


    @Test fun conflictingEditsKeepBothDraftsAndNeverRollBackANewerFeedVersion() = runTest {
        val original = textMessage(1).copy(isCurrentDevice = false)
        var latest = original
        val service = FakeService().apply {
            messagesWithEditsResult = { after, retraction, afterEdit ->
                MessagesPage(if (after == 0L) listOf(original) else emptyList(), 1, nextRetractionCursor = retraction,
                    editedMessages = if (latest.editSequence > afterEdit) listOf(latest) else emptyList(), nextEditCursor = latest.editSequence)
            }
            editTextResult = { _, _, _ -> throw FerryApiException(409, "edit_conflict", "changed") }
        }
        val model = connectedComposer(MemoryContentStore(), service)
        model.updateDraft("unsent composer draft")
        model.beginEdit(original.id) // Text from another device is editable too.
        model.updateDraft("late composer callback")
        model.updateEditDraft("my edit")
        latest = original.copy(text = "other device", editSequence = 2, editedBy = "Other device")
        model.saveEdit()
        runCurrent()
        assertTrue(model.state.value.edit!!.conflict)
        assertEquals(listOf("my edit" to 0L), service.editWrites)
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals("my edit", model.state.value.edit?.draft)
        assertEquals("unsent composer draft", model.state.value.draft)
        model.saveEdit()
        runCurrent()
        assertEquals(1, service.editWrites.size) // A newer version alone never authorizes another write.
        latest = latest.copy(text = "newer still", editSequence = 3)
        advanceTimeBy(2_000)
        runCurrent()
        model.reviewLatestEdit(2)
        assertEquals(0L, model.state.value.edit?.base)
        model.reviewLatestEdit(3)
        assertEquals("my edit", model.state.value.edit?.draft)
        val delayedSave = CompletableDeferred<FerryMessage.Text>()
        service.editTextResult = { _, _, _ -> delayedSave.await() }
        model.saveEdit()
        runCurrent()
        latest = latest.copy(text = "after my save", editSequence = 5)
        advanceTimeBy(2_000)
        runCurrent()
        delayedSave.complete(original.copy(text = "my edit", editSequence = 4, editedBy = "Pixel"))
        runCurrent()
        assertEquals("after my save", model.state.value.editTarget?.text)
        assertEquals("my edit", model.state.value.edit?.draft)
        assertTrue(model.state.value.edit!!.conflict)
        assertEquals(listOf("my edit" to 0L, "my edit" to 3L), service.editWrites)
        model.disconnect()
    }

    @Test fun editCapabilityAndRetractionsAreExplicitRatherThanInferredFromA404() = runTest {
        val original = textMessage(1)
        var modern = false
        var deleted = false
        val service = FakeService().apply {
            messagesWithEditsResult = { after, retraction, _ ->
                MessagesPage(if (after == 0L) listOf(original) else emptyList(), 1,
                    retractedIds = if (deleted) listOf(original.id) else emptyList(),
                    nextRetractionCursor = if (deleted) 1 else retraction, nextEditCursor = if (modern) 0L else null)
            }
            editTextResult = { _, _, _ -> throw FerryApiException(404, "not_found", "missing route or message") }
        }
        val model = connectedComposer(MemoryContentStore(), service)
        model.beginEdit(original.id)
        assertNull(model.state.value.edit)
        modern = true
        advanceTimeBy(2_000)
        runCurrent()
        model.beginEdit(original.id)
        model.updateEditDraft("keep this edit")
        model.saveEdit()
        runCurrent()
        assertEquals("keep this edit", model.state.value.edit?.draft)
        assertTrue(model.state.value.messages.any { it.id == original.id })
        deleted = true
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals("keep this edit", model.state.value.edit?.draft) // Readable for copying after deletion.
        assertNull(model.state.value.editTarget)
        assertTrue(model.state.value.messages.isEmpty())
        model.disconnect()
    }

    @Test fun editAheadOfCreationSurvivesCatchUpAndADeleteWinsOverALateSave() = runTest {
        val rows = (1..3).map(::textMessage)
        val edited = rows.last().copy(text = "already edited", editSequence = 7)
        var deleted = false
        val service = FakeService().apply {
            messagesWithEditsResult = { after, retraction, afterEdit ->
                val page = rows.filter { it.sequence > after }.take(FerryJson.MESSAGE_PAGE_LIMIT)
                MessagesPage(page, page.lastOrNull()?.sequence ?: after,
                    retractedIds = if (deleted) listOf(edited.id) else emptyList(),
                    nextRetractionCursor = if (deleted) 1 else retraction,
                    editedMessages = if (afterEdit < 7) listOf(edited) else emptyList(), nextEditCursor = 7)
            }
        }
        val model = connectedComposer(MemoryContentStore(), service)
        assertEquals("already edited", (model.state.value.messages.last() as FerryMessage.Text).text)
        assertEquals(listOf(1L, 2L, 3L), model.state.value.messages.map { it.sequence })
        lateinit var late: Continuation<FerryMessage.Text>
        service.editTextResult = { _, _, _ -> suspendCoroutine { late = it } }
        model.beginEdit(edited.id)
        model.updateEditDraft("late save")
        model.saveEdit()
        runCurrent()
        deleted = true
        advanceTimeBy(2_000)
        runCurrent()
        late.resume(edited.copy(text = "late save", editSequence = 8))
        runCurrent()
        assertEquals("late save", model.state.value.edit?.draft)
        assertEquals(false, model.state.value.edit?.saving)
        assertTrue(model.state.value.messages.none { it.id == edited.id })
        model.disconnect()
    }

    @Test fun recordingQueuesOnlyOnStopAndOnlyExplicitSendConsumesIt() = runTest {
        val content = MemoryContentStore()
        val attempts = mutableListOf<String>(); val payloads = mutableListOf<String>()
        val peer = FakeService().apply { sendTextResult = { textMessage(9) }; sendFileResult = { selected ->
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
            assertEquals("", model.state.value.draft); assertEquals(listOf("default" to "keep text"), peer.sentTexts)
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
        model.requestVoice(); assertNull(model.state.value.voice); model.disconnect()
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
        }; sendTextResult = { textMessage(9) } }
        val model = connectedComposer(content, peer)
        model.updateDraft("keep this"); model.pick("existing"); runCurrent()
        var revoked = 0
        val shot = model.startCamera { CameraFiles(temp.root).create(CameraKind.Photo) { revoked++ } }!!
        assertEquals(PendingCamera(shot.ticket), model.state.value.pendingCamera)
        model.requestVoice(); model.send(); model.clearFiles(); runCurrent()
        assertNull(model.state.value.voice); assertTrue(attempts.isEmpty()); assertTrue(!model.state.value.canAddFiles)
        model.setActive(false)
        java.io.RandomAccessFile(shot.file, "rw").use { cameraFd ->
            cameraFd.write(jpeg)
            model.cameraResult(shot.ticket, true); model.cameraResult(shot.ticket, false)
            assertEquals(PendingCamera(shot.ticket, preparing = true), model.state.value.pendingCamera)
            assertEquals(1, revoked); assertTrue(!shot.file.exists()); runCurrent()
            assertEquals("existing", model.state.value.files.single().file.uri)
            // An open camera FD outlives URI revocation. It must not edit either upload attempt.
            cameraFd.seek(0); cameraFd.write(ByteArray(jpeg.size))
            model.setActive(true); runCurrent()
            val queued = model.state.value.files.last()
            assertTrue(queued.file.name.endsWith(".jpg")); assertNull(model.state.value.pendingCamera)
            assertTrue(attempts.isEmpty()); model.send(); runCurrent()
            assertEquals(queued.id, model.state.value.files.single().id); assertEquals("unconfirmed", model.state.value.files.single().error)
            model.send(); runCurrent(); assertTrue(model.state.value.files.isEmpty())
            assertTrue(runCatching { queued.file.open(content) }.exceptionOrNull() is ClosedChannelException)
        }
        assertEquals(listOf("application/octet-stream", "image/jpeg", "image/jpeg"), attempts)
        assertEquals("", model.state.value.draft); assertEquals(listOf("default" to "keep this"), peer.sentTexts); model.disconnect()
    }

    @Test fun acceptedCameraPreparationCanBeCanceledBeforeTheSnapshotIsQueued() = runTest {
        val model = connectedComposer(MemoryContentStore())
        val shot = model.startCamera { CameraFiles(temp.root).create(CameraKind.Photo) {} }!!
        assertEquals(PendingCamera(shot.ticket), model.state.value.pendingCamera)
        shot.file.writeBytes(byteArrayOf(-1, -40, -1, 0))
        model.cameraResult(shot.ticket, true)
        assertEquals(PendingCamera(shot.ticket, preparing = true), model.state.value.pendingCamera)
        assertTrue(model.state.value.files.isEmpty())
        assertFalse(model.state.value.canSend)
        model.discardCamera()
        assertNull(model.state.value.pendingCamera)
        runCurrent()
        model.cameraResult(shot.ticket, true)
        assertNull(model.state.value.pendingCamera)
        assertTrue(model.state.value.files.isEmpty())
        assertTrue(temp.root.walk().none { it.isFile })
        model.disconnect()
    }

    @Test fun cameraReturnKeepsOpeningLockAcrossPauseAndRebindAndQueuesOnlyAfterUnlock() = runTest {
        val peer = FakeService().apply { joinResult = { AccessClaim(device(), "token") } }
        val model = model(peer, this); model.start(); model.updateServerAddress("http://ferry.local"); model.connect(); runCurrent()
        model.openSettings(); model.changeLock("", "local"); runCurrent(); model.closeSettings()
        model.updateDraft("private"); model.pick("prior"); runCurrent()
        val shot = model.startCamera { CameraFiles(temp.root).create(CameraKind.Video) {} }!!
        model.cameraLaunched(shot.ticket); assertTrue(model.state.value.locked) // Even in multi-window without onStop.
        model.setActive(false)
        assertEquals(shot.ticket, model.awaitingCameraTicket) // New Activity rebinds this exact key; no relaunch.
        shot.file.writeBytes(byteArrayOf(0, 0, 0, 16) + "ftypiso6".toByteArray() + ByteArray(4))
        model.cameraResult(shot.ticket, true); assertNull(model.awaitingCameraTicket)
        assertEquals(PendingCamera(shot.ticket, preparing = true), model.state.value.pendingCamera)
        runCurrent()
        model.setActive(true); model.unlock("wrong"); runCurrent()
        assertTrue(model.state.value.locked); assertEquals("prior", model.state.value.files.single().file.uri)
        model.unlock("local"); runCurrent(); model.cameraResult(shot.ticket, true)
        assertEquals(listOf("application/octet-stream", "video/mp4"), model.state.value.files.map { it.file.mediaType })
        assertTrue(model.state.value.files.last().file.name.endsWith(".mp4")); assertTrue(peer.fileWrites.isEmpty())
        assertNull(model.state.value.pendingCamera)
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
        assertEquals(PendingCamera(copying.ticket, preparing = true), model.state.value.pendingCamera)
        model.disconnect()
        assertNull(model.state.value.pendingCamera)
        model.connect(); runCurrent() // IO dispatched for the old session cannot append.
        model.updateDraft("new"); val live = take()
        for (stale in listOf(canceled, old, copying)) model.cameraResult(stale.ticket, true)
        assertEquals(live.ticket, model.awaitingCameraTicket)
        assertEquals(PendingCamera(live.ticket), model.state.value.pendingCamera)
        assertTrue(live.file.exists()); assertTrue(model.state.value.files.isEmpty())
        assertEquals("new", model.state.value.draft); model.disconnect()
        assertEquals(listOf(canceled.file, old.file, copying.file, live.file), revoked)
        assertTrue(temp.root.walk().none { it.isFile })
    }

    @Test fun delayedFavoriteWriteCannotRestoreAStarRemovedByAnotherDevice() = runTest {
        val row = textMessage(1)
        val pending = CompletableDeferred<FavoriteChange>()
        var revision = 0L
        val peer = FakeService().apply {
            historyResult = { _, _ -> HistoryPage(SearchPage(listOf(row), 0), 1, 0, 0, 0) }
            favoriteResult = { _, _ -> pending.await() }
            favoriteFeedResult = { after, retraction, edit, favorite ->
                MessagesPage(emptyList(), after, nextRetractionCursor = retraction, nextEditCursor = edit,
                    favoriteChanges = if (revision > favorite) listOf(FavoriteChange(row.id, false, revision)) else emptyList(),
                    nextFavoriteCursor = revision)
            }
        }
        val model = connectedComposer(MemoryContentStore(), peer)
        model.setFavorite(row.id, true); runCurrent()
        assertTrue(row.id in model.state.value.favorites.pending)
        revision = 3
        advanceTimeBy(2_000); runCurrent()
        pending.complete(FavoriteChange(row.id, true, 2)); runCurrent()
        assertEquals(FavoriteChange(row.id, false, 3), model.state.value.favorites.versions[row.id])
        assertTrue(model.state.value.favorites.pending.isEmpty())
        model.disconnect()
    }

    @Test fun searchAndFavoriteSnapshotsCannotResurrectAnEarlierTextVersion() = runTest {
        val original = textMessage(1)
        val edited = original.copy(text = "no longer matches", editSequence = 7, editedBy = "Other")
        val search = CompletableDeferred<SearchPage>()
        val favorites = CompletableDeferred<HistoryPage>()
        var changed = false
        val peer = FakeService().apply {
            historyResult = { kind, _ -> if (kind == History.TIMELINE) HistoryPage(SearchPage(listOf(original), 0), 1, 0, 0, 0) else favorites.await() }
            favoriteFeedResult = { after, retraction, edit, favorite ->
                MessagesPage(emptyList(), after, nextRetractionCursor = retraction,
                    editedMessages = if (changed && edit < 7) listOf(edited) else emptyList(), nextEditCursor = if (changed) 7 else 0,
                    nextFavoriteCursor = favorite)
            }
            searchResult = { _, _ -> search.await() }
        }
        val model = connectedComposer(MemoryContentStore(), peer)
        model.openSearch(); model.updateSearch(SearchQuery("Text")); model.search(); runCurrent()
        changed = true; advanceTimeBy(2_000); runCurrent()
        search.complete(SearchPage(listOf(original), 0)); runCurrent()
        assertTrue(model.state.value.search!!.hits.isEmpty())
        assertTrue(model.state.value.search!!.changed)
        model.closeSearch(); model.openFavorites(); runCurrent()
        favorites.complete(HistoryPage(SearchPage(listOf(original), 0, listOf(FavoriteChange(original.id, true, 1))), 1, 0, 0, 1))
        runCurrent()
        assertEquals(edited.text, (model.state.value.favoriteRows.single() as FerryMessage.Text).text)
        model.beginEdit(original.id); assertEquals(7L, model.state.value.edit!!.base)
        model.disconnect()
    }

    @Test fun loadingOlderHistoryKeepsForwardCursorAndAppliesNewerEditsBeforeCreation() = runTest {
        val head = textMessage(100)
        val old = textMessage(50)
        val edited = old.copy(text = "edited while page loads", editSequence = 9, editedBy = "Other")
        val page = CompletableDeferred<HistoryPage>()
        val cursors = mutableListOf<Long>()
        var changed = false
        val peer = FakeService().apply {
            historyResult = { _, before -> if (before == 0L) HistoryPage(SearchPage(listOf(head), 100), 100, 0, 0, 0) else page.await() }
            favoriteFeedResult = { after, retraction, edit, favorite ->
                cursors += after
                MessagesPage(emptyList(), after, nextRetractionCursor = retraction,
                    editedMessages = if (changed && edit < 9) listOf(edited) else emptyList(), nextEditCursor = if (changed) 9 else 0,
                    nextFavoriteCursor = favorite)
            }
        }
        val model = connectedComposer(MemoryContentStore(), peer)
        model.loadMoreHistory(); runCurrent()
        changed = true; advanceTimeBy(2_000); runCurrent()
        page.complete(HistoryPage(SearchPage(listOf(old), 0), 100, 0, 0, 0)); runCurrent()
        assertEquals(listOf(50L, 100L), model.state.value.messages.map { it.sequence })
        assertEquals(edited.text, (model.state.value.messages.first() as FerryMessage.Text).text)
        advanceTimeBy(2_000); runCurrent()
        assertTrue(cursors.all { it == 100L })
        assertEquals(0L, model.state.value.timelinePage.before)
        model.disconnect()
    }

    private fun FerryViewModel.pick(vararg uris: String) = finishFilePick(beginFilePick(), uris.toList())

    private val agent = TimelineInfo("f".repeat(32), "Agent", protected = true)
    private val work = TimelineInfo("a".repeat(32), "Work")
    private val ready = LocalAiStatus(true, agent.id, "Agent", "d".repeat(32), canOperate = true, online = true,
        commands = listOf(AiCommand("/status", "Show status"), AiCommand("/queue", "Inspect waiting turns"), AiCommand("/next", "Run next")), mediaVersion = 1)

    private fun TestScope.agentTimeline(peer: FakeService, vararg rows: FerryMessage, content: ContentStore = MemoryContentStore()): FerryViewModel {
        peer.timelinesResult = { listOf(TimelineInfo("default", "Default"), agent, work) }
        peer.aiResult = { _, _ -> ready }
        peer.historyResult = { _, _ -> HistoryPage(SearchPage(rows.toList(), 0), rows.maxOfOrNull { it.sequence } ?: 0L, 0, 0, 0) }
        val model = connectedComposer(content, peer)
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
        assertEquals(4, model.state.value.agent.receipts.first().number)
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

    @Test fun agentMediaWaitsForOriginalsAndKeepsALaterCaptionDraft() = runTest {
        val upload = CompletableDeferred<FerryMessage>()
        val peer = FakeService().apply {
            sendFileResult = { file -> if (file.uri == "first") imageMessage().copy(id = "1".repeat(32)) else upload.await() }
        }
        val model = agentTimeline(peer, content = MemoryContentStore(mapOf("first" to 8L, "second" to 12L)))
        model.finishFilePick(model.beginFilePick(), listOf("first", "second")); runCurrent()
        model.updateDraft("Caption"); model.send(); runCurrent()
        assertTrue(peer.interactions.isEmpty())
        assertEquals(listOf("1".repeat(32)), model.state.value.agent.media?.ids)
        assertEquals(8L, model.state.value.agent.media?.bytes)
        model.updateDraft("A later draft")
        upload.complete(imageMessage().copy(id = "2".repeat(32), sequence = 2)); runCurrent()
        val turn = peer.interactions.single()
        assertEquals("prompt", turn.getString("kind"))
        assertEquals("Caption", turn.getString("text"))
        assertEquals(listOf("1".repeat(32), "2".repeat(32)),
            List(turn.getJSONArray("file_ids").length()) { turn.getJSONArray("file_ids").getString(it) })
        assertEquals("A later draft", model.state.value.draft)
        assertTrue(model.state.value.files.isEmpty())
        assertNull(model.state.value.agent.media)
        model.disconnect()
    }

    @Test fun agentMediaCountsConfirmedBytesOnRetryAndNeverRepeatsAnUncertainUpload() = runTest {
        val peer = FakeService().apply {
            sendFileResult = { file -> if (file.uri == "first") imageMessage().copy(id = "1".repeat(32))
                else throw FerryApiException(429, "rate_limit", "Try later") }
        }
        val model = agentTimeline(peer, content = MemoryContentStore(mapOf(
            "first" to (40L shl 20), "second" to (10L shl 20), "extra" to (20L shl 20))))
        model.finishFilePick(model.beginFilePick(), listOf("first", "second")); runCurrent()
        model.send(); runCurrent()
        assertEquals(40L shl 20, model.state.value.agent.media?.bytes)
        assertFalse(model.state.value.agent.media!!.uploadUnknown)
        model.finishFilePick(model.beginFilePick(), listOf("extra")); runCurrent()
        model.send(); runCurrent() // 40 MiB confirmed + 10 + 20 exceeds the turn limit.
        assertEquals(2, peer.fileWrites.size)
        assertTrue(peer.interactions.isEmpty())
        model.removeFile(model.state.value.files.last().id)
        peer.sendFileResult = { throw java.io.IOException("connection reset") }
        model.send(); runCurrent()
        assertTrue(model.state.value.agent.media!!.uploadUnknown)
        assertFalse(model.state.value.canSend)
        model.send(); runCurrent()
        assertEquals(3, peer.fileWrites.size)
        assertTrue(peer.interactions.isEmpty())
        model.disconnect()
    }

    @Test fun selectedCopyKeepsRawOrderAndLegacyForwardDoesNotIgnoreFiles() = runTest {
        val first = textMessage(1).copy(text = "**First**", isCurrentDevice = false)
        val second = textMessage(2).copy(text = "# Second")
        val file = imageMessage().copy(id = "file", sequence = 3)
        val peer = selectionService(listOf(first, second, file)).apply {
            timelinesResult = { listOf(TimelineInfo("default", "Default"), TimelineInfo("c".repeat(32), "Work")) }
        }
        val model = connectedComposer(MemoryContentStore(), peer)
        model.updateDraft("keep this draft")
        model.startRecallSelection()
        model.toggleRecallSelection(second.id)
        model.toggleRecallSelection(first.id)
        assertEquals("**First**\n\n# Second", model.selectedTextToCopy())
        assertTrue(model.canForwardSelection())
        model.toggleRecallSelection(file.id)
        assertNull(model.selectedTextToCopy())
        assertFalse(model.canForwardSelection())
        model.beginForwardSelection()
        assertNull(model.state.value.forward)
        assertTrue(peer.forwardedMessages.isEmpty())
        assertEquals("keep this draft", model.state.value.draft)
        assertEquals(setOf(first.id, second.id, file.id), model.state.value.bulkRecall?.selectedIds)
        model.disconnect()
    }

    @Test fun selectedFavoritesPreserveSelectionAndRetryOnlyFailuresInTheOriginalDirection() = runTest {
        val rows = (1..3).map(::textMessage)
        val writes = mutableListOf<Pair<String, Boolean>>()
        var failing = true
        val peer = selectionService(rows, listOf(FavoriteChange("m1", true, 1))).apply {
            favoriteResult = { id, favorite ->
                writes += id to favorite
                if (id == "m2" && failing) throw java.io.IOException("offline")
                FavoriteChange(id, favorite, writes.size.toLong() + 1)
            }
        }
        val model = connectedComposer(MemoryContentStore(), peer)
        model.startRecallSelection()
        listOf("m3", "m1", "m2").forEach(model::toggleRecallSelection)
        val request = model.selectionFavoriteRequest()!!
        assertTrue(request.favorite)
        assertEquals(listOf("m2", "m3"), request.ids)
        model.setSelectedFavorites(request); runCurrent()
        assertEquals(listOf("m2" to true), writes)
        assertEquals(setOf("m1", "m2", "m3"), model.state.value.bulkRecall?.selectedIds)
        assertEquals(setOf("m2", "m3"), model.state.value.bulkRecall?.favoriteAttempt?.remaining)
        failing = false
        val retry = model.selectionFavoriteRequest(retry = true)!!
        assertTrue(retry.favorite)
        assertEquals(listOf("m2", "m3"), retry.ids)
        model.setSelectedFavorites(retry); runCurrent()
        assertEquals(listOf("m2" to true, "m2" to true, "m3" to true), writes)
        assertTrue(rows.all { model.state.value.favorites.starred(it.id) })
        val removal = model.selectionFavoriteRequest()!!
        assertFalse(removal.favorite)
        model.toggleRecallSelection("m3")
        model.setSelectedFavorites(removal); runCurrent() // stale confirmation must not affect a changed selection.
        assertEquals(3, writes.size)
        model.disconnect()
    }

    @Test fun selectedFavoriteStopWaitsForTheCurrentWriteAndDoesNotRetryConfirmedMessages() = runTest {
        val pending = CompletableDeferred<Unit>()
        val writes = mutableListOf<String>()
        val peer = selectionService((1..3).map(::textMessage)).apply {
            favoriteResult = { id, favorite ->
                writes += id
                if (id == "m2") pending.await()
                FavoriteChange(id, favorite, writes.size.toLong())
            }
        }
        val model = connectedComposer(MemoryContentStore(), peer)
        model.startRecallSelection()
        listOf("m1", "m2", "m3").forEach(model::toggleRecallSelection)
        model.setSelectedFavorites(model.selectionFavoriteRequest()!!); runCurrent()
        model.cancelBulkRecall()
        assertEquals(BulkRecallPhase.STOPPING, model.state.value.bulkRecall?.phase)
        pending.complete(Unit); runCurrent()
        assertEquals(listOf("m1", "m2"), writes)
        assertEquals(setOf("m3"), model.state.value.bulkRecall?.favoriteAttempt?.remaining)
        model.setSelectedFavorites(model.selectionFavoriteRequest(retry = true)!!); runCurrent()
        assertEquals(listOf("m1", "m2", "m3"), writes)
        assertEquals(setOf("m1", "m2", "m3"), model.state.value.bulkRecall?.selectedIds)
        model.disconnect()
    }

    @Test fun aLateSelectedFavoriteCannotMutateARetiredConnection() = runTest {
        lateinit var response: Continuation<FavoriteChange>
        val peer = selectionService(listOf(textMessage(1))).apply {
            favoriteResult = { _, _ -> suspendCoroutine { response = it } }
        }
        val model = connectedComposer(MemoryContentStore(), peer)
        model.startRecallSelection(); model.toggleRecallSelection("m1")
        model.setSelectedFavorites(model.selectionFavoriteRequest()!!); runCurrent()
        model.disconnect()
        response.resume(FavoriteChange("m1", true, 1)); runCurrent()
        assertNull(model.state.value.bulkRecall)
        assertEquals(Favorites(), model.state.value.favorites)
    }

    @Test fun selectedTagsCanExplicitlyRemoveFromAMixedSelectionAndApplyToAll() = runTest {
        val tag = TagInfo("a".repeat(32), "Work", TagColor.BLUE, TagScope.ALL)
        val revision = "b".repeat(32)
        val first = textMessage(1).copy(tags = listOf(tag.id))
        val second = textMessage(2)
        val requests = mutableListOf<Triple<List<String>, List<String>, List<String>>>()
        val peer = selectionService(listOf(first, second)).apply {
            historyResult = { _, _ -> HistoryPage(SearchPage(listOf(first, second), 0), 2, 0, 0, 0, 1, revision) }
            tagsResult = { TagCatalog(revision, listOf(tag)) }
            taggedFeedResult = { after, retract, edit, favorite, mark ->
                MessagesPage(emptyList(), after, nextRetractionCursor = retract, nextEditCursor = edit,
                    nextFavoriteCursor = favorite, nextTagCursor = mark, tagsRevision = revision)
            }
            tagWriteResult = { ids, add, remove ->
                requests += Triple(ids, add, remove)
                ids.map { TagChange(it, if (add.isEmpty()) emptyList() else listOf(tag.id), requests.size.toLong() + 1) }
            }
        }
        val model = connectedComposer(MemoryContentStore(), peer)
        model.startRecallSelection()
        model.toggleRecallSelection(second.id); model.toggleRecallSelection(first.id)
        model.setSelectedTag(tag.id, adding = false); runCurrent()
        assertEquals(Triple(listOf(first.id), emptyList<String>(), listOf(tag.id)), requests[0])
        assertEquals(setOf(first.id, second.id), model.state.value.bulkRecall?.selectedIds)
        model.setSelectedTag(tag.id, adding = true); runCurrent()
        assertEquals(Triple(listOf(first.id, second.id), listOf(tag.id), emptyList<String>()), requests[1])
        assertEquals(listOf(tag.id), model.state.value.tags.ids(first))
        assertEquals(listOf(tag.id), model.state.value.tags.ids(second))
        model.disconnect()
    }

    @Test fun selectedTagChunksStopAfterTheCurrentAtomicWriteAndRetryOnlyTheRest() = runTest {
        val tag = TagInfo("a".repeat(32), "Work", TagColor.BLUE, TagScope.ALL)
        val revision = "b".repeat(32)
        val rows = (1..205).map(::textMessage)
        val requests = mutableListOf<List<String>>()
        val pending = CompletableDeferred<Unit>()
        val peer = selectionService(rows).apply {
            historyResult = { _, _ -> HistoryPage(SearchPage(rows, 0), 205, 0, 0, 0, 1, revision) }
            tagsResult = { TagCatalog(revision, listOf(tag)) }
            taggedFeedResult = { after, retract, edit, favorite, mark ->
                MessagesPage(emptyList(), after, nextRetractionCursor = retract, nextEditCursor = edit,
                    nextFavoriteCursor = favorite, nextTagCursor = mark, tagsRevision = revision)
            }
            tagWriteResult = { ids, add, remove ->
                assertEquals(listOf(tag.id), add); assertTrue(remove.isEmpty())
                requests += ids
                if (requests.size == 1) pending.await()
                ids.map { TagChange(it, listOf(tag.id), requests.size.toLong() + 1) }
            }
        }
        val model = connectedComposer(MemoryContentStore(), peer)
        model.startRecallSelection(); rows.reversed().forEach { model.toggleRecallSelection(it.id) }
        model.setSelectedTag(tag.id, adding = true); runCurrent()
        model.cancelBulkRecall()
        pending.complete(Unit); runCurrent()
        assertEquals(listOf(200), requests.map { it.size })
        assertEquals(rows.drop(200).map { it.id }.toSet(), model.state.value.bulkRecall?.tagAttempt?.remaining)
        model.retrySelectedTags(); runCurrent()
        assertEquals(listOf(200, 5), requests.map { it.size })
        assertEquals(rows.map { it.id }, requests.flatten())
        assertEquals(205, model.state.value.bulkRecall?.selectedIds?.size)
        assertTrue(rows.all { tag.id in model.state.value.tags.ids(it) })
        model.disconnect()
    }

    @Test fun forwardingAfterAPartialDeleteResetsTheStaleDeleteAttempt() = runTest {
        val work = TimelineInfo("c".repeat(32), "Work")
        val rows: List<FerryMessage> = (1..3).map(::textMessage)
        val peer = selectionService(rows).apply {
            sessionInfoResult = { SessionInfo(device(), features = ServerFeatures(messageForward = true)) }
            timelinesResult = { listOf(TimelineInfo("default", "Default"), work) }
            retractResult = { if (it != "m1") throw FerryApiException(503, "unavailable", "Disk unavailable") }
            forwardResult = { source -> if (source.id == "m3") throw FerryApiException(409, "changed", "Changed") else forwardedCopy(source) }
        }
        val model = connectedComposer(MemoryContentStore(), peer)
        model.startRecallSelection()
        rows.forEach { model.toggleRecallSelection(it.id) }
        model.requestBulkRecall()
        model.confirmBulkRecall(); runCurrent()
        assertEquals(BulkRecall(setOf("m2", "m3"), attemptSize = 3,
            failures = mapOf("m2" to "Disk unavailable", "m3" to "Disk unavailable"), context = model.state.value.messageActionContext), model.state.value.bulkRecall)
        model.beginForwardSelection()
        model.chooseForwardTarget(work.id)
        model.forwardMessage(); runCurrent()
        assertEquals(1, model.state.value.forward?.completedCount)
        // m2 now lives in Work too: it is neither a deleted nor a failed row of the old Delete attempt.
        assertEquals(BulkRecall(setOf("m3"), failures = mapOf("m3" to "Disk unavailable"), context = model.state.value.messageActionContext), model.state.value.bulkRecall)
        model.disconnect()
    }

    @Test fun selectedMixedForwardPreservesOrderAndStopResumesOnlyUnsentOriginals() = runTest {
        val work = TimelineInfo("c".repeat(32), "Work")
        val agent = TimelineInfo("b".repeat(32), "Agent", protected = true)
        val pending = CompletableDeferred<Unit>()
        val file = imageMessage().copy(id = "m2", sequence = 2, menuSequence = 91,
            file = FerryFile("photo.png", "image/png", 4, "/api/v1/files/m2"))
        val rows: List<FerryMessage> = listOf(textMessage(1), file, textMessage(3))
        val peer = selectionService(rows).apply {
            sessionInfoResult = { SessionInfo(device(), features = ServerFeatures(messageForward = true)) }
            timelinesResult = { listOf(TimelineInfo("default", "Default"), work, agent) }
            forwardResult = { source ->
                if (source.id == file.id) pending.await()
                forwardedCopy(source)
            }
        }
        val model = connectedComposer(MemoryContentStore(), peer)
        assertTrue(model.canForward(file))
        model.updateDraft("keep this draft")
        model.startRecallSelection()
        listOf("m3", "m1", "m2").forEach(model::toggleRecallSelection)
        assertNull(model.selectedTextToCopy())
        assertTrue(model.canForwardSelection())
        model.beginForwardSelection()
        model.chooseForwardTarget(agent.id)
        assertNull(model.state.value.forward?.targetId)
        model.chooseForwardTarget(work.id)
        model.forwardMessage(); runCurrent()
        model.stopForward()
        pending.complete(Unit); runCurrent()
        assertEquals(rows.take(2), peer.forwardedMessages.map { it.third })
        assertEquals(2, model.state.value.forward?.completedCount)
        assertEquals(setOf("m3"), model.state.value.bulkRecall?.selectedIds)
        model.forwardMessage(); runCurrent()
        assertEquals(rows, peer.forwardedMessages.map { it.third })
        assertTrue(peer.forwardedMessages.all { it.first == work.id && it.second == "default" })
        assertTrue(peer.sentTexts.isEmpty())
        assertTrue(peer.fileWrites.isEmpty())
        assertEquals(0, peer.attachmentCalls)
        assertTrue(peer.interactions.isEmpty())
        assertTrue(model.state.value.forward!!.complete)
        assertNull(model.state.value.bulkRecall)
        assertEquals("keep this draft", model.state.value.draft)
        assertEquals(rows, model.state.value.messages)
        model.disconnect()
    }

    @Test fun uncertainFileCopyStopsMixedForwardWithoutRepeatingConfirmedOrUnknownCopies() = runTest {
        val work = TimelineInfo("c".repeat(32), "Work")
        val file = imageMessage().copy(id = "m2", sequence = 2)
        val rows: List<FerryMessage> = listOf(textMessage(1), file, textMessage(3))
        for (failure in listOf("timeout", "same ID", "wrong metadata", "source changed")) {
            val peer = selectionService(rows).apply {
                sessionInfoResult = { SessionInfo(device(), features = ServerFeatures(messageForward = true)) }
                timelinesResult = { listOf(TimelineInfo("default", "Default"), work) }
                forwardResult = { source ->
                    if (source.id != file.id) forwardedCopy(source)
                    else when (failure) {
                        "timeout" -> throw java.net.SocketTimeoutException("lost reply")
                        "same ID" -> source
                        "wrong metadata" -> file.copy(id = "new", file = file.file.copy(size = 99))
                        else -> throw FerryApiException(409, "source_changed", "The source changed.")
                    }
                }
            }
            val model = connectedComposer(MemoryContentStore(), peer)
            model.startRecallSelection()
            rows.forEach { model.toggleRecallSelection(it.id) }
            model.beginForwardSelection(); model.chooseForwardTarget(work.id)
            model.forwardMessage(); runCurrent()
            assertEquals(rows.take(2), peer.forwardedMessages.map { it.third })
            assertEquals(1, model.state.value.forward?.completedCount)
            assertEquals(setOf("m2", "m3"), model.state.value.bulkRecall?.selectedIds)
            assertEquals(failure != "source changed", model.state.value.forward?.unknown)
            if (failure != "source changed") {
                model.forwardMessage(); model.checkForwardOutcome(); runCurrent()
                assertEquals(2, peer.forwardedMessages.size)
            }
            assertTrue(peer.fileWrites.isEmpty())
            assertTrue(peer.sentTexts.isEmpty())
            model.disconnect()
        }
    }

    @Test fun anUnknownSelectedAgentForwardRequiresItsReceiptBeforeTheNextOriginal() = runTest {
        val agent = TimelineInfo("b".repeat(32), "Agent", protected = true)
        val rows = (1..2).map(::textMessage)
        var first = true
        val peer = selectionService(rows).apply {
            timelinesResult = { listOf(TimelineInfo("default", "Default"), agent) }
            aiResult = { _, _ -> LocalAiStatus(true, agent.id, agent.name, "d".repeat(32), true, true) }
            interactionResult = {
                if (first) { first = false; throw java.io.IOException("lost reply") }
                AiReceipt(it.getString("id"), "queued")
            }
        }
        val model = connectedComposer(MemoryContentStore(), peer)
        model.startRecallSelection()
        listOf("m2", "m1").forEach(model::toggleRecallSelection)
        model.beginForwardSelection(); model.chooseForwardTarget(agent.id)
        model.forwardMessage(); runCurrent()
        assertTrue(model.state.value.forward!!.unknown)
        assertEquals(1, peer.interactions.size)
        model.forwardMessage(); runCurrent()
        assertEquals(1, peer.interactions.size)
        model.checkForwardOutcome(); runCurrent()
        assertEquals(1, model.state.value.forward?.completedCount)
        assertFalse(model.state.value.forward!!.complete)
        assertEquals(1, peer.interactions.size)
        assertEquals(setOf("m2"), model.state.value.bulkRecall?.selectedIds)
        model.forwardMessage(); runCurrent()
        assertEquals(rows.map { it.text }, peer.interactions.map { it.getString("text") })
        assertTrue(model.state.value.forward!!.complete)
        assertEquals(2, peer.interactions.map { it.getString("id") }.distinct().size)
        model.disconnect()
    }

    private fun forwardedCopy(source: FerryMessage): FerryMessage = when (source) {
        is FerryMessage.Text -> source.copy(id = "copy-" + source.id, sequence = source.sequence + 10)
        is FerryMessage.File -> source.copy(id = "copy-" + source.id, sequence = source.sequence + 10,
            file = source.file.copy(downloadUrl = "/api/v1/files/copy-" + source.id))
    }

    private fun selectionService(rows: List<FerryMessage>, stars: List<FavoriteChange> = emptyList()) = FakeService().apply {
        historyResult = { _, _ -> HistoryPage(SearchPage(rows, 0, stars), rows.maxOf { it.sequence }, 0, 0, stars.maxOfOrNull { it.sequence } ?: 0L) }
        favoriteFeedResult = { after, retract, edit, favorite ->
            MessagesPage(emptyList(), after, nextRetractionCursor = retract, nextEditCursor = edit, nextFavoriteCursor = favorite)
        }
    }

    private fun TestScope.connectedComposer(
        content: ContentStore,
        service: FakeService = FakeService(),
        elapsedMillis: () -> Long = { 0L },
    ): FerryViewModel {
        service.joinResult = { AccessClaim(device(), "token") }
        return model(service, this, content, elapsedMillis).also {
            it.updateServerAddress("http://10.0.0.2:42817")
            it.connect()
            runCurrent()
        }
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
        elapsedMillis: () -> Long = { 0L },
    ): FerryViewModel {
        val dispatcher = StandardTestDispatcher(scope.testScheduler)
        return FerryViewModel(
            service, MemoryCredentials(), MemorySettings(), contentStore, "Android", scope, dispatcher, elapsedMillis,
        )
    }

    private fun device() = FerryDevice(
        "0123456789abcdef0123456789abcdef", "Pixel", DeviceKind.ANDROID, "2026-08-30T10:00:00Z",
    )

    internal class FakeService : FerryService {
        var timelinesResult: suspend () -> List<TimelineInfo> = { throw FerryApiException(404, "not_found", "old server") }
        override suspend fun timelines(endpoint: ServerEndpoint, token: String) = timelinesResult()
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
        var historyResult: (suspend (History, Long) -> HistoryPage)? = null
        override suspend fun history(endpoint: ServerEndpoint, token: String, kind: History, before: Long) =
            historyResult?.invoke(kind, before) ?: throw PagingUnavailable(plainFeed = true)
        var favoriteFeedResult: (suspend (Long, Long, Long, Long) -> MessagesPage)? = null
        override suspend fun favoriteMessages(endpoint: ServerEndpoint, token: String, after: Long, afterRetraction: Long, afterEdit: Long, afterFavorite: Long) =
            favoriteFeedResult?.invoke(after, afterRetraction, afterEdit, afterFavorite) ?: messages(endpoint, token, after, afterRetraction, afterEdit)
        var favoriteResult: suspend (String, Boolean) -> FavoriteChange = { _, _ -> error("unexpected favorite") }
        override suspend fun setFavorite(endpoint: ServerEndpoint, token: String, id: String, favorite: Boolean) = favoriteResult(id, favorite)
        var searchResult: suspend (SearchQuery, Long) -> SearchPage = { _, _ -> error("unexpected search") }
        override suspend fun search(endpoint: ServerEndpoint, token: String, query: SearchQuery, before: Long) = searchResult(query, before)

        var tagCreateCalls = 0
        override suspend fun createTag(endpoint: ServerEndpoint, token: String, draft: TagDraft, timeline: String): TagInfo {
            tagCreateCalls++
            throw FerryApiException(404, "not_found", "Unexpected tag creation")
        }
        var tagsResult: suspend () -> TagCatalog = { throw FerryApiException(404, "not_found", "No tags") }
        override suspend fun tags(endpoint: ServerEndpoint, token: String) = tagsResult()
        var taggedFeedResult: (suspend (Long, Long, Long, Long, Long?) -> MessagesPage)? = null
        override suspend fun taggedMessages(endpoint: ServerEndpoint, token: String, after: Long, afterRetraction: Long, afterEdit: Long, afterFavorite: Long, afterTag: Long?) =
            taggedFeedResult?.invoke(after, afterRetraction, afterEdit, afterFavorite, afterTag) ?: favoriteMessages(endpoint, token, after, afterRetraction, afterEdit, afterFavorite)
        var tagWriteResult: suspend (List<String>, List<String>, List<String>) -> List<TagChange> = { _, _, _ -> error("unexpected tag write") }
        override suspend fun setMessageTags(endpoint: ServerEndpoint, token: String, ids: List<String>, add: List<String>, remove: List<String>) = tagWriteResult(ids,add,remove)

        var storageCalls = 0
        var storageResult: suspend () -> ServerStorage = { error("storage unavailable") }
        override suspend fun serverStorage(endpoint: ServerEndpoint, token: String): ServerStorage { storageCalls++; return storageResult() }
        var revokeDeviceResult: suspend (String) -> Unit = { }
        override suspend fun revokeDevice(endpoint: ServerEndpoint, token: String, id: String) = revokeDeviceResult(id)
        var devicesResult: suspend () -> List<FerryDevice> = { emptyList() }
        override suspend fun devices(endpoint: ServerEndpoint, token: String) = devicesResult()
        var sessionInfoResult: (suspend () -> SessionInfo)? = null
        override suspend fun sessionInfo(endpoint: ServerEndpoint, token: String) = sessionInfoResult?.invoke() ?: SessionInfo(sessionResult())
        val nameWrites = mutableListOf<String>()
        var nameResult: suspend (String) -> String = { it }
        var removeNameResult: suspend () -> Unit = { }
        var profileResult: suspend (String) -> FerryDevice = { error("unexpected profile read") }
        override suspend fun deviceProfile(endpoint: ServerEndpoint, token: String, id: String) = profileResult(id)
        override suspend fun setDisplayName(endpoint: ServerEndpoint, token: String, id: String, name: String): String { nameWrites += name; return nameResult(name) }
        override suspend fun removeDisplayName(endpoint: ServerEndpoint, token: String, id: String) { nameWrites += ""; removeNameResult() }
        override suspend fun devicePhoto(endpoint: ServerEndpoint, token: String, id: String): DevicePhoto = throw FerryApiException(404, "not_found", "no photo")
        override suspend fun setDevicePhoto(endpoint: ServerEndpoint, token: String, id: String, png: ByteArray): String = error("unexpected photo")
        override suspend fun removeDevicePhoto(endpoint: ServerEndpoint, token: String, id: String) = Unit
        var fileLimitResult: suspend () -> Long = { FerryFileLimit.DEFAULT_BYTES }
        var setFileLimitResult: suspend (Long, Long) -> Long = { value, _ -> value }
        override suspend fun fileLimit(endpoint: ServerEndpoint, token: String) = fileLimitResult()
        override suspend fun setFileLimit(endpoint: ServerEndpoint, token: String, value: Long, expected: Long) = setFileLimitResult(value, expected)
        var imageLimitResult: suspend () -> Long = { FerryImageLimit.DEFAULT_BYTES }
        var setImageLimitResult: suspend (Long, Long) -> Long = { value, _ -> value }
        override suspend fun imageLimit(endpoint: ServerEndpoint, token: String) = imageLimitResult()
        override suspend fun setImageLimit(endpoint: ServerEndpoint, token: String, value: Long, expected: Long) = setImageLimitResult(value, expected)
        val linkPreviewCalls = mutableListOf<Boolean?>()
        var linkPreviewResult: suspend (Boolean?) -> Boolean = { it ?: false }
        override suspend fun linkPreviews(endpoint: ServerEndpoint, token: String, enabled: Boolean?): Boolean {
            linkPreviewCalls += enabled
            return linkPreviewResult(enabled)
        }
        val accessCalls = mutableListOf<String?>()
        var accessResult: suspend (String?) -> Boolean = { error("unexpected access request") }
        override suspend fun access(endpoint: ServerEndpoint, token: String, newPassword: String?): Boolean {
            accessCalls += newPassword
            return accessResult(newPassword)
        }
        var joinResult: suspend () -> AccessClaim = { error("unexpected join") }
        var sessionResult: suspend () -> FerryDevice = {
            FerryDevice("0123456789abcdef0123456789abcdef", "Pixel", DeviceKind.ANDROID, "2026-08-30T10:00:00Z")
        }
        var sendTextResult: suspend (String) -> FerryMessage = { error("unexpected send") }
        val forwardedMessages = mutableListOf<Triple<String, String, FerryMessage>>()
        var forwardResult: suspend (FerryMessage) -> FerryMessage = { error("unexpected forward") }
        override suspend fun forwardMessage(endpoint: ServerEndpoint, token: String, sourceTimeline: String, source: FerryMessage): FerryMessage {
            forwardedMessages += Triple(endpoint.timeline, sourceTimeline, source)
            return forwardResult(source)
        }
        val fileWrites = mutableListOf<SelectedContent>()
        var uploadSteps: Map<String, List<Long>> = emptyMap()
        override suspend fun sendGroupedFile(endpoint: ServerEndpoint, token: String, file: SelectedContent, limit: Long, batchId: String?, progress: (Long) -> Unit): FerryMessage {
            uploadSteps[file.uri]?.forEach(progress)
            return sendFile(endpoint, token, file, limit)
        }
        var sendFileResult: suspend (SelectedContent) -> FerryMessage = { error("unexpected file send") }
        var downloadResult: suspend () -> Unit = { }
        var downloadProgressResult: (suspend ((Long) -> Unit) -> Unit)? = null
        var groupDownloadResult: suspend ((Long) -> Unit) -> Unit = { error("unexpected group download") }
        override suspend fun download(endpoint: ServerEndpoint, token: String, file: FerryFile, destinationUri: String, onProgress: (Long) -> Unit) {
            downloadProgressResult?.invoke(onProgress) ?: downloadResult()
        }
        override suspend fun saveGroup(endpoint: ServerEndpoint, token: String, ids: List<String>, batch: String, destinationUri: String, limit: Long, onProgress: (Long) -> Unit) =
            groupDownloadResult(onProgress)
        var attachmentResult: suspend () -> ByteArray = { error("unexpected attachment") }
        var attachmentCalls = 0
        var thumbnailCalls = 0
        val editWrites = mutableListOf<Pair<String, Long>>()
        var editTextResult: suspend (String, String, Long) -> FerryMessage.Text = { _, _, _ -> error("unexpected edit") }
        override suspend fun editText(endpoint: ServerEndpoint, token: String, id: String, text: String, expectedEditSequence: Long): FerryMessage.Text {
            editWrites += text to expectedEditSequence
            return editTextResult(id, text, expectedEditSequence)
        }
        val previewWrites = mutableListOf<Set<String>>()
        var editPreviewResult: suspend (String, String, Long, Set<String>) -> FerryMessage.Text = { _, _, _, _ -> error("unexpected preview edit") }
        override suspend fun editText(endpoint: ServerEndpoint, token: String, id: String, text: String, expectedEditSequence: Long, dismissedPreviews: Set<String>): FerryMessage.Text {
            previewWrites += dismissedPreviews
            return editPreviewResult(id, text, expectedEditSequence, dismissedPreviews)
        }
        var textHistoryResult: suspend (String, Long) -> TextHistoryPage = { _, _ -> error("unexpected text history") }
        override suspend fun textHistory(endpoint: ServerEndpoint, token: String, id: String, before: Long) = textHistoryResult(id, before)
        var messagesWithEditsResult: (suspend (Long, Long, Long) -> MessagesPage)? = null
        val messageCursors = mutableListOf<Long>()
        var messagesResult: suspend (Long, Long) -> MessagesPage = { after, retraction ->
            MessagesPage(emptyList(), after, nextRetractionCursor = retraction)
        }
        val retractCalls = mutableListOf<String>()
        var retractResult: suspend (String) -> Unit = { error("unexpected recall") }
        var joins = 0
        override suspend fun join(endpoint: ServerEndpoint, deviceName: String, password: String): AccessClaim { joins++; return joinResult() }
        override suspend fun session(endpoint: ServerEndpoint, token: String) = sessionResult()
        override suspend fun messages(endpoint: ServerEndpoint, token: String, after: Long, afterRetraction: Long, afterEdit: Long): MessagesPage {
            messageCursors += after
            return messagesWithEditsResult?.invoke(after, afterRetraction, afterEdit) ?: messagesResult(after, afterRetraction)
        }
        override suspend fun retract(endpoint: ServerEndpoint, token: String, id: String) {
            retractCalls += id
            retractResult(id)
        }
        val sentTexts = mutableListOf<Pair<String, String>>()
        override suspend fun sendText(endpoint: ServerEndpoint, token: String, text: String): FerryMessage {
            sentTexts += endpoint.timeline to text
            return sendTextResult(text)
        }
        override suspend fun sendFile(endpoint: ServerEndpoint, token: String, file: SelectedContent, limit: Long): FerryMessage { fileWrites += file; return sendFileResult(file) }
        override suspend fun download(endpoint: ServerEndpoint, token: String, file: FerryFile, destinationUri: String) =
            downloadResult()
        override suspend fun thumbnail(endpoint: ServerEndpoint, token: String, message: FerryMessage.File): ByteArray {
            thumbnailCalls++
            return attachmentResult()
        }
        override suspend fun attachment(endpoint: ServerEndpoint, token: String, file: FerryFile): ByteArray {
            attachmentCalls++
            return attachmentResult()
        }
    }

    internal class MemoryCredentials : CredentialStore {
        val values = mutableMapOf<String, String>()
        var removeError: Exception? = null
        override fun token(origin: String) = values[origin]
        override fun save(origin: String, token: String) { values[origin] = token }
        override fun remove(origin: String) {
            removeError?.let { throw it }
            values.remove(origin)
        }
    }

    internal class MemorySettings(
        override var origin: String? = null,
        override var deviceName: String? = null,
        override var display: DisplayOptions = DisplayOptions(),
        var lockRecord: String? = null,
    ) : SettingsStore {
        override var shareDestinations: String? = null
        override fun read() = lockRecord
        override fun replace(record: String?) { lockRecord = record }
    }

    internal class MemoryContentStore(val sizes: Map<String, Long> = emptyMap()) : ContentStore {
        val deleted = mutableListOf<String>()
        override suspend fun describe(uri: String) = SelectedContent(uri, "file", "application/octet-stream", sizes[uri] ?: 0)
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
