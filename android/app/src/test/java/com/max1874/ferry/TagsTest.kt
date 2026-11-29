package com.max1874.ferry

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TagsTest {
    private fun hex(n: Int) = n.toString(16).padStart(32, '0')
    private val me = FerryDevice(hex(0xd1), "Pixel", DeviceKind.ANDROID, "2026-08-30T10:00:00Z")
    private val work = TimelineInfo(hex(0x77), "Work")
    private val green = TagInfo(hex(0xa1), "Green", TagColor.GREEN, TagScope.ALL, count = 1)
    private val red = TagInfo(hex(0xa2), "Red tag", TagColor.RED, TagScope.ALL, count = 2)
    private val blue = TagInfo(hex(0xa3), "Work only", TagColor.BLUE, TagScope.TIMELINE, work.id, 1)
    private val rev1 = "1".repeat(32)
    private val rev2 = "2".repeat(32)
    private fun text(n: Int, vararg tags: TagInfo) = FerryMessage.Text(hex(n), n.toLong(), "Mac", DeviceKind.MAC, "2026-08-30T10:00:00Z",
        "text $n", tags = tags.map { it.id })
    private fun file(n: Int, vararg tags: TagInfo) = FerryMessage.File(hex(n), n.toLong(), "Mac", DeviceKind.MAC, "2026-08-30T10:00:00Z",
        FerryFile("photo$n.jpg", "image/jpeg", 10, "/api/v1/files/${hex(n)}"), batchId = "b".repeat(32), tags = tags.map { it.id })

    // ---- JSON contract ---------------------------------------------------------------------------

    private fun row(extra: String = "") =
        """{"id":"${hex(1)}","sequence":1,"kind":"text","sender_name":"Mac","sender_kind":"mac","created_at":"2026-08-30T10:00:00Z","text":"a"$extra}"""

    @Test fun messageRowsCarryOptionalDistinctTagIds() {
        assertEquals(emptyList<String>(), FerryJson.message(row().toByteArray()).tags)
        assertEquals(listOf(red.id, green.id), FerryJson.message(row(""","tags":["${red.id}","${green.id}"]""").toByteArray()).tags)
        val file = """{"id":"${hex(2)}","sequence":2,"kind":"file","sender_name":"Mac","sender_kind":"mac","created_at":"2026-08-30T10:00:00Z","file":{"name":"a.txt","media_type":"text/plain","size":1,"download_url":"/api/v1/files/${hex(2)}"},"tags":["${blue.id}"]}"""
        assertEquals(listOf(blue.id), FerryJson.message(file.toByteArray()).tags)
        for (bad in listOf(""","tags":"${red.id}"""", ""","tags":["red"]""", ""","tags":["${red.id}","${red.id}"]""", ""","tags":[7]""",
            ""","tags":null""", ""","tags":{}""")) {
            assertThrows(bad, FerryProtocolException::class.java) { FerryJson.message(row(bad).toByteArray()) }
        }
    }

    private fun tagJson(id: String = red.id, name: String = "Red tag", color: String = "red", scope: String = "all", timeline: String? = null, count: String? = "2") =
        """{"id":"$id","name":"$name","color":"$color","scope":"$scope"""" + (timeline?.let { ""","timeline_id":"$it"""" } ?: "") + (count?.let { ""","count":$it""" } ?: "") + "}"

    @Test fun catalogIsStrictAndAvailabilityIsGlobalOrLocal() {
        val ok = """{"revision":"$rev1","tags":[${tagJson()},${tagJson(blue.id, "Work only", "blue", "timeline", work.id, "1")},${tagJson(green.id, "Green", "green", "timeline", "default", "0")}]}"""
        val catalog = TagJson.catalog(ok.toByteArray())
        assertEquals(rev1, catalog.revision)
        assertEquals(listOf(red.id, blue.id, green.id), catalog.tags.map { it.id })
        assertEquals(work.id, catalog[blue.id]?.timeline); assertNull(catalog[red.id]?.timeline)
        assertEquals(listOf(red.id, green.id), catalog.availableIn("default").map { it.id })
        assertEquals(listOf(red.id, blue.id), catalog.availableIn(work.id).map { it.id })
        assertEquals(listOf(red.id), catalog.shared.map { it.id })
        assertEquals(listOf(blue.id), catalog.localTo(work.id).map { it.id })
        assertEquals(emptyList<String>(), catalog.localTo(hex(0x55)).map { it.id })
        // Pills: only tags available in the open timeline, in catalog order.
        assertEquals(listOf(red.id), catalog.known(listOf(blue.id, red.id, hex(0xff)), "default").map { it.id })
        assertEquals(listOf(red.id, blue.id), catalog.known(listOf(blue.id, red.id), work.id).map { it.id })
        val bad = listOf(
            """{"revision":"xyz","tags":[]}""", """{"tags":[]}""", """{"revision":"$rev1"}""",
            """{"revision":"$rev1","tags":[${tagJson(color = "")}]}""", """{"revision":"$rev1","tags":[{"id":"${red.id}","name":"Red","color":5,"scope":"all","count":1}]}""", """{"revision":"$rev1","tags":[${tagJson(scope = "list")}]}""",
            """{"revision":"$rev1","tags":[${tagJson(scope = "timeline")}]}""", """{"revision":"$rev1","tags":[${tagJson(timeline = "default")}]}""",
            """{"revision":"$rev1","tags":[${tagJson(scope = "timeline", timeline = "nope")}]}""",
            """{"revision":"$rev1","tags":[{"id":"${red.id}","name":"Red","color":"red","scope":"timeline","timeline_id":null,"count":1}]}""",
            """{"revision":"$rev1","tags":[${tagJson(count = "-1")}]}""", """{"revision":"$rev1","tags":[${tagJson(count = null)}]}""",
            """{"revision":"$rev1","tags":[${tagJson(name = "")}]}""", """{"revision":"$rev1","tags":[${tagJson(name = " padded")}]}""",
            """{"revision":"$rev1","tags":[${tagJson(name = "x".repeat(33))}]}""", """{"revision":"$rev1","tags":[${tagJson(id = "abc")}]}""",
            """{"revision":"$rev1","tags":[${tagJson()},${tagJson(name = "Other")}]}""",
            """{"revision":"$rev1","tags":[${(0 until 65).joinToString(",") { tagJson(id = hex(0x100 + it), name = "t$it") }}]}""",
        )
        for (invalid in bad) assertThrows(invalid, FerryProtocolException::class.java) { TagJson.catalog(invalid.toByteArray()) }
        // A newer server's color this build does not know is shown as gray, not a failed catalog.
        assertEquals(TagColor.GRAY, TagJson.catalog("""{"revision":"$rev1","tags":[${tagJson(color = "chartreuse")}]}""".toByteArray()).tags.single().color)
        assertEquals(27, TagColor.entries.size); assertEquals(TagColor.entries.size, TagColor.entries.map { it.wire }.toSet().size)
        assertEquals(TagColor.MAGENTA, TagJson.catalog("""{"revision":"$rev1","tags":[${tagJson(color = "magenta")}]}""".toByteArray()).tags.single().color)
        assertEquals(64, TagJson.catalog("""{"revision":"$rev1","tags":[${(0 until 64).joinToString(",") { tagJson(id = hex(0x100 + it), name = "t$it") }}]}""".toByteArray()).tags.size)
    }

    @Test fun namesAreUniqueAmongTheTagsAvailableWhereTheyLive() {
        val other = TagInfo(hex(0xb1), "Elsewhere", TagColor.PINK, TagScope.TIMELINE, hex(0x88))
        val catalog = TagCatalog(rev1, listOf(other, green, red, blue))
        // Local to Default: clashes with shared names and Default's own, not with another timeline's.
        assertEquals(red, catalog.nameConflict(TagDraft("RED TAG", shared = false), "default", null))
        assertNull(catalog.nameConflict(TagDraft("work ONLY", shared = false), "default", null))
        assertNull(catalog.nameConflict(TagDraft("elsewhere", shared = false), "default", null))
        assertEquals(blue, catalog.nameConflict(TagDraft("work only", shared = false), work.id, null))
        // Shared: clashes with any name anywhere.
        assertEquals(other, catalog.nameConflict(TagDraft(" elsewhere "), "default", null))
        assertEquals(blue, catalog.nameConflict(TagDraft("Work Only"), "default", null))
        // Its own name never clashes.
        assertNull(catalog.nameConflict(TagDraft("Work only"), work.id, blue.id))
    }

    private fun change(n: Int, seq: Long, vararg tags: TagInfo) = """{"id":"${hex(n)}","tags":[${tags.joinToString(",") { "\"${it.id}\"" }}],"sequence":$seq}"""

    @Test fun forwardTagStreamNeedsAllFieldsInStrictOrder() {
        fun page(fields: String) = """{"messages":[],"next_cursor":3$fields}""".toByteArray()
        val plain = FerryJson.messages(page(""))
        assertEquals(emptyList<TagChange>(), plain.tagChanges); assertNull(plain.nextTagCursor); assertNull(plain.tagsRevision)
        val ok = FerryJson.messages(page(""","tag_changes":[${change(1, 4, red)},${change(2, 6)}],"next_tag_cursor":6,"tags_revision":"$rev2""""))
        assertEquals(listOf(TagChange(hex(1), listOf(red.id), 4), TagChange(hex(2), emptyList(), 6)), ok.tagChanges)
        assertEquals(6L, ok.nextTagCursor); assertEquals(rev2, ok.tagsRevision)
        assertEquals(9L, FerryJson.messages(page(""","tag_changes":[],"next_tag_cursor":9,"tags_revision":"$rev2"""")).nextTagCursor)
        for (invalid in listOf(
            ""","next_tag_cursor":6""", ""","tag_changes":[],"next_tag_cursor":6""", ""","tag_changes":[],"tags_revision":"$rev2"""",
            ""","tag_changes":[${change(1, 6)},${change(2, 4)}],"next_tag_cursor":6,"tags_revision":"$rev2"""",
            ""","tag_changes":[${change(1, 4)},${change(1, 6)}],"next_tag_cursor":6,"tags_revision":"$rev2"""",
            ""","tag_changes":[${change(1, 0)}],"next_tag_cursor":6,"tags_revision":"$rev2"""",
            ""","tag_changes":[${change(1, 7)}],"next_tag_cursor":6,"tags_revision":"$rev2"""",
            ""","tag_changes":[${change(1, 1)},${change(2, 2)},${change(3, 3)}],"next_tag_cursor":6,"tags_revision":"$rev2"""",
            ""","tag_changes":[],"next_tag_cursor":-1,"tags_revision":"$rev2"""",
            ""","tag_changes":[],"next_tag_cursor":6,"tags_revision":"no"""",
            ""","tag_changes":[{"id":"${hex(1)}","sequence":3}],"next_tag_cursor":6,"tags_revision":"$rev2"""",
        )) {
            assertThrows(invalid, FerryProtocolException::class.java) { FerryJson.messages(page(invalid)) }
        }
    }

    @Test fun historyPagesCarryTagHighWaterMarksOrNeither() {
        fun page(fields: String) = """{"messages":[${row(""","tags":["${red.id}"]""")}],"favorite_changes":[],"has_more":false,"next_before":0,"next_cursor":1,"next_retraction_cursor":0,"next_edit_cursor":0,"next_favorite_cursor":0$fields}""".toByteArray()
        val tagged = FerryJson.history(page(""","next_tag_cursor":12,"tags_revision":"$rev1""""), History.TIMELINE, 0)
        assertEquals(12L, tagged.nextTagCursor); assertEquals(rev1, tagged.tagsRevision)
        assertEquals(listOf(red.id), tagged.rows.messages.single().tags)
        val legacy = FerryJson.history(page(""), History.TIMELINE, 0)
        assertNull(legacy.nextTagCursor); assertNull(legacy.tagsRevision)
        for (invalid in listOf(""","next_tag_cursor":12""", ""","tags_revision":"$rev1"""", ""","next_tag_cursor":-2,"tags_revision":"$rev1"""")) {
            assertThrows(invalid, FerryProtocolException::class.java) { FerryJson.history(page(invalid), History.TIMELINE, 0) }
        }
    }

    @Test fun usageAndWriteResponsesAreChecked() {
        val usage = TagJson.usage("""{"total":5,"timelines":{"default":3,"${work.id}":2}}""".toByteArray())
        assertEquals(TagUsage(5, mapOf("default" to 3L, work.id to 2L)), usage)
        assertEquals(3L, usage.outside(work.id))
        assertEquals(2L, usage.outside("default"))
        assertEquals(5L, usage.outside(hex(0x99)))
        for (invalid in listOf("""{"total":-1,"timelines":{}}""", """{"total":1,"timelines":{"x":1}}""", """{"total":1,"timelines":{"default":2}}""", """{"total":1}""",
            """{"total":3,"timelines":{"default":2,"${work.id}":2}}"""))
            assertThrows(invalid, FerryProtocolException::class.java) { TagJson.usage(invalid.toByteArray()) }
        val ids = listOf(hex(1), hex(2))
        assertEquals(listOf(TagChange(hex(1), listOf(red.id), 9)),
            TagJson.changes("""{"changes":[${change(1, 9, red)}]}""".toByteArray(), ids, listOf(red.id), emptyList()))
        for (invalid in listOf("""{"changes":[${change(3, 9, red)}]}""", """{"changes":[${change(1, 9)}]}""",
            """{"changes":[${change(1, 9, red)},${change(1, 10, red)}]}""", """{}""")) {
            assertThrows(invalid, FerryProtocolException::class.java) { TagJson.changes(invalid.toByteArray(), ids, listOf(red.id), emptyList()) }
        }
        assertThrows(FerryProtocolException::class.java) {
            TagJson.changes("""{"changes":[${change(1, 9, red)}]}""".toByteArray(), ids, emptyList(), listOf(red.id))
        }
    }

    @Test fun namesFollowTheServerRules() {
        assertEquals(null, TagJson.nameProblem("  Work  ")); assertEquals(null, TagJson.nameProblem("😀".repeat(32)))
        assertEquals("Enter a tag name.", TagJson.nameProblem("   "))
        assertEquals("Use at most 32 characters for the name.", TagJson.nameProblem("😀".repeat(33)))
        assertEquals("Remove control characters from the name.", TagJson.nameProblem("a\u0007b"))
        assertTrue(TagJson.nameProblem("ferry_int_x") != null)
        assertEquals("Twelve chars", pillName("Twelve chars")); assertEquals("Thirteen cha…", pillName("Thirteen chars"))
        assertEquals("😀".repeat(12) + "…", pillName("😀".repeat(13)))
        assertEquals("Tags: Green, Red tag", tagsLabel(listOf(green, red)))
    }

    // ---- HTTP contract ---------------------------------------------------------------------------

    @Test fun searchSendsTheTagOnceWithOrWithoutText() = runBlocking {
        assertEquals(null, SearchQuery(tag = red.id).validation)
        assertEquals("Enter a search term or choose a type.", SearchQuery().validation)
        assertEquals("kind=all&before=0&limit=50&tag=${red.id}", SearchQuery(tag = red.id).parameters(0))
        assertEquals("q=cat%20dog&kind=all&before=7&limit=50&tag=${red.id}", SearchQuery(" cat dog ", tag = red.id).parameters(7))
        assertEquals("kind=media&before=0&limit=50&tag=${red.id}", SearchQuery(kind = SearchKind.MEDIA, tag = red.id).parameters(0))
        assertEquals("q=&kind=media&before=0&limit=50", SearchQuery(kind = SearchKind.MEDIA).parameters(0))
        assertThrows(FerryProtocolException::class.java) { SearchQuery(tag = "red").parameters(0) }
        val urls = mutableListOf<String>()
        val client = FerryClient(NoContent, openConnection = {
            urls += it.toString(); Connection(200, """{"messages":[],"favorite_changes":[],"has_more":false,"next_before":0}""")
        })
        client.search(ServerEndpoint.parse("http://ferry.local").scoped(work.id), "device", SearchQuery("x", SearchKind.GIF, red.id), 0)
        assertEquals(listOf("http://ferry.local/api/v1/timelines/${work.id}/search?q=x&kind=gif&before=0&limit=50&tag=${red.id}"), urls)
    }

    @Test fun clientUsesServerWideCatalogRoutesAndScopedAssignments() = runBlocking {
        val sent = mutableListOf<Connection>()
        var reply = Connection(200, "{}")
        val client = FerryClient(NoContent, openConnection = { url -> reply.also { it.requested = url.toString(); sent += it } })
        val endpoint = ServerEndpoint.parse("http://ferry.local").scoped(work.id)
        fun body() = JSONObject(sent.last().sent.toString(Charsets.UTF_8))

        reply = Connection(200, """{"revision":"$rev1","tags":[${tagJson()}]}""")
        assertEquals(listOf(red.id), client.tags(endpoint, "device").tags.map { it.id })
        assertEquals("http://ferry.local/api/v1/tags" to "GET", sent.last().requested to sent.last().requestMethod)
        assertEquals("Bearer device", sent.last().getRequestProperty("Authorization"))

        // New tags are shared unless the form says otherwise; a local one names the open timeline.
        reply = Connection(201, tagJson(blue.id, "Work only", "blue", "timeline", work.id, null))
        assertEquals(blue.id, client.createTag(endpoint, "device", TagDraft(" Work only ", TagColor.BLUE, shared = false), work.id).id)
        assertEquals("http://ferry.local/api/v1/tags" to "POST", sent.last().requested to sent.last().requestMethod)
        assertEquals(setOf("name", "color", "scope", "timeline_id"), body().keys().asSequence().toSet())
        assertEquals("Work only", body().getString("name")); assertEquals("timeline", body().getString("scope")); assertEquals(work.id, body().getString("timeline_id"))
        reply = Connection(201, tagJson(count = null))
        client.createTag(endpoint, "device", TagDraft("Red tag", TagColor.RED), work.id)
        assertEquals(setOf("name", "color", "scope"), body().keys().asSequence().toSet()); assertEquals("all", body().getString("scope"))
        reply = Connection(201, tagJson(name = "Other", count = null))
        assertThrows(FerryProtocolException::class.java) { runBlocking { client.createTag(endpoint, "device", TagDraft("Red tag", TagColor.RED), work.id) } }
        reply = Connection(201, tagJson(blue.id, "Work only", "blue", "timeline", "default", null)) // local to another timeline
        assertThrows(FerryProtocolException::class.java) { runBlocking { client.createTag(endpoint, "device", TagDraft("Work only", TagColor.BLUE, shared = false), work.id) } }

        // Sharing off: scope and the timeline where it stays.
        reply = Connection(200, """{"tag":${tagJson(scope = "timeline", timeline = work.id)},"removed":3}""")
        val update = client.updateTag(endpoint, "device", red, TagDraft("Red tag", TagColor.RED, shared = false), work.id, rev1)
        assertEquals(3L, update.removed); assertEquals(work.id, update.tag.timeline)
        assertEquals("http://ferry.local/api/v1/tags/${red.id}" to "PATCH", sent.last().requested to sent.last().requestMethod)
        assertEquals(setOf("expected_revision", "scope", "timeline_id"), body().keys().asSequence().toSet())
        assertEquals(rev1, body().getString("expected_revision")); assertEquals("timeline", body().getString("scope")); assertEquals(work.id, body().getString("timeline_id"))
        // Sharing on: scope only.
        reply = Connection(200, """{"tag":${tagJson(blue.id, "Work only", "blue")},"removed":0}""")
        client.updateTag(endpoint, "device", blue, TagDraft("Work only", TagColor.BLUE), work.id, rev1)
        assertEquals(setOf("expected_revision", "scope"), body().keys().asSequence().toSet()); assertEquals("all", body().getString("scope"))
        reply = Connection(200, """{"tag":${tagJson(name = "Renamed", color = "pink")},"removed":0}""")
        client.updateTag(endpoint, "device", red, TagDraft("Renamed", TagColor.PINK), work.id, rev1)
        assertEquals(setOf("expected_revision", "name", "color"), body().keys().asSequence().toSet())
        reply = Connection(200, """{"tag":${tagJson(name = "Someone else")},"removed":0}""")
        assertThrows(FerryProtocolException::class.java) { runBlocking { client.updateTag(endpoint, "device", red, TagDraft("Renamed", TagColor.PINK), work.id, rev1) } }
        // A tag of another timeline is never edited from this one.
        assertThrows(IllegalArgumentException::class.java) { runBlocking { client.updateTag(endpoint, "device", blue, TagDraft("X", TagColor.BLUE), "default", rev1) } }

        // Copy: definitions only, every requested tag created or skipped.
        val copied = TagInfo(hex(0xc1), "Work only", TagColor.BLUE, TagScope.TIMELINE, "default")
        reply = Connection(200, """{"created":[${tagJson(copied.id, "Work only", "blue", "timeline", "default", null)}],"skipped":[{"id":"${green.id}","name":"Green"}]}""")
        val result = client.copyTags(endpoint, "device", work.id, "default", listOf(blue.id, green.id), rev1)
        assertEquals(TagCopyResult(listOf(copied), listOf(green.id to "Green")), result)
        assertEquals("http://ferry.local/api/v1/tags/copy" to "POST", sent.last().requested to sent.last().requestMethod)
        assertEquals(setOf("expected_revision", "from_timeline", "to_timeline", "tag_ids"), body().keys().asSequence().toSet())
        assertEquals(work.id, body().getString("from_timeline")); assertEquals("default", body().getString("to_timeline"))
        assertEquals(listOf(blue.id, green.id), body().getJSONArray("tag_ids").let { a -> List(a.length()) { a.getString(it) } })
        for (invalid in listOf(
            """{"created":[],"skipped":[{"id":"${green.id}","name":"Green"}]}""", // one missing
            """{"created":[${tagJson(copied.id, "Work only", "blue", "timeline", work.id, null)}],"skipped":[{"id":"${green.id}","name":"Green"}]}""", // wrong target
            """{"created":[${tagJson(copied.id, "Work only", "blue")}],"skipped":[{"id":"${green.id}","name":"Green"}]}""", // shared
            """{"created":[${tagJson(copied.id, "Work only", "blue", "timeline", "default", null)}],"skipped":[{"id":"${red.id}","name":"Red"}]}""", // not asked
            """{"created":[]}""",
        )) {
            reply = Connection(200, invalid)
            assertThrows(invalid, FerryProtocolException::class.java) { runBlocking { client.copyTags(endpoint, "device", work.id, "default", listOf(blue.id, green.id), rev1) } }
        }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { client.copyTags(endpoint, "device", work.id, work.id, listOf(blue.id), rev1) } }

        reply = Connection(200, """{"total":4,"timelines":{"default":4}}""")
        assertEquals(4L, client.tagUsage(endpoint, "device", red.id).total)
        assertEquals("http://ferry.local/api/v1/tags/${red.id}/usage" to "GET", sent.last().requested to sent.last().requestMethod)

        reply = Connection(200, """{"removed":4}""")
        assertEquals(4L, client.deleteTag(endpoint, "device", red.id, rev1))
        assertEquals("http://ferry.local/api/v1/tags/${red.id}" to "DELETE", sent.last().requested to sent.last().requestMethod)
        assertEquals(setOf("expected_revision"), body().keys().asSequence().toSet())

        reply = Connection(200, """{"changes":[${change(1, 8, red)}]}""")
        assertEquals(8L, client.setMessageTags(endpoint, "device", listOf(hex(1), hex(2)), listOf(red.id), emptyList()).single().sequence)
        assertEquals("http://ferry.local/api/v1/timelines/${work.id}/messages/tags" to "POST", sent.last().requested to sent.last().requestMethod)
        assertEquals(listOf(hex(1), hex(2)), body().getJSONArray("message_ids").let { a -> List(a.length()) { a.getString(it) } })
        assertEquals(1, body().getJSONArray("add").length()); assertEquals(0, body().getJSONArray("remove").length())
        reply = Connection(409, """{"error":{"code":"tag_not_allowed","message":"not here"}}""")
        val error = runCatching { client.setMessageTags(endpoint, "device", listOf(hex(1)), listOf(blue.id), emptyList()) }.exceptionOrNull()
        assertEquals("tag_not_allowed", (error as FerryApiException).code)

        reply = Connection(200, """{"messages":[],"next_cursor":5,"favorite_changes":[],"next_favorite_cursor":8,"tag_changes":[],"next_tag_cursor":11,"tags_revision":"$rev1"}""")
        assertEquals(11L, client.messages(endpoint, "device", 5, 4, 3, afterFavorite = 8, afterTag = 11).nextTagCursor)
        assertEquals("http://ferry.local/api/v1/timelines/${work.id}/messages?live_only=1&after=5&after_retraction=4&after_edit=3&after_favorite=8&after_tag=11&limit=2",
            sent.last().requested)
    }

    // ---- Sync ------------------------------------------------------------------------------------

    @Test fun streamAppliesTheLastStateBySequenceAndARecallWins() = runTest {
        val peer = Peer().apply { rows = listOf(text(2), text(1, red)) }
        val model = connected(peer)
        val m1 = model.state.value.messages.first { it.id == hex(1) }
        val m2 = model.state.value.messages.first { it.id == hex(2) }
        assertEquals(5L, model.state.value.tags.pollCursor)
        assertEquals(listOf(red), model.state.value.tags.of(m1, model.state.value.timelineId))
        assertEquals(listOf(5L), peer.tagCursors) // the snapshot's high-water mark opens the stream

        // Older than the snapshot's high-water mark: already reflected there.
        peer.queue(tags = listOf(TagChange(m1.id, emptyList(), 4), TagChange(m2.id, listOf(green.id), 6), TagChange(hex(99), listOf(red.id), 7)))
        poll()
        assertEquals(listOf(red), model.state.value.tags.of(m1, model.state.value.timelineId))
        assertEquals(listOf(green), model.state.value.tags.of(m2, model.state.value.timelineId))
        assertEquals(listOf(red.id), model.state.value.tags.states[hex(99)]?.tags) // kept for an unloaded ID, like favorites
        assertEquals(7L, model.state.value.tags.pollCursor)

        peer.queue(tags = listOf(TagChange(m1.id, listOf(green.id, red.id), 8)))
        poll()
        assertEquals(listOf(green, red), model.state.value.tags.of(m1, model.state.value.timelineId)) // catalog order
        assertEquals(8L, model.state.value.tags.pollCursor)

        // A recall in the same page wins, and a later tag change never brings the message back.
        peer.queue(retracted = listOf(m1.id), tags = listOf(TagChange(m1.id, listOf(red.id), 9)))
        poll()
        assertTrue(model.state.value.messages.none { it.id == m1.id })
        assertNull(model.state.value.tags.states[m1.id])
        peer.queue(tags = listOf(TagChange(m1.id, listOf(red.id), 10)))
        poll()
        assertNull(model.state.value.tags.states[m1.id])
        assertEquals(listOf(5L, 5L, 7L, 8L, 9L), peer.tagCursors.take(5))
        model.disconnect()
        assertEquals(Tags(), model.state.value.tags)
    }

    @Test fun aServerBeforeTagsNeverAsksForTheStream() = runTest {
        val peer = Peer().apply { rows = listOf(text(1)); tagCursor = null; catalogResult = { throw FerryApiException(404, "not_found", "old") } }
        val model = connected(peer)
        poll()
        assertTrue(peer.tagCursors.isNotEmpty() && peer.tagCursors.all { it == null })
        assertEquals(false, model.state.value.tags.supported)
        assertNull(model.state.value.tags.catalog)
        assertEquals(ConnectionPhase.CONNECTED, model.state.value.phase)
        model.disconnect()
    }

    @Test fun anIncompleteTagStreamIsAProtocolError() = runTest {
        val peer = Peer().apply { rows = listOf(text(1)) }
        val model = connected(peer)
        peer.dropTagFields = true
        poll()
        assertEquals(ConnectionPhase.OFFLINE, model.state.value.phase)
        assertEquals("Incomplete tag stream", model.state.value.statusMessage)
        assertEquals(5L, model.state.value.tags.pollCursor)
        model.disconnect()
    }

    @Test fun catalogIsReadAfterSessionStartAndOncePerChangedRevision() = runTest {
        val first = CompletableDeferred<TagCatalog>()
        val peer = Peer().apply { rows = listOf(text(1)); catalogResult = { if (catalogReads == 1) first.await() else TagCatalog(revision, catalogTags) } }
        val model = connected(peer)
        assertEquals(1, peer.catalogReads) // The snapshot named the same revision while the first read was in flight.
        first.complete(TagCatalog(rev1, peer.catalogTags)); runCurrent()
        poll(); poll()
        assertEquals(1, peer.catalogReads)
        assertEquals(rev1, model.state.value.tags.catalog?.revision)

        peer.revision = rev2; peer.catalogTags = listOf(green, red)
        poll()
        assertEquals(2, peer.catalogReads)
        assertEquals(rev2, model.state.value.tags.catalog?.revision)
        assertEquals(listOf(green, red), model.state.value.tags.catalog?.tags)
        poll(); poll()
        assertEquals(2, peer.catalogReads)

        // A failed read is reported once; the same revision never retries on its own.
        peer.revision = "3".repeat(32); peer.catalogResult = { throw FerryApiException(503, "unavailable", "Server busy") }
        poll(); poll(); poll()
        assertEquals(3, peer.catalogReads)
        assertEquals("Could not load tags: Server busy", model.state.value.tags.error)
        assertEquals(rev2, model.state.value.tags.catalog?.revision) // the last good catalog stays shown
        model.disconnect()
    }

    @Test fun unknownTagIdsAreHiddenAndTriggerOneRead() = runTest {
        val purple = TagInfo(hex(0xa4), "Purple", TagColor.PURPLE, TagScope.ALL)
        val pink = TagInfo(hex(0xa5), "Pink", TagColor.PINK, TagScope.ALL)
        val peer = Peer().apply { rows = listOf(text(2), text(1)); catalogTags = listOf(red) }
        val model = connected(peer)
        assertEquals(1, peer.catalogReads)
        peer.queue(tags = listOf(TagChange(hex(1), listOf(red.id, purple.id), 6)))
        poll()
        val m1 = model.state.value.messages.first { it.id == hex(1) }
        assertEquals(listOf(red), model.state.value.tags.of(m1, model.state.value.timelineId)) // purple is not rendered while unknown
        assertEquals(2, peer.catalogReads)
        // The read did not list it (deleted meanwhile): another row naming it reads nothing more.
        peer.queue(tags = listOf(TagChange(hex(2), listOf(purple.id), 7)))
        poll(); poll()
        assertEquals(2, peer.catalogReads)
        peer.catalogTags = listOf(pink, red)
        peer.queue(tags = listOf(TagChange(hex(2), listOf(pink.id, purple.id), 8)))
        poll()
        assertEquals(3, peer.catalogReads)
        val m2 = model.state.value.messages.first { it.id == hex(2) }
        assertEquals(listOf(pink), model.state.value.tags.of(m2, model.state.value.timelineId))
        model.disconnect()
    }

    @Test fun messageToggleWritesOnceAndAnOlderStreamChangeCannotUndoIt() = runTest {
        val peer = Peer().apply { rows = listOf(text(1, red)) }
        val model = connected(peer)
        val m1 = model.state.value.messages.single()
        val reply = CompletableDeferred<List<TagChange>>()
        peer.writeResult = { _, _, _ -> reply.await() }
        model.toggleTag(listOf(m1), red.id, PreviewSurface.Timeline, m1.id); runCurrent()
        model.toggleTag(listOf(m1), red.id, PreviewSurface.Timeline, m1.id); runCurrent() // pending: ignored
        assertEquals(listOf(Triple(listOf(m1.id), emptyList<String>(), listOf(red.id))), peer.writes)
        assertEquals(setOf(m1.id), model.state.value.tags.pending)
        reply.complete(listOf(TagChange(m1.id, emptyList(), 12))); runCurrent()
        assertEquals(emptyList<TagInfo>(), model.state.value.tags.of(m1, model.state.value.timelineId))
        assertEquals(emptySet<String>(), model.state.value.tags.pending)
        peer.queue(tags = listOf(TagChange(m1.id, listOf(red.id), 11)))
        poll()
        assertEquals(emptyList<TagInfo>(), model.state.value.tags.of(m1, model.state.value.timelineId))

        peer.writeResult = { ids, add, _ -> ids.map { TagChange(it, add, 13) } }
        model.toggleTag(listOf(m1), green.id, PreviewSurface.Timeline, m1.id); runCurrent()
        assertEquals(Triple(listOf(m1.id), listOf(green.id), emptyList<String>()), peer.writes.last())
        assertEquals(listOf(green), model.state.value.tags.of(m1, model.state.value.timelineId))
        // Local to another timeline: never sent from this one.
        model.toggleTag(listOf(m1), blue.id, PreviewSurface.Timeline, m1.id); runCurrent()
        assertEquals(2, peer.writes.size)

        peer.writeResult = { _, _, _ -> throw FerryApiException(409, "tag_not_allowed", "no") }
        model.toggleTag(listOf(m1), red.id, PreviewSurface.Timeline, m1.id); runCurrent()
        assertEquals("Couldn't update tags: “Red tag” is no longer available in this timeline.", model.state.value.tags.errors[m1.id])
        assertEquals(listOf(green), model.state.value.tags.of(m1, model.state.value.timelineId))
        model.disconnect()
    }

    @Test fun groupToggleActsOnExactlyTheRepresentedMembers() = runTest {
        val peer = Peer().apply { rows = listOf(file(3, red), file(2), file(1, red)) }
        val model = connected(peer)
        val members = model.state.value.messages.filterIsInstance<FerryMessage.File>()
        val hidden = file(9, red) // a sibling this view doesn't show
        peer.writeResult = { ids, add, remove -> ids.map { id ->
            val now = model.state.value.tags.ids(model.state.value.messages.first { it.id == id })
            TagChange(id, (now + add - remove.toSet()).distinct(), 20L + peer.writes.size)
        } }
        // Mixed: added to the member lacking it, in one request.
        model.toggleTag(members + hidden, red.id, PreviewSurface.Timeline, "batch:b"); runCurrent()
        assertEquals(Triple(listOf(hex(2)), listOf(red.id), emptyList<String>()), peer.writes.last())
        assertTrue(members.all { red.id in model.state.value.tags.ids(it) })
        // Every member has it: removed from all of them.
        model.toggleTag(members, red.id, PreviewSurface.Timeline, "batch:b"); runCurrent()
        assertEquals(Triple(members.map { it.id }, emptyList<String>(), listOf(red.id)), peer.writes.last())
        assertTrue(members.none { red.id in model.state.value.tags.ids(it) })
        // None has it: added to all.
        model.toggleTag(members, red.id, PreviewSurface.Timeline, "batch:b"); runCurrent()
        assertEquals(Triple(members.map { it.id }, listOf(red.id), emptyList<String>()), peer.writes.last())
        assertEquals(listOf(red), model.state.value.tags.union(members, model.state.value.timelineId))
        assertEquals(3, peer.writes.size)
        // A failure is reported on the group, and nothing is retried.
        peer.writeResult = { _, _, _ -> throw FerryApiException(404, "not_found", "gone") }
        model.toggleTag(members, green.id, PreviewSurface.Timeline, "batch:b"); runCurrent()
        assertEquals("Couldn't update tags: The tag or a message is no longer available.", model.state.value.tags.errors["batch:b"])
        assertEquals(4, peer.writes.size)
        model.disconnect()
    }

    @Test fun timelineSwitchResetsMessageTagsAndDropsALateWrite() = runTest {
        val peer = Peer().apply { rows = listOf(text(1, red)) }
        val model = connected(peer)
        val m1 = model.state.value.messages.single()
        peer.queue(tags = listOf(TagChange(m1.id, listOf(green.id), 6)))
        poll()
        val reply = CompletableDeferred<List<TagChange>>()
        peer.writeResult = { _, _, _ -> reply.await() }
        model.toggleTag(listOf(m1), red.id, PreviewSurface.Timeline, m1.id); runCurrent()
        assertEquals(setOf(m1.id), model.state.value.tags.pending)
        peer.rows = listOf(text(5, blue)); peer.tagCursor = 30
        model.requestTimeline(work); runCurrent()
        assertEquals(work.id, model.state.value.timelineId)
        assertNull(model.state.value.tags.states[m1.id])
        assertEquals(emptySet<String>(), model.state.value.tags.pending)
        assertEquals(30L, model.state.value.tags.pollCursor)
        assertEquals(rev1, model.state.value.tags.catalog?.revision) // server-wide: kept
        reply.complete(listOf(TagChange(m1.id, listOf(green.id, red.id), 7))); runCurrent()
        assertNull(model.state.value.tags.states[m1.id])
        assertEquals(emptyMap<String, String>(), model.state.value.tags.errors)
        assertEquals(listOf(blue), model.state.value.tags.of(model.state.value.messages.single(), model.state.value.timelineId))
        assertEquals(30L, peer.tagCursors.last())
        model.disconnect()
    }

    @Test fun tagFilterSearchesTheTagAndDropsAHitThatLosesIt() = runTest {
        val peer = Peer().apply { rows = listOf(text(1)) }
        val model = connected(peer)
        peer.searchResult = { SearchPage(listOf(text(4, red), text(3, red)), 0) }
        model.openFilter(SearchKind.ALL, blue.id); runCurrent() // not shared with Default
        assertNull(model.state.value.search)
        model.openFilter(SearchKind.ALL, red.id); runCurrent()
        assertEquals(listOf(SearchQuery(tag = red.id)), peer.searches)
        assertEquals(true, model.state.value.search?.filter)
        assertEquals(listOf(hex(4), hex(3)), model.state.value.search?.hits?.map { it.id })
        assertEquals("Red tag", filterTitle(model.state.value.search!!.query, model.state.value))
        peer.queue(tags = listOf(TagChange(hex(3), listOf(green.id), 6), TagChange(hex(4), listOf(green.id, red.id), 7)))
        poll()
        assertEquals(listOf(hex(4)), model.state.value.search?.hits?.map { it.id })
        assertEquals(true, model.state.value.search?.changed)
        model.search(); runCurrent() // Refresh
        assertEquals(false, model.state.value.search?.changed)
        peer.queue(tags = listOf(TagChange(hex(1), listOf(red.id), 8))) // gained the tag: results are stale
        poll()
        assertEquals(true, model.state.value.search?.changed)
        assertEquals(listOf(hex(4), hex(3)), model.state.value.search?.hits?.map { it.id }) // as the server listed them
        model.openFilter(SearchKind.ALL); runCurrent()
        assertNull(model.state.value.search)
        model.openSearch(); model.updateSearch(SearchQuery("cat", SearchKind.LINK, green.id)); model.search(); runCurrent()
        assertEquals(SearchQuery("cat", SearchKind.LINK, green.id), peer.searches.last())
        model.disconnect()
    }

    @Test fun keepOnlyHereAndDeleteConfirmWithExactUsageCounts() = runTest {
        val mine = TagInfo(hex(0xa6), "Mine", TagColor.TEAL, TagScope.TIMELINE, "default", 4)
        val peer = Peer().apply { rows = listOf(text(1)); catalogTags = listOf(green, mine, red, blue) }
        val model = connected(peer)
        model.openTags(); runCurrent()
        assertEquals(2, peer.catalogReads)
        assertEquals(listOf("default", work.id), model.state.value.timelines.map { it.id })
        val catalog = model.state.value.tags.catalog!!
        assertEquals(listOf(green, red), catalog.shared); assertEquals(listOf(mine), catalog.localTo("default"))

        // Sharing off for a shared tag: counts the messages outside this timeline, and always asks.
        peer.usageResult = { TagUsage(5, mapOf("default" to 3L, work.id to 2L)) }
        model.openTagEditor(red)
        assertEquals(true, model.state.value.tagsPanel?.editor?.draft?.shared)
        model.updateTagDraft(TagDraft.of(red).copy(shared = false))
        model.saveTag(); runCurrent()
        val keep = model.state.value.tagsPanel?.confirm as TagConfirm.KeepHere
        assertEquals(2L, keep.count); assertEquals(rev1, keep.revision); assertEquals("default", keep.timeline.id)
        assertEquals("“Red tag” will belong only to “Default”. It will be removed from 2 messages in other timelines. The messages stay." to "Keep only here",
            tagConfirmText(keep))
        assertTrue(peer.updates.isEmpty())
        model.cancelTagConfirm() // Cancel changes nothing and keeps the form.
        assertTrue(peer.updates.isEmpty())
        assertEquals(false, model.state.value.tagsPanel?.editor?.draft?.shared)
        model.saveTag(); runCurrent(); model.confirmTagChange(); runCurrent()
        assertEquals(listOf(TagWrite(red.id, TagDraft("Red tag", TagColor.RED, shared = false), "default", rev1)), peer.updates)
        assertEquals("Saved “Red tag”. Removed from 2 messages.", model.state.value.tagsPanel?.notice)
        assertNull(model.state.value.tagsPanel?.editor)
        assertEquals(3, peer.catalogReads)

        // Nothing tagged elsewhere: still asked, with the zero wording.
        peer.usageResult = { TagUsage(3, mapOf("default" to 3L)) }
        model.openTagEditor(green); model.updateTagDraft(TagDraft.of(green).copy(shared = false)); model.saveTag(); runCurrent()
        val none = model.state.value.tagsPanel?.confirm as TagConfirm.KeepHere
        assertEquals("“Green” will belong only to “Default”. No messages in other timelines use it." to "Keep only here", tagConfirmText(none))
        model.cancelTagConfirm(); model.closeTagEditor()
        assertEquals(1, peer.updates.size)

        // Sharing on for a local tag: nothing is removed, so nothing is asked.
        model.openTagEditor(mine)
        assertEquals(false, model.state.value.tagsPanel?.editor?.draft?.shared)
        model.updateTagDraft(TagDraft.of(mine).copy(shared = true)); model.saveTag(); runCurrent()
        assertNull(model.state.value.tagsPanel?.confirm)
        assertEquals(TagWrite(mine.id, TagDraft("Mine", TagColor.TEAL, shared = true), "default", rev1), peer.updates.last())

        // A new tag is shared by default; unchecked, it belongs to the open timeline.
        model.openTagEditor(null)
        assertEquals(TagDraft(), model.state.value.tagsPanel?.editor?.draft); assertTrue(TagDraft().shared)
        model.updateTagDraft(TagDraft("Fresh", TagColor.ORANGE, shared = false)); model.saveTag(); runCurrent()
        assertEquals(listOf(TagDraft("Fresh", TagColor.ORANGE, shared = false) to "default"), peer.creates)
        assertEquals("Added “Fresh”.", model.state.value.tagsPanel?.notice)

        // A tag local to another timeline is not managed here.
        model.openTagEditor(blue)
        assertNull(model.state.value.tagsPanel?.editor)

        // Delete: the exact total first; Cancel sends nothing. Shared tags say "in all timelines".
        peer.usageResult = { TagUsage(1, mapOf("default" to 1L)) }
        model.requestDeleteTag(green); runCurrent()
        val delete = model.state.value.tagsPanel?.confirm as TagConfirm.Delete
        assertEquals(TagConfirm.Delete(green, rev1, 1), delete)
        assertEquals("Delete tag “Green”? It will be removed from 1 message, in all timelines. The messages stay." to "Delete tag", tagConfirmText(delete))
        model.cancelTagConfirm()
        assertTrue(peer.deletes.isEmpty())
        model.requestDeleteTag(green); runCurrent(); model.confirmTagChange(); runCurrent()
        assertEquals(listOf(green.id to rev1), peer.deletes)
        assertEquals("Deleted “Green”. Removed from 1 message.", model.state.value.tagsPanel?.notice)
        peer.usageResult = { TagUsage(4, mapOf("default" to 4L)) }
        model.requestDeleteTag(mine); runCurrent()
        assertEquals("Delete tag “Mine”? It will be removed from 4 messages. The messages stay." to "Delete tag",
            tagConfirmText(model.state.value.tagsPanel!!.confirm!!))
        model.requestDeleteTag(blue); runCurrent() // another timeline's: ignored
        model.closeTags()
        assertNull(model.state.value.tagsPanel)
        model.disconnect()
    }

    @Test fun copyTagsCopiesThisTimelinesOwnTagsToAnotherTimeline() = runTest {
        val mine = TagInfo(hex(0xa6), "Mine", TagColor.TEAL, TagScope.TIMELINE, "default", 4)
        val ours = TagInfo(hex(0xa7), "Ours", TagColor.YELLOW, TagScope.TIMELINE, "default", 0)
        val peer = Peer().apply { rows = listOf(text(1)); catalogTags = listOf(green, mine, ours, red, blue) }
        val model = connected(peer)
        model.openTags(); runCurrent()
        model.openTagCopy()
        val copy = model.state.value.tagsPanel?.copying!!
        assertEquals(TagCopy("default", rev1, target = null, selected = setOf(mine.id, ours.id)), copy) // all checked
        model.copyTags(); runCurrent() // no target yet
        assertTrue(peer.copies.isEmpty())
        model.updateTagCopy(work.id, copy.selected - ours.id)
        peer.copyResult = { _, to, ids -> TagCopyResult(ids.map { TagInfo(hex(0xc0 + it.takeLast(1).toInt(16)), "Mine", TagColor.TEAL, TagScope.TIMELINE, to) }, emptyList()) }
        model.copyTags(); runCurrent()
        assertEquals(listOf(Triple("default", work.id, listOf(mine.id)) to rev1), peer.copies)
        assertEquals("Copied 1 tag to “Work”.", model.state.value.tagsPanel?.notice)
        assertNull(model.state.value.tagsPanel?.copying)
        assertEquals(3, peer.catalogReads)

        peer.copyResult = { _, to, _ -> TagCopyResult(listOf(TagInfo(hex(0xc9), "Ours", TagColor.YELLOW, TagScope.TIMELINE, to)), listOf(mine.id to "Mine")) }
        model.openTagCopy(); model.updateTagCopy(work.id, setOf(mine.id, ours.id)); model.copyTags(); runCurrent()
        assertEquals(listOf(mine.id, ours.id), peer.copies.last().first.third) // catalog order
        assertEquals("Copied 1 tag to “Work”. Skipped 1 already there.", model.state.value.tagsPanel?.notice)

        // A stale catalog closes the dialog with the reason, rereads, and never retries.
        peer.copyResult = { _, _, _ -> throw FerryApiException(409, "tags_changed", "changed") }
        model.openTagCopy(); model.updateTagCopy(work.id, setOf(mine.id)); model.copyTags(); runCurrent()
        assertEquals(3, peer.copies.size)
        assertNull(model.state.value.tagsPanel?.copying)
        assertEquals("Tags were changed on another device. Review the current tags and try again.", model.state.value.tagsPanel?.error)
        assertEquals(5, peer.catalogReads)
        // A removed target keeps the dialog open with the reason.
        peer.copyResult = { _, _, _ -> throw FerryApiException(404, "timeline_not_found", "gone") }
        model.openTagCopy(); model.updateTagCopy(work.id, setOf(mine.id)); model.copyTags(); runCurrent()
        assertEquals("That timeline no longer exists. Review the list.", model.state.value.tagsPanel?.copying?.error)
        model.closeTagCopy()
        assertNull(model.state.value.tagsPanel?.copying)

        // Without tags of its own, the timeline has nothing to copy.
        peer.catalogTags = listOf(green, red, blue); peer.revision = rev2
        model.refreshTags(); runCurrent()
        model.openTagCopy()
        assertNull(model.state.value.tagsPanel?.copying)
        model.disconnect()
    }

    @Test fun timelineSwitchShowsTheNewTimelinesTagsAndDropsAnOpenForm() = runTest {
        val peer = Peer().apply { rows = listOf(text(1, blue, red)) }
        val model = connected(peer)
        val m1 = model.state.value.messages.single()
        assertEquals(listOf(red), model.state.value.tags.of(m1, "default")) // Work's own tag is never shown in Default
        assertEquals(listOf(red, blue), model.state.value.tags.of(m1, work.id))
        model.openTags(); runCurrent()
        val reply = CompletableDeferred<TagUsage>()
        peer.usageResult = { reply.await() }
        model.openTagEditor(red); model.updateTagDraft(TagDraft.of(red).copy(shared = false)); model.saveTag(); runCurrent()
        assertEquals(true, model.state.value.tagsPanel?.busy)
        peer.rows = listOf(text(5))
        model.requestTimeline(work); runCurrent()
        assertEquals(TagsPanel(), model.state.value.tagsPanel) // still open, now for Work, with nothing left of Default's form
        reply.complete(TagUsage(1, mapOf("default" to 1L))); runCurrent()
        assertEquals(TagsPanel(), model.state.value.tagsPanel)
        assertEquals(listOf(blue), model.state.value.tags.catalog?.localTo(work.id))
        model.openTagEditor(blue)
        assertEquals(blue, model.state.value.tagsPanel?.editor?.target)
        assertTrue(peer.updates.isEmpty())
        model.disconnect()
    }

    @Test fun staleRevisionReloadsWithAMessageAndNeverRetries() = runTest {
        val peer = Peer().apply { rows = listOf(text(1)) }
        val model = connected(peer)
        model.openTags(); runCurrent()
        val reads = peer.catalogReads
        peer.updateResult = { _, _, _ -> throw FerryApiException(409, "tags_changed", "changed") }
        model.openTagEditor(green)
        model.updateTagDraft(TagDraft.of(green).copy(name = "Lime"))
        model.saveTag(); runCurrent()
        assertEquals(1, peer.updates.size)
        assertEquals("Tags were changed on another device. Review the current tags and try again.", model.state.value.tagsPanel?.error)
        assertNull(model.state.value.tagsPanel?.editor)
        assertEquals(reads + 1, peer.catalogReads)
        // A taken name keeps the form open with the reason.
        peer.updateResult = { _, _, _ -> throw FerryApiException(409, "tag_name_taken", "taken") }
        model.openTagEditor(green); model.updateTagDraft(TagDraft.of(green).copy(name = "Lime")); model.saveTag(); runCurrent()
        assertEquals("A tag with this name already exists here or in another timeline.", model.state.value.tagsPanel?.editor?.error)
        // Checked locally first: no request for a name the catalog already lists.
        model.updateTagDraft(TagDraft.of(green).copy(name = "red TAG")); model.saveTag(); runCurrent()
        assertEquals("A tag named “Red tag” already exists.", model.state.value.tagsPanel?.editor?.error)
        // A shared name must be unique everywhere, including another timeline's own tags.
        model.updateTagDraft(TagDraft.of(green).copy(name = "work only")); model.saveTag(); runCurrent()
        assertEquals("A tag named “Work only” already exists in another timeline.", model.state.value.tagsPanel?.editor?.error)
        assertEquals(2, peer.updates.size)
        model.disconnect()
    }

    // ---- Fixtures --------------------------------------------------------------------------------

    private fun TestScope.poll() { advanceTimeBy(2_000); runCurrent() }

    private fun TestScope.connected(peer: Peer): FerryViewModel {
        val model = FerryViewModel(peer, Credentials(), Settings(), NoContent, "Android", this, StandardTestDispatcher(testScheduler),
            elapsedMillis = { testScheduler.currentTime })
        model.updateServerAddress("http://10.0.0.2:42817")
        model.connect()
        runCurrent()
        assertEquals(ConnectionPhase.CONNECTED, model.state.value.phase)
        return model
    }

    /** Serves SPEC section 3 exactly as a fake: catalog, history high-water marks, the forward tag stream and writes. */
    private inner class Peer : FerryService {
        var rows: List<FerryMessage> = emptyList()
        var tagCursor: Long? = 5
        var revision = rev1
        var catalogTags = listOf(green, red, blue)
        var catalogReads = 0
        var catalogResult: suspend () -> TagCatalog = { TagCatalog(revision, catalogTags) }
        val tagCursors = mutableListOf<Long?>()
        var dropTagFields = false
        private val pages = ArrayDeque<(Long, Long) -> MessagesPage>()
        val writes = mutableListOf<Triple<List<String>, List<String>, List<String>>>()
        var writeResult: suspend (List<String>, List<String>, List<String>) -> List<TagChange> = { _, _, _ -> error("unexpected tag write") }
        var usageResult: suspend () -> TagUsage = { error("unexpected usage") }
        val updates = mutableListOf<TagWrite>()
        var updateResult: suspend (TagInfo, TagDraft, String) -> TagUpdate = { tag, draft, timeline ->
            TagUpdate(tag.copy(name = draft.trimmed, color = draft.color, scope = if (draft.shared) TagScope.ALL else TagScope.TIMELINE,
                timeline = timeline.takeUnless { draft.shared }), if (draft.unshares(tag)) usageResult().outside(timeline) else 0L)
        }
        val creates = mutableListOf<Pair<TagDraft, String>>()
        val copies = mutableListOf<Pair<Triple<String, String, List<String>>, String>>()
        var copyResult: suspend (String, String, List<String>) -> TagCopyResult = { _, _, _ -> error("unexpected copy") }
        val deletes = mutableListOf<Pair<String, String>>()
        val searches = mutableListOf<SearchQuery>()
        var searchResult: suspend () -> SearchPage = { error("unexpected search") }

        fun queue(tags: List<TagChange> = emptyList(), retracted: List<String> = emptyList()) {
            pages += { after, retraction -> MessagesPage(emptyList(), after, retracted, retraction + retracted.size, tagChanges = tags) }
        }

        override suspend fun tags(endpoint: ServerEndpoint, token: String): TagCatalog { catalogReads++; return catalogResult() }
        override suspend fun tagUsage(endpoint: ServerEndpoint, token: String, id: String) = usageResult()
        override suspend fun updateTag(endpoint: ServerEndpoint, token: String, tag: TagInfo, draft: TagDraft, timeline: String, expectedRevision: String): TagUpdate {
            updates += TagWrite(tag.id, draft, timeline, expectedRevision); return updateResult(tag, draft, timeline)
        }
        override suspend fun createTag(endpoint: ServerEndpoint, token: String, draft: TagDraft, timeline: String): TagInfo {
            creates += draft to timeline
            return TagInfo(hex(0xe0 + creates.size), draft.trimmed, draft.color, if (draft.shared) TagScope.ALL else TagScope.TIMELINE, timeline.takeUnless { draft.shared })
        }
        override suspend fun copyTags(endpoint: ServerEndpoint, token: String, from: String, to: String, ids: List<String>, expectedRevision: String): TagCopyResult {
            copies += Triple(from, to, ids) to expectedRevision; return copyResult(from, to, ids)
        }
        override suspend fun deleteTag(endpoint: ServerEndpoint, token: String, id: String, expectedRevision: String): Long {
            deletes += id to expectedRevision; return usageResult().total
        }
        override suspend fun setMessageTags(endpoint: ServerEndpoint, token: String, ids: List<String>, add: List<String>, remove: List<String>): List<TagChange> {
            writes += Triple(ids, add, remove); return writeResult(ids, add, remove)
        }
        override suspend fun timelines(endpoint: ServerEndpoint, token: String) = listOf(TimelineInfo("default", "Default"), work)
        override suspend fun join(endpoint: ServerEndpoint, deviceName: String, password: String) = AccessClaim(me, "token")
        override suspend fun history(endpoint: ServerEndpoint, token: String, kind: History, before: Long): HistoryPage {
            val listed = if (kind == History.TIMELINE) rows else emptyList()
            return HistoryPage(SearchPage(listed, 0L), rows.maxOfOrNull { it.sequence } ?: 0L, 0L, 0L, 0L, tagCursor, tagCursor?.let { revision })
        }
        override suspend fun messages(endpoint: ServerEndpoint, token: String, after: Long, afterRetraction: Long, afterEdit: Long, afterFavorite: Long?, afterTag: Long?): MessagesPage {
            tagCursors += afterTag
            val page = pages.removeFirstOrNull()?.invoke(after, afterRetraction) ?: MessagesPage(emptyList(), after, nextRetractionCursor = afterRetraction)
            if (afterTag == null || dropTagFields) return page.copy(nextEditCursor = afterEdit, nextFavoriteCursor = afterFavorite, tagChanges = emptyList())
            return page.copy(nextEditCursor = afterEdit, nextFavoriteCursor = afterFavorite,
                nextTagCursor = maxOf(afterTag, page.tagChanges.maxOfOrNull { it.sequence } ?: 0L), tagsRevision = revision)
        }
        override suspend fun search(endpoint: ServerEndpoint, token: String, query: SearchQuery, before: Long): SearchPage {
            searches += query; return searchResult()
        }
        override suspend fun access(endpoint: ServerEndpoint, token: String, newPassword: String?): Boolean = error("unexpected")
        override suspend fun session(endpoint: ServerEndpoint, token: String): FerryDevice = error("unexpected")
        override suspend fun serverStorage(endpoint: ServerEndpoint, token: String): ServerStorage = error("unexpected")
        override suspend fun liveMessage(endpoint: ServerEndpoint, token: String, id: String, sequence: Long, afterRetraction: Long): FerryMessage? = error("unexpected")
        override suspend fun linkPreview(endpoint: ServerEndpoint, token: String, id: String, url: String): LinkPreview = error("unexpected")
        override suspend fun setFavorite(endpoint: ServerEndpoint, token: String, id: String, favorite: Boolean): FavoriteChange = error("unexpected")
        override suspend fun editText(endpoint: ServerEndpoint, token: String, id: String, text: String, expectedEditSequence: Long): FerryMessage.Text = error("unexpected")
        override suspend fun retract(endpoint: ServerEndpoint, token: String, id: String) = error("unexpected")
        override suspend fun sendText(endpoint: ServerEndpoint, token: String, text: String): FerryMessage = error("unexpected")
        override suspend fun sendFile(endpoint: ServerEndpoint, token: String, file: SelectedContent, batchId: String?): FerryMessage = error("unexpected")
        override suspend fun download(endpoint: ServerEndpoint, token: String, file: FerryFile, destinationUri: String, onProgress: (Long) -> Unit) = error("unexpected")
        override suspend fun playbackUrl(endpoint: ServerEndpoint, token: String, message: FerryMessage.File): String = error("unexpected")
        override suspend fun attachment(endpoint: ServerEndpoint, token: String, file: FerryFile): ByteArray = error("unexpected")
    }

    private data class TagWrite(val id: String, val draft: TagDraft, val timeline: String, val revision: String)

    private class Credentials : CredentialStore {
        val values = mutableMapOf<String, String>()
        override fun token(origin: String) = values[origin]
        override fun save(origin: String, token: String) { values[origin] = token }
        override fun remove(origin: String) { values.remove(origin) }
    }

    private class Settings(
        override var origin: String? = null,
        override var deviceName: String? = null,
        override var display: DisplayOptions = DisplayOptions(),
    ) : SettingsStore {
        override fun read(): String? = null
        override fun replace(record: String?) = Unit
    }

    private object NoContent : ContentStore {
        override suspend fun describe(uri: String) = SelectedContent(uri, "file", "application/octet-stream", 0)
        override fun open(uri: String) = ByteArrayInputStream(ByteArray(0))
        override fun create(uri: String) = ByteArrayOutputStream()
        override fun delete(uri: String) = true
    }

    private class Connection(private val status: Int, body: String) : HttpURLConnection(URL("http://127.0.0.1")) {
        private val bytes = body.toByteArray()
        val sent = ByteArrayOutputStream()
        var requested = ""
        // The JVM's base class refuses PATCH; Android's connection accepts it, as Ferry's rename already relies on.
        override fun setRequestMethod(value: String) { method = value }
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getResponseCode() = status
        override fun getContentType() = "application/json"
        override fun getInputStream(): java.io.InputStream = ByteArrayInputStream(bytes)
        override fun getErrorStream() = if (status in 200..299) null else ByteArrayInputStream(bytes)
        override fun getOutputStream(): java.io.OutputStream = sent
    }
}
