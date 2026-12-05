package com.max1874.ferry

import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

// Notifications are local to this installation. Nothing here stores, logs or forwards message text:
// the store keeps options, two prompt flags and one creation sequence per watched timeline.

enum class NotifyScope(val wire: String) { All("all"), Selected("selected") }

/** Persisted like [DisplayOptions]. Absent or unreadable fields take these defaults. */
data class NotificationPrefs(
    val agentReplies: Boolean = true,
    val newMessages: Boolean = false,
    val timelines: NotifyScope = NotifyScope.All,
    val selected: Set<String> = emptySet(),
    val filesOnly: Boolean = false,
    val showPreview: Boolean = false,
    /** Each key combines the normalized server origin and timeline ID. */
    val muted: Set<String> = emptySet(),
) {
    val anyOn: Boolean get() = agentReplies || newMessages
    /** Ordinary messages from other devices in [timeline]. */
    fun isMuted(timeline: String, origin: String = ""): Boolean = "$origin|$timeline" in muted
    fun messagesFrom(timeline: String, origin: String = ""): Boolean =
        newMessages && !isMuted(timeline, origin) && (timelines == NotifyScope.All || timeline in selected)
    /** Whether any alert can come from [timeline]. Agent replies come only from the managed (protected) catalog entry. */
    fun watches(timeline: TimelineInfo, origin: String = ""): Boolean =
        !isMuted(timeline.id, origin) && ((timeline.protected && agentReplies) || messagesFrom(timeline.id, origin))

    /** Unmuting also opts this timeline into an existing Selected selection. */
    fun toggleTimeline(timeline: TimelineInfo, origin: String = ""): NotificationPrefs {
        val key = "$origin|${timeline.id}"
        return if (watches(timeline, origin)) copy(muted = muted + key)
            else copy(muted = muted - key, selected = if (timelines == NotifyScope.Selected) selected + timeline.id else selected)
    }

    fun encode(): String = JSONObject().put("agentReplies", agentReplies).put("newMessages", newMessages)
        .put("timelines", timelines.wire).put("selected", JSONArray(selected.sorted())).put("filesOnly", filesOnly)
        .put("showPreview", showPreview).put("muted", JSONArray(muted.sorted())).toString()

    companion object {
        private val timelineId = Regex("^(default|[0-9a-f]{32})$")
        private const val MAX_SELECTED = 64
        fun decode(encoded: String): NotificationPrefs {
            val root = try { JSONObject(encoded) } catch (_: Exception) { return NotificationPrefs() }
            fun ids(key: String): Set<String> = root.optJSONArray(key)?.let { rows ->
                (0 until rows.length()).mapNotNull { rows.opt(it) as? String }
                    .filter(timelineId::matches).take(MAX_SELECTED).toSet()
            }.orEmpty()
            return NotificationPrefs(
                agentReplies = root.optBoolean("agentReplies", true),
                newMessages = root.optBoolean("newMessages", false),
                timelines = NotifyScope.entries.find { it.wire == root.optString("timelines") } ?: NotifyScope.All,
                selected = ids("selected"),
                muted = root.optJSONArray("muted")?.let { rows -> (0 until rows.length())
                    .mapNotNull { rows.opt(it) as? String }.filter { key ->
                        val origin = key.substringBeforeLast('|', missingDelimiterValue = "")
                        key.contains('|') && timelineId.matches(key.substringAfterLast('|')) &&
                            (origin.isEmpty() || runCatching { ServerEndpoint.parse(origin).origin == origin }.getOrDefault(false))
                    }.take(512).toSet() }.orEmpty(),
                filesOnly = root.optBoolean("filesOnly", false),
                showPreview = root.optBoolean("showPreview", false),
            )
        }
    }
}

/** The Settings section. [blocked] only after a prompt was answered, or when Android offers no prompt. */
data class NotificationPanel(val prefs: NotificationPrefs = NotificationPrefs(), val blocked: Boolean = false)

/** Options and per-timeline cursors (IDs and creation sequences only). One lock per process: the open app,
 * the background Agent wait and the background job claim new rows from the same cursors. */
abstract class NotificationStore {
    protected abstract fun load(key: String): String?
    /** [durable] writes must reach storage before returning, or throw. */
    protected abstract fun store(key: String, value: String?, durable: Boolean)

    var prefs: NotificationPrefs
        get() = synchronized(lock) { load(PREFS)?.let(NotificationPrefs::decode) ?: NotificationPrefs() }
        set(value) = synchronized(lock) { store(PREFS, value.encode(), durable = true) }
    /** The system prompt was answered at least once, so a refusal is the user's. */
    var permissionAsked: Boolean
        get() = synchronized(lock) { load(ASKED) == "1" }
        set(value) = synchronized(lock) { store(ASKED, if (value) "1" else null, durable = false) }
    /** The first Agent turn with Agent replies on already offered the prompt. */
    var agentPrompted: Boolean
        get() = synchronized(lock) { load(AGENT_PROMPTED) == "1" }
        set(value) = synchronized(lock) { store(AGENT_PROMPTED, if (value) "1" else null, durable = false) }

    private fun book(origin: String): MutableMap<String, Long> {
        val root = load(CURSORS)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return mutableMapOf()
        val values = root.optJSONObject("cursors")
        if (root.optString("origin") != origin || values == null) return mutableMapOf()
        return values.keys().asSequence().mapNotNull { key ->
            (values.opt(key) as? Number)?.toLong()?.takeIf { it >= 0 }?.let { key to it }
        }.toMap(mutableMapOf())
    }

    private fun save(origin: String, cursors: Map<String, Long>) =
        store(CURSORS, JSONObject().put("origin", origin).put("cursors", JSONObject(cursors)).toString(), durable = false)

    fun cursor(origin: String, timeline: String): Long? = synchronized(lock) { book(origin)[timeline] }

    /** Start [timeline] at [head] so nothing already there alerts. Never moves an existing cursor. */
    fun seed(origin: String, timeline: String, head: Long): Unit = synchronized(lock) {
        val book = book(origin)
        if (timeline !in book) { book[timeline] = maxOf(0L, head); save(origin, book) }
    }

    /** Advance [timeline] to [next] and return the cursor it replaced: the caller alerts only for rows after it,
     * so two readers of one page never both alert for a row. Without a cursor nothing is claimed: seed first. */
    fun claim(origin: String, timeline: String, next: Long): Long? = synchronized(lock) {
        val book = book(origin)
        val old = book[timeline] ?: return null
        if (next > old) { book[timeline] = next; save(origin, book) }
        old
    }

    /** Forget timelines no longer watched (or removed), so watching one again starts at its head. */
    fun retain(origin: String, timelines: Set<String>): Unit = synchronized(lock) {
        val book = book(origin)
        if (book.keys.retainAll(timelines)) save(origin, book)
    }

    fun clearCursors(): Unit = synchronized(lock) { store(CURSORS, null, durable = false) }

    private companion object {
        val lock = Any()
        const val PREFS = "prefs"
        const val ASKED = "permission_asked"
        const val AGENT_PROMPTED = "agent_prompted"
        const val CURSORS = "cursors"
    }
}

class MemoryNotificationStore : NotificationStore() {
    private val values = mutableMapOf<String, String>()
    override fun load(key: String): String? = values[key]
    override fun store(key: String, value: String?, durable: Boolean) { if (value == null) values.remove(key) else values[key] = value }
}

/** What the view model needs from the platform. [NotificationHost.off] posts nothing and keeps options in memory. */
interface NotificationHost {
    val store: NotificationStore
    /** Posting can show something now (permission granted and app notifications on). */
    fun allowed(): Boolean
    /** Android 13+ without the permission: a prompt may be shown after an explicit action. */
    fun requestable(): Boolean
    fun post(origin: String, token: String, alerts: List<FerryAlert>)
    /** Remove the posted alerts of [timeline], or all of them. */
    fun dismiss(timeline: String?)
    /** Withdraw previews after the local lock changes. */
    fun privacyChanged()
    fun startAgentWait(wait: AgentWait)
    fun stopAgentWait()
    fun scheduleChecks(enabled: Boolean)

    companion object {
        fun off(): NotificationHost = object : NotificationHost {
            override val store: NotificationStore = MemoryNotificationStore()
            override fun allowed() = false
            override fun requestable() = false
            override fun post(origin: String, token: String, alerts: List<FerryAlert>) = Unit
            override fun dismiss(timeline: String?) = Unit
            override fun privacyChanged() = Unit
            override fun startAgentWait(wait: AgentWait) = Unit
            override fun stopAgentWait() = Unit
            override fun scheduleChecks(enabled: Boolean) = Unit
        }
    }
}

/** Process-wide flags shared by the activity, the background Agent wait and the background job. */
internal object FerryProcess {
    /** An activity is started (between onStart and onStop). */
    @Volatile var visible = false
    /** The open app's 15-second check is running; the background job defers to it. */
    @Volatile var watching = false
}

/** One notification per timeline; Agent replies apart from ordinary messages. [publicTitle] never previews. */
data class FerryAlert(val timeline: String, val agent: Boolean, val title: String, val text: String? = null,
                      val count: Int = 1, val publicTitle: String = title, val file: Boolean = false)

internal const val PREVIEW_CHARACTERS = 100
/** Worst-case text rows of one forward page still fit the client's 2 MiB response budget. */
internal const val NOTIFY_PAGE = 4
internal const val NOTIFY_FOREGROUND_MS = 15_000L

internal fun previewText(value: String): String {
    val flat = value.trim().replace(Regex("\\s+"), " ")
    if (flat.codePointCount(0, flat.length) <= PREVIEW_CHARACTERS) return flat
    return flat.substring(0, flat.offsetByCodePoints(0, PREVIEW_CHARACTERS)) + "…"
}

/** The notify decision for one newly created row. Edits, recalls and tag changes never reach here: callers
 * read only the creation stream. [hidePreview] holds whenever a local opening lock is set. */
internal fun alertFor(message: FerryMessage, timeline: TimelineInfo, prefs: NotificationPrefs, viewing: Boolean,
                      hidePreview: Boolean, origin: String = ""): FerryAlert? {
    if (message.isCurrentDevice || viewing || prefs.isMuted(timeline.id, origin)) return null
    val agent = timeline.protected && message.agent
    val wanted = when {
        agent -> prefs.agentReplies
        else -> prefs.messagesFrom(timeline.id, origin) && (!prefs.filesOnly || message is FerryMessage.File)
    }
    if (!wanted) return null
    val plain = if (agent) "The Agent replied" else "New message in ${timeline.name}"
    val file = message is FerryMessage.File
    if (!prefs.showPreview || hidePreview) return FerryAlert(timeline.id, agent, plain, file = file)
    val body = when (message) {
        is FerryMessage.Text -> previewText(message.text)
        is FerryMessage.File -> previewText(message.file.name)
    }
    return FerryAlert(timeline.id, agent, timeline.name, "${message.senderName}: $body", publicTitle = plain, file = file)
}

/** Collapse to one alert per timeline and kind; the newest row speaks, the count adds up. */
internal fun summarize(alerts: List<FerryAlert>): List<FerryAlert> =
    alerts.groupBy { it.timeline to it.agent }.values.map { group -> group.last().copy(count = group.sumOf { it.count }) }

/** The catalog, or Default alone on a server that predates named timelines. */
internal suspend fun notificationCatalog(service: FerryService, server: ServerEndpoint, token: String): List<TimelineInfo> = try {
    service.timelines(server, token)
} catch (error: FerryApiException) {
    if (error.status == 404) listOf(TimelineInfo(ServerEndpoint.DEFAULT_TIMELINE, "Default")) else throw error
}

/** Current delivery policy. A prepared preview may only lose information when policy changes. */
internal data class NotificationDelivery(val prefs: NotificationPrefs, val hidePreview: Boolean, val origin: String = "") {
    fun prepare(alert: FerryAlert): FerryAlert? {
        val wanted = !prefs.isMuted(alert.timeline, origin) && (if (alert.agent) prefs.agentReplies else prefs.messagesFrom(alert.timeline, origin) && (!prefs.filesOnly || alert.file))
        if (!wanted) return null
        return if (hidePreview || !prefs.showPreview) alert.copy(title = alert.publicTitle, text = null) else alert
    }
}

/** Reads live installation state, never a snapshot taken before a network request. Unreadable identity or
 * policy suppresses delivery. Callers may choose a hidden preview when only the lock record is unreadable. */
internal class NotificationEnvironment(
    val origin: () -> String?,
    val credential: (String) -> String?,
    val allowed: () -> Boolean,
    val prefs: () -> NotificationPrefs,
    val hidePreview: () -> Boolean,
) {
    fun delivery(origin: String, token: String): NotificationDelivery? = try {
        if (this.origin() != origin || credential(origin) != token || !allowed()) null
        else NotificationDelivery(prefs(), hidePreview(), origin).takeIf { it.prefs.anyOn }
    } catch (_: Exception) { null }
}

/** Read each live feed from its cursor. Every asynchronous result is checked against the current session and
 * policy before it changes a cursor or delivers anything. The platform checks again at the actual post. */
internal suspend fun checkTimelines(service: FerryService, store: NotificationStore, server: ServerEndpoint, token: String,
                                    timelines: List<TimelineInfo>, pages: Int, delivery: () -> NotificationDelivery?,
                                    post: (List<FerryAlert>) -> Unit): List<FerryAlert> {
    val posted = mutableListOf<FerryAlert>()
    for (timeline in timelines) {
        val policy = delivery() ?: break
        if (!policy.prefs.watches(timeline, server.origin)) continue
        val feed = server.scoped(timeline.id)
        try {
            val start = store.cursor(server.origin, timeline.id)
            if (start == null) {
                val head = service.headCursor(feed, token)
                val current = delivery() ?: break
                if (current.prefs.watches(timeline, server.origin)) store.seed(server.origin, timeline.id, head)
                continue
            }
            var after: Long = start
            var end: Long = start
            val candidates = mutableListOf<Pair<Long, FerryAlert>>() // Only short previews; never the rows themselves.
            for (page in 0 until pages) {
                val read = service.arrivals(feed, token, after, NOTIFY_PAGE)
                val current = delivery() ?: return posted
                for (row in read.messages) alertFor(row, timeline, current.prefs, viewing = false, hidePreview = current.hidePreview, origin = server.origin)
                    ?.let { candidates += row.sequence to it }
                end = maxOf(end, read.nextCursor)
                if (!current.prefs.watches(timeline, server.origin) || read.messages.size < NOTIFY_PAGE || read.nextCursor <= after) break
                after = read.nextCursor
            }
            val current = delivery() ?: break
            if (!current.prefs.watches(timeline, server.origin)) continue
            val previous = store.claim(server.origin, timeline.id, end) ?: continue
            val fresh = summarize(candidates.filter { it.first > previous }.mapNotNull { current.prepare(it.second) })
            if (fresh.isNotEmpty()) { post(fresh); posted += fresh }
        } catch (error: CancellationException) {
            throw error
        } catch (error: FerryApiException) {
            if (error.status == 401) throw error
        } catch (_: Exception) {
            // Offline, a removed timeline or an unreadable policy: retain its cursor for a later check.
        }
    }
    return posted
}

/** One background pass. Changes during a pass suppress its results without cancelling a newer session's job. */
internal suspend fun backgroundCheck(service: FerryService, store: NotificationStore, env: NotificationEnvironment,
                                     post: (String, String, List<FerryAlert>) -> Unit): Boolean {
    val server: ServerEndpoint
    val token: String
    try {
        if (!env.prefs().anyOn || !env.allowed()) return false
        server = env.origin()?.let { runCatching { ServerEndpoint.parse(it) }.getOrNull() } ?: return false
        token = env.credential(server.origin) ?: return false
    } catch (_: Exception) { return true } // Unreadable this time is not signed out.
    return try {
        val catalog = notificationCatalog(service, server, token)
        val current = env.delivery(server.origin, token) ?: return true
        val watched = catalog.filter { current.prefs.watches(it, server.origin) }
        store.retain(server.origin, watched.mapTo(mutableSetOf()) { it.id })
        checkTimelines(service, store, server, token, watched, pages = 50,
            delivery = { env.delivery(server.origin, token) }) { post(server.origin, token, it) }
        true
    } catch (error: CancellationException) {
        throw error
    } catch (error: FerryApiException) {
        error.status != 401 || env.delivery(server.origin, token) == null
    } catch (_: Exception) {
        true
    }
}

// ---- Background Agent wait ------------------------------------------------------------------------

internal const val AGENT_WAIT_LIMIT_MS = 30 * 60_000L
internal const val AGENT_WAIT_POLL_MS = 4_000L
private const val RECEIPT_GONE = "gone"

enum class WaitEnd { Replied, Ended, Stopped }

/** This device's submitted turn in the managed timeline, followed after the app left the foreground.
 * [after] is the creation sequence already shown (or -1 to start at the head); [ticket] names this start. */
data class AgentWait(val origin: String, val timeline: String, val name: String, val receipt: String, val after: Long,
                     val ticket: Long = 0)

/** What the wait reads from the platform on every round. [session] is the stored credential while the same
 * server is saved; [foreground] also turns true once this wait was replaced or stopped. */
internal class WaitEnvironment(
    val clock: () -> Long,
    val sleep: suspend (Long) -> Unit,
    val session: () -> String?,
    val foreground: () -> Boolean,
    val allowed: () -> Boolean,
    val prefs: () -> NotificationPrefs,
    val hidePreview: () -> Boolean,
    val post: (String, List<FerryAlert>) -> Unit,
)

/** Checked before every round. */
internal fun waitOver(now: Long, deadline: Long, foreground: Boolean, agentReplies: Boolean): Boolean =
    foreground || !agentReplies || now >= deadline

/** A settled receipt ends the wait. Only a failed, cancelled or unknown turn gets "The Agent turn ended". */
internal fun receiptEnd(state: String?): WaitEnd? = when (state) {
    "failed", "cancelled", "unknown" -> WaitEnd.Ended
    "completed", RECEIPT_GONE -> WaitEnd.Stopped
    else -> null // queued, claimed, or not read this round
}

/** This device's turn among the open managed timeline's receipts, still queued or working. */
internal fun FerryUiState.waitingTurn(): String? {
    if (!timelineProtected) return null
    agent.pending?.id?.takeIf { it.isNotEmpty() }?.let { return it }
    return agent.receipts.firstOrNull { it.state == "queued" || it.state == "claimed" }?.id
}

/** Read the managed timeline and the receipt every few seconds until the reply arrives, the receipt settles,
 * 30 minutes pass, the app returns, the option is off or the credential is gone. Never sends anything. */
internal suspend fun followAgentTurn(service: FerryService, store: NotificationStore, wait: AgentWait, env: WaitEnvironment): WaitEnd {
    val server = ServerEndpoint.parse(wait.origin)
    val timeline = TimelineInfo(wait.timeline, wait.name, protected = true)
    val deadline = env.clock() + AGENT_WAIT_LIMIT_MS
    // A replacement credential starts a different session; it must never inherit this wait or its response.
    val token = try { env.session() } catch (_: Exception) { null } ?: return WaitEnd.Stopped
    fun delivery(): NotificationDelivery? = try {
        val prefs = env.prefs()
        if (env.session() != token || !env.allowed() || prefs.isMuted(wait.timeline, wait.origin) || waitOver(env.clock(), deadline, env.foreground(), prefs.agentReplies)) null
        else NotificationDelivery(prefs, env.hidePreview(), wait.origin)
    } catch (_: Exception) { null }
    suspend fun replied(): Boolean {
        if (delivery() == null) return false
        if (store.cursor(server.origin, timeline.id) == null) {
            val head = if (wait.after >= 0) wait.after else service.headCursor(server.scoped(timeline.id), token)
            if (delivery() == null) return false
            store.seed(server.origin, timeline.id, head)
        }
        return checkTimelines(service, store, server, token, listOf(timeline), pages = 8,
            delivery = { delivery() }) { env.post(token, it) }.any { it.agent }
    }
    while (true) {
        if (delivery() == null) return WaitEnd.Stopped
        try {
            if (replied()) return WaitEnd.Replied
            if (delivery() == null) return WaitEnd.Stopped
            val end = receiptEnd(receiptState(service, server, token, wait))
            if (delivery() == null) return WaitEnd.Stopped
            if (end != null) {
                if (replied()) return WaitEnd.Replied // A reply committed with the completion.
                val current = delivery() ?: return WaitEnd.Stopped
                if (end == WaitEnd.Ended) {
                    current.prepare(FerryAlert(timeline.id, agent = true, title = "The Agent turn ended"))?.let { env.post(token, listOf(it)) }
                }
                return end
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: FerryApiException) {
            if (error.status == 401) return WaitEnd.Stopped
        } catch (_: Exception) {
            // Not read this round. The deadline still bounds the wait.
        }
        env.sleep(AGENT_WAIT_POLL_MS)
    }
}

/** A refusal other than 401/408/429 means this device has no such turn: the wait has nothing to follow. */
private suspend fun receiptState(service: FerryService, server: ServerEndpoint, token: String, wait: AgentWait): String? = try {
    service.interactionReceipt(server, token, wait.timeline, wait.receipt).state
} catch (error: CancellationException) {
    throw error
} catch (error: FerryApiException) {
    when {
        error.status == 401 -> throw error
        error.status in 400..499 && error.status != 408 && error.status != 429 -> RECEIPT_GONE
        else -> null
    }
} catch (_: Exception) {
    null
}
