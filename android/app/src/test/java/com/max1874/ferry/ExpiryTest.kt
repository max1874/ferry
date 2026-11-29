package com.max1874.ferry

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Expiring messages and timeline auto-cleanup (features v2 §1–2): helpers, wire contract and ViewModel flows. */
@OptIn(ExperimentalCoroutinesApi::class)
class ExpiryTest {
    private val id = "0123456789abcdef0123456789abcdef"
    private val work = TimelineInfo("fedcba9876543210fedcba9876543210", "Work")
    private val agent = TimelineInfo("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "Agent", protected = true)
    private val me = FerryDevice("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "Pixel", DeviceKind.ANDROID, "2026-08-30T10:00:00Z")

    // ---- Durations ------------------------------------------------------------------------------

    @Test fun compactLabelsUseTheLargestExactUnit() {
        val cases = mapOf(60L to "1m", 300L to "5m", 3_540L to "59m", 3_600L to "1h", 5_400L to "90m", 82_800L to "23h",
            86_400L to "1d", 129_600L to "36h", 259_200L to "3d", 604_800L to "1w", 864_000L to "10d", 1_209_600L to "2w",
            31_536_000L to "365d")
        cases.forEach { (seconds, label) -> assertEquals("$seconds", label, Durations.compact(seconds)) }
        val long = mapOf(60L to "1 minute", 300L to "5 minutes", 3_600L to "1 hour", 7_200L to "2 hours", 5_400L to "90 minutes",
            86_400L to "1 day", 259_200L to "3 days", 604_800L to "1 week", 1_209_600L to "2 weeks", 129_600L to "36 hours")
        long.forEach { (seconds, label) -> assertEquals("$seconds", label, Durations.label(seconds)) }
        assertEquals(listOf("5 minutes", "1 hour", "1 day", "1 week"), Durations.presets.map(Durations::label))
        assertEquals("Don't expire", Durations.expiryLabel(0)); assertEquals("1 hour", Durations.expiryLabel(3_600))
    }

    @Test fun remainingTimeRoundsDownAndNeverHidesAPastDueMessage() {
        val cases = mapOf(-5_000L to "<1m", 0L to "<1m", 59_999L to "<1m", 60_000L to "1m", 299_999L to "4m", 3_599_999L to "59m",
            3_600_000L to "1h", 86_399_999L to "23h", 86_400_000L to "1d", 30L * 86_400_000 to "30d")
        cases.forEach { (millis, label) -> assertEquals("$millis", label, Durations.remaining(millis)) }
    }

    @Test fun customAcceptsWholeNumbersFromOneMinuteToThreeHundredSixtyFiveDays() {
        val m = Durations.CustomUnit.Minutes; val h = Durations.CustomUnit.Hours; val d = Durations.CustomUnit.Days
        assertEquals(60L, Durations.custom("1", m)); assertEquals(300L, Durations.custom(" 5 ", m))
        assertEquals(31_536_000L, Durations.custom("525600", m)); assertNull(Durations.custom("525601", m))
        assertEquals(31_536_000L, Durations.custom("8760", h)); assertNull(Durations.custom("8761", h))
        assertEquals(31_536_000L, Durations.custom("365", d)); assertNull(Durations.custom("366", d))
        for (bad in listOf("", " ", "0", "-1", "+1", "1.5", "1e3", "１", "999999999", "9999999999")) assertNull(bad, Durations.custom(bad, d))
        assertTrue(Durations.valid(60) && Durations.valid(31_536_000) && !Durations.valid(59) && !Durations.valid(31_536_001) && !Durations.valid(0))
        assertEquals("3" to d, Durations.customParts(259_200)); assertEquals("2" to h, Durations.customParts(7_200))
        assertEquals("90" to m, Durations.customParts(5_400)); assertEquals("" to m, Durations.customParts(0))
        assertEquals("Choose between 1 minute and 365 days.", Durations.RANGE_PROBLEM)
    }

    @Test fun confirmationStatesTheExactScopeAndCount() {
        val start = "Messages in “Work” older than 1 day will be deleted from all devices, including favorites and tagged messages. "
        assertEquals(start + "No messages are older yet.", cleanupWarning("Work", RetentionReview(86_400, 0)))
        assertEquals(start + "1 message is already older and will be deleted within a few seconds.", cleanupWarning("Work", RetentionReview(86_400, 1)))
        assertEquals(start + "12 messages are already older and will be deleted within a few seconds.", cleanupWarning("Work", RetentionReview(86_400, 12)))
    }

    @Test fun defaultExpiryIsStoredWithDisplayPreferencesAndOldRecordsDecode() {
        assertEquals(0L, DisplayOptions().defaultExpiry)
        val old = """{"alias":"Me","theme":"Dark","size":"Large","spacing":"Compact","autoImages":false}"""
        assertEquals(DisplayOptions(alias = "Me", theme = ThemeChoice.Dark, size = MessageSize.Large, spacing = Spacing.Compact,
            automaticImages = false), DisplayOptions.decode(old))
        val chosen = DisplayOptions(alias = "Me", defaultExpiry = 3_600)
        assertEquals(chosen, DisplayOptions.decode(chosen.encode()))
        for (bad in listOf("59", "31536001", "\"3600\"", "-60", "null")) {
            assertEquals(bad, 0L, DisplayOptions.decode("""{"defaultExpiry":$bad}""").defaultExpiry)
        }
    }

    // ---- Parsing --------------------------------------------------------------------------------

    private fun textRow(expires: String? = null, extra: String = "") =
        """{"id":"$id","sequence":4,"kind":"text","sender_name":"Mac","sender_kind":"mac","created_at":"2026-08-30T10:00:00Z","text":"hi"""" +
            (expires?.let { ""","expires_at":$it""" } ?: "") + extra + "}"

    private fun fileRow(expires: String?) =
        """{"id":"$id","sequence":5,"kind":"file","sender_name":"Mac","sender_kind":"mac","created_at":"2026-08-30T10:00:00Z",""" +
            """"file":{"name":"a.txt","media_type":"text/plain","size":1,"download_url":"/api/v1/files/$id"}""" +
            (expires?.let { ""","expires_at":$it""" } ?: "") + "}"

    @Test fun messagesCarryExpiresAtOnlyWhenTheServerSetsIt() {
        assertEquals("2026-08-30T11:00:00Z", FerryJson.message(textRow("\"2026-08-30T11:00:00Z\"").toByteArray()).expiresAt)
        assertEquals("2026-08-31T10:00:00Z", FerryJson.message(fileRow("\"2026-08-31T10:00:00Z\"").toByteArray()).expiresAt)
        assertNull(FerryJson.message(textRow().toByteArray()).expiresAt)
        assertNull(FerryJson.message(fileRow(null).toByteArray()).expiresAt)
        assertNull(FerryJson.message(textRow("null").toByteArray()).expiresAt)
        for (bad in listOf("\"tomorrow\"", "\"\"", "1767225600")) {
            assertThrows(bad, FerryProtocolException::class.java) { FerryJson.message(textRow(bad).toByteArray()) }
        }
        // Forward feed and edit stream rows keep it; an edit never changes it.
        val edited = textRow("\"2026-08-30T11:00:00Z\"", ""","edit_sequence":7""").replace("\"sequence\":4", "\"sequence\":3")
        val page = FerryJson.messages("""{"messages":[${textRow("\"2026-08-30T11:00:00Z\"")}],"next_cursor":4,"edited_messages":[$edited],"next_edit_cursor":7}""".toByteArray())
        assertEquals(listOf("2026-08-30T11:00:00Z"), page.messages.map { it.expiresAt })
        assertEquals(listOf("2026-08-30T11:00:00Z"), page.editedMessages.map { it.expiresAt })
        val search = FerryJson.searchPage("""{"messages":[${fileRow("\"2026-08-31T10:00:00Z\"")}],"has_more":false,"next_before":0,"favorite_changes":[]}""".toByteArray(), 0)
        assertEquals("2026-08-31T10:00:00Z", search.messages.single().expiresAt)
        val members = listOf(FerryJson.message(fileRow("\"2026-08-31T10:00:05Z\"").toByteArray()),
            FerryJson.message(fileRow("\"2026-08-31T10:00:01Z\"").toByteArray()), FerryJson.message(fileRow(null).toByteArray()))
        assertEquals("2026-08-31T10:00:01Z", earliestExpiry(members)); assertNull(earliestExpiry(members.takeLast(1)))
    }

    @Test fun catalogAndDetailCarryRetentionOnlyWhenOn() {
        val list = TimelineJson.catalog("""{"timelines":[{"id":"default","name":"Default","retention_seconds":86400},
            {"id":"${work.id}","name":"Work"}]}""".toByteArray())
        assertEquals(listOf(86_400L, null), list.map { it.retentionSeconds })
        val detail = TimelineJson.detail("""{"id":"${work.id}","name":"Work","revision":"${"c".repeat(32)}","message_count":3,"retention_seconds":300}""".toByteArray(), work.id)
        assertEquals(300L, detail.retentionSeconds)
        for (bad in listOf("0", "59", "31536001", "\"86400\"", "null", "1.5")) {
            assertThrows(bad, FerryProtocolException::class.java) {
                TimelineJson.catalog("""{"timelines":[{"id":"default","name":"Default","retention_seconds":$bad}]}""".toByteArray())
            }
        }
    }

    @Test fun retentionResponsesAreStrict() {
        assertEquals(TimelineRetention(0), RetentionJson.decode("""{"retention_seconds":0}""".toByteArray(), preview = false))
        assertEquals(TimelineRetention(3_600, 4), RetentionJson.decode("""{"retention_seconds":3600,"affected":4}""".toByteArray(), preview = true))
        for ((bad, preview) in listOf("""{}""" to false, """{"retention_seconds":30}""" to false, """{"retention_seconds":"0"}""" to false,
            """{"retention_seconds":0}""" to true, """{"retention_seconds":0,"affected":-1}""" to true, """{"retention_seconds":0,"affected":"2"}""" to true,
            "not json" to false)) {
            assertThrows(bad, FerryProtocolException::class.java) { RetentionJson.decode(bad.toByteArray(), preview) }
        }
        assertEquals(setOf("seconds", "expected_seconds"), JSONObject(String(RetentionJson.body(0, 3_600))).keys().asSequence().toSet())
        assertThrows(IllegalArgumentException::class.java) { RetentionJson.body(59, 0) }
    }

    // ---- Wire -----------------------------------------------------------------------------------

    @Test fun textSendCarriesExpiresInOnlyWhenChosen() = runBlocking {
        val sent = mutableListOf<Connection>()
        val client = FerryClient(NoContent, openConnection = { url -> Connection(201, textRow("\"2026-08-30T11:00:00Z\"")).also { it.target = url.toString(); sent += it } })
        val server = ServerEndpoint.parse("http://ferry.local")
        assertEquals("2026-08-30T11:00:00Z", client.sendText(server, "device", "hi", 3_600).expiresAt)
        client.sendText(server, "device", "plain")
        client.sendText(server.scoped(work.id), "device", "scoped", 300)
        val bodies = sent.map { JSONObject(it.sent.toString(Charsets.UTF_8)) }
        assertEquals(setOf("text", "expires_in"), bodies[0].keys().asSequence().toSet()); assertEquals(3_600L, bodies[0].getLong("expires_in"))
        assertEquals(setOf("text"), bodies[1].keys().asSequence().toSet())
        assertEquals(300L, bodies[2].getLong("expires_in"))
        assertEquals(listOf("http://ferry.local/api/v1/messages/text", "http://ferry.local/api/v1/messages/text",
            "http://ferry.local/api/v1/timelines/${work.id}/messages/text"), sent.map { it.target })
        for (bad in listOf(0L, 59L, 31_536_001L)) {
            assertThrows(IllegalArgumentException::class.java) { runBlocking { client.sendText(server, "device", "hi", bad) } }
        }
        assertEquals(3, sent.size) // An out-of-range value never leaves the device.
    }

    @Test fun eachFileCarriesTheExpiryHeaderOnlyWhenChosen() = runBlocking {
        val sent = mutableListOf<Connection>()
        val client = FerryClient(NoContent, openConnection = { Connection(201, fileRow("\"2026-08-31T10:00:00Z\"")).also { sent += it } })
        val server = ServerEndpoint.parse("http://ferry.local")
        val file = SelectedContent("", "a.txt", "text/plain", 1, byteArrayOf(1))
        val batch = "c".repeat(32)
        client.sendFile(server, "device", file, batch, 604_800); client.sendFile(server, "device", file, batch, 604_800)
        client.sendFile(server, "device", file, null)
        assertEquals(listOf("604800", "604800", null), sent.map { it.getRequestProperty("X-Ferry-Expires-In") })
        assertEquals(listOf(batch, batch, null), sent.map { it.getRequestProperty("X-Ferry-Batch-ID") })
        assertThrows(IllegalArgumentException::class.java) { runBlocking { client.sendFile(server, "device", file, null, 59) } }
        assertEquals(3, sent.size)
    }

    @Test fun retentionReadsPreviewsAndWritesTheTimelineRoute() = runBlocking {
        val sent = mutableListOf<Connection>()
        var next = Connection(200, """{"retention_seconds":0}""")
        val client = FerryClient(NoContent, openConnection = { url -> next.also { it.target = url.toString(); sent += it } })
        // Server-wide route: the content scope of the open timeline never leaks into the path.
        val server = ServerEndpoint.parse("http://ferry.local").scoped(work.id)
        assertEquals(TimelineRetention(0), client.timelineRetention(server, "device", "default"))
        next = Connection(200, """{"retention_seconds":0,"affected":7}""")
        assertEquals(TimelineRetention(0, 7), client.timelineRetention(server, "device", work.id, 86_400))
        next = Connection(200, """{"retention_seconds":86400}""")
        assertEquals(86_400L, client.setTimelineRetention(server, "device", work.id, 86_400, 0))
        assertEquals(listOf("http://ferry.local/api/v1/timelines/default/retention", "http://ferry.local/api/v1/timelines/${work.id}/retention?seconds=86400",
            "http://ferry.local/api/v1/timelines/${work.id}/retention"), sent.map { it.target })
        assertEquals(listOf("GET", "GET", "PUT"), sent.map { it.requestMethod })
        assertTrue(sent.all { it.getRequestProperty("Authorization") == "Bearer device" })
        val body = JSONObject(sent.last().sent.toString(Charsets.UTF_8))
        assertEquals(setOf("seconds", "expected_seconds"), body.keys().asSequence().toSet())
        assertEquals(86_400L, body.getLong("seconds")); assertEquals(0L, body.getLong("expected_seconds"))

        next = Connection(200, """{"retention_seconds":3600}""")
        assertThrows(FerryProtocolException::class.java) { runBlocking { client.setTimelineRetention(server, "device", work.id, 0, 3_600) } }
        next = Connection(409, """{"error":{"code":"timeline_changed","message":"changed"}}""")
        val conflict = runCatching { client.setTimelineRetention(server, "device", work.id, 0, 3_600) }.exceptionOrNull() as FerryApiException
        assertEquals(409, conflict.status); assertEquals("timeline_changed", conflict.code)
        val count = sent.size
        assertThrows(IllegalArgumentException::class.java) { runBlocking { client.timelineRetention(server, "device", "../x") } }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { client.timelineRetention(server, "device", work.id, 30) } }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { client.setTimelineRetention(server, "device", work.id, 59, 0) } }
        assertEquals(count, sent.size)
    }

    // ---- Composer expiry ------------------------------------------------------------------------

    @Test fun aConfirmedTextSendReturnsTheChoiceToTheDefault() = runTest {
        val peer = Peer()
        val settings = Settings(display = DisplayOptions(defaultExpiry = 86_400))
        val model = connected(peer, settings)
        assertEquals(86_400L, model.state.value.expiryChoice)
        model.chooseExpiry(300); model.updateDraft("one"); model.send(); runCurrent()
        assertEquals("one" to 300L, peer.texts.last())
        assertEquals(86_400L, model.state.value.expiryChoice); assertNull(model.state.value.expiryOverride)
        model.updateDraft("two"); model.send(); runCurrent()
        assertEquals("two" to 86_400L, peer.texts.last())
        model.chooseExpiry(0); model.updateDraft("three"); model.send(); runCurrent()
        assertEquals("three" to null, peer.texts.last()); assertEquals(86_400L, model.state.value.expiryChoice)
        // Out-of-range picks are ignored.
        model.chooseExpiry(59); assertEquals(86_400L, model.state.value.expiryChoice)
        model.setDefaultExpiry(3_600)
        assertEquals(3_600L, settings.display.defaultExpiry); assertEquals(3_600L, model.state.value.expiryChoice)
        model.setDefaultExpiry(31_536_001); assertEquals(3_600L, settings.display.defaultExpiry)
        model.disconnect()
    }

    @Test fun aFailedOrIgnoredSendKeepsTheChoice() = runTest {
        val peer = Peer().apply { textResult = { _, _ -> throw FerryApiException(500, "internal", "Server failed.") } }
        val model = connected(peer)
        model.chooseExpiry(3_600); model.updateDraft("keep"); model.send(); runCurrent()
        assertEquals(3_600L, model.state.value.expiryChoice); assertEquals("keep", model.state.value.draft)
        assertEquals("Server failed.", model.state.value.sendError)
        // A server that silently drops the field stores a message without expiry. Say so; never resend.
        peer.textResult = { text, _ -> text(text, null) }
        model.send(); runCurrent()
        assertEquals(listOf("keep" to 3_600L, "keep" to 3_600L), peer.texts); assertEquals("", model.state.value.draft)
        assertTrue(model.state.value.sendError!!.contains("did not apply the expiry"))
        assertEquals(3_600L, model.state.value.expiryChoice)
        model.disconnect()
    }

    @Test fun everyFileOfOneSendSharesTheChoiceAndARetryKeepsIt() = runTest {
        var failB = true
        val peer = Peer().apply { fileResult = { file, expires ->
            if (file.uri == "b" && failB) { failB = false; throw FerryApiException(500, "internal", "Upload failed.") }
            file(file, expires)
        } }
        val model = connected(peer, content = Files)
        model.chooseExpiry(300)
        model.finishFilePick(model.beginFilePick(), listOf("a", "b", "c")); runCurrent()
        assertEquals(3, model.state.value.files.size)
        model.send(); runCurrent()
        assertEquals(listOf("a" to 300L, "b" to 300L), peer.files.map { it.first to it.third })
        assertEquals(300L, model.state.value.expiryChoice) // A failed send keeps it.
        model.chooseExpiry(3_600) // Changing it now cannot split the group that already started.
        model.send(); runCurrent()
        assertEquals(listOf("a", "b", "b", "c"), peer.files.map { it.first })
        assertEquals(listOf(300L, 300L, 300L, 300L), peer.files.map { it.third })
        assertEquals(1, peer.files.map { it.second }.distinct().size); assertTrue(peer.files.first().second != null)
        assertTrue(model.state.value.files.isEmpty())
        assertEquals(0L, model.state.value.expiryChoice) // The whole queue was confirmed.
        model.disconnect()
    }

    @Test fun switchingTimelineOrServerReturnsToTheDefaultAndTheAgentTimelineHasNoExpiry() = runTest {
        val peer = Peer().apply { catalog = listOf(TimelineInfo("default", "Default"), work, agent) }
        val model = connected(peer)
        model.chooseExpiry(300); model.requestTimeline(work); runCurrent()
        assertEquals(work.id, model.state.value.timelineId); assertEquals(0L, model.state.value.expiryChoice)
        model.requestTimeline(agent); runCurrent()
        model.chooseExpiry(300); assertEquals(0L, model.state.value.expiryChoice)
        model.requestTimeline(work); runCurrent(); model.chooseExpiry(3_600)
        model.updateServerAddress("http://10.0.0.3:42817"); model.connect(); runCurrent()
        assertEquals(ConnectionPhase.CONNECTED, model.state.value.phase); assertEquals(0L, model.state.value.expiryChoice)
        model.disconnect()
    }

    // ---- Auto-cleanup ---------------------------------------------------------------------------

    @Test fun turningOnPreviewsAndAsksBeforeTheOneWrite() = runTest {
        val peer = Peer().apply { affected = 3 }
        val model = connected(peer)
        assertNull(model.state.value.timeline.retentionSeconds)
        val catalogReads = peer.timelineReads
        model.openAutoCleanup(); runCurrent()
        assertEquals(0L, model.state.value.autoCleanup?.expected); assertEquals(listOf("default" to null), peer.reads)
        model.saveAutoCleanup(86_400); runCurrent()
        assertEquals("default" to 86_400L, peer.reads.last())
        assertEquals(RetentionReview(86_400, 3), model.state.value.autoCleanup?.confirm); assertTrue(peer.writes.isEmpty())
        model.reviewAutoCleanupChoices() // Cancel on the confirmation changes nothing.
        assertNull(model.state.value.autoCleanup?.confirm); assertTrue(peer.writes.isEmpty())
        model.saveAutoCleanup(86_400); runCurrent(); model.confirmAutoCleanup(); runCurrent()
        assertEquals(listOf(Triple("default", 86_400L, 0L)), peer.writes)
        assertNull(model.state.value.autoCleanup)
        assertEquals(86_400L, model.state.value.timeline.retentionSeconds)
        assertEquals(86_400L, model.state.value.timelines.first().retentionSeconds)
        assertEquals(catalogReads + 1, peer.timelineReads) // The catalog is read again after saving.
        model.disconnect()
    }

    @Test fun lengtheningOrTurningOffWritesWithoutAPreviewAndShorteningAsks() = runTest {
        val peer = Peer().apply { stored["default"] = 3_600 }
        val model = connected(peer)
        assertEquals(3_600L, model.state.value.timeline.retentionSeconds) // the header subtitle's source
        model.openAutoCleanup(); runCurrent(); model.saveAutoCleanup(86_400); runCurrent()
        assertEquals(listOf(Triple("default", 86_400L, 3_600L)), peer.writes); assertNull(model.state.value.autoCleanup)
        model.openAutoCleanup(); runCurrent(); model.saveAutoCleanup(86_400); runCurrent() // unchanged: just closes
        assertNull(model.state.value.autoCleanup); assertEquals(1, peer.writes.size)
        model.openAutoCleanup(); runCurrent(); model.saveAutoCleanup(0); runCurrent()
        assertEquals(Triple("default", 0L, 86_400L), peer.writes.last()); assertNull(model.state.value.timeline.retentionSeconds)
        peer.stored["default"] = 86_400
        model.openAutoCleanup(); runCurrent(); model.saveAutoCleanup(3_600); runCurrent()
        assertEquals(RetentionReview(3_600, 0), model.state.value.autoCleanup?.confirm); assertEquals(2, peer.writes.size)
        model.confirmAutoCleanup(); runCurrent()
        assertEquals(Triple("default", 3_600L, 86_400L), peer.writes.last())
        assertTrue(peer.reads.none { it.second != null && it.second!! > 3_600L }) // only the turn-on/shortening was previewed
        model.disconnect()
    }

    @Test fun aConflictReloadsTheCurrentSettingAndNeverRetries() = runTest {
        val peer = Peer()
        val model = connected(peer)
        model.openAutoCleanup(); runCurrent(); model.saveAutoCleanup(300); runCurrent()
        peer.stored["default"] = 3_600 // another device
        peer.write = { _, _, _ -> throw FerryApiException(409, "timeline_changed", "changed") }
        model.confirmAutoCleanup(); runCurrent()
        val panel = model.state.value.autoCleanup!!
        assertEquals(CLEANUP_CHANGED, panel.error); assertEquals(3_600L, panel.expected); assertNull(panel.confirm)
        assertEquals(false, panel.busy); assertEquals(3_600L, model.state.value.timeline.retentionSeconds)
        advanceTimeBy(30_000); runCurrent()
        assertEquals(1, peer.writes.size)
        // A preview that already sees another device's change asks for a review instead of a confirmation.
        peer.stored["default"] = 600
        model.saveAutoCleanup(300); runCurrent()
        assertEquals(CLEANUP_CHANGED, model.state.value.autoCleanup?.error); assertEquals(600L, model.state.value.autoCleanup?.expected)
        assertNull(model.state.value.autoCleanup?.confirm); assertEquals(1, peer.writes.size)
        model.disconnect()
    }

    @Test fun repliesThatOutliveTheDialogOrTimelineAreDropped() = runTest {
        val read = CompletableDeferred<TimelineRetention>()
        val peer = Peer()
        val model = connected(peer)
        peer.read = { _, _ -> withContext(NonCancellable) { read.await() } }
        model.openAutoCleanup(); runCurrent(); assertEquals(true, model.state.value.autoCleanup?.busy)
        model.requestTimeline(work); runCurrent()
        assertNull(model.state.value.autoCleanup)
        read.complete(TimelineRetention(600)); runCurrent()
        assertNull(model.state.value.autoCleanup); assertNull(model.state.value.timelines.first().retentionSeconds)

        peer.read = { tl, _ -> TimelineRetention(peer.stored[tl] ?: 0) }
        peer.stored[work.id] = 3_600
        val write = CompletableDeferred<Long>()
        peer.write = { tl, seconds, _ -> withContext(NonCancellable) { write.await() }.also { peer.stored[tl] = seconds } }
        model.openAutoCleanup(); runCurrent(); model.saveAutoCleanup(86_400); runCurrent()
        assertEquals(true, model.state.value.autoCleanup?.saving)
        model.closeAutoCleanup(); assertEquals(true, model.state.value.autoCleanup?.saving) // a sent change reports first
        val catalogReads = peer.timelineReads
        model.requestTimeline(TimelineInfo("default", "Default")); runCurrent()
        write.complete(86_400); runCurrent()
        assertEquals("default", model.state.value.timelineId); assertNull(model.state.value.autoCleanup)
        assertEquals(catalogReads, peer.timelineReads)
        // Only the read that opened the dialog was applied, never the write that outlived it.
        assertEquals(3_600L, model.state.value.timelines.single { it.id == work.id }.retentionSeconds)

        // Closing drops a late read too; reopening starts a fresh one.
        val late = CompletableDeferred<TimelineRetention>()
        peer.read = { _, _ -> withContext(NonCancellable) { late.await() } }
        model.openAutoCleanup(); runCurrent(); model.closeAutoCleanup()
        late.complete(TimelineRetention(300)); runCurrent()
        assertNull(model.state.value.autoCleanup); assertNull(model.state.value.timeline.retentionSeconds)
        model.disconnect()
    }

    @Test fun aRenameKeepsTheTimelinesAutoCleanup() = runTest {
        val peer = Peer().apply { stored[work.id] = 3_600 }
        val model = connected(peer)
        model.requestTimeline(model.state.value.timelines.single { it.id == work.id }); runCurrent() // as the drawer does
        assertEquals(3_600L, model.state.value.timeline.retentionSeconds)
        model.openTimelineEditor(TimelineEdit.Rename); model.saveTimelineName("Projects"); runCurrent()
        assertEquals(TimelineInfo(work.id, "Projects", retentionSeconds = 3_600), model.state.value.timeline)
        assertEquals(3_600L, model.state.value.timelines.single { it.id == work.id }.retentionSeconds)
        model.disconnect()
    }

    @Test fun anOlderServerSaysAutoCleanupIsUnavailable() = runTest {
        val peer = Peer().apply { read = { _, _ -> throw FerryApiException(404, "http_error", "Ferry Server returned HTTP 404") } }
        val model = connected(peer)
        model.openAutoCleanup(); runCurrent()
        val panel = model.state.value.autoCleanup!!
        assertEquals("Auto-cleanup is not available on this server. Check for a Ferry server update.", panel.error)
        assertNull(panel.expected); assertEquals(false, panel.busy)
        model.saveAutoCleanup(300); runCurrent(); assertTrue(peer.writes.isEmpty())
        model.closeAutoCleanup(); assertNull(model.state.value.autoCleanup)
        model.disconnect()
    }

    // ---- Fixtures -------------------------------------------------------------------------------

    private fun TestScope.connected(peer: Peer, settings: Settings = Settings(), content: ContentStore = NoContent): FerryViewModel {
        val model = FerryViewModel(peer, Credentials(), settings, content, "Android", this, StandardTestDispatcher(testScheduler),
            elapsedMillis = { testScheduler.currentTime })
        model.updateServerAddress("http://10.0.0.2:42817")
        model.connect()
        runCurrent()
        assertEquals(ConnectionPhase.CONNECTED, model.state.value.phase)
        return model
    }

    private var nextSequence = 1L
    private fun nextId() = (nextSequence++).toString(16).padStart(32, '0')

    private fun text(body: String, expires: Long?): FerryMessage = nextId().let {
        FerryMessage.Text(it, nextSequence, "Pixel", DeviceKind.ANDROID, "2026-08-30T10:00:00Z", body, isCurrentDevice = true,
            expiresAt = expires?.let { "2026-08-30T11:00:00Z" })
    }

    private fun file(file: SelectedContent, expires: Long?): FerryMessage = nextId().let {
        FerryMessage.File(it, nextSequence, "Pixel", DeviceKind.ANDROID, "2026-08-30T10:00:00Z",
            FerryFile(file.name, file.mediaType, 1, "/api/v1/files/$it"), isCurrentDevice = true, expiresAt = expires?.let { "2026-08-30T11:00:00Z" })
    }

    private inner class Peer : FerryService {
        var catalog = listOf(TimelineInfo("default", "Default"), work)
        val stored = mutableMapOf<String, Long>()
        var affected = 0L
        var timelineReads = 0
        override suspend fun timelines(endpoint: ServerEndpoint, token: String): List<TimelineInfo> {
            timelineReads++
            return catalog.map { it.copy(retentionSeconds = stored[it.id]?.takeIf { s -> s > 0 }) }
        }
        val reads = mutableListOf<Pair<String, Long?>>()
        var read: suspend (String, Long?) -> TimelineRetention = { tl, seconds -> TimelineRetention(stored[tl] ?: 0, seconds?.let { affected }) }
        override suspend fun timelineRetention(endpoint: ServerEndpoint, token: String, id: String, seconds: Long?): TimelineRetention {
            reads += id to seconds; return read(id, seconds)
        }
        val writes = mutableListOf<Triple<String, Long, Long>>()
        var write: suspend (String, Long, Long) -> Long = { tl, seconds, expected ->
            if ((stored[tl] ?: 0) != expected) throw FerryApiException(409, "timeline_changed", "changed")
            stored[tl] = seconds; seconds
        }
        override suspend fun setTimelineRetention(endpoint: ServerEndpoint, token: String, id: String, seconds: Long, expected: Long): Long {
            writes += Triple(id, seconds, expected); return write(id, seconds, expected)
        }
        val texts = mutableListOf<Pair<String, Long?>>()
        var textResult: suspend (String, Long?) -> FerryMessage = { body, expires -> text(body, expires) }
        override suspend fun sendText(endpoint: ServerEndpoint, token: String, text: String) = sendText(endpoint, token, text, null)
        override suspend fun sendText(endpoint: ServerEndpoint, token: String, text: String, expiresIn: Long?): FerryMessage {
            texts += text to expiresIn; return textResult(text, expiresIn)
        }
        val files = mutableListOf<Triple<String, String?, Long?>>()
        var fileResult: suspend (SelectedContent, Long?) -> FerryMessage = { content, expires -> file(content, expires) }
        override suspend fun sendFile(endpoint: ServerEndpoint, token: String, file: SelectedContent, batchId: String?) =
            sendFile(endpoint, token, file, batchId, null)
        override suspend fun sendFile(endpoint: ServerEndpoint, token: String, file: SelectedContent, batchId: String?, expiresIn: Long?): FerryMessage {
            files += Triple(file.uri, batchId, expiresIn); return fileResult(file, expiresIn)
        }
        // Like the current server, the rename reply carries only the ID and name.
        override suspend fun renameTimeline(endpoint: ServerEndpoint, token: String, id: String, name: String, expectedName: String) = TimelineInfo(id, name)
        override suspend fun join(endpoint: ServerEndpoint, deviceName: String, password: String) = AccessClaim(me, "token")
        override suspend fun history(endpoint: ServerEndpoint, token: String, kind: History, before: Long) =
            HistoryPage(SearchPage(emptyList(), 0L), 0L, 0L, 0L, 0L)
        override suspend fun messages(endpoint: ServerEndpoint, token: String, after: Long, afterRetraction: Long, afterEdit: Long, afterFavorite: Long?, afterTag: Long?) =
            MessagesPage(emptyList(), after, nextRetractionCursor = afterRetraction, nextEditCursor = afterEdit, nextFavoriteCursor = afterFavorite)
        override suspend fun access(endpoint: ServerEndpoint, token: String, newPassword: String?): Boolean = error("unexpected")
        override suspend fun session(endpoint: ServerEndpoint, token: String): FerryDevice = error("unexpected")
        override suspend fun serverStorage(endpoint: ServerEndpoint, token: String): ServerStorage = error("unexpected")
        override suspend fun search(endpoint: ServerEndpoint, token: String, query: SearchQuery, before: Long): SearchPage = error("unexpected")
        override suspend fun liveMessage(endpoint: ServerEndpoint, token: String, id: String, sequence: Long, afterRetraction: Long): FerryMessage? = error("unexpected")
        override suspend fun linkPreview(endpoint: ServerEndpoint, token: String, id: String, url: String): LinkPreview = error("unexpected")
        override suspend fun setFavorite(endpoint: ServerEndpoint, token: String, id: String, favorite: Boolean): FavoriteChange = error("unexpected")
        override suspend fun editText(endpoint: ServerEndpoint, token: String, id: String, text: String, expectedEditSequence: Long): FerryMessage.Text = error("unexpected")
        override suspend fun retract(endpoint: ServerEndpoint, token: String, id: String) = error("unexpected")
        override suspend fun download(endpoint: ServerEndpoint, token: String, file: FerryFile, destinationUri: String, onProgress: (Long) -> Unit) = error("unexpected")
        override suspend fun playbackUrl(endpoint: ServerEndpoint, token: String, message: FerryMessage.File): String = error("unexpected")
        override suspend fun attachment(endpoint: ServerEndpoint, token: String, file: FerryFile): ByteArray = error("unexpected")
    }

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

    private object Files : ContentStore by NoContent {
        override suspend fun describe(uri: String) = SelectedContent(uri, "$uri.txt", "text/plain", 1)
    }

    private class Connection(private val status: Int, body: String, private val type: String = "application/json") :
        HttpURLConnection(URL("http://127.0.0.1")) {
        private val bytes = body.toByteArray()
        var target = ""
        val sent = ByteArrayOutputStream()
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getResponseCode() = status
        override fun getContentType() = type
        override fun getInputStream(): java.io.InputStream = ByteArrayInputStream(bytes)
        override fun getErrorStream() = if (status in 200..299) null else ByteArrayInputStream(bytes)
        override fun getOutputStream(): java.io.OutputStream = sent
    }
}
