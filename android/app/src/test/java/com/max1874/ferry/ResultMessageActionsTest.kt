package com.max1874.ferry

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** The result page is authoritative even when its originals are absent from, or duplicated in, chat. */
@OptIn(ExperimentalCoroutinesApi::class)
class ResultMessageActionsTest {
    private enum class Results { Favorites, Search, Tags, Types }
    private val tag = TagInfo("a".repeat(32), "Work", TagColor.BLUE, TagScope.ALL)
    private val revision = "b".repeat(32)
    private val destination = TimelineInfo("c".repeat(32), "Work")
    private val device = FerryDevice("d".repeat(32), "Review phone", DeviceKind.ANDROID, "2026-12-12T12:00:00Z")
    private val head = text(99)
    private fun text(n: Int) = FerryMessage.Text(n.toString(16).padStart(32, '0'), n.toLong(), "Browser", DeviceKind.BROWSER,
        "2026-12-12T12:00:00Z", "Original $n https://example.test/$n", tags = listOf(tag.id))
    private fun file(n: Int, batch: String? = null) = FerryMessage.File(n.toString(16).padStart(32, '0'), n.toLong(),
        "Browser", DeviceKind.BROWSER, "2026-12-12T12:00:00Z",
        FerryFile("Notes-$n.txt", "text/plain", 12, "/api/v1/files/$n"), batchId = batch, tags = listOf(tag.id))

    private data class Fixture(val model: FerryViewModel, val peer: FerryViewModelTest.FakeService,
        val originals: List<FerryMessage>, val writes: MutableList<Pair<String, Boolean>>)

    private fun TestScope.fixture(results: Results, rows: List<FerryMessage> = listOf(text(1), text(2)),
        cached: List<FerryMessage> = listOf(head), type: SearchKind = SearchKind.LINK): Fixture {
        val writes = mutableListOf<Pair<String, Boolean>>()
        val stars = rows.mapIndexed { index, row -> FavoriteChange(row.id, true, index + 1L) }
        val peer = FerryViewModelTest.FakeService().apply {
            joinResult = { AccessClaim(device, "test-token") }
            sessionInfoResult = { SessionInfo(device, features = ServerFeatures(search = true, messageForward = true, replies = true, replyGroups = true)) }
            historyResult = { kind, _ -> HistoryPage(SearchPage(if (kind == History.FAVORITES) rows.reversed() else cached, 0,
                if (kind == History.FAVORITES) stars else emptyList()), 99, 0, 0, 0, 1, revision) }
            tagsResult = { TagCatalog(revision, listOf(tag)) }
            taggedFeedResult = { after, retract, edit, favorite, mark -> MessagesPage(emptyList(), after,
                nextRetractionCursor = retract, nextEditCursor = edit, nextFavoriteCursor = favorite,
                nextTagCursor = mark, tagsRevision = revision) }
            searchResult = { _, _ -> SearchPage(rows.reversed(), 0) }
            timelinesResult = { listOf(TimelineInfo("default", "Default"), destination) }
            favoriteResult = { id, value -> writes += id to value; FavoriteChange(id, value, rows.size + writes.size.toLong()) }
            retractResult = {}
            messagesResult = { after, retract -> MessagesPage(rows.filter { it.sequence > after }, rows.maxOf { it.sequence },
                nextRetractionCursor = retract, nextEditCursor = 0) }
            forwardResult = { source -> when (source) {
                is FerryMessage.Text -> source.copy(id = "copy-" + source.id, sequence = source.sequence + 100)
                is FerryMessage.File -> source.copy(id = "copy-" + source.id, sequence = source.sequence + 100)
            } }
        }
        val model = FerryViewModel(peer, FerryViewModelTest.MemoryCredentials(), FerryViewModelTest.MemorySettings(),
            FerryViewModelTest.MemoryContentStore(mapOf("queued" to 12)), "Review phone", backgroundScope,
            StandardTestDispatcher(testScheduler), elapsedMillis = { testScheduler.currentTime })
        model.updateServerAddress("http://10.0.0.2:42817")
        model.connect(); runCurrent()
        model.updateDraft("Keep this draft")
        when (results) {
            Results.Favorites -> model.openFavorites()
            Results.Search -> { model.openSearch(); model.updateSearch(SearchQuery("Original")); model.search() }
            Results.Tags -> model.changeFilter(emptyList(), listOf(tag.id))
            Results.Types -> model.changeFilter(listOf(type), emptyList())
        }
        runCurrent()
        assertEquals(rows.reversed().map { it.id }, model.state.value.visibleActionMessages.map { it.id })
        return Fixture(model, peer, rows, writes)
    }

    @Test fun allFourContextsSelectOnlyTheirOriginalsAndReuseCopyForwardAndFavorites() = runTest {
        for (context in Results.entries) {
            val (model, peer, rows, writes) = fixture(context)
            val originalContext = model.state.value.messageActionContext
            assertEquals(listOf(head), model.state.value.messages)
            model.startRecallSelection()
            model.toggleRecallSelection(head.id)
            assertTrue(model.state.value.bulkRecall!!.selectedIds.isEmpty())
            rows.reversed().forEach { model.toggleRecallSelection(it.id) }
            assertEquals(rows.map { (it as FerryMessage.Text).text }.joinToString("\n\n"), model.selectedTextToCopy())
            assertTrue(model.canForwardSelection())
            model.beginForwardSelection()
            assertEquals(rows, model.state.value.forward!!.sources)
            assertEquals("default", model.state.value.forward!!.sourceTimeline)
            model.cancelForward()
            val request = model.selectionFavoriteRequest()!!
            assertEquals(context != Results.Favorites, request.favorite)
            assertEquals(rows.map { it.id }, request.ids)
            model.setSelectedFavorites(request); runCurrent()
            assertEquals(rows.map { it.id to (context != Results.Favorites) }, writes)
            assertEquals(2, model.state.value.bulkRecall!!.favoriteAttempt!!.completed)
            assertEquals(originalContext.surface, model.state.value.messageActionContext.surface)
            assertEquals(originalContext.query, model.state.value.messageActionContext.query)
            assertEquals("Keep this draft", model.state.value.draft)
            assertEquals(listOf(head), model.state.value.messages)
            if (context == Results.Favorites) {
                assertTrue(model.state.value.favoriteRows.isEmpty())
                assertTrue(model.state.value.bulkRecall!!.selectedIds.isEmpty())
            } else assertEquals(rows.map { it.id }.toSet(), model.state.value.bulkRecall!!.selectedIds)
            assertTrue(peer.retractCalls.isEmpty())
            model.disconnect()
        }
    }

    @Test fun allFourContextsDeleteOriginalIdsAndRetryOnlyTheUnconfirmedVisibleRows() = runTest {
        for (context in Results.entries) {
            val (model, peer, rows) = fixture(context)
            peer.retractResult = { if (it == rows[1].id) throw FerryApiException(503, "unavailable", "Try later") }
            model.startRecallSelection()
            rows.reversed().forEach { model.toggleRecallSelection(it.id) }
            model.requestBulkRecall(); model.confirmBulkRecall(); runCurrent()
            assertEquals(rows.map { it.id }, peer.retractCalls)
            assertEquals(setOf(rows[1].id), model.state.value.bulkRecall!!.selectedIds)
            assertEquals(setOf(rows[1].id), model.state.value.bulkRecall!!.failures.keys)
            assertEquals(listOf(rows[1]), model.state.value.visibleActionMessages)
            peer.retractResult = {}
            model.requestBulkRecall(); model.confirmBulkRecall(); runCurrent()
            assertEquals(listOf(rows[0].id, rows[1].id, rows[1].id), peer.retractCalls)
            assertTrue(model.state.value.visibleActionMessages.isEmpty())
            assertTrue(model.state.value.bulkRecall!!.selectedIds.isEmpty())
            assertEquals(BulkRecallPhase.SELECTING, model.state.value.bulkRecall!!.phase)
            assertEquals(listOf(head), model.state.value.messages)
            assertEquals("Keep this draft", model.state.value.draft)
            model.disconnect()
        }
    }

    @Test fun peerRetractionsCountAsDeletedWhileLeavingATagResultDoesNot() = runTest {
        val rows = listOf(text(1), text(2), text(3))
        val (model, peer) = fixture(Results.Tags, rows)
        val response = CompletableDeferred<Unit>()
        peer.retractResult = { response.await() }
        model.startRecallSelection(); rows.forEach { model.toggleRecallSelection(it.id) }
        model.requestBulkRecall(); model.confirmBulkRecall(); runCurrent()
        peer.taggedFeedResult = { after, retract, edit, favorite, mark -> MessagesPage(emptyList(), after,
            retractedIds = if (retract < 1) listOf(rows[1].id) else emptyList(), nextRetractionCursor = 1,
            nextEditCursor = edit, nextFavoriteCursor = favorite, nextTagCursor = 2, tagsRevision = revision,
            tagChanges = if ((mark ?: 0) < 2) listOf(TagChange(rows[2].id, emptyList(), 2)) else emptyList()) }
        advanceTimeBy(2_000); runCurrent()
        assertEquals(setOf(rows[0].id), model.state.value.bulkRecall!!.selectedIds)
        assertEquals(setOf(rows[2].id), model.state.value.bulkRecall!!.skippedIds)
        response.complete(Unit); runCurrent()
        val batch = model.state.value.bulkRecall!!
        assertEquals(listOf(rows[0].id), peer.retractCalls)
        assertEquals(2, batch.attemptSize - batch.selectedIds.size - batch.skippedIds.size)
        assertEquals(BulkRecallPhase.SELECTING, batch.phase)
        assertTrue(batch.selectedIds.isEmpty())
        assertEquals(listOf(head), model.state.value.messages)
        model.disconnect()
    }

    @Test fun aTagRemovedFromResultsRetiresDeleteConfirmationAndCannotFallBackToItsChatCopy() = runTest {
        val first = text(1)
        val (model, peer) = fixture(Results.Tags, cached = listOf(first, head))
        model.startRecallSelection(); model.toggleRecallSelection(first.id); model.toggleRecallSelection(text(2).id)
        model.requestBulkRecall()
        peer.taggedFeedResult = { after, retract, edit, favorite, mark -> MessagesPage(emptyList(), after,
            nextRetractionCursor = retract, nextEditCursor = edit, nextFavoriteCursor = favorite,
            nextTagCursor = 2, tagsRevision = revision,
            tagChanges = if ((mark ?: 0) < 2) listOf(TagChange(first.id, emptyList(), 2)) else emptyList()) }
        advanceTimeBy(2_000); runCurrent()
        assertTrue(model.state.value.messages.any { it.id == first.id })
        assertFalse(model.state.value.visibleActionMessages.any { it.id == first.id })
        assertEquals(setOf(text(2).id), model.state.value.bulkRecall!!.selectedIds)
        assertEquals(BulkRecallPhase.SELECTING, model.state.value.bulkRecall!!.phase)
        model.confirmBulkRecall(); runCurrent()
        assertTrue(peer.retractCalls.isEmpty())
        model.cancelBulkRecall()
        assertNull(model.messageTextToCopy(first, model.state.value.messageActionContext))
        assertFalse(model.canForward(first))
        model.beginEdit(first.id); model.recall(first); model.setFavorite(first.id, true); model.beginSelectText(first.id)
        runCurrent()
        assertNull(model.state.value.edit); assertNull(model.state.value.selectText)
        assertTrue(peer.retractCalls.isEmpty())
        model.disconnect()
    }

    @Test fun editsAndUnstarsPruneResultsEvenWhenChatStillContainsTheOriginal() = runTest {
        for (context in listOf(Results.Search, Results.Types, Results.Favorites)) {
            val original = text(1)
            val (model, peer) = fixture(context, cached = listOf(original, head))
            model.startRecallSelection(); model.toggleRecallSelection(original.id)
            peer.taggedFeedResult = { after, retract, edit, favorite, mark -> MessagesPage(emptyList(), after,
                nextRetractionCursor = retract, nextEditCursor = 2, nextFavoriteCursor = 10,
                nextTagCursor = mark, tagsRevision = revision,
                editedMessages = if (context != Results.Favorites && (edit ?: 0) < 2)
                    listOf(original.copy(text = "No longer matching", editSequence = 2)) else emptyList(),
                favoriteChanges = if (context == Results.Favorites && favorite < 10) listOf(FavoriteChange(original.id, false, 10)) else emptyList()) }
            advanceTimeBy(2_000); runCurrent()
            assertTrue(model.state.value.messages.any { it.id == original.id })
            assertTrue(model.state.value.bulkRecall!!.selectedIds.isEmpty())
            assertNull(model.selectedTextToCopy())
            model.requestBulkRecall(); model.confirmBulkRecall(); runCurrent()
            assertTrue(peer.retractCalls.isEmpty())
            model.disconnect()
        }
    }

    @Test fun removingAFailedFavoriteOrTagResultRetiresItsRetryWithoutInventingAnAck() = runTest {
        for (context in listOf(Results.Favorites, Results.Tags)) for (recalled in listOf(false, true)) {
            val (model, peer, rows) = fixture(context)
            model.startRecallSelection(); rows.forEach { model.toggleRecallSelection(it.id) }
            if (context == Results.Favorites) {
                peer.favoriteResult = { _, _ -> throw FerryApiException(503, "unavailable", "Try later") }
                model.setSelectedFavorites(model.selectionFavoriteRequest()!!)
            } else {
                peer.tagWriteResult = { _, _, _ -> throw FerryApiException(503, "unavailable", "Try later") }
                model.setSelectedTag(tag.id, adding = false)
            }
            runCurrent()
            peer.taggedFeedResult = { after, retract, edit, favorite, mark -> MessagesPage(emptyList(), after,
                retractedIds = if (recalled && retract < 1) listOf(rows[0].id) else emptyList(),
                nextRetractionCursor = if (recalled) 1 else retract, nextEditCursor = edit, nextFavoriteCursor = 10,
                nextTagCursor = 2, tagsRevision = revision,
                favoriteChanges = if (!recalled && context == Results.Favorites && favorite < 10) listOf(FavoriteChange(rows[0].id, false, 10)) else emptyList(),
                tagChanges = if (!recalled && context == Results.Tags && (mark ?: 0) < 2) listOf(TagChange(rows[0].id, emptyList(), 2)) else emptyList()) }
            advanceTimeBy(2_000); runCurrent()
            val batch = model.state.value.bulkRecall!!
            assertEquals(setOf(rows[1].id), batch.selectedIds)
            if (context == Results.Favorites) {
                assertEquals(setOf(rows[1].id), batch.favoriteAttempt!!.remaining)
                assertEquals(setOf(rows[0].id), batch.favoriteAttempt.skipped)
                assertEquals(0, batch.favoriteAttempt.completed)
                assertFalse(rows[0].id in batch.favoriteAttempt.failures)
            } else {
                assertEquals(setOf(rows[1].id), batch.tagAttempt!!.remaining)
                assertEquals(setOf(rows[0].id), batch.tagAttempt.skipped)
                assertEquals(0, batch.tagAttempt.completed)
                assertFalse(rows[0].id in batch.tagAttempt.failures)
            }
            model.disconnect()
        }
    }

    @Test fun inFlightFavoriteAndTagAcksStillCountAfterAPeerRemovesTheirResult() = runTest {
        for (context in listOf(Results.Favorites, Results.Tags)) {
            val (model, peer, rows) = fixture(context)
            val response = CompletableDeferred<Unit>()
            peer.favoriteResult = { id, value -> response.await(); FavoriteChange(id, value, 20) }
            peer.tagWriteResult = { ids, _, _ -> response.await(); ids.map { TagChange(it, emptyList(), 20) } }
            model.startRecallSelection(); rows.forEach { model.toggleRecallSelection(it.id) }
            if (context == Results.Favorites) model.setSelectedFavorites(model.selectionFavoriteRequest()!!)
            else model.setSelectedTag(tag.id, adding = false)
            runCurrent()
            peer.taggedFeedResult = { after, retract, edit, favorite, mark -> MessagesPage(emptyList(), after,
                nextRetractionCursor = retract, nextEditCursor = edit, nextFavoriteCursor = 10,
                nextTagCursor = 2, tagsRevision = revision,
                favoriteChanges = if (context == Results.Favorites && favorite < 10) listOf(FavoriteChange(rows[0].id, false, 10)) else emptyList(),
                tagChanges = if (context == Results.Tags && (mark ?: 0) < 2) listOf(TagChange(rows[0].id, emptyList(), 2)) else emptyList()) }
            advanceTimeBy(2_000); runCurrent()
            assertEquals(setOf(rows[1].id), model.state.value.bulkRecall!!.selectedIds)
            response.complete(Unit); runCurrent()
            val batch = model.state.value.bulkRecall!!
            assertEquals(BulkRecallPhase.SELECTING, batch.phase)
            assertTrue(batch.selectedIds.isEmpty())
            if (context == Results.Favorites) {
                assertEquals(2, batch.favoriteAttempt!!.completed)
                assertTrue(batch.favoriteAttempt.skipped.isEmpty())
            } else {
                assertEquals(2, batch.tagAttempt!!.completed)
                assertTrue(batch.tagAttempt.skipped.isEmpty())
            }
            assertTrue(model.state.value.favorites.pending.isEmpty())
            assertTrue(model.state.value.tags.pending.isEmpty())
            model.disconnect()
        }
    }

    @Test fun changingQueryOrTimelineRejectsCapturedActionsAndPreservesDraftAndQueue() = runTest {
        val (model, peer, rows, writes) = fixture(Results.Search)
        model.finishFilePick(model.beginFilePick(), listOf("queued")); runCurrent()
        val queue = model.state.value.files
        model.startRecallSelection(); rows.forEach { model.toggleRecallSelection(it.id) }
        val request = model.selectionFavoriteRequest()!!
        val oldContext = model.state.value.messageActionContext
        model.updateSearch(SearchQuery("A different query"))
        assertNull(model.state.value.bulkRecall)
        model.search(); runCurrent()
        model.startRecallSelection(); rows.forEach { model.toggleRecallSelection(it.id) }
        model.setSelectedFavorites(request); runCurrent()
        assertTrue(writes.isEmpty())
        model.cancelBulkRecall()
        model.recall(rows[0], oldContext); model.beginForward(rows[0], oldContext)
        model.selectMessages(rows, oldContext); runCurrent()
        assertTrue(peer.retractCalls.isEmpty()); assertNull(model.state.value.forward); assertNull(model.state.value.bulkRecall)
        assertEquals("Keep this draft", model.state.value.draft)
        assertEquals(queue, model.state.value.files)
        model.clearFiles()
        model.startRecallSelection(); model.toggleRecallSelection(rows[0].id); model.requestBulkRecall()
        model.requestTimeline(destination); runCurrent()
        assertEquals(destination.id, model.state.value.timelineId)
        assertNull(model.state.value.bulkRecall)
        model.confirmBulkRecall(); runCurrent()
        assertTrue(peer.retractCalls.isEmpty())
        model.disconnect()
    }

    @Test fun ownTagRemovalCountsAcknowledgmentsAndStopKeepsOnlyTheRemainingVisibleBatch() = runTest {
        val rows = (1..201).map(::text)
        val (model, peer) = fixture(Results.Tags, rows)
        val response = CompletableDeferred<Unit>()
        val writes = mutableListOf<Triple<List<String>, List<String>, List<String>>>()
        peer.tagWriteResult = { ids, add, remove ->
            writes += Triple(ids, add, remove)
            if (writes.size == 1) response.await()
            ids.map { TagChange(it, emptyList(), 2) }
        }
        model.startRecallSelection(); rows.reversed().forEach { model.toggleRecallSelection(it.id) }
        model.setSelectedTag(tag.id, adding = false); runCurrent()
        assertEquals(200, writes.single().first.size)
        model.cancelBulkRecall()
        response.complete(Unit); runCurrent()
        assertEquals(200, model.state.value.bulkRecall!!.tagAttempt!!.completed)
        assertEquals(setOf(rows.last().id), model.state.value.bulkRecall!!.selectedIds)
        assertEquals(listOf(rows.last()), model.state.value.visibleActionMessages)
        model.retrySelectedTags(); runCurrent()
        assertEquals(listOf(rows.last().id), writes.last().first)
        assertTrue(writes.all { it.second.isEmpty() && it.third == listOf(tag.id) })
        assertTrue(model.state.value.bulkRecall!!.selectedIds.isEmpty())
        assertTrue(model.state.value.visibleActionMessages.isEmpty())
        assertEquals(1, model.state.value.bulkRecall!!.tagAttempt!!.completed)
        model.disconnect()
    }

    @Test fun aFavoriteAckAfterLeavingSearchSettlesItsWriteButCannotStartTheNextOne() = runTest {
        val (model, peer, rows) = fixture(Results.Search)
        val response = CompletableDeferred<Unit>()
        val writes = mutableListOf<String>()
        peer.favoriteResult = { id, value -> writes += id; response.await(); FavoriteChange(id, value, 10) }
        model.startRecallSelection(); rows.forEach { model.toggleRecallSelection(it.id) }
        model.setSelectedFavorites(model.selectionFavoriteRequest()!!); runCurrent()
        assertEquals(listOf(rows.first().id), writes)
        model.updateSearch(SearchQuery("Changed while in flight"))
        response.complete(Unit); runCurrent()
        assertNull(model.state.value.bulkRecall)
        assertEquals(listOf(rows.first().id), writes)
        assertTrue(model.state.value.favorites.starred(rows.first().id))
        assertTrue(model.state.value.favorites.pending.isEmpty())
        assertEquals("Changed while in flight", model.state.value.search!!.query.text)
        model.disconnect()
    }

    @Test fun aDeleteAckAfterChangingTypeFilterDoesNotTouchTheNewResultsOrSelection() = runTest {
        val (model, peer, rows) = fixture(Results.Types)
        val response = CompletableDeferred<Unit>()
        peer.retractResult = { response.await() }
        model.startRecallSelection(); rows.forEach { model.toggleRecallSelection(it.id) }
        model.requestBulkRecall(); model.confirmBulkRecall(); runCurrent()
        assertEquals(listOf(rows.first().id), peer.retractCalls)
        model.resetFilters()
        assertNull(model.state.value.bulkRecall)
        response.complete(Unit); runCurrent()
        assertEquals(listOf(rows.first().id), peer.retractCalls)
        assertNull(model.state.value.search)
        assertEquals(listOf(head), model.state.value.messages)
        model.disconnect()
    }

    @Test fun forwardDoesNotUseAHiddenCopyAfterItsResultWasInvalidated() = runTest {
        val original = text(1)
        val (model, peer) = fixture(Results.Search, cached = listOf(original, head))
        model.startRecallSelection(); model.toggleRecallSelection(original.id)
        model.beginForwardSelection(); runCurrent()
        model.chooseForwardTarget(destination.id)
        peer.taggedFeedResult = { after, retract, edit, favorite, mark -> MessagesPage(emptyList(), after,
            nextRetractionCursor = retract, nextEditCursor = 2, nextFavoriteCursor = favorite,
            nextTagCursor = mark, tagsRevision = revision,
            editedMessages = if ((edit ?: 0) < 2) listOf(original.copy(text = "Changed", editSequence = 2)) else emptyList()) }
        advanceTimeBy(2_000); runCurrent()
        model.forwardMessage(); runCurrent()
        assertTrue(peer.forwardedMessages.isEmpty())
        assertTrue(model.state.value.forward!!.message!!.contains("changed"))
        assertEquals("Keep this draft", model.state.value.draft)
        model.disconnect()
    }

    @Test fun fileSelectionDisablesCopyAndGroupSelectionUsesOnlyItsCapturedMembers() = runTest {
        val batch = "e".repeat(32)
        val members = listOf(file(1, batch), file(2, batch))
        val extra = file(3, batch)
        val (model, peer) = fixture(Results.Search, members + extra)
        model.selectMessages(members, model.state.value.messageActionContext)
        assertEquals(members.map { it.id }.toSet(), model.state.value.bulkRecall!!.selectedIds)
        assertNull(model.selectedTextToCopy())
        assertTrue(model.canForwardSelection())
        model.beginForwardSelection()
        assertEquals(members, model.state.value.forward!!.sources)
        model.cancelForward(); model.cancelBulkRecall()
        val context = model.state.value.messageActionContext
        model.startGroupAction(GroupMode.Delete, members, context)
        model.updateSearch(SearchQuery("Different group")); model.confirmGroupAction(); runCurrent()
        assertTrue(peer.retractCalls.isEmpty())
        model.startGroupAction(GroupMode.Delete, members, context); runCurrent()
        assertNull(model.state.value.group)
        model.disconnect()
    }

    @Test fun partialResultGroupsReplyOnlyToIndividualFilesAndRejectStaleWholeGroupCallbacks() = runTest {
        val batch = "e".repeat(32)
        val shown = (1..2).map { file(it, batch).let { row -> row.copy(file = row.file.copy(name = "Original-$it.txt")) } }
        val hidden = file(3, batch).copy(file = FerryFile("Hidden.png", "image/png", 12, "/api/v1/files/3"), tags = emptyList())
        val whole = shown + hidden
        for (context in Results.entries) {
            val model = fixture(context, shown, cached = whole + head, type = SearchKind.DOCUMENT).model
            val resultContext = model.state.value.messageActionContext
            val group = timelineEntries(model.state.value.visibleActionMessages, true).single() as TimelineEntry.Batch
            assertEquals(shown.reversed(), group.members)
            assertEquals(3, model.state.value.messages.filterIsInstance<FerryMessage.File>().size)
            // This same eligibility function controls the group menu and the command itself.
            assertFalse(model.canReplyGroup(group.members))
            model.beginGroupReply(group.members, resultContext); runCurrent()
            assertNull(model.state.value.reply)
            assertNull(model.state.value.reveal)
            assertEquals(resultContext, model.state.value.messageActionContext)
            assertEquals("Keep this draft", model.state.value.draft)

            assertTrue(model.canReply(shown.first()))
            model.beginReply(shown.first(), resultContext); runCurrent()
            assertFalse(model.state.value.viewingFavorites)
            assertNull(model.state.value.search)
            assertEquals(shown.first().id, model.state.value.reply!!.id)
            assertEquals(0, model.state.value.reply!!.group)
            assertEquals(shown.first().id, model.state.value.reveal!!.id)
            assertFalse(model.state.value.reveal!!.group)
            assertEquals("Keep this draft", model.state.value.draft)
            model.cancelReply()

            // A captured result callback cannot become a whole-send action after navigation.
            model.beginGroupReply(group.members, resultContext); runCurrent()
            assertNull(model.state.value.reply)
            val timelineContext = model.state.value.messageActionContext
            assertTrue(model.canReplyGroup(whole.reversed()))
            model.beginGroupReply(whole.reversed(), timelineContext)
            assertEquals(shown.first().id, model.state.value.reply!!.id)
            assertEquals(3, model.state.value.reply!!.group)
            assertEquals("3 files · Original-1.txt", model.state.value.replyPreview()!!.second)
            assertEquals("Keep this draft", model.state.value.draft)
            model.cancelReply()
            model.openSearch(); model.updateSearch(SearchQuery("Original")); model.search(); runCurrent()
            model.beginGroupReply(whole, timelineContext); runCurrent()
            assertNull(model.state.value.reply)
            assertFalse(model.canReplyGroup(group.members))
            model.disconnect()
        }
    }

    @Test fun replyFromEveryResultContextExplicitlyRevealsTheOriginalAndKeepsTheDraft() = runTest {
        for (context in Results.entries) {
            val (model, _, rows) = fixture(context)
            assertTrue(model.canReply(rows.first()))
            model.beginReply(rows.first(), model.state.value.messageActionContext); runCurrent()
            assertFalse(model.state.value.viewingFavorites)
            assertNull(model.state.value.search)
            assertEquals(rows.first().id, model.state.value.reply!!.id)
            assertEquals("Keep this draft", model.state.value.draft)
            assertEquals(rows.first().id, model.state.value.reveal!!.id)
            model.disconnect()
        }
    }

    @Test fun aQueuedSingleActionCannotStartAfterItsResultContextChanges() = runTest {
        val (model, peer, rows, writes) = fixture(Results.Search)
        model.setFavorite(rows.first().id, true)
        model.updateSearch(SearchQuery("Retired before dispatch"))
        runCurrent()
        assertTrue(writes.isEmpty())
        assertTrue(model.state.value.favorites.pending.isEmpty())
        model.search(); runCurrent()
        model.recall(rows.first())
        model.closeSearch()
        runCurrent()
        assertTrue(peer.retractCalls.isEmpty())
        assertTrue(model.state.value.recalling.isEmpty())
        model.disconnect()
    }
}
