package com.max1874.ferry

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FerryClientTest {
    private val id = "0123456789abcdef0123456789abcdef"

    @Test fun joinUsesAndroidIdentityAndExactJsonContract() {
        val token = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQ"
        val response = """{"device":{"id":"$id","name":"Pixel","kind":"android","created_at":"2026-08-30T10:00:00Z"},"token":"$token"}"""
        val connection = FakeConnection(200, response.toByteArray(), "application/json")
        val client = FerryClient(MemoryContentStore(), openConnection = { connection })

        val claim = runBlocking {
            client.join(ServerEndpoint.parse("http://10.0.0.2:42817"), "Pixel", "secret")
        }

        assertEquals("POST", connection.requestMethod)
        assertEquals(false, connection.instanceFollowRedirects)
        assertEquals("android", connection.getRequestProperty("X-Ferry-Device-Kind"))
        val body = JSONObject(connection.sent.toString(Charsets.UTF_8))
        assertEquals(setOf("device_name", "password"), body.keys().asSequence().toSet())
        assertEquals("Pixel", body.getString("device_name"))
        assertEquals("secret", body.getString("password"))
        assertEquals(DeviceKind.ANDROID, claim.device.kind)
        assertEquals(token, claim.token)
    }

    @Test fun editPutsExactDraftAndExpectedVersionWithDeviceAuthentication() = runBlocking {
        val response = """{"id":"$id","sequence":2,"sender_name":"Mac","sender_kind":"mac","created_at":"2026-08-30T10:00:00Z","kind":"text","text":" draft ","edit_sequence":9,"edited_by":"Pixel"}"""
        val connection = FakeConnection(200, response.toByteArray(), "application/json")
        var requested = ""
        val client = FerryClient(MemoryContentStore(), openConnection = { requested = it.toString(); connection })
        val result = client.editText(ServerEndpoint.parse("http://10.0.0.2:42817"), "device-token", id, " draft ", 3L)
        assertEquals("http://10.0.0.2:42817/api/v1/messages/$id/text", requested)
        assertEquals("PUT", connection.requestMethod)
        assertEquals("Bearer device-token", connection.getRequestProperty("Authorization"))
        val body = JSONObject(connection.sent.toString(Charsets.UTF_8))
        assertEquals(setOf("text", "expected_edit_sequence"), body.keys().asSequence().toSet())
        assertEquals(" draft ", body.getString("text"))
        assertEquals(3L, body.getLong("expected_edit_sequence"))
        assertEquals(9L, result.editSequence)
        assertEquals("Pixel", result.editedBy)
    }

    @Test fun searchEncodesLiteralTermsAndTypesAndDecodesNormalMessagesNewestFirst() = runBlocking {
        val second = "0".repeat(32)
        val text = """{"id":"$id","sequence":9,"kind":"text","sender_name":"Mac","sender_kind":"mac","created_at":"2026-08-30T10:00:00Z","text":"a URL"}"""
        val file = """{"id":"$second","sequence":3,"kind":"file","sender_name":"Pixel","sender_kind":"android","created_at":"2026-08-30T10:00:00Z","file":{"name":"100%.txt","media_type":"text/plain","size":0,"download_url":"/api/v1/files/$second"}}"""
        val body = """{"messages":[$text,$file],"has_more":true,"next_before":3,"favorite_changes":[{"id":"$second","favorite":true,"sequence":11}]}"""
        val connection = FakeConnection(200, body.toByteArray(), "application/json")
        val endpoint = ServerEndpoint.parse("http://ferry.local")
        var url = ""
        val client = FerryClient(MemoryContentStore(), openConnection = { url = it.toString(); connection })
        val page = client.search(endpoint, "device-token", SearchQuery(" α &+%?# "), 0)
        assertEquals("http://ferry.local/api/v1/search?q=%CE%B1%20%26%2B%25%3F%23&kind=all&before=0&limit=50", url)
        assertEquals("GET", connection.requestMethod); assertEquals("Bearer device-token", connection.getRequestProperty("Authorization"))
        assertEquals(listOf(id, second), page.messages.map { it.id }); assertEquals(3L, page.nextBefore)
        assertEquals("100%.txt", (page.messages.last() as FerryMessage.File).file.name)
        assertEquals(setOf(FavoriteChange(second, true, 11), FavoriteChange(id, false, 0)), page.favoriteChanges.toSet())
        listOf(SearchKind.MEDIA, SearchKind.GIF, SearchKind.LINK, SearchKind.VOICE, SearchKind.MUSIC, SearchKind.DOCUMENT).forEach { kind ->
            assertEquals("q=&kind=${kind.wire}&before=3&limit=50", SearchQuery(kind = kind).parameters(3))
        }
        assertTrue(SearchQuery("  ").validation != null); assertTrue(SearchQuery("\uD800").validation != null)
        assertEquals(null, SearchQuery("😀".repeat(64)).validation); assertTrue(SearchQuery("😀".repeat(65)).validation != null)
        for ((invalid, before) in listOf(body to 9L, body.replace("$text,$file", "$file,$text") to 0L,
            body.replace("$text,$file", "$text,$file,$file") to 0L, body.replace("true", "false") to 0L,
            body.replace("true", "\"true\"") to 0L, body.replace("next_before\":3", "next_before\":1") to 0L,
            """{"messages":[],"has_more":true,"next_before":0}""" to 0L)) {
            assertTrue(runCatching { FerryJson.searchPage(invalid.toByteArray(), before) }.exceptionOrNull() is FerryProtocolException)
        }
        assertEquals(SearchPage(emptyList(), 0), FerryJson.searchPage("""{"messages":[],"favorite_changes":[],"has_more":false,"next_before":0}""".toByteArray(), 0))
        assertTrue(runCatching { FerryJson.searchPage("""{"messages":[],"has_more":false,"next_before":0}""".toByteArray(), 0) }.exceptionOrNull() is PagingUnavailable)
    }

    @Test fun replyToParsesAndTheSendBodyNamesTheOriginal() {
        val id = "0123456789abcdef0123456789abcdef"
        val base = """{"id":"$id","sequence":5,"sender_name":"Phone","sender_kind":"android","created_at":"2026-08-30T10:00:00Z","kind":"text","text":"re""""
        val live = FerryJson.message(("$base," + "\"reply_to\":{\"id\":\"$id\",\"available\":true,\"sequence\":2,\"kind\":\"file\",\"sender_name\":\"Mac\",\"file\":{\"name\":\"a.png\",\"media_type\":\"image/png\"}}}").toByteArray()) as FerryMessage.Text
        val ref = live.replyTo!!
        assertTrue(ref.live); assertEquals("Mac", ref.sender); assertEquals("a.png · image/png", ref.excerpt); assertEquals(2L, ref.sequence)
        val gone = FerryJson.message("$base,\"reply_to\":{\"id\":\"$id\",\"available\":false}}".toByteArray()) as FerryMessage.Text
        assertEquals(ReplyRef(id, false), gone.replyTo); assertTrue(!gone.replyTo!!.live)
        assertNull((FerryJson.message("$base}".toByteArray()) as FerryMessage.Text).replyTo)
        assertTrue(runCatching { FerryJson.message("$base,\"reply_to\":{\"id\":\"x\",\"available\":true}}".toByteArray()) }.isFailure)
        val sent = org.json.JSONObject(String(FerryJson.textBody("hi", replyTo = id)))
        assertEquals(id, sent.getString("reply_to")); assertEquals("hi", sent.getString("text")); assertEquals(2, sent.length())
        assertTrue(!org.json.JSONObject(String(FerryJson.textBody("hi"))).has("reply_to"))
        val body = org.json.JSONObject(String(IntegrationJson.interactionBody(id, "r", "prompt", "hi", null, emptyList(), id)))
        assertEquals(id, body.getString("reply_to"))
    }

    @Test fun groupReplyParsesItsCountAndTheSendBodiesFlagTheWholeSend() {
        val id = "0123456789abcdef0123456789abcdef"
        val base = """{"id":"$id","sequence":5,"sender_name":"Phone","sender_kind":"android","created_at":"2026-08-30T10:00:00Z","kind":"text","text":"re""""
        fun ref(count: String) = (FerryJson.message(("$base,\"reply_to\":{\"id\":\"$id\",\"available\":true,\"sequence\":2,\"kind\":\"file\"," +
            "\"sender_name\":\"Mac\",\"file\":{\"name\":\"a.png\",\"media_type\":\"image/png\"},\"group_count\":$count}}").toByteArray()) as FerryMessage.Text).replyTo!!
        val three = ref("3")
        assertTrue(three.live); assertTrue(three.group); assertEquals("3 files · a.png", three.excerpt)
        assertTrue(!ref("1").live) // The group no longer exists: "Original message unavailable", as a recalled original.
        assertTrue(!ref("\"x\"").live)
        val sent = org.json.JSONObject(String(FerryJson.textBody("hi", replyTo = id, replyGroup = true)))
        assertEquals(id, sent.getString("reply_to")); assertTrue(sent.getBoolean("reply_to_group"))
        assertTrue(!org.json.JSONObject(String(FerryJson.textBody("hi", replyTo = id))).has("reply_to_group"))
        val prompt = org.json.JSONObject(String(IntegrationJson.interactionBody(id, "r", "prompt", "hi", null, emptyList(), id, replyGroup = true)))
        assertTrue(prompt.getBoolean("reply_to_group"))
    }

    @Test fun senderFieldsParseLenientlyAndRunsGroupConsecutiveSenders() {
        val a = "0123456789abcdef0123456789abcdef"; val b = "fedcba9876543210fedcba9876543210"
        fun msg(id: String, seq: Int, extra: String) = FerryJson.message(
            ("{\"id\":\"$id\",\"sequence\":$seq,\"sender_name\":\"Phone\",\"sender_kind\":\"android\",\"created_at\":\"2026-08-30T10:00:00Z\",\"kind\":\"text\",\"text\":\"t\"$extra}").toByteArray())
        val withProfile = msg(a, 1, ",\"sender_id\":\"$b\",\"sender_photo\":\"0123456789abcdef\",\"sender_display_name\":\" Ana \"")
        assertEquals(SenderProfile(b, "0123456789abcdef", "Ana"), withProfile.profile)
        assertNull(msg(a, 1, ",\"sender_id\":\"nope\"").profile) // malformed: ignored, not fatal
        assertEquals(SenderProfile(b), msg(a, 1, ",\"sender_id\":\"$b\",\"sender_photo\":\"bad\",\"sender_display_name\":\"  \"").profile)
        assertNull(msg(a, 1, ",\"sender_id\":\"$b\",\"agent\":true").profile) // connector results have no device
        val devices = FerryJson.devices(("{\"devices\":[{\"id\":\"$b\",\"name\":\"Mac\",\"kind\":\"browser\",\"created_at\":\"2026-08-30T10:00:00Z\"," +
            "\"photo\":\"0123456789abcdef\",\"display_name\":\"Ana\"}]}").toByteArray())
        assertEquals("Ana", devices.single().displayName); assertEquals("0123456789abcdef", devices.single().photo)

        fun t(n: Int, device: String?, name: String = "Phone", agent: Boolean = false, mine: Boolean = false) = FerryMessage.Text("m$n", n.toLong(), name,
            DeviceKind.ANDROID, "2026-08-30T10:00:00Z", "x", isCurrentDevice = mine, agent = agent, profile = device?.let { SenderProfile(it, null, null) })
        val rows = listOf(t(1, a), t(2, a), t(3, b, mine = true), t(4, null, "Agent", agent = true), t(5, null, "Agent", agent = true), t(6, null), t(7, null), t(8, a))
            .map { TimelineEntry.Item(it) }
        val latest = mapOf(a to SenderSeen("00000000000000cc", "Ana"))
        val starts = senderRunStarts(rows, latest)
        assertEquals(setOf("m1", "m3", "m4", "m6", "m8"), starts.keys)
        assertEquals(SenderMark(a, "00000000000000cc", "Ana", agent = false, mine = false), starts["m1"])
        assertEquals("Phone", starts["m3"]?.name); assertTrue(starts["m3"]!!.mine); assertEquals("P", starts["m3"]?.initial)
        assertTrue(starts["m4"]!!.agent)
        // Paged in at the top, appended at the bottom or recalled from the middle: recomputed from the list.
        assertEquals(setOf("m0", "m3", "m4", "m6", "m8"), senderRunStarts(listOf(TimelineEntry.Item(t(0, a))) + rows, latest).keys)
        assertEquals(setOf("m1", "m3", "m4", "m6", "m8"), senderRunStarts(rows + TimelineEntry.Item(t(9, a)), latest).keys)
        assertEquals(setOf("m1", "m4", "m6", "m8"), senderRunStarts(rows.filterNot { it.key == "m3" }, latest).keys)
        assertEquals(setOf("m1", "m3", "m4", "m8"), senderRunStarts(rows.filterNot { it.key == "m6" || it.key == "m7" }, latest).keys)
        assertEquals(setOf("m1", "m3", "m4", "m6"), senderRunStarts(rows.dropLast(1) + TimelineEntry.Item(t(8, null)), latest).keys)
        // The newest read wins.
        assertEquals(SenderSeen("00000000000000dd", null), latest.note(listOf(t(10, a).copy(profile = SenderProfile(a, "00000000000000dd"))))[a])
    }

    @Test fun progressParsesStrictlyAndSettlesIntoActivity() {
        val e = "e".repeat(32); val a = "a".repeat(32); val m = "b".repeat(32)
        val view = AgentProgressJson.view(("{\"epoch\":\"$e\",\"revision\":7,\"turns\":[{\"source\":\"$a\",\"state\":\"working\",\"sequence\":2,\"blocks\":[" +
            "{\"type\":\"thinking\",\"text\":\"t\"},{\"type\":\"tool\",\"name\":\"bash\",\"input\":\"ls\\n  -la\",\"status\":\"running\"}," +
            "{\"type\":\"tool\",\"name\":\"read\",\"input\":\"\",\"output\":\"\",\"status\":\"done\"}]}]}").toByteArray())
        assertEquals(7L, view.revision)
        val blocks = view.turns.single().blocks
        assertEquals("ls -la", (blocks[1] as ProgressBlock.Tool).line)
        assertNull((blocks[1] as ProgressBlock.Tool).output); assertEquals("", (blocks[2] as ProgressBlock.Tool).output)
        assertEquals(240, ProgressBlock.Tool("x", "y".repeat(500), null, "done").line.length)
        for (bad in listOf("{\"epoch\":\"x\",\"revision\":1,\"turns\":[]}",
            "{\"epoch\":\"$e\",\"revision\":-1,\"turns\":[]}",
            "{\"epoch\":\"$e\",\"revision\":1,\"turns\":[{\"source\":\"$a\",\"state\":\"working\",\"message_id\":\"$m\",\"sequence\":1,\"blocks\":[]}]}",
            "{\"epoch\":\"$e\",\"revision\":1,\"turns\":[{\"source\":\"$a\",\"state\":\"completed\",\"sequence\":1,\"blocks\":[]}]}",
            "{\"epoch\":\"$e\",\"revision\":1,\"turns\":[{\"source\":\"$a\",\"state\":\"working\",\"sequence\":1,\"blocks\":[{\"type\":\"tool\",\"name\":\"\",\"input\":\"\",\"status\":\"done\"}]}]}",
            "{\"epoch\":\"$e\",\"revision\":1,\"turns\":[{\"source\":\"$a\",\"state\":\"working\",\"sequence\":1,\"blocks\":[{\"type\":\"tool\",\"name\":\"n\",\"input\":\"\",\"status\":\"lost\"}]}]}",
            "not json")) {
            assertTrue(bad, runCatching { AgentProgressJson.view(bad.toByteArray()) }.exceptionOrNull() is FerryProtocolException)
        }
        // The reply shows the final prose; the Activity keeps the work before it.
        val tool = ProgressBlock.Tool("bash", "", null, "done")
        assertNull(agentActivity(listOf(ProgressBlock.Prose("answer"))))
        assertEquals(AgentActivity(listOf(tool, tool), "Activity · 2 tools"), agentActivity(listOf(tool, tool, ProgressBlock.Prose("answer"))))
        assertEquals("Activity · Thinking", agentActivity(listOf(ProgressBlock.Thinking("t"), ProgressBlock.Prose("a")))?.label)
        assertEquals("Activity · Notes", agentActivity(listOf(ProgressBlock.Prose("a"), ProgressBlock.Prose("b")))?.label)
        var progress = AgentProgress()
        for (i in 1..40) progress = progress.apply(ProgressView(e, i.toLong(), listOf(ProgressTurn(a, false, "%032x".format(i), 1, listOf(tool))))).progress
        assertEquals(AgentProgress.KEEP, progress.activity.size)
        assertEquals("%032x".format(40), progress.activity.keys.last()); assertTrue("%032x".format(8) !in progress.activity)
        progress = progress.apply(ProgressView(e, 41, listOf(ProgressTurn(a, true, null, 1, listOf(tool))))).progress
        assertEquals(1, progress.working.size); assertTrue(progress.unknown().working.isEmpty())
        assertEquals(listOf(2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L), generateSequence(progressBackoff(0)) { progressBackoff(it) }.take(6).toList())
    }

    @Test fun aKeptActivityWaitsSixtySecondsForItsReplyAndACompletionWithoutItsReplyAsksForARead() {
        val e = "e".repeat(32); val a = "a".repeat(32); val r1 = "1".repeat(32); val r2 = "2".repeat(32)
        val tool = ProgressBlock.Tool("bash", "", null, "done")
        val shown = mutableSetOf<String>()
        val first = AgentProgress().apply(ProgressView(e, 1, listOf(ProgressTurn(a, false, r1, 1, listOf(tool)))), now = 1_000) { it in shown }
        assertTrue(first.arrived) // The reply is not in the chat yet: read the timeline now.
        assertEquals(mapOf(r1 to 61_000L), first.progress.waiting)
        // Its reply arrives in time: kept for good, past the deadline too.
        shown += r1
        val kept = first.progress.settle(30_000) { it in shown }
        assertTrue(kept.waiting.isEmpty()); assertTrue(r1 in kept.settle(500_000) { false }.activity)
        // A reply already shown asks for nothing; one that never arrives is dropped after 60 s, not before.
        val second = kept.apply(ProgressView(e, 2, listOf(ProgressTurn(a, false, r1, 1, listOf(tool)), ProgressTurn(a, false, r2, 2, listOf(tool)))), now = 2_000) { it in shown }
        assertTrue(second.arrived)
        assertTrue(r2 in second.progress.settle(62_000) { it in shown }.activity)
        val dropped = second.progress.settle(62_001) { it in shown }
        assertTrue(r2 !in dropped.activity); assertTrue(dropped.waiting.isEmpty()); assertTrue(r1 in dropped.activity)
        assertTrue(!dropped.apply(ProgressView(e, 3, listOf(ProgressTurn(a, false, r1, 1, listOf(tool)))), now = 3_000) { it in shown }.arrived)
    }

    @Test fun profileSyncWritesOnlyWhatDiffers() {
        assertEquals(ProfileSync.Keep, photoSync(null, null))
        assertEquals(ProfileSync.Remove, photoSync(null, byteArrayOf(1)))
        assertEquals(ProfileSync.Set, photoSync(byteArrayOf(1), null))
        assertEquals(ProfileSync.Set, photoSync(byteArrayOf(1), byteArrayOf(2)))
        assertEquals(ProfileSync.Keep, photoSync(byteArrayOf(1, 2), byteArrayOf(1, 2)))
        assertEquals(ProfileSync.Keep, nameSync("", null))
        assertEquals(ProfileSync.Keep, nameSync(" Ana ", "Ana"))
        assertEquals(ProfileSync.Set, nameSync("Ana", "Bo"))
        assertEquals(ProfileSync.Set, nameSync("Ana", null))
        assertEquals(ProfileSync.Remove, nameSync("  ", "Ana"))
        val body = org.json.JSONObject(String(FerryJson.nameBody("Ana"))); assertEquals("Ana", body.getString("name")); assertEquals(1, body.length())
        assertEquals("0123456789abcdef", FerryJson.photoRevisionBody("{\"photo\":\"0123456789abcdef\"}".toByteArray()))
        assertEquals("0123456789abcdef", FerryJson.photoRevision("\"0123456789abcdef\""))
    }

    @Test fun chatFiltersRepeatKindAndTagAndKeepCompactLabels() {
        val a = "0123456789abcdef0123456789abcdef"; val b = "fedcba9876543210fedcba9876543210"
        // One value reads exactly as before, so an older server keeps answering.
        assertEquals("q=&kind=media&before=0&limit=50", SearchQuery("", listOf(SearchKind.MEDIA), emptyList()).parameters(0))
        assertEquals("kind=all&before=0&limit=50&tag=$a", SearchQuery("", emptyList(), listOf(a)).parameters(0))
        assertEquals("kind=media&kind=link&before=5&limit=50&tag=$a&tag=$b",
            SearchQuery("", listOf(SearchKind.MEDIA, SearchKind.LINK), listOf(a, b)).parameters(5))
        assertEquals(SearchQuery(kind = SearchKind.GIF, tag = a), SearchQuery("", listOf(SearchKind.GIF), listOf(a)))
        assertEquals(SearchQuery(), SearchQuery("", emptyList(), emptyList()))
        assertEquals("All", typeFilterLabel(emptyList())); assertEquals("Music", typeFilterLabel(listOf(SearchKind.MUSIC)))
        assertEquals("Media +2", typeFilterLabel(listOf(SearchKind.MEDIA, SearchKind.LINK, SearchKind.GIF)))
        assertEquals("Tags", tagFilterLabel(emptyList())); assertEquals("Red", tagFilterLabel(listOf("Red"))); assertEquals("2 tags", tagFilterLabel(listOf("Red", "Blue")))
        val order = SearchKind.filters
        assertEquals(listOf(SearchKind.MEDIA, SearchKind.GIF), toggledFilter(listOf(SearchKind.GIF), SearchKind.MEDIA, order))
        assertEquals(listOf(SearchKind.GIF), toggledFilter(listOf(SearchKind.MEDIA, SearchKind.GIF), SearchKind.MEDIA, order))
    }

    @Test fun searchDialogOffersTheFilterTypesAndSendsEachWithOrWithoutATerm() = runBlocking {
        assertEquals(listOf(SearchKind.ALL, SearchKind.MEDIA, SearchKind.DOCUMENT, SearchKind.LINK, SearchKind.MUSIC, SearchKind.VOICE, SearchKind.GIF),
            SearchKind.search)
        assertEquals(listOf("All", "Media", "Files", "Links", "Music", "Voice", "GIFs"), SearchKind.search.map { it.filterLabel })
        assertEquals(SearchKind.filters + SearchKind.ALL, SearchKind.search.drop(1) + SearchKind.ALL); assertEquals(SearchKind.ALL, SearchQuery().kind)
        val prompt = "Enter a search term or choose a type."
        assertEquals(prompt, SearchQuery().validation); assertEquals(prompt, SearchQuery(" \t ", SearchKind.ALL).validation)
        assertEquals(null, SearchQuery(" cat ", SearchKind.ALL).validation)
        assertEquals("q=cat&kind=all&before=0&limit=50", SearchQuery(" cat ", SearchKind.ALL).parameters(0))
        for (kind in SearchKind.search - SearchKind.ALL) {
            assertEquals(null, SearchQuery("", kind).validation); assertEquals(null, SearchQuery("  ", kind).validation)
            assertEquals(null, SearchQuery(" cat ", kind).validation)
            assertEquals("q=&kind=${kind.wire}&before=0&limit=50", SearchQuery("  ", kind).parameters(0))
            assertEquals("q=cat%20%26%20dog&kind=${kind.wire}&before=7&limit=50", SearchQuery(" cat & dog ", kind).parameters(7))
            assertTrue(SearchQuery("😀".repeat(65), kind).validation != null)
        }
        assertEquals(listOf("media", "document", "link", "music", "voice", "gif"), (SearchKind.search - SearchKind.ALL).map { it.wire })
        val endpoint = ServerEndpoint.parse("http://ferry.local")
        val urls = mutableListOf<String>()
        val client = FerryClient(MemoryContentStore(), openConnection = {
            urls += it.toString(); FakeConnection(200, """{"messages":[],"favorite_changes":[],"has_more":false,"next_before":0}""".toByteArray(), "application/json")
        })
        client.search(endpoint, "device-token", SearchQuery("cat", SearchKind.GIF), 0)
        client.search(endpoint, "device-token", SearchQuery(kind = SearchKind.VOICE), 0)
        assertEquals(listOf("http://ferry.local/api/v1/search?q=cat&kind=gif&before=0&limit=50",
            "http://ferry.local/api/v1/search?q=&kind=voice&before=0&limit=50"), urls)
    }

    @Test fun historyRequestsFiftyNewestWithExclusiveBeforeAndSeparateBoundForLargeText() = runBlocking {
        val endpoint = ServerEndpoint.parse("http://ferry.local")
        var url = ""
        val text = "a".repeat(FerryJson.MAX_TEXT_BYTES)
        fun row(i: Int) = """{"id":"${i.toString(16).padStart(32, '0')}","sequence":$i,"kind":"text","sender_name":"Pixel","sender_kind":"android","created_at":"2026-08-30T10:00:00Z","text":"$text"}"""
        fun response(first: Int, last: Int, next: Int) = """{"messages":[${(first downTo last).joinToString(",", transform = ::row)}],"has_more":${next != 0},"next_before":$next,"favorite_changes":[],"next_cursor":100,"next_retraction_cursor":32,"next_edit_cursor":67,"next_favorite_cursor":19}"""
        var bytes = response(100, 51, 51).toByteArray()
        assertTrue(bytes.size > FerryJson.MAX_JSON_BYTES); assertTrue(FerryJson.MAX_HISTORY_BYTES > 6L * 50 * FerryJson.MAX_TEXT_BYTES)
        val client = FerryClient(MemoryContentStore(), openConnection = { url = it.toString(); FakeConnection(200, bytes, "application/json") })
        val first = client.history(endpoint, "token", History.TIMELINE)
        assertEquals("http://ferry.local/api/v1/messages?history=timeline&limit=50", url)
        assertEquals((100L downTo 51L).toList(), first.rows.messages.map { it.sequence }); assertEquals(51L, first.rows.nextBefore)
        assertEquals(listOf(100L,32L,67L,19L), listOf(first.nextCursor, first.nextRetractionCursor, first.nextEditCursor, first.nextFavoriteCursor))
        bytes = response(50, 1, 0).toByteArray(); val last = client.history(endpoint, "token", History.TIMELINE, 51L)
        assertEquals("http://ferry.local/api/v1/messages?history=timeline&limit=50&before=51", url)
        assertEquals(50, last.rows.messages.size); assertEquals(0L, last.rows.nextBefore)
        bytes = response(51, 1, 0).toByteArray()
        assertTrue(runCatching { client.history(endpoint, "token", History.TIMELINE) }.exceptionOrNull() is FerryProtocolException)
    }

    @Test fun historyRejectsLegacyPagesAndDoesNotAcceptUnknownFavoritesOrWrongBoundaries() = runBlocking {
        val endpoint = ServerEndpoint.parse("http://ferry.local")
        var bytes = """{"messages":[],"next_cursor":0}""".toByteArray()
        var status = 200
        val client = FerryClient(MemoryContentStore(), openConnection = { FakeConnection(status, bytes, "application/json") })
        for (code in listOf(200, 400, 404, 405, 401, 503)) {
            status = code
            val error = runCatching { client.history(endpoint, "token", History.TIMELINE) }.exceptionOrNull()
            if (code in listOf(401, 503)) assertEquals(code, (error as FerryApiException).status) else assertTrue(error is PagingUnavailable)
        }
        val row = """{"id":"$id","sequence":7,"kind":"text","sender_name":"Mac","sender_kind":"mac","created_at":"2026-08-30T10:00:00Z","text":"ok"}"""
        val yes = """{"id":"$id","favorite":true,"sequence":3}"""
        fun page(changes: String, next: Long = 0) = """{"messages":[$row],"favorite_changes":[$changes],"has_more":false,"next_before":$next,"next_cursor":7,"next_retraction_cursor":0,"next_edit_cursor":0,"next_favorite_cursor":3}""".toByteArray()
        assertEquals(id, FerryJson.history(page(yes), History.FAVORITES, 8).rows.messages.single().id)
        for (invalid in listOf(page(""), page(yes.replace("true", "false")), page(yes, 7), page(yes.replace(":3", ":4")),
            page(yes.replace(id, "0".repeat(32))), page("$yes,$yes"))) {
            assertTrue(runCatching { FerryJson.history(invalid, History.FAVORITES, 8) }.exceptionOrNull() is FerryProtocolException)
        }
        assertTrue(runCatching { FerryJson.history(page(yes), History.FAVORITES, 7) }.exceptionOrNull() is FerryProtocolException)
    }

    @Test fun authenticatedFavoriteUsesExplicitBooleanAndAnOptionalIndependentPollCursor() = runBlocking {
        val server = ServerEndpoint.parse("http://ferry.local")
        var response = ""
        var url = ""
        lateinit var connection: FakeConnection
        val client = FerryClient(MemoryContentStore(), openConnection = {
            url = it.toString(); FakeConnection(200, response.toByteArray(), "application/json").also { c -> connection = c }
        })
        for (wanted in listOf(false, true)) {
            val sequence = if (wanted) 7L else 0L
            response = """{"id":"$id","favorite":$wanted,"sequence":$sequence}"""
            assertEquals(FavoriteChange(id, wanted, sequence), client.setFavorite(server, "secret", id, wanted))
            assertEquals("http://ferry.local/api/v1/messages/$id/favorite", url)
            assertEquals("PUT", connection.requestMethod); assertEquals("Bearer secret", connection.getRequestProperty("Authorization"))
            val body = JSONObject(connection.sent.toString(Charsets.UTF_8))
            assertEquals(setOf("favorite"), body.keys().asSequence().toSet()); assertEquals(wanted, body.get("favorite"))
        }
        for (bad in listOf(response.replace(id, "0".repeat(32)), response.replace("true", "false"), response.replace(":7", ":0"))) {
            response = bad
            assertTrue(runCatching { client.setFavorite(server, "secret", id, true) }.exceptionOrNull() is FerryProtocolException)
        }
        response = """{"messages":[],"next_cursor":5,"favorite_changes":[],"next_favorite_cursor":8}"""
        assertEquals(8L, client.messages(server, "secret", 5, 4, 3, afterFavorite = 8).nextFavoriteCursor)
        assertEquals("http://ferry.local/api/v1/messages?live_only=1&after=5&after_retraction=4&after_edit=3&after_favorite=8&limit=2", url)
        assertEquals("GET", connection.requestMethod); assertEquals("Bearer secret", connection.getRequestProperty("Authorization"))
    }

    @Test fun targetedJumpRequestsOneLiveRowAndNeverOpensTheNeighborOfAPendingRecall() = runBlocking {
        val server = ServerEndpoint.parse("http://ferry.local")
        val row = """{"id":"$id","sequence":8,"kind":"text","sender_name":"Mac","sender_kind":"mac","created_at":"2026-08-30T10:00:00Z","text":"current"}"""
        var bytes = byteArrayOf()
        lateinit var connection: FakeConnection
        val client = FerryClient(MemoryContentStore(), openConnection = { url ->
            assertEquals("http://ferry.local/api/v1/messages?live_only=1&after=7&after_retraction=12&limit=1", url.toString())
            FakeConnection(200, bytes, "application/json").also { connection = it }
        })
        suspend fun lookup(message: String, recalls: String = ""): FerryMessage? {
            bytes = """{"messages":[$message],"next_cursor":10,"retracted_ids":[$recalls],"next_retraction_cursor":13}""".toByteArray()
            return client.liveMessage(server, "joined", id, 8, 12)
        }
        assertEquals(id, lookup(row)?.id)
        assertEquals("GET", connection.requestMethod); assertEquals("Bearer joined", connection.getRequestProperty("Authorization"))
        val neighbor = row.replace(id, "0".repeat(32))
        assertEquals(null, lookup(neighbor.replace(":8", ":9"))) // filtered target: no completed recall ID yet
        assertEquals(null, lookup(neighbor)); assertEquals(null, lookup(row.replace(":8", ":9")))
        assertEquals(null, lookup("")); assertEquals(null, lookup(row, "\"$id\""))
    }

    @Test fun previewPostsOnlyTheOriginalTokenToFerryAndRendersUsefulDetails() = runBlocking {
        val url = "HTTPS://Example.org/harbor%2Fwest?a=b#arrival"
        val connection = FakeConnection(200, """{"title":"Example.org","description":"Ferry timetable","image":null}""".toByteArray(), "application/json")
        val calls = mutableListOf<String>()
        val client = FerryClient(MemoryContentStore(), openConnection = { calls += it.toString(); connection })
        assertEquals(LinkPreview(null, "Ferry timetable", null), client.linkPreview(ServerEndpoint.parse("http://ferry.local"), "joined", id, url))
        assertEquals(listOf("http://ferry.local/api/v1/messages/$id/link-preview"), calls)
        assertEquals("POST", connection.requestMethod); assertEquals(false, connection.instanceFollowRedirects)
        assertEquals("Bearer joined", connection.getRequestProperty("Authorization")); assertEquals("application/json", connection.getRequestProperty("Content-Type"))
        val body = JSONObject(connection.sent.toString(Charsets.UTF_8)); assertEquals(setOf("url"), body.keys().asSequence().toSet()); assertEquals(url, body.get("url"))
    }

    @Test fun videoPostsExactOriginalAndOnlyUsesPublishedTitle() = runBlocking {
        val url = "HTTPS://M.YOUTUBE.COM:443/watch?t=%35&v=aB_c-123456#first"
        val connection = FakeConnection(200, """{"title":"Into the harbor","description":"ignored","image":"ignored"}""".toByteArray(), "application/json")
        val client = FerryClient(MemoryContentStore(), openConnection = { assertEquals("/api/v1/messages/$id/link-preview", it.path); connection })
        assertEquals(LinkPreview("Into the harbor", null, null), client.linkPreview(ServerEndpoint.parse("https://ferry.invalid"), "joined", id, url))
        assertEquals("POST", connection.requestMethod); assertEquals("Bearer joined", connection.getRequestProperty("Authorization"))
        assertEquals(url, JSONObject(connection.sent.toString(Charsets.UTF_8)).getString("url"))
        for (title in listOf("", "Watch aB_c-123456", "Watch aB_c-123456 on YouTube", "YouTube", "aB_c-123456", url)) assertTrue(runCatching {
            LinkPreview.decode(JSONObject().put("title", title).toString().toByteArray(), url)
        }.isFailure)
    }

    @Test fun previewRejectsRepeatedTextOversizeAndDropsInvalidImagesWithoutLosingText() {
        val url = "https://example.org/harbor"
        val json = JSONObject().put("title", url).put("description", "example.org/harbor")
        assertTrue(runCatching { LinkPreview.decode(json.put("image", JSONObject.NULL).toString().toByteArray(), url) }.isFailure)
        for (otherAddress in listOf("https://example.org/harbor?canonical", "www.example.org/ship", "Example.org")) {
            assertTrue(runCatching { LinkPreview.decode(json.put("title", otherAddress).toString().toByteArray(), url) }.isFailure)
        }
        json.put("title", "A real title")
        for (image in listOf("https://images.example.org/photo.png", JSONObject().put("type", "image/svg+xml").put("data", "AAAA"),
            JSONObject().put("type", "image/png").put("data", "_-00"),
            JSONObject().put("type", "image/jpeg").put("data", java.util.Base64.getEncoder().encodeToString(ByteArray(LinkPreview.MAX_IMAGE_BYTES + 1))))) {
            assertEquals(LinkPreview("A real title", null, null), LinkPreview.decode(json.put("image", image).toString().toByteArray(), url))
        }
        assertTrue(runCatching { LinkPreview.decode(ByteArray(LinkPreview.MAX_RESPONSE_BYTES + 1), url) }.isFailure)
        assertTrue(LinkPreview.validDimensions(2048, 1024)); assertTrue(!LinkPreview.validDimensions(2048, 1025))
        assertTrue(!LinkPreview.validDimensions(1, 2049)); assertTrue(!LinkPreview.validDimensions(-1, -1))
    }

    @Test fun serverStorageReadsOnlyTheJoinedOriginAndRejectsInvalidOrMissingCapacity() = runBlocking {
        val server = ServerEndpoint.parse("https://ferry.local:42817")
        var status = 200
        var response = """{"available_bytes":123,"total_bytes":5000000000}"""
        lateinit var connection: FakeConnection
        val client = FerryClient(MemoryContentStore(), openConnection = { url ->
            assertEquals("${server.origin}/api/v1/server/storage", url.toString())
            FakeConnection(status, response.toByteArray(), "application/json").also { connection = it }
        })
        assertEquals(ServerStorage(123, 5_000_000_000), client.serverStorage(server, "device"))
        assertEquals("GET", connection.requestMethod); assertEquals("Bearer device", connection.getRequestProperty("Authorization"))
        assertTrue(!connection.instanceFollowRedirects && !connection.useCaches && connection.sent.size() == 0)
        for (code in listOf(404, 503, 401)) {
            status = code
            assertEquals(code, (runCatching { client.serverStorage(server, "device") }.exceptionOrNull() as FerryApiException).status)
        }
        status = 200
        for (invalid in listOf("{}", "null", "[]", "{", """{"total_bytes":5}""", """{"available_bytes":0}""") +
            listOf("null", "-1", "6", "2.5", "\"2\"", "true", "9223372036854775808").map { """{"available_bytes":$it,"total_bytes":5}""" } +
            listOf("null", "-1", "0", "2.5", "\"5\"", "true", "9223372036854775808").map { """{"available_bytes":0,"total_bytes":$it}""" }) {
            response = invalid
            assertTrue(invalid, runCatching { client.serverStorage(server, "device") }.exceptionOrNull() is FerryProtocolException)
        }
        response = " ".repeat(4096) + """{"available_bytes":1,"total_bytes":1}"""
        assertTrue(runCatching { client.serverStorage(server, "device") }.exceptionOrNull() is FerryProtocolException)
    }

    @Test fun sharedAccessUsesAuthenticatedExistingEndpointAndStrictStatus() = runBlocking {
        val server = ServerEndpoint.parse("http://ferry.local")
        for (password in listOf(null, "shared secret", "")) {
            val required = !password.isNullOrEmpty(); val connection = FakeConnection(200, "{\"password_required\":$required}".toByteArray(), "application/json")
            val client = FerryClient(MemoryContentStore(), openConnection = { assertEquals("/api/v1/settings/access", it.path); connection })
            assertEquals(required, client.access(server, "device", password)); assertEquals("Bearer device", connection.getRequestProperty("Authorization"))
            assertEquals(if (password == null) "GET" else "PUT", connection.requestMethod)
            if (password == null) assertEquals(0, connection.sent.size()) else {
                val body = JSONObject(connection.sent.toString(Charsets.UTF_8)); assertEquals(1, body.length()); assertEquals(password, body.get("password"))
            }
        }
        assertTrue(runCatching { FerryJson.accessRequired("{\"password_required\":\"false\"}".toByteArray()) }.exceptionOrNull() is FerryProtocolException)
    }

    @Test fun optionalBatchHeaderIsNotConfusedWithServerQualifiedMessageKey() = runBlocking {
        val server = ServerEndpoint.parse("http://ferry.local"); val key = "f".repeat(32)
        val file = SelectedContent("", "one.txt", "text/plain", 0, ByteArray(0))
        val base = """{"id":"$id","sequence":1,"sender_name":"Pixel","sender_kind":"android","created_at":"2026-08-30T10:00:00Z","kind":"file","file":{"name":"one.txt","media_type":"text/plain","size":0,"download_url":"/api/v1/files/$id"}}"""
        for (batch in listOf(null, id)) {
            val body = JSONObject(base).also { if (batch != null) it.put("batch_id", key) }.toString()
            val connection = FakeConnection(201, body.toByteArray(), "application/json")
            val client = FerryClient(MemoryContentStore(), openConnection = { connection })
            val sent = client.sendFile(server, "device", file, batch) as FerryMessage.File
            assertEquals(if (batch == null) null else key, sent.batchId); assertEquals(batch, connection.getRequestProperty("X-Ferry-Batch-ID"))
        }
        assertTrue(runCatching { FerryJson.message(JSONObject(base).put("batch_id", "BAD").toString().toByteArray()) }.exceptionOrNull() is FerryProtocolException)
    }

    @Test fun playbackIssuesOnlyAnAuthenticatedPostAndAcceptsOnlyASameOriginCanonicalTicket() = runBlocking {
        val endpoint = ServerEndpoint.parse("https://ferry.local:42817")
        val message = FerryMessage.File(id, 1, "Pixel", DeviceKind.ANDROID, "2026-08-30T10:00:00Z",
            FerryFile("clip.M4V", "application/octet-stream", 42, "/api/v1/files/$id"))
        val device = "A".repeat(43)
        val ticket = "B".repeat(42) + "A"
        val path = "/api/v1/downloads/$ticket"
        var returned = path
        var status = 201
        val posts = mutableListOf<FakeConnection>()
        val client = FerryClient(MemoryContentStore(), openConnection = { url ->
            assertEquals("${endpoint.origin}/api/v1/files/$id/link", url.toString())
            FakeConnection(status, JSONObject().put("url", returned).toString().toByteArray(), "application/json").also(posts::add)
        })
        assertEquals("${endpoint.origin}$path?play=1", client.playbackUrl(endpoint, device, message))
        val post = posts.single()
        assertEquals("POST", post.requestMethod); assertEquals("Bearer $device", post.getRequestProperty("Authorization"))
        assertTrue(!post.instanceFollowRedirects && !post.useCaches); assertEquals(0, post.sent.size())
        for (bad in listOf("", "//other.test$path", "https://ferry.local:42817$path", "/api/v1/downloads/$device", "$path?play=1",
            "$path#x", "$path/../other", path.replace("/downloads/", "/files/"), "$path%2f", path.dropLast(1) + "B")) {
            returned = bad
            assertTrue(runCatching { client.playbackUrl(endpoint, device, message) }.exceptionOrNull() is FerryProtocolException)
        }
        returned = path
        for (code in listOf(200, 301, 401, 503)) { status = code; assertTrue(runCatching { client.playbackUrl(endpoint, device, message) }.isFailure) }
        val count = posts.size
        for (bad in listOf(message.copy(id = "../other"), message.copy(file = message.file.copy(downloadUrl = "//other.test")),
            message.copy(file = message.file.copy(mediaType = "text/plain")))) assertTrue(runCatching { client.playbackUrl(endpoint, device, bad) }.isFailure)
        assertEquals(count, posts.size)
    }

    @Test fun authenticatedDownloadWritesOnlyTheDeclaredPayload() {
        val connection = FakeConnection(200, "hello".toByteArray(), "application/octet-stream")
        val store = MemoryContentStore()
        val client = FerryClient(store, openConnection = { connection })
        val file = FerryFile("hello.txt", "text/plain", 5, "/api/v1/files/$id")

        runBlocking {
            client.download(ServerEndpoint.parse("http://10.0.0.2:42817"), "token", file, "destination")
        }

        assertEquals("Bearer token", connection.getRequestProperty("Authorization"))
        assertEquals("hello", store.saved.toString(Charsets.UTF_8))
        assertTrue(store.deleted.isEmpty())
    }

    @Test fun sizeMismatchDeletesThePartialDestination() {
        val connection = FakeConnection(200, "short".toByteArray(), "application/octet-stream")
        val store = MemoryContentStore()
        val client = FerryClient(store, openConnection = { connection })
        val file = FerryFile("file.bin", "application/octet-stream", 9, "/api/v1/files/$id")

        runCatching {
            runBlocking {
                client.download(ServerEndpoint.parse("http://10.0.0.2:42817"), "token", file, "destination")
            }
        }.onSuccess { error("Expected a protocol failure") }

        assertEquals(listOf("destination"), store.deleted)
    }

    @Test fun failedCleanupIsPartOfTheVisibleDownloadError() {
        val connection = FakeConnection(200, "short".toByteArray(), "application/octet-stream")
        val client = FerryClient(MemoryContentStore(deleteSucceeds = false), openConnection = { connection })
        val file = FerryFile("file.bin", "application/octet-stream", 9, "/api/v1/files/$id")

        val error = runCatching {
            runBlocking {
                client.download(ServerEndpoint.parse("http://10.0.0.2:42817"), "token", file, "destination")
            }
        }.exceptionOrNull()

        assertTrue(error is FerryProtocolException)
        assertTrue(error!!.message!!.contains("incomplete destination file could not be removed"))
    }

    @Test fun unauthorizedDownloadPreservesTheCleanupFailureFlag() {
        val body = """{"error":{"code":"invalid_token","message":"expired"}}""".toByteArray()
        val connection = FakeConnection(401, body, "application/json")
        val client = FerryClient(MemoryContentStore(deleteSucceeds = false), openConnection = { connection })
        val file = FerryFile("file.bin", "application/octet-stream", 9, "/api/v1/files/$id")

        val error = runCatching {
            runBlocking {
                client.download(ServerEndpoint.parse("http://10.0.0.2:42817"), "token", file, "destination")
            }
        }.exceptionOrNull()

        assertTrue(error is FerryApiException)
        assertEquals(true, (error as FerryApiException).cleanupFailed)
    }

    @Test fun knownAndUnknownUploadSizesAcceptTheLimitAndRejectOneByteMore() = runBlocking {
        val cap = FerryFileLimit.MAX_BYTES
        val endpoint = ServerEndpoint.parse("http://10.0.0.2:42817")
        val response = """{"id":"$id","sequence":1,"kind":"file","sender_name":"Pixel","sender_kind":"android","created_at":"2026-08-30T10:00:00Z",
            "file":{"name":"file","media_type":"application/octet-stream","size":$cap,"download_url":"/api/v1/files/$id"}}"""
        for (size in listOf(cap, cap + 1)) for (declared in listOf(null, size)) {
            val sink = CountingSink()
            val store = object : ContentStore by MemoryContentStore() {
                override fun open(uri: String) = GeneratedBytes(size)
            }
            var requests = 0
            val client = FerryClient(store, openConnection = {
                requests++
                object : FakeConnection(201, response.toByteArray(), "application/json") {
                    override fun getOutputStream() = sink
                }
            })
            val result = runCatching { client.sendFile(endpoint, "token", SelectedContent("content", "file", "application/octet-stream", declared)) }
            if (size == cap) {
                assertEquals(cap, (result.getOrThrow() as FerryMessage.File).file.size)
                assertTrue(sink.count in (cap + 1)..(cap + 1024)) // The limit excludes multipart framing.
            } else {
                val error = result.exceptionOrNull() as FerryApiException
                assertEquals(413, error.status)
                assertEquals("Files must be ${FerryFileLimit.MAX_MIB} MiB or smaller.", error.message)
                assertEquals(if (declared == null) 1 else 0, requests)
            }
        }
    }

    @Test fun streamsAMaximumSizeDownloadAndRemovesAnOverlongDownload() = runBlocking {
        val cap = FerryFileLimit.MAX_BYTES
        val file = FerryFile("photo.jpg", "image/jpeg", cap, "/api/v1/files/$id")
        for (size in listOf(cap, cap + 1)) {
            val sink = CountingSink()
            val destinations = MemoryContentStore()
            val store = object : ContentStore by destinations {
                override fun create(uri: String) = sink
            }
            val client = FerryClient(store, openConnection = {
                object : FakeConnection(200, byteArrayOf(), "image/jpeg") {
                    override fun getInputStream() = GeneratedBytes(size)
                }
            })
            val result = runCatching { client.download(ServerEndpoint.parse("http://10.0.0.2"), "token", file, "destination") }
            assertEquals(cap, sink.count)
            if (size == cap) {
                result.getOrThrow()
                assertTrue(destinations.deleted.isEmpty())
            } else {
                assertTrue(result.exceptionOrNull() is FerryProtocolException)
                assertEquals(listOf("destination"), destinations.deleted)
            }
        }
    }

    @Test fun previewBudgetIsCheckedBeforeOpeningAConnection() = runBlocking {
        val client = FerryClient(MemoryContentStore(), openConnection = { error("over-budget preview requested") })
        val file = FerryFile("photo.jpg", "image/jpeg", FerryFile.MAX_INLINE_IMAGE_BYTES + 1, "/api/v1/files/$id")
        val error = runCatching { client.attachment(ServerEndpoint.parse("http://10.0.0.2"), "token", file) }.exceptionOrNull()
        assertTrue(error is FerryProtocolException)
    }

    @Test fun inlinePreviewReadsExactlyTheAdmittedSize() = runBlocking {
        val file = FerryFile("photo.jpg", "image/jpeg", 2, "/api/v1/files/$id")
        for (size in 1..3) {
            val bytes = ByteArray(size) { it.toByte() }
            val client = FerryClient(MemoryContentStore(), openConnection = { FakeConnection(200, bytes, "image/jpeg") })
            val result = runCatching { client.attachment(ServerEndpoint.parse("http://10.0.0.2"), "token", file) }
            if (size == 2) assertTrue(result.getOrThrow().contentEquals(bytes))
            else assertTrue(result.exceptionOrNull() is FerryProtocolException)
        }
    }

    // The clipboard's read grant can be gone by the time the user sends, so a
    // pasted image must upload from the bytes taken at paste time.
    @Test fun pastedImageUploadsItsSnapshotWithoutReopeningTheUri() {
        val response = """{"id":"$id","sequence":1,"kind":"file","sender_name":"Pixel","sender_kind":"android","created_at":"2026-08-30T10:00:00Z",""" +
            """"file":{"name":"shot.png","media_type":"image/png","size":3,"download_url":"/api/v1/files/$id"}}"""
        val connection = FakeConnection(201, response.toByteArray(), "application/json")
        val store = ClipboardContentStore { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
        val client = FerryClient(store, openConnection = { connection })

        val pasted = runBlocking { store.snapshot("content://clipboard/1") }
        runBlocking { client.sendFile(ServerEndpoint.parse("http://10.0.0.2:42817"), "token", pasted) }

        assertEquals(3L, pasted.size)
        val body = connection.sent.toByteArray()
        val header = "filename=\"shot.png\"\r\nContent-Type: image/png\r\n\r\n".toByteArray()
        val start = (0..body.size - header.size).first { body.copyOfRange(it, it + header.size).contentEquals(header) } + header.size
        assertTrue(body.copyOfRange(start, start + 3).contentEquals(byteArrayOf(1, 2, 3)))
    }

    @Test fun oversizedPasteIsRejectedWhenItIsRead() {
        val store = ClipboardContentStore { GeneratedBytes(MAX_PASTED_IMAGE_BYTES + 1) }

        val error = runCatching { runBlocking { store.snapshot("content://clipboard/1") } }.exceptionOrNull()

        assertEquals(413, (error as FerryApiException).status)
    }

    @Test fun boundsAFullPageOfMaximallyEscapedText() {
        val connection = FakeConnection(
            200,
            """{"messages":[],"next_cursor":0}""".toByteArray(),
            "application/json",
        )
        var requestedUrl = ""
        val client = FerryClient(MemoryContentStore(), openConnection = {
            requestedUrl = it.toString()
            connection
        })

        val page = runBlocking {
            client.messages(ServerEndpoint.parse("http://10.0.0.2:42817"), "token", 0)
        }

        assertTrue(requestedUrl.endsWith("?live_only=1&after=0&after_retraction=0&after_edit=0&limit=2"))
        assertTrue(2 * FerryJson.MESSAGE_PAGE_LIMIT * FerryJson.MAX_TEXT_BYTES * 6 < FerryJson.MAX_JSON_BYTES)
        assertTrue(page.messages.isEmpty())
    }

    @Test fun cancellationDisconnectsBlockingNetworkIo() = runBlocking {
        val connection = BlockingConnection()
        val client = FerryClient(MemoryContentStore(), openConnection = { connection })
        val request = launch(Dispatchers.IO) {
            client.messages(ServerEndpoint.parse("http://10.0.0.2:42817"), "token", 0)
        }
        assertTrue(connection.started.await(2, TimeUnit.SECONDS))

        request.cancelAndJoin()

        assertTrue(connection.disconnected.await(2, TimeUnit.SECONDS))
    }

    @Test fun cancelingMetadataDisconnectsTheOutstandingPost() = runBlocking {
        val connection = BlockingConnection()
        val client = FerryClient(MemoryContentStore(), openConnection = { connection })
        val request = launch(Dispatchers.IO) { client.linkPreview(ServerEndpoint.parse("https://ferry.invalid"), "joined", id, "https://example.org/") }
        assertTrue(connection.started.await(2, TimeUnit.SECONDS)); request.cancelAndJoin()
        assertEquals("POST", connection.requestMethod); assertTrue(connection.disconnected.count == 0L)
    }

    private open class FakeConnection(
        private val status: Int,
        val response: ByteArray,
        private val responseType: String,
    ) : HttpURLConnection(URL("http://127.0.0.1")) {
        val sent = ByteArrayOutputStream()
        val disconnected = CountDownLatch(1)
        override fun connect() = Unit
        override fun disconnect() { disconnected.countDown() }
        override fun usingProxy() = false
        override fun getResponseCode() = status
        override fun getContentType() = responseType
        override fun getInputStream(): java.io.InputStream = ByteArrayInputStream(response)
        override fun getErrorStream() = if (status in 200..299) null else ByteArrayInputStream(response)
        override fun getOutputStream(): java.io.OutputStream = sent
    }

    private class BlockingConnection : FakeConnection(200, ByteArray(0), "application/json") {
        val started = CountDownLatch(1)
        override fun getInputStream() = object : java.io.InputStream() {
            override fun read(): Int {
                started.countDown()
                check(disconnected.await(2, TimeUnit.SECONDS)) { "Read was not disconnected on cancellation" }
                return -1
            }
        }
    }

    private class MemoryContentStore(private val deleteSucceeds: Boolean = true) : ContentStore {
        var saved = ByteArray(0)
        val deleted = mutableListOf<String>()
        override suspend fun describe(uri: String) = SelectedContent(uri, "file", "application/octet-stream", null)
        override fun open(uri: String) = ByteArrayInputStream(ByteArray(0))
        override fun create(uri: String) = object : ByteArrayOutputStream() {
            override fun close() {
                saved = toByteArray()
                super.close()
            }
        }
        override fun delete(uri: String): Boolean { deleted += uri; return deleteSucceeds }
    }

    /** A clipboard image whose URI may be opened once, at paste time. */
    private class ClipboardContentStore(private val bytes: (String) -> java.io.InputStream) : ContentStore {
        private var opened = 0
        override suspend fun describe(uri: String) = SelectedContent(uri, "shot.png", "image/png", null)
        override fun open(uri: String): java.io.InputStream {
            if (opened++ > 0) error("the URI was reopened after paste")
            return bytes(uri)
        }
        override fun create(uri: String) = error("unexpected")
        override fun delete(uri: String) = true
    }

}
