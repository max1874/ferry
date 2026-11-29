package com.max1874.ferry

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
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
        assertEquals(setOf("agentReplies", "newMessages", "timelines", "selected", "filesOnly", "showPreview"), json.keys().asSequence().toSet())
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

    @Test fun firstCheckSeedsAtTheHeadWithoutAlertingForOldHistory() = runBlocking {
        val peer = Peer().apply { rows[work.id] = (1L..30L).map { text(it) }.toMutableList() }
        val store = MemoryNotificationStore()
        val prefs = NotificationPrefs(newMessages = true)
        val posts = mutableListOf<FerryAlert>()
        assertTrue(checkTimelines(peer, store, server, "token", listOf(work), prefs, false, pages = 8) { posts += it }.isEmpty())
        assertEquals(30L, store.cursor(origin, work.id))
        assertEquals(0, peer.arrivalReads)
        assertTrue(posts.isEmpty())

        peer.rows.getValue(work.id) += listOf(text(31, mine = true), text(32), file(33), text(34))
        checkTimelines(peer, store, server, "token", listOf(work), prefs, false, pages = 8) { posts += it }
        assertEquals(listOf(FerryAlert(work.id, false, "New message in Work", count = 3)), posts)
        assertEquals(34L, store.cursor(origin, work.id))
        assertEquals(listOf(30L, 34L), peer.arrivalAfters) // Two pages of at most four.
        assertTrue(peer.arrivalLimits.all { it == NOTIFY_PAGE })

        posts.clear()
        peer.rows.getValue(work.id) += text(35, mine = true)
        checkTimelines(peer, store, server, "token", listOf(work), prefs, false, pages = 8) { posts += it }
        assertTrue(posts.isEmpty()) // This device's own message moves the cursor and alerts nothing.
        assertEquals(35L, store.cursor(origin, work.id))
        assertTrue(peer.sends.isEmpty())
    }

    @Test fun aFailedReadKeepsTheCursorAndUnauthorizedStopsTheCheck() = runBlocking {
        val peer = Peer().apply { rows[work.id] = mutableListOf(text(1)); rows[default.id] = mutableListOf(text(1)) }
        val store = MemoryNotificationStore().apply { seed(origin, work.id, 1); seed(origin, default.id, 1) }
        val prefs = NotificationPrefs(newMessages = true)
        val posts = mutableListOf<FerryAlert>()
        peer.rows.getValue(work.id) += text(2); peer.rows.getValue(default.id) += text(2)
        peer.arrivalError = { id -> if (id == work.id) java.io.IOException("offline") else null }
        checkTimelines(peer, store, server, "token", listOf(work, default), prefs, false, pages = 8) { posts += it }
        assertEquals(1L, store.cursor(origin, work.id)) // Read again next time.
        assertEquals(listOf(default.id), posts.map { it.timeline })
        peer.arrivalError = { FerryApiException(401, "invalid_token", "gone") }
        val error = runCatching { checkTimelines(peer, store, server, "token", listOf(work), prefs, false, pages = 8) { posts += it } }.exceptionOrNull()
        assertEquals(401, (error as FerryApiException).status)
        // Pages read before a session ends are not claimed: [live] turns false, nothing advances.
        peer.arrivalError = { null }
        checkTimelines(peer, store, server, "token", listOf(work), prefs, false, pages = 8, live = { peer.arrivalReads < 4 }) { posts += it }
        assertEquals(1L, store.cursor(origin, work.id))
    }

    @Test fun backgroundJobChecksWatchedTimelinesAndCancelsItselfWhenItCannotHelp() = runBlocking {
        val peer = Peer().apply {
            catalog = listOf(default, work, agent)
            rows[default.id] = mutableListOf(text(1)); rows[work.id] = mutableListOf(text(1)); rows[agent.id] = mutableListOf(text(1))
        }
        val store = MemoryNotificationStore()
        val posts = mutableListOf<FerryAlert>()
        suspend fun run(credential: String? = "token", allowed: Boolean = true) =
            backgroundCheck(peer, store, origin, { credential }, allowed, hidePreview = false) { posts += it }
        store.prefs = NotificationPrefs(agentReplies = false)
        assertFalse(run()) // Both options are off: the job is not needed.
        assertEquals(0, peer.catalogReads)
        store.prefs = NotificationPrefs(newMessages = true, timelines = NotifyScope.Selected, selected = setOf(work.id))
        assertFalse(run(allowed = false))
        assertFalse(run(credential = null)) // The credential is gone.
        assertFalse(backgroundCheck(peer, store, null, { "token" }, true, false) { posts += it })
        assertTrue(run()) // Seeds Work and the managed timeline (Agent replies is on); Default is not watched.
        assertEquals(setOf(work.id, agent.id), peer.headReads.toSet())
        peer.rows.getValue(work.id) += text(2); peer.rows.getValue(default.id) += text(2)
        peer.rows.getValue(agent.id) += text(2, "Done", sender = "Agent", agentRow = true)
        assertTrue(run())
        assertEquals(setOf(FerryAlert(work.id, false, "New message in Work"), FerryAlert(agent.id, true, "The Agent replied")), posts.toSet())
        peer.catalogError = FerryApiException(401, "invalid_token", "revoked")
        assertFalse(run())
        peer.catalogError = java.io.IOException("offline")
        assertTrue(run())
        assertTrue(peer.sends.isEmpty())
    }

    @Test fun anAgentReplyToATurnStartedOnAnotherDeviceNotifiesOnlyWhileItsTimelineIsNotViewed() {
        val defaults = NotificationPrefs() // Agent replies on, New messages off.
        val reply = text(2, "Done", sender = "Agent", agentRow = true) // A reply never comes from this device.
        assertEquals(FerryAlert(agent.id, true, "The Agent replied"), alertFor(reply, agent, defaults, viewing = false, hidePreview = false))
        assertNull(alertFor(reply, agent, defaults, viewing = true, hidePreview = false))
        assertNull(alertFor(text(1, "From the PC"), agent, defaults, viewing = false, hidePreview = false)) // The PC's prompt itself.
        assertNull(alertFor(reply, agent, NotificationPrefs(agentReplies = false), viewing = false, hidePreview = false))
    }

    @Test fun withTheDefaultsTheClosedAppStillReportsAnAgentReplyToATurnFromThePc() = runBlocking {
        val peer = Peer().apply { catalog = listOf(default, agent); rows[default.id] = mutableListOf(text(1)); rows[agent.id] = mutableListOf(text(1)) }
        val store = MemoryNotificationStore() // NotificationPrefs(): only Agent replies, the default.
        val posts = mutableListOf<FerryAlert>()
        suspend fun run() = backgroundCheck(peer, store, origin, { "token" }, allowed = true, hidePreview = false) { posts += it }
        assertTrue(run()) // Stays scheduled; seeds only the managed timeline.
        assertEquals(listOf(agent.id), peer.headReads)
        peer.rows.getValue(agent.id) += listOf(text(2, "Summarize this", sender = "Mac"), text(3, "Done", sender = "Agent", agentRow = true))
        peer.rows.getValue(default.id) += text(2)
        assertTrue(run())
        assertEquals(listOf(FerryAlert(agent.id, true, "The Agent replied")), posts)
        assertTrue(run())
        assertEquals(1, posts.size) // Claimed once.
    }

    @Test fun theBackgroundJobIsScheduledForAgentRepliesAloneAndCancelledWhenEverythingIsOff() = runTest {
        val peer = Peer().apply { rows[default.id] = mutableListOf() }
        val host = FakeHost()
        val model = connected(peer, host) // Defaults: Agent replies only.
        assertEquals(true, host.schedules.last())
        model.enteredBackground() // Closing the app keeps it; nothing cancels it on the way out.
        assertEquals(true, host.schedules.last())
        model.enteredForeground()
        model.openSettings(); runCurrent()
        model.updateNotifications(NotificationPrefs(agentReplies = false))
        assertEquals(false, host.schedules.last())
        model.updateNotifications(NotificationPrefs())
        assertEquals(true, host.schedules.last())
        model.disconnect()
        assertEquals(false, host.schedules.last())
    }

    // ---- Background Agent wait --------------------------------------------------------------------

    @Test fun waitStopRulesArePure() {
        assertFalse(waitOver(now = 0, deadline = AGENT_WAIT_LIMIT_MS, foreground = false, agentReplies = true))
        assertTrue(waitOver(now = AGENT_WAIT_LIMIT_MS, deadline = AGENT_WAIT_LIMIT_MS, foreground = false, agentReplies = true))
        assertTrue(waitOver(now = 0, deadline = AGENT_WAIT_LIMIT_MS, foreground = true, agentReplies = true))
        assertTrue(waitOver(now = 0, deadline = AGENT_WAIT_LIMIT_MS, foreground = false, agentReplies = false))
        assertEquals(30 * 60_000L, AGENT_WAIT_LIMIT_MS)
        for (state in listOf("failed", "cancelled", "unknown")) assertEquals(WaitEnd.Ended, receiptEnd(state))
        assertEquals(WaitEnd.Stopped, receiptEnd("completed"))
        for (state in listOf("queued", "claimed", null)) assertNull(receiptEnd(state))

        val receipts = listOf(AgentReceiptView("a".repeat(32), 2, "completed"), AgentReceiptView("b".repeat(32), 1, "claimed"))
        assertEquals("b".repeat(32), FerryUiState(deviceName = "Pixel", timeline = agent, agent = AgentPanel(receipts = receipts)).waitingTurn())
        assertEquals("c".repeat(32), FerryUiState(deviceName = "Pixel", timeline = agent,
            agent = AgentPanel(pending = AgentSubmission("c".repeat(32), unknown = true), receipts = receipts)).waitingTurn())
        assertNull(FerryUiState(deviceName = "Pixel", timeline = agent, agent = AgentPanel(pending = AgentSubmission("", media = true))).waitingTurn())
        assertNull(FerryUiState(deviceName = "Pixel", timeline = work, agent = AgentPanel(receipts = receipts)).waitingTurn())
        assertNull(FerryUiState(deviceName = "Pixel", timeline = agent, agent = AgentPanel(receipts = receipts.take(1))).waitingTurn())
    }

    private val turn = "9".repeat(32)
    private fun waitFor(after: Long = 1) = AgentWait(origin, agent.id, agent.name, turn, after)

    private fun TestScope.environment(posts: MutableList<FerryAlert>, session: () -> String? = { "token" }, foreground: () -> Boolean = { false },
                                      prefs: NotificationPrefs = NotificationPrefs(), hide: Boolean = false) = WaitEnvironment(
        clock = { testScheduler.currentTime }, sleep = { delay(it) }, session = session, foreground = foreground,
        prefs = { prefs }, hidePreview = { hide }, post = { posts += it })

    @Test fun waitPostsTheAgentReplyThenStops() = runTest {
        val peer = Peer().apply { rows[agent.id] = mutableListOf(text(1)) }
        peer.onReceipt = { reads -> if (reads == 3) peer.rows.getValue(agent.id) += text(2, "Done", sender = "Agent", agentRow = true); "claimed" }
        val posts = mutableListOf<FerryAlert>()
        val end = followAgentTurn(peer, MemoryNotificationStore(), waitFor(), environment(posts, prefs = NotificationPrefs(showPreview = true)))
        assertEquals(WaitEnd.Replied, end)
        assertEquals(listOf(FerryAlert(agent.id, true, "Agent", "Agent: Done", publicTitle = "The Agent replied")), posts)
        assertEquals(3, peer.receiptReads)
        assertEquals(3 * AGENT_WAIT_POLL_MS, testScheduler.currentTime)
        assertTrue(peer.sends.isEmpty())
    }

    @Test fun waitEndsOnASettledReceipt() = runTest {
        for ((state, expected) in listOf("failed" to WaitEnd.Ended, "cancelled" to WaitEnd.Ended, "completed" to WaitEnd.Stopped)) {
            val peer = Peer().apply { rows[agent.id] = mutableListOf(text(1)); onReceipt = { state } }
            val posts = mutableListOf<FerryAlert>()
            assertEquals(expected, followAgentTurn(peer, MemoryNotificationStore(), waitFor(), environment(posts)))
            assertEquals(if (expected == WaitEnd.Ended) listOf(FerryAlert(agent.id, true, "The Agent turn ended")) else emptyList<FerryAlert>(), posts)
        }
        // A reply committed with the completion still arrives as the reply, not as "ended".
        val peer = Peer().apply { rows[agent.id] = mutableListOf(text(1)) }
        peer.onReceipt = { peer.rows.getValue(agent.id) += text(2, "x", sender = "Agent", agentRow = true); "completed" }
        val posts = mutableListOf<FerryAlert>()
        assertEquals(WaitEnd.Replied, followAgentTurn(peer, MemoryNotificationStore(), waitFor(), environment(posts, hide = true)))
        assertEquals(listOf(FerryAlert(agent.id, true, "The Agent replied")), posts)
        // A turn this device does not have (never admitted) has nothing to follow.
        val missing = Peer().apply { rows[agent.id] = mutableListOf(text(1)); receiptError = FerryApiException(404, "not_found", "no") }
        assertEquals(WaitEnd.Stopped, followAgentTurn(missing, MemoryNotificationStore(), waitFor(), environment(mutableListOf())))
    }

    @Test fun waitStopsAfterThirtyMinutesOnReturnOrWhenTheCredentialIsGone() = runTest {
        val peer = Peer().apply { rows[agent.id] = mutableListOf(text(1)); onReceipt = { "queued" } }
        assertEquals(WaitEnd.Stopped, followAgentTurn(peer, MemoryNotificationStore(), waitFor(), environment(mutableListOf())))
        assertTrue(testScheduler.currentTime >= AGENT_WAIT_LIMIT_MS && testScheduler.currentTime < AGENT_WAIT_LIMIT_MS + AGENT_WAIT_POLL_MS)

        val returned = Peer().apply { rows[agent.id] = mutableListOf(text(1)) }
        assertEquals(WaitEnd.Stopped, followAgentTurn(returned, MemoryNotificationStore(), waitFor(), environment(mutableListOf(), foreground = { true })))
        assertEquals(0, returned.receiptReads + returned.arrivalReads)
        assertEquals(WaitEnd.Stopped, followAgentTurn(returned, MemoryNotificationStore(), waitFor(),
            environment(mutableListOf(), prefs = NotificationPrefs(agentReplies = false))))
        assertEquals(0, returned.receiptReads + returned.arrivalReads)

        var rounds = 0
        val gone = Peer().apply { rows[agent.id] = mutableListOf(text(1)); onReceipt = { "claimed" } }
        assertEquals(WaitEnd.Stopped, followAgentTurn(gone, MemoryNotificationStore(), waitFor(), environment(mutableListOf(), session = {
            if (++rounds > 2) null else "token" })))
        assertEquals(2, gone.receiptReads)

        val revoked = Peer().apply { rows[agent.id] = mutableListOf(text(1)); arrivalError = { FerryApiException(401, "invalid_token", "revoked") } }
        assertEquals(WaitEnd.Stopped, followAgentTurn(revoked, MemoryNotificationStore(), waitFor(), environment(mutableListOf())))
        assertEquals(0, revoked.receiptReads)
    }

    @Test fun waitWithoutAShownCursorStartsAtTheHead() = runTest {
        val peer = Peer().apply { rows[agent.id] = mutableListOf(text(1), text(2, "old reply", sender = "Agent", agentRow = true)); onReceipt = { "completed" } }
        val posts = mutableListOf<FerryAlert>()
        assertEquals(WaitEnd.Stopped, followAgentTurn(peer, MemoryNotificationStore(), waitFor(after = -1), environment(posts)))
        assertTrue(posts.isEmpty())
        assertEquals(listOf(agent.id), peer.headReads)
    }

    // ---- Client wire ------------------------------------------------------------------------------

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

    // ---- View model -------------------------------------------------------------------------------

    private class FakeHost(var allow: Boolean = true, var canAsk: Boolean = false) : NotificationHost {
        override val store = MemoryNotificationStore()
        val posts = mutableListOf<FerryAlert>()
        val waits = mutableListOf<AgentWait>()
        var stops = 0
        val schedules = mutableListOf<Boolean>()
        override fun allowed() = allow
        override fun requestable() = canAsk
        override fun post(origin: String, alerts: List<FerryAlert>) { posts += alerts }
        override fun dismiss(timeline: String?) = Unit
        override fun startAgentWait(wait: AgentWait) { waits += wait }
        override fun stopAgentWait() { stops++ }
        override fun scheduleChecks(enabled: Boolean) { schedules += enabled }
    }

    private fun TestScope.connected(peer: Peer, host: FakeHost, prefs: NotificationPrefs = NotificationPrefs()): FerryViewModel {
        host.store.prefs = prefs
        val model = FerryViewModel(peer, Credentials(), Settings(), NoContent, "Pixel", this, StandardTestDispatcher(testScheduler),
            elapsedMillis = { testScheduler.currentTime })
        model.attachNotifications(host)
        model.updateServerAddress(origin)
        model.connect(); runCurrent()
        assertEquals(ConnectionPhase.CONNECTED, model.state.value.phase)
        return model
    }

    @Test fun openTimelineAlertsOnlyWhileItIsNotViewed() = runTest {
        val peer = Peer().apply { rows[default.id] = mutableListOf(text(1)) }
        val host = FakeHost()
        val model = connected(peer, host, NotificationPrefs(newMessages = true))
        assertEquals(1L, host.store.cursor(origin, default.id)) // Seeded from the snapshot on screen.
        assertTrue(host.schedules.last()) // New messages on: the background job is scheduled.

        model.setWindowFocused(true)
        peer.rows.getValue(default.id) += text(2)
        advanceTimeBy(2_001); runCurrent()
        assertTrue(model.state.value.messages.any { it.sequence == 2L })
        assertTrue(host.posts.isEmpty())
        assertEquals(2L, host.store.cursor(origin, default.id))

        model.setWindowFocused(false) // Split screen, or another window has focus.
        peer.rows.getValue(default.id) += listOf(text(3), text(4, mine = true))
        advanceTimeBy(2_001); runCurrent(); advanceTimeBy(2_001); runCurrent()
        assertEquals(listOf(FerryAlert(default.id, false, "New message in Default")), host.posts)
        assertEquals(4L, host.store.cursor(origin, default.id))
        model.disconnect()
        assertEquals(false, host.schedules.last())
        assertNull(host.store.cursor(origin, default.id))
    }

    @Test fun otherTimelinesAreCheckedEveryFifteenSecondsWhileOpen() = runTest {
        val peer = Peer().apply {
            catalog = listOf(default, work)
            rows[default.id] = mutableListOf(text(1)); rows[work.id] = mutableListOf(text(1), text(2))
        }
        val host = FakeHost()
        val model = connected(peer, host, NotificationPrefs(newMessages = true, showPreview = true))
        assertEquals(2L, host.store.cursor(origin, work.id)) // Seeded at its head, no alert for history.
        assertTrue(FerryProcess.watching)
        peer.rows.getValue(work.id) += text(3, "hello")
        advanceTimeBy(NOTIFY_FOREGROUND_MS + 1); runCurrent()
        assertEquals(listOf(FerryAlert(work.id, false, "Work", "Mac: hello", publicTitle = "New message in Work")), host.posts)
        model.enteredBackground() // The background job takes over.
        assertFalse(FerryProcess.watching)
        val reads = peer.arrivalReads
        peer.rows.getValue(work.id) += text(4)
        advanceTimeBy(5 * NOTIFY_FOREGROUND_MS); runCurrent()
        assertEquals(reads, peer.arrivalReads)
        model.disconnect()
    }

    @Test fun backgroundingWithATurnStillQueuedStartsTheWaitAndTheFirstTurnPromptsOnce() = runTest {
        val peer = Peer().apply { catalog = listOf(default, agent); rows[default.id] = mutableListOf(); rows[agent.id] = mutableListOf(text(1)) }
        val host = FakeHost(canAsk = true)
        val model = connected(peer, host)
        var prompts = 0
        model.notificationPrompt = { prompts++ }
        model.setWindowFocused(true)
        model.requestTimeline(agent); runCurrent()
        assertTrue(model.state.value.agentReady)
        model.updateDraft("Summarize"); model.send(); runCurrent()
        assertEquals(1, prompts)
        val receipt = model.state.value.agent.receipts.single().id
        model.enteredBackground()
        assertEquals(listOf(AgentWait(origin, agent.id, "Agent", receipt, 1)), host.waits)
        model.enteredForeground()
        assertEquals(1, host.stops)
        model.updateDraft("Again"); model.send(); runCurrent()
        assertEquals(1, prompts) // Never nags.
        val second = model.state.value.agent.selected!!

        // Leaving the managed timeline drops its receipts; the turn submitted there is still followed.
        model.requestTimeline(default); runCurrent()
        assertEquals(default.id, model.state.value.timelineId)
        model.enteredBackground()
        assertEquals(AgentWait(origin, agent.id, "Agent", second, 1), host.waits.last())
        model.enteredForeground()
        // Blocked notifications, or more than 30 minutes later: nothing follows the turn.
        host.allow = false; model.enteredBackground(); model.enteredForeground()
        host.allow = true; advanceTimeBy(AGENT_WAIT_LIMIT_MS); model.enteredBackground()
        assertEquals(2, host.waits.size)
        assertTrue(peer.sends.isEmpty())
        model.disconnect()
    }

    @Test fun settingsPromptOnlyWhenTurningAnOptionOnAndReportABlock() = runTest {
        val peer = Peer().apply { rows[default.id] = mutableListOf() }
        val host = FakeHost(allow = false, canAsk = true)
        val model = connected(peer, host, NotificationPrefs(agentReplies = false))
        var prompts = 0
        model.notificationPrompt = { prompts++ }
        model.updateNotifications(NotificationPrefs(newMessages = true))
        assertEquals(0, prompts) // Only from the open Settings screen.
        model.openSettings(); runCurrent()
        model.updateNotifications(NotificationPrefs(agentReplies = false, newMessages = true))
        assertEquals(0, prompts) // A prompt launched without focus would never be seen.
        model.setWindowFocused(true)
        model.updateNotifications(NotificationPrefs(agentReplies = false, showPreview = true))
        assertEquals(0, prompts)
        assertFalse(model.notificationPanel.value.blocked) // Nothing is on.
        model.updateNotifications(NotificationPrefs(agentReplies = false, newMessages = true, showPreview = true))
        assertEquals(1, prompts)
        assertFalse(model.notificationPanel.value.blocked) // Not asked yet.
        model.notificationPermissionResult()
        assertTrue(model.notificationPanel.value.blocked)
        assertEquals(NotificationPrefs(agentReplies = false, newMessages = true, showPreview = true), host.store.prefs)
        assertEquals(false, host.schedules.last()) // Blocked: no background job.
        model.updateNotifications(host.store.prefs.copy(filesOnly = true))
        assertEquals(1, prompts)
        host.allow = true; host.canAsk = false
        model.enteredForeground() // Allowed in system settings meanwhile.
        assertFalse(model.notificationPanel.value.blocked)
        assertEquals(true, host.schedules.last())
        model.disconnect()
    }

    @Test fun tappingANotificationSwitchesThroughTheNormalRules() = runTest {
        val peer = Peer().apply { catalog = listOf(default, work); rows[default.id] = mutableListOf(); rows[work.id] = mutableListOf() }
        val model = connected(peer, FakeHost())
        model.openFromNotification("http://elsewhere:1", work.id); runCurrent()
        assertEquals(default.id, model.state.value.timelineId)
        model.updateDraft("unsent")
        model.openFromNotification(origin, work.id); runCurrent()
        assertEquals(work, model.state.value.pendingTimeline) // Asks before discarding the draft.
        assertEquals("unsent", model.state.value.draft)
        model.cancelTimelineSwitch(); model.updateDraft("")
        // A tap delivered before the activity resumes waits for it (onNewIntent precedes onResume).
        model.setActive(false)
        model.openFromNotification(origin, work.id); runCurrent()
        assertEquals(default.id, model.state.value.timelineId)
        model.setActive(true); runCurrent()
        assertEquals(work.id, model.state.value.timelineId)
        model.disconnect()
    }

    // ---- Fakes ------------------------------------------------------------------------------------

    private class Peer : FerryService {
        val me = FerryDevice("ab".repeat(16), "Pixel", DeviceKind.ANDROID, "2026-08-30T10:00:00Z")
        var catalog = listOf(TimelineInfo(ServerEndpoint.DEFAULT_TIMELINE, "Default"))
        var catalogError: Exception? = null
        var catalogReads = 0
        val rows = mutableMapOf<String, MutableList<FerryMessage>>()
        var arrivalReads = 0
        val arrivalAfters = mutableListOf<Long>()
        val arrivalLimits = mutableListOf<Int>()
        var arrivalError: (String) -> Exception? = { null }
        val headReads = mutableListOf<String>()
        var receiptReads = 0
        var onReceipt: (Int) -> String = { "queued" }
        var receiptError: Exception? = null
        val sends = mutableListOf<String>()
        private fun of(endpoint: ServerEndpoint) = rows.getOrPut(endpoint.timeline) { mutableListOf() }

        override suspend fun timelines(endpoint: ServerEndpoint, token: String): List<TimelineInfo> {
            catalogReads++; catalogError?.let { throw it }; return catalog
        }
        override suspend fun arrivals(endpoint: ServerEndpoint, token: String, after: Long, limit: Int): MessagesPage {
            arrivalReads++; arrivalAfters += after; arrivalLimits += limit
            arrivalError(endpoint.timeline)?.let { throw it }
            val page = of(endpoint).filter { it.sequence > after }.take(limit)
            return MessagesPage(page, page.lastOrNull()?.sequence ?: after)
        }
        override suspend fun headCursor(endpoint: ServerEndpoint, token: String): Long {
            headReads += endpoint.timeline; return of(endpoint).maxOfOrNull { it.sequence } ?: 0L
        }
        override suspend fun interactionReceipt(endpoint: ServerEndpoint, token: String, timeline: String, id: String): AiReceipt {
            receiptReads++; receiptError?.let { throw it }; return AiReceipt(id, onReceipt(receiptReads))
        }
        override suspend fun submitInteraction(endpoint: ServerEndpoint, token: String, timeline: String, body: ByteArray, id: String) =
            AiReceipt(id, "queued")
        override suspend fun localAi(endpoint: ServerEndpoint, token: String, enabled: Boolean?, revision: String?) =
            LocalAiStatus(true, "fedcba9876543210fedcba9876543210", "Agent", "d".repeat(32), canOperate = true, online = true)
        override suspend fun join(endpoint: ServerEndpoint, deviceName: String, password: String) = AccessClaim(me, "token")
        override suspend fun access(endpoint: ServerEndpoint, token: String, newPassword: String?) = false
        override suspend fun session(endpoint: ServerEndpoint, token: String) = me
        override suspend fun serverStorage(endpoint: ServerEndpoint, token: String): ServerStorage = error("unexpected storage")
        override suspend fun history(endpoint: ServerEndpoint, token: String, kind: History, before: Long): HistoryPage {
            val newest = of(endpoint).sortedByDescending { it.sequence }.take(FerryJson.HISTORY_LIMIT)
            return HistoryPage(SearchPage(newest, 0, emptyList()), of(endpoint).maxOfOrNull { it.sequence } ?: 0L, 0, 0, 0)
        }
        override suspend fun search(endpoint: ServerEndpoint, token: String, query: SearchQuery, before: Long): SearchPage = error("unexpected search")
        override suspend fun messages(endpoint: ServerEndpoint, token: String, after: Long, afterRetraction: Long, afterEdit: Long, afterFavorite: Long?, afterTag: Long?): MessagesPage {
            val page = of(endpoint).filter { it.sequence > after }.take(FerryJson.MESSAGE_PAGE_LIMIT)
            return MessagesPage(page, page.lastOrNull()?.sequence ?: after, nextRetractionCursor = afterRetraction, nextEditCursor = afterEdit,
                nextFavoriteCursor = afterFavorite ?: 0)
        }
        override suspend fun liveMessage(endpoint: ServerEndpoint, token: String, id: String, sequence: Long, afterRetraction: Long): FerryMessage? = null
        override suspend fun linkPreview(endpoint: ServerEndpoint, token: String, id: String, url: String): LinkPreview = error("unexpected preview")
        override suspend fun setFavorite(endpoint: ServerEndpoint, token: String, id: String, favorite: Boolean): FavoriteChange = error("unexpected")
        override suspend fun editText(endpoint: ServerEndpoint, token: String, id: String, text: String, expectedEditSequence: Long): FerryMessage.Text = error("unexpected")
        override suspend fun retract(endpoint: ServerEndpoint, token: String, id: String) = error("unexpected")
        override suspend fun sendText(endpoint: ServerEndpoint, token: String, text: String): FerryMessage { sends += text; error("never sends") }
        override suspend fun sendFile(endpoint: ServerEndpoint, token: String, file: SelectedContent, batchId: String?): FerryMessage { sends += file.name; error("never sends") }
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

    private class Settings(override var origin: String? = null, override var deviceName: String? = null,
                           override var display: DisplayOptions = DisplayOptions()) : SettingsStore {
        override fun read(): String? = null
        override fun replace(record: String?) = Unit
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
