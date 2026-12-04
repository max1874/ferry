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
class NativeTagsContractTest {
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
        assertEquals(11L, client.taggedMessages(endpoint, "device", 5, 4, 3, afterFavorite = 8, afterTag = 11).nextTagCursor)
        assertEquals("http://ferry.local/api/v1/timelines/${work.id}/messages?live_only=1&after=5&after_retraction=4&after_edit=3&after_favorite=8&after_tag=11&limit=2",
            sent.last().requested)
    }

    @Test fun olderSnapshotCannotUndoAnAcknowledgedTagChange() {
        val row = text(1, red)
        val catalog = TagCatalog(rev1, listOf(green, red, blue))
        val read = Tags(catalog = catalog, pollCursor = 5).seed(listOf(row), 5)
        val acknowledged = read.apply(listOf(TagChange(row.id, listOf(green.id), 8)))
        assertEquals(listOf(green.id), acknowledged.seed(listOf(row), 6).ids(row))
        assertEquals(listOf(green), acknowledged.of(row, "default"))
        assertEquals(emptyMap<String, TagChange>(), acknowledged.remove(row.id).states)
        assertEquals(catalog, acknowledged.forTimeline().catalog)
        assertNull(acknowledged.forTimeline().pollCursor)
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
