package com.max1874.ferry

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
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
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NotificationsTest {
    private val origin = "http://10.0.0.2:42817"
    private val server = ServerEndpoint.parse(origin)
    private val default = TimelineInfo(ServerEndpoint.DEFAULT_TIMELINE, "Default")
    private val work = TimelineInfo("0123456789abcdef0123456789abcdef", "Work")
    private val agent = TimelineInfo("fedcba9876543210fedcba9876543210", "Agent", protected = true)

    private fun text(n: Long, body: String = "Text $n", mine: Boolean = false, sender: String = "Mac", agentRow: Boolean = false) =
        FerryMessage.Text("%032x".format(n), n, sender, DeviceKind.MAC, "2026-08-30T10:00:00Z", body, isCurrentDevice = mine, agent = agentRow)

    private fun file(n: Long, name: String = "photo$n.jpg", mine: Boolean = false) = FerryMessage.File(
        "%032x".format(n), n, "Pixel 9", DeviceKind.ANDROID, "2026-08-30T10:00:00Z",
        FerryFile(name, "image/jpeg", 10, "/api/v1/files/${"%032x".format(n)}"), isCurrentDevice = mine)

    // ---- Preferences ------------------------------------------------------------------------------

    @Test fun preferencesDefaultWhenAbsentAndRoundTripAsJson() {
        val defaults = NotificationPrefs()
        assertTrue(defaults.agentReplies); assertFalse(defaults.newMessages); assertEquals(NotifyScope.All, defaults.timelines)
        assertTrue(defaults.selected.isEmpty()); assertFalse(defaults.filesOnly); assertFalse(defaults.showPreview)
        assertEquals(defaults, NotificationPrefs.decode("{}"))
        assertEquals(defaults, NotificationPrefs.decode("not json"))
        assertEquals(defaults, MemoryNotificationStore().prefs)
        val custom = NotificationPrefs(agentReplies = false, newMessages = true, timelines = NotifyScope.Selected,
            selected = setOf(work.id, "default"), filesOnly = true, showPreview = true)
        assertEquals(custom, NotificationPrefs.decode(custom.encode()))
        val json = JSONObject(custom.encode())
        assertEquals(setOf("agentReplies", "newMessages", "timelines", "selected", "filesOnly", "showPreview", "muted"), json.keys().asSequence().toSet())
        assertEquals("selected", json.getString("timelines"))
        assertEquals(listOf("0123456789abcdef0123456789abcdef", "default"), List(json.getJSONArray("selected").length()) { json.getJSONArray("selected").getString(it) })
        // One missing field keeps its default; unknown or malformed values never select anything.
        assertEquals(NotificationPrefs(newMessages = true), NotificationPrefs.decode("""{"newMessages":true}"""))
        val odd = NotificationPrefs.decode("""{"timelines":"some","selected":["default","../x",7,"${"A".repeat(32)}"]}""")
        assertEquals(NotifyScope.All, odd.timelines); assertEquals(setOf("default"), odd.selected)
        val store = MemoryNotificationStore()
        store.prefs = custom
        assertEquals(custom, store.prefs)
    }

    // ---- The notify decision ----------------------------------------------------------------------

    @Test fun decisionSkipsOwnDeviceViewedTimelineAndUnwantedKinds() {
        val all = NotificationPrefs(newMessages = true)
        assertEquals(FerryAlert(work.id, false, "New message in Work"), alertFor(text(1), work, all, viewing = false, hidePreview = false))
        assertNull(alertFor(text(1, mine = true), work, all, viewing = false, hidePreview = false))
        assertNull(alertFor(file(1, mine = true), work, all, viewing = false, hidePreview = false))
        assertNull(alertFor(text(1), work, all, viewing = true, hidePreview = false))
        assertNull(alertFor(text(1), work, NotificationPrefs(), viewing = false, hidePreview = false)) // New messages off by default.

        val files = all.copy(filesOnly = true)
        assertNull(alertFor(text(1), work, files, viewing = false, hidePreview = false))
        assertEquals("New message in Work", alertFor(file(2), work, files, viewing = false, hidePreview = false)?.title)

        val selected = all.copy(timelines = NotifyScope.Selected, selected = setOf(work.id))
        assertEquals(work.id, alertFor(text(1), work, selected, viewing = false, hidePreview = false)?.timeline)
        assertNull(alertFor(text(1), default, selected, viewing = false, hidePreview = false))
        assertTrue(selected.watches(work)); assertFalse(selected.watches(default))
    }

    @Test fun agentRepliesComeOnlyFromConnectorRowsInTheManagedTimeline() {
        val reply = text(5, "Done.", sender = "Agent", agentRow = true)
        val off = NotificationPrefs(agentReplies = false, newMessages = true)
        assertEquals(FerryAlert(agent.id, true, "The Agent replied"), alertFor(reply, agent, NotificationPrefs(), viewing = false, hidePreview = false))
        assertNull(alertFor(reply, agent, NotificationPrefs(), viewing = true, hidePreview = false))
        assertNull(alertFor(reply, agent, off, viewing = false, hidePreview = false)) // Agent replies off wins over New messages.
        // Another device's prompt in the managed timeline is an ordinary message.
        assertNull(alertFor(text(6, "prompt"), agent, NotificationPrefs(), viewing = false, hidePreview = false))
        assertEquals(FerryAlert(agent.id, false, "New message in Agent"), alertFor(text(6, "prompt"), agent, off, viewing = false, hidePreview = false))
        // Only the protected catalog entry makes an agent row a reply.
        assertEquals(FerryAlert(work.id, false, "New message in Work"), alertFor(reply, work, off, viewing = false, hidePreview = false))
        assertNull(alertFor(reply, work, NotificationPrefs(), viewing = false, hidePreview = false))
        assertTrue(NotificationPrefs().watches(agent)); assertFalse(NotificationPrefs().watches(work))
    }

    @Test fun previewShowsSenderAndFirstHundredCharactersOrFilenameAndNeverWhileLocked() {
        val preview = NotificationPrefs(newMessages = true, showPreview = true)
        val long = "😀" + "a".repeat(120) + "\n\nend"
        val alert = alertFor(text(1, long), work, preview, viewing = false, hidePreview = false)!!
        assertEquals("Work", alert.title)
        assertEquals("Mac: 😀" + "a".repeat(99) + "…", alert.text)
        assertEquals("New message in Work", alert.publicTitle)
        assertEquals("Mac: two lines", alertFor(text(2, "  two\n lines "), work, preview, viewing = false, hidePreview = false)?.text)
        assertEquals("Pixel 9: report.pdf", alertFor(file(3, "report.pdf"), work, preview, viewing = false, hidePreview = false)?.text)
        val reply = alertFor(text(4, "Here you go", sender = "Agent", agentRow = true), agent, preview, viewing = false, hidePreview = false)!!
        assertEquals("Agent: Here you go", reply.text); assertEquals("The Agent replied", reply.publicTitle)
        // A local opening lock hides every preview, whatever the option says.
        assertEquals(FerryAlert(work.id, false, "New message in Work"), alertFor(text(1, long), work, preview, viewing = false, hidePreview = true))
        assertEquals(FerryAlert(agent.id, true, "The Agent replied"),
            alertFor(text(4, "Here you go", sender = "Agent", agentRow = true), agent, preview, viewing = false, hidePreview = true))
        assertEquals(100, previewText("b".repeat(100)).length)
        assertEquals(listOf(FerryAlert(work.id, false, "Work", "Mac: 2", count = 2, publicTitle = "New message in Work")),
            summarize(listOf(alertFor(text(1, "1"), work, preview, false, false)!!, alertFor(text(2, "2"), work, preview, false, false)!!)))
    }

    // ---- Cursors ----------------------------------------------------------------------------------

    @Test fun cursorsSeedOnceClaimOnceAndBelongToOneServer() {
        val store = MemoryNotificationStore()
        assertNull(store.claim(origin, work.id, 9)) // Never claim before a seed.
        store.seed(origin, work.id, 7)
        store.seed(origin, work.id, 3)
        assertEquals(7L, store.cursor(origin, work.id))
        assertEquals(7L, store.claim(origin, work.id, 9))
        assertEquals(9L, store.claim(origin, work.id, 9)) // A second reader of the same page claims nothing new.
        assertEquals(9L, store.claim(origin, work.id, 8)) // Never moves back.
        assertNull(store.cursor("http://other:1", work.id))
        store.seed(origin, default.id, 2)
        store.retain(origin, setOf(default.id))
        assertNull(store.cursor(origin, work.id)); assertEquals(2L, store.cursor(origin, default.id))
        store.seed("http://other:1", work.id, 1) // A new server replaces the old server's cursors.
        assertNull(store.cursor(origin, default.id))
        store.clearCursors()
        assertNull(store.cursor("http://other:1", work.id))
    }

    @Test fun clientReadsLiveArrivalsAndTheHeadCursorOfTheScopedTimeline() = runBlocking {
        val urls = mutableListOf<String>()
        var body = ""
        val client = FerryClient(NoContent, openConnection = { urls += it.toString(); Connection(body.toByteArray()) })
        body = """{"messages":[],"next_cursor":5,"retracted_ids":[],"next_retraction_cursor":0}"""
        assertEquals(5L, client.arrivals(server.scoped(work.id), "token", 5, NOTIFY_PAGE).nextCursor)
        client.arrivals(server, "token", 0, 1)
        body = """{"messages":[],"has_more":false,"next_before":0,"favorite_changes":[],"next_cursor":41,"next_retraction_cursor":2,"next_edit_cursor":3,"next_favorite_cursor":4}"""
        assertEquals(41L, client.headCursor(server.scoped(work.id), "token"))
        assertEquals(listOf("$origin/api/v1/timelines/${work.id}/messages?live_only=1&after=5&limit=4",
            "$origin/api/v1/messages?live_only=1&after=0&limit=1",
            "$origin/api/v1/timelines/${work.id}/messages?history=timeline&limit=1"), urls)
        assertTrue(runCatching { client.arrivals(server, "token", 0, NOTIFY_PAGE + 1) }.exceptionOrNull() is IllegalArgumentException)
    }

    // The server response is deliberately held while installation state changes. These exercise the actual
    // background pass, including its cursor writes, instead of only calling the notification text helper.
    private class DeliveryState(val store: MemoryNotificationStore) {
        var origin: String? = "http://10.0.0.2:42817"
        var token: String? = "original"
        var allowed = true
        var lock = false
        var unreadable = false
        val environment = NotificationEnvironment(origin = { origin }, credential = { token }, allowed = { allowed },
            prefs = { if (unreadable) error("policy unavailable") else store.prefs }, hidePreview = { lock })
    }

    private suspend fun TestScope.delayedPass(change: (DeliveryState) -> Unit, rows: List<FerryMessage>): Pair<List<FerryAlert>, Long?> {
        val store = MemoryNotificationStore().apply {
            prefs = NotificationPrefs(newMessages = true, showPreview = true)
            seed(origin, work.id, 0)
        }
        val state = DeliveryState(store)
        val entered = CompletableDeferred<Unit>()
        val response = CompletableDeferred<MessagesPage>()
        val service = object : FerryService by FerryClient(NoContent) {
            override suspend fun timelines(endpoint: ServerEndpoint, token: String) = listOf(work)
            override suspend fun arrivals(endpoint: ServerEndpoint, token: String, after: Long, limit: Int): MessagesPage {
                assertEquals("original", token)
                entered.complete(Unit)
                return response.await()
            }
        }
        val posted = mutableListOf<FerryAlert>()
        val pass = async {
            backgroundCheck(service, store, state.environment) { target, credential, alerts ->
                assertEquals(origin, target); assertEquals("original", credential)
                posted += alerts
            }
        }
        runCurrent()
        assertTrue("The forward request must be in flight before the policy changes", entered.isCompleted)
        change(state)
        response.complete(MessagesPage(rows, rows.maxOf { it.sequence }))
        pass.await()
        return posted to store.cursor(origin, work.id)
    }

    @Test fun enablingLockWhileResponseIsHeldRedactsItsLateDelivery() = runTest {
        val (posted, cursor) = delayedPass({ it.lock = true }, listOf(text(1, "private response")))
        assertEquals(listOf(FerryAlert(work.id, false, "New message in Work")), posted)
        assertEquals(1L, cursor)
    }

    @Test fun changingServerOrCredentialWhileResponseIsHeldCannotPostOrAdvanceOldCursor() = runTest {
        for (change in listOf<(DeliveryState) -> Unit>(
            { it.origin = "http://other:42817" }, { it.token = "replacement" }, { it.token = null }
        )) {
            val (posted, cursor) = delayedPass(change, listOf(text(1, "private response")))
            assertTrue(posted.isEmpty())
            assertEquals(0L, cursor)
        }
    }

    @Test fun disablingDeliveryOrUnreadablePolicyWhileResponseIsHeldFailsClosed() = runTest {
        for (change in listOf<(DeliveryState) -> Unit>(
            { it.allowed = false }, { it.unreadable = true },
            { it.store.prefs = NotificationPrefs(agentReplies = false, newMessages = false) },
            { it.store.prefs = NotificationPrefs(newMessages = true, timelines = NotifyScope.Selected, selected = setOf(default.id)) }
        )) {
            val (posted, cursor) = delayedPass(change, listOf(text(1, "private response")))
            assertTrue(posted.isEmpty())
            assertEquals(0L, cursor)
        }
    }

    @Test fun changingPreviewAndFileFiltersWhileResponseIsHeldUsesCurrentChoices() = runTest {
        val (hidden, _) = delayedPass({ it.store.prefs = it.store.prefs.copy(showPreview = false) }, listOf(text(1, "private response")))
        assertNull(hidden.single().text)
        val (files, _) = delayedPass({ it.store.prefs = it.store.prefs.copy(filesOnly = true) }, listOf(file(1, "kept.jpg"), text(2, "excluded")))
        assertEquals(1, files.single().count)
        assertEquals("Pixel 9: kept.jpg", files.single().text)
        assertTrue(files.single().file)
    }

    @Test fun lateHeadResponseCannotSeedACursorForAReplacedSession() = runTest {
        val store = MemoryNotificationStore().apply { prefs = NotificationPrefs(newMessages = true) }
        val state = DeliveryState(store)
        val response = CompletableDeferred<Long>()
        val entered = CompletableDeferred<Unit>()
        val service = object : FerryService by FerryClient(NoContent) {
            override suspend fun timelines(endpoint: ServerEndpoint, token: String) = listOf(work)
            override suspend fun headCursor(endpoint: ServerEndpoint, token: String): Long { entered.complete(Unit); return response.await() }
        }
        val pass = async { backgroundCheck(service, store, state.environment) { _, _, _ -> error("A seed must never post") } }
        runCurrent(); assertTrue(entered.isCompleted)
        state.token = "replacement"
        response.complete(42)
        pass.await()
        assertNull(store.cursor(origin, work.id))
    }

    private object NoContent : ContentStore {
        override suspend fun describe(uri: String) = SelectedContent(uri, "file", "application/octet-stream", 0)
        override fun open(uri: String) = ByteArrayInputStream(ByteArray(0))
        override fun create(uri: String) = ByteArrayOutputStream()
        override fun delete(uri: String) = true
    }

    private class Connection(private val body: ByteArray) : HttpURLConnection(URL("http://127.0.0.1")) {
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getResponseCode() = 200
        override fun getContentType() = "application/json"
        override fun getInputStream(): java.io.InputStream = ByteArrayInputStream(body)
    }
}
