package com.max1874.ferry

import org.json.JSONArray
import org.json.JSONObject

/** The 27 catalog colors, in the order of the Edit form. [label] names a swatch for accessibility.
 * The server palette may grow: [decode] shows a color this build does not know as gray. */
enum class TagColor(val wire: String, val label: String) {
    GRAY("gray", "Gray"), RED("red", "Red"), ORANGE("orange", "Orange"), YELLOW("yellow", "Yellow"), GREEN("green", "Green"),
    TEAL("teal", "Teal"), BLUE("blue", "Blue"), PURPLE("purple", "Purple"), PINK("pink", "Pink"),
    SLATE("slate", "Slate"), CORAL("coral", "Coral"), AMBER("amber", "Amber"), LIME("lime", "Lime"), MINT("mint", "Mint"),
    CYAN("cyan", "Cyan"), SKY("sky", "Sky"), VIOLET("violet", "Violet"), ROSE("rose", "Rose"),
    BROWN("brown", "Brown"), MAROON("maroon", "Maroon"), GOLD("gold", "Gold"), OLIVE("olive", "Olive"), TAN("tan", "Tan"),
    NAVY("navy", "Navy"), INDIGO("indigo", "Indigo"), LAVENDER("lavender", "Lavender"), MAGENTA("magenta", "Magenta"),
    ;

    companion object {
        fun decode(wire: String): TagColor = entries.firstOrNull { it.wire == wire } ?: GRAY
    }
}

/** Shared with all timelines, or local to one timeline. */
enum class TagScope(val wire: String) { ALL("all"), TIMELINE("timeline") }

/** [timeline] is set exactly when the tag is local to that timeline. */
data class TagInfo(val id: String, val name: String, val color: TagColor, val scope: TagScope,
                   val timeline: String? = null, val count: Long = 0) {
    val shared: Boolean get() = scope == TagScope.ALL
    /** Listed, applied and managed in [timeline]: every shared tag, and the tags local to it. */
    fun availableIn(timeline: String): Boolean = shared || this.timeline == timeline
}

/** The server-wide catalog, in server (name) order, and the opaque revision every catalog write replaces. */
data class TagCatalog(val revision: String, val tags: List<TagInfo>) {
    private val index = tags.associateBy { it.id }
    operator fun get(id: String): TagInfo? = index[id]
    fun availableIn(timeline: String): List<TagInfo> = tags.filter { it.availableIn(timeline) }
    val shared: List<TagInfo> get() = tags.filter { it.shared }
    fun localTo(timeline: String): List<TagInfo> = tags.filter { !it.shared && it.timeline == timeline }
    /** The known tags among [ids] available in [timeline], in catalog order. Any other ID is never rendered. */
    fun known(ids: Collection<String>, timeline: String): List<TagInfo> =
        if (ids.isEmpty()) emptyList() else ids.toSet().let { set -> tags.filter { it.id in set && it.availableIn(timeline) } }

    /** The tag whose name a save of [draft] in [timeline] would collide with under case folding, if any.
     * A shared name must be unique everywhere; a local one among the tags available in its timeline. */
    fun nameConflict(draft: TagDraft, timeline: String, except: String?): TagInfo? = tags.firstOrNull {
        it.id != except && it.name.equals(draft.trimmed, ignoreCase = true) && (draft.shared || it.availableIn(timeline))
    }
}

/** A message's whole tag set after its latest change. Rows from a history page carry that page's high-water mark. */
data class TagChange(val id: String, val tags: List<String>, val sequence: Long)

/** Live tagged messages of one tag, per timeline, for exact confirmation counts. */
data class TagUsage(val total: Long, val timelines: Map<String, Long>) {
    /** Assignments outside [timeline]: what keeping the tag only in [timeline] removes. */
    fun outside(timeline: String): Long = total - (timelines[timeline] ?: 0L)
}

data class TagUpdate(val tag: TagInfo, val removed: Long)

/** The result of `Copy tags…`: the new local tags of the target, and the requested tags it already had by name. */
data class TagCopyResult(val created: List<TagInfo>, val skipped: List<Pair<String, String>>)

/** The Add/Edit form. [shared] is `Share with all timelines`; off means local to the open timeline. */
data class TagDraft(val name: String = "", val color: TagColor = TagColor.GRAY, val shared: Boolean = true) {
    val trimmed: String get() = name.trim()

    /** True when saving takes a shared tag out of every other timeline. */
    fun unshares(from: TagInfo): Boolean = from.shared && !shared

    fun changes(from: TagInfo): Boolean = trimmed != from.name || color != from.color || shared != from.shared

    companion object {
        fun of(tag: TagInfo) = TagDraft(tag.name, tag.color, tag.shared)
    }
}

/**
 * Tag state of the open timeline. [catalog] is server-wide; [states] holds the last known tag set per
 * message, versioned like favorites: a stream change applies only when its sequence is newer.
 * A message without a state shows the tags its own row carried.
 */
data class Tags(
    val supported: Boolean? = null, // false: the server predates tags
    val catalog: TagCatalog? = null,
    val loading: Boolean = false,
    val error: String? = null,
    val states: Map<String, TagChange> = emptyMap(),
    val pollCursor: Long? = null, // Set only by a confirmed snapshot, then the forward stream.
    val pending: Set<String> = emptySet(), // message IDs with a write in flight
    val errors: Map<String, String> = emptyMap(), // by message ID, or by group key for a group write
) {
    val canSet: Boolean get() = pollCursor != null && catalog != null

    fun ids(message: FerryMessage): List<String> = states[message.id]?.tags ?: message.tags
    /** The pills of [message] in the open [timeline]: known tags available there, in catalog order. */
    fun of(message: FerryMessage, timeline: String): List<TagInfo> = catalog?.known(ids(message), timeline).orEmpty()
    /** A group header's pills: the union of its members' tags, each once. */
    fun union(messages: List<FerryMessage>, timeline: String): List<TagInfo> = catalog?.known(messages.flatMap(::ids), timeline).orEmpty()

    /** Rows read with tag state as of [version] (a page's tag high-water mark). Never replaces a newer state. */
    fun seed(rows: Collection<FerryMessage>, version: Long): Tags {
        if (version <= 0) return this
        val newer = rows.filter { version > (states[it.id]?.sequence ?: -1L) }
        if (newer.isEmpty()) return this
        return copy(states = states + newer.associate { it.id to TagChange(it.id, it.tags, version) })
    }

    /** Explicit changes, even for unloaded IDs: the last state by sequence wins. */
    fun apply(changes: List<TagChange>): Tags {
        val newer = changes.filter { it.sequence > (states[it.id]?.sequence ?: -1L) }
        if (newer.isEmpty()) return this
        val updates = newer.associateBy { it.id }
        return copy(states = states + updates, errors = errors - updates.keys)
    }

    fun remove(id: String): Tags = if (id !in states && id !in pending && id !in errors) this
        else copy(states = states - id, pending = pending - id, errors = errors - id)

    /** Per-message state only. The catalog and its revision are server-wide. */
    fun forTimeline(): Tags = copy(states = emptyMap(), pollCursor = null, pending = emptySet(), errors = emptyMap())
}

/** The Tags screen of the open timeline while non-null. [editor] is the open Add/Edit form, [confirm] a pending
 * destructive step, [copying] the `Copy tags…` dialog. */
data class TagsPanel(
    val editor: TagEditor? = null,
    val confirm: TagConfirm? = null,
    val copying: TagCopy? = null,
    val busy: Boolean = false,
    val error: String? = null,
    val notice: String? = null,
)

/** [target] is null when adding. [revision] is the catalog revision the form was opened on. */
data class TagEditor(val target: TagInfo?, val revision: String?, val draft: TagDraft, val error: String? = null)

/** `Copy tags…` from [from]: [selected] of its local tags into [target], bound to the catalog [revision]. */
data class TagCopy(val from: String, val revision: String, val target: String? = null, val selected: Set<String> = emptySet(),
                   val error: String? = null)

sealed interface TagConfirm {
    val tag: TagInfo
    val revision: String
    val count: Long

    /** Saving [draft] keeps [tag] only in [timeline] and removes it from [count] messages elsewhere. */
    data class KeepHere(override val tag: TagInfo, override val revision: String, override val count: Long, val draft: TagDraft,
                        val timeline: TimelineInfo) : TagConfirm
    data class Delete(override val tag: TagInfo, override val revision: String, override val count: Long) : TagConfirm
}

internal object TagJson {
    private val hex = Regex("^[0-9a-f]{32}$")
    private val timelineId = Regex("^(default|[0-9a-f]{32})$")
    const val MAX_TAGS = 64
    const val MAX_NAME = 32
    const val MAX_MESSAGES = 200

    /** The server's rules: trimmed, 1–32 characters, no control characters, nothing shaped like an API token. */
    fun nameProblem(name: String): String? {
        val trimmed = name.trim()
        return when {
            trimmed.isEmpty() -> "Enter a tag name."
            trimmed.codePointCount(0, trimmed.length) > MAX_NAME -> "Use at most $MAX_NAME characters for the name."
            trimmed.codePoints().anyMatch { Character.isISOControl(it) } -> "Remove control characters from the name."
            trimmed.contains("ferry_int_") -> "Choose a name that does not look like an API token."
            else -> null
        }
    }

    private fun <T> decode(bytes: ByteArray, block: (JSONObject) -> T): T = try {
        block(JSONObject(bytes.toString(Charsets.UTF_8)))
    } catch (error: FerryProtocolException) { throw error } catch (error: Exception) {
        throw FerryProtocolException("Invalid tag response", error)
    }

    private fun integer(value: JSONObject, key: String): Long = when (val number = value.get(key)) {
        is Int -> number.toLong()
        is Long -> number
        else -> throw FerryProtocolException("Invalid $key")
    }.also { if (it < 0) throw FerryProtocolException("Invalid $key") }

    fun revision(value: Any?): String = (value as? String)?.takeIf(hex::matches) ?: throw FerryProtocolException("Invalid tags revision")

    private fun ids(value: Any?, pattern: Regex): List<String> {
        val rows = value as? JSONArray ?: throw FerryProtocolException("Invalid ID list")
        if (rows.length() > MAX_TAGS) throw FerryProtocolException("Oversized ID list")
        val list = List(rows.length()) { (rows.get(it) as? String)?.takeIf(pattern::matches) ?: throw FerryProtocolException("Invalid ID") }
        if (list.distinct().size != list.size) throw FerryProtocolException("Duplicate ID")
        return list
    }

    /** A message row's optional `tags`: distinct tag IDs. Absent means none. */
    fun messageTags(value: JSONObject): List<String> = if (!value.has("tags")) emptyList() else ids(value.get("tags"), hex)

    private fun tag(value: JSONObject, counted: Boolean): TagInfo {
        val id = (value.get("id") as? String)?.takeIf(hex::matches) ?: throw FerryProtocolException("Invalid tag ID")
        val name = value.get("name") as? String
        if (name == null || name != name.trim() || nameProblem(name) != null) throw FerryProtocolException("Invalid tag name")
        val color = (value.get("color") as? String)?.takeIf { it.isNotEmpty() }?.let(TagColor::decode) ?: throw FerryProtocolException("Invalid tag color")
        val scope = TagScope.entries.firstOrNull { it.wire == value.get("scope") } ?: throw FerryProtocolException("Invalid tag scope")
        // The timeline is present exactly when the tag is local.
        if (value.has("timeline_id") != (scope == TagScope.TIMELINE)) throw FerryProtocolException("Invalid tag timeline")
        val timeline = if (scope == TagScope.TIMELINE) {
            (value.get("timeline_id") as? String)?.takeIf(timelineId::matches) ?: throw FerryProtocolException("Invalid tag timeline")
        } else null
        val count = if (counted || value.has("count")) integer(value, "count") else 0L
        return TagInfo(id, name, color, scope, timeline, count)
    }

    fun catalog(bytes: ByteArray): TagCatalog = decode(bytes) { root ->
        val revision = revision(root.get("revision"))
        val rows = root.getJSONArray("tags")
        if (rows.length() > MAX_TAGS) throw FerryProtocolException("Oversized tag catalog")
        val tags = List(rows.length()) { tag(rows.getJSONObject(it), counted = true) }
        if (tags.distinctBy { it.id }.size != tags.size) throw FerryProtocolException("Duplicate tag in catalog")
        TagCatalog(revision, tags)
    }

    private fun matches(tag: TagInfo, draft: TagDraft, timeline: String) = tag.name == draft.trimmed && tag.color == draft.color &&
        tag.shared == draft.shared && (draft.shared || tag.timeline == timeline)

    /** The created tag must be the one that was sent. */
    fun created(bytes: ByteArray, draft: TagDraft, timeline: String): TagInfo = decode(bytes) { root ->
        tag(root, counted = false).also {
            if (!matches(it, draft, timeline)) throw FerryProtocolException("Tag response does not match the request")
        }
    }

    /** The saved tag must be the one the form described: a different one means the write wasn't ours. */
    fun updated(bytes: ByteArray, id: String, draft: TagDraft, timeline: String): TagUpdate = decode(bytes) { root ->
        val tag = tag(root.getJSONObject("tag"), counted = false)
        if (tag.id != id || !matches(tag, draft, timeline)) throw FerryProtocolException("Tag response does not match the request")
        TagUpdate(tag, integer(root, "removed"))
    }

    fun removed(bytes: ByteArray): Long = decode(bytes) { integer(it, "removed") }

    fun usage(bytes: ByteArray): TagUsage = decode(bytes) { root ->
        val total = integer(root, "total")
        val per = root.getJSONObject("timelines")
        val counts = per.keys().asSequence().associateWith { key ->
            if (!timelineId.matches(key)) throw FerryProtocolException("Invalid timeline ID")
            integer(per, key)
        }
        if (counts.values.any { it > total } || counts.values.sum() > total) throw FerryProtocolException("Invalid tag usage")
        TagUsage(total, counts)
    }

    /** Each requested tag is either created as a local tag of [to] or skipped, once. */
    fun copied(bytes: ByteArray, to: String, ids: List<String>): TagCopyResult = decode(bytes) { root ->
        val createdRows = root.getJSONArray("created")
        val created = List(createdRows.length()) { tag(createdRows.getJSONObject(it), counted = false) }
        val skippedRows = root.getJSONArray("skipped")
        val skipped = List(skippedRows.length()) {
            val row = skippedRows.getJSONObject(it)
            val id = (row.get("id") as? String)?.takeIf(hex::matches) ?: throw FerryProtocolException("Invalid tag ID")
            id to ((row.get("name") as? String) ?: throw FerryProtocolException("Invalid tag name"))
        }
        if (created.any { it.shared || it.timeline != to || it.id in ids } || created.distinctBy { it.id }.size != created.size ||
            skipped.any { it.first !in ids } || skipped.distinctBy { it.first }.size != skipped.size ||
            created.size + skipped.size != ids.size) {
            throw FerryProtocolException("Tag response does not match the request")
        }
        TagCopyResult(created, skipped)
    }

    private fun change(value: JSONObject): TagChange {
        val id = (value.get("id") as? String)?.takeIf(hex::matches) ?: throw FerryProtocolException("Invalid Ferry ID")
        return TagChange(id, ids(value.get("tags"), hex), integer(value, "sequence"))
    }

    data class Stream(val changes: List<TagChange>, val cursor: Long, val revision: String)

    /** The forward page's opt-in tag stream: all three fields, or none from a page that didn't ask. */
    fun stream(root: JSONObject, limit: Int): Stream? {
        val present = listOf("tag_changes", "next_tag_cursor", "tags_revision").count(root::has)
        if (present == 0) return null
        if (present != 3) throw FerryProtocolException("Incomplete tag stream")
        val cursor = integer(root, "next_tag_cursor")
        val rows = root.getJSONArray("tag_changes")
        if (rows.length() > limit) throw FerryProtocolException("Oversized tag page")
        val changes = List(rows.length()) { change(rows.getJSONObject(it)) }
        if (changes.any { it.sequence == 0L } || changes.zipWithNext().any { (a, b) -> a.sequence >= b.sequence } ||
            changes.distinctBy { it.id }.size != changes.size || cursor < (changes.lastOrNull()?.sequence ?: 0L)) {
            throw FerryProtocolException("Invalid tag cursor or ordering")
        }
        return Stream(changes, cursor, revision(root.get("tags_revision")))
    }

    /** A history page's tag high-water mark and catalog revision, both or neither (a server before tags). */
    fun snapshot(root: JSONObject): Pair<Long, String>? {
        val present = listOf("next_tag_cursor", "tags_revision").count(root::has)
        if (present == 0) return null
        if (present != 2) throw FerryProtocolException("Incomplete tag snapshot")
        return integer(root, "next_tag_cursor") to revision(root.get("tags_revision"))
    }

    /** The write's per-message results: only requested IDs, once each, each reflecting the requested change. */
    fun changes(bytes: ByteArray, ids: List<String>, add: List<String>, remove: List<String>): List<TagChange> = decode(bytes) { root ->
        val rows = root.getJSONArray("changes")
        val changes = List(rows.length()) { change(rows.getJSONObject(it)) }
        if (changes.distinctBy { it.id }.size != changes.size || changes.any { change ->
                change.id !in ids || add.any { it !in change.tags } || remove.any { it in change.tags } }) {
            throw FerryProtocolException("Tag response does not match the request")
        }
        changes
    }

    private fun JSONObject.bytes() = toString().toByteArray(Charsets.UTF_8)

    /** A shared tag, or a tag local to [timeline] (the open one). */
    fun createBody(draft: TagDraft, timeline: String): ByteArray {
        require(nameProblem(draft.name) == null && timelineId.matches(timeline))
        return JSONObject().put("name", draft.trimmed).put("color", draft.color.wire)
            .put("scope", if (draft.shared) TagScope.ALL.wire else TagScope.TIMELINE.wire).apply {
                if (!draft.shared) put("timeline_id", timeline)
            }.bytes()
    }

    /** Only the fields that change, bound to the catalog revision the form was opened on. Turning sharing off
     * names [timeline], where the tag stays. */
    fun updateBody(revision: String, from: TagInfo, draft: TagDraft, timeline: String): ByteArray {
        require(hex.matches(revision) && nameProblem(draft.name) == null && timelineId.matches(timeline))
        require(from.availableIn(timeline))
        return JSONObject().put("expected_revision", revision).apply {
            if (draft.trimmed != from.name) put("name", draft.trimmed)
            if (draft.color != from.color) put("color", draft.color.wire)
            if (draft.shared != from.shared) {
                if (draft.shared) put("scope", TagScope.ALL.wire)
                else put("scope", TagScope.TIMELINE.wire).put("timeline_id", timeline)
            }
        }.bytes()
    }

    fun deleteBody(revision: String): ByteArray {
        require(hex.matches(revision))
        return JSONObject().put("expected_revision", revision).bytes()
    }

    fun copyBody(revision: String, from: String, to: String, ids: List<String>): ByteArray {
        require(hex.matches(revision) && timelineId.matches(from) && timelineId.matches(to) && from != to)
        require(ids.size in 1..MAX_TAGS && ids.distinct().size == ids.size && ids.all(hex::matches))
        return JSONObject().put("expected_revision", revision).put("from_timeline", from).put("to_timeline", to)
            .put("tag_ids", JSONArray(ids)).bytes()
    }

    fun assignBody(ids: List<String>, add: List<String>, remove: List<String>): ByteArray {
        require(ids.size in 1..MAX_MESSAGES && ids.distinct().size == ids.size && ids.all(hex::matches))
        require((add + remove).all(hex::matches) && add.none { it in remove } && (add.isNotEmpty() || remove.isNotEmpty()))
        return JSONObject().put("message_ids", JSONArray(ids)).put("add", JSONArray(add)).put("remove", JSONArray(remove)).bytes()
    }
}
