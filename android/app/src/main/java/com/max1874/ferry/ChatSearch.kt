package com.max1874.ferry

import java.net.URLEncoder

enum class SearchKind(val wire: String, val label: String) {
    ALL("all", "All"), TEXT("text", "Text"), LINK("link", "Links"), IMAGE("image", "Images"), FILE("file", "Files"),
    // Content-type partitions used by the chat filter. The server classifies by stored MIME, then name.
    MEDIA("media", "Media"), GIF("gif", "GIFs"), VOICE("voice", "Voice"), MUSIC("music", "Music"), DOCUMENT("document", "Files");

    companion object {
        /** The chat's type filter entries after All, in the Web's order (`TYPE_FILTERS`). */
        val filters = listOf(MEDIA, DOCUMENT, LINK, MUSIC, VOICE, GIF)
        /** The search dialog offers the filter's types, All first as the default. The server
         * still accepts the legacy text, image and file wire values; no client view offers them. */
        val search = listOf(ALL) + filters
    }
}

internal val SearchKind.filterLabel: String get() = if (this == SearchKind.ALL) "All" else label

/**
 * [kinds] and [tags] are alternatives within each list (any may match) and combine with each other and the
 * term (all must match). No kinds means all. The Search dialog picks at most one of each; the chat filters several.
 */
data class SearchQuery(val text: String, val kinds: List<SearchKind>, val tags: List<String>) {
    constructor(text: String = "", kind: SearchKind = SearchKind.ALL, tag: String? = null) :
        this(text, if (kind == SearchKind.ALL) emptyList() else listOf(kind), listOfNotNull(tag))

    /** The Search dialog's single choices. */
    val kind: SearchKind get() = kinds.singleOrNull() ?: SearchKind.ALL
    val tag: String? get() = tags.singleOrNull()
    fun withKind(kind: SearchKind) = copy(kinds = if (kind == SearchKind.ALL) emptyList() else listOf(kind))
    fun withTag(tag: String?) = copy(tags = listOfNotNull(tag))

    val term = text.trim()
    val validation = when {
        term.isEmpty() && kinds.isEmpty() && tags.isEmpty() -> "Enter a search term or choose a type."
        term.length > 256 || term.toByteArray().size > 256 -> "Search terms can be at most 256 UTF-8 bytes."
        !Charsets.UTF_8.newEncoder().canEncode(term) -> "Enter valid Unicode text."
        else -> null
    }

    internal fun parameters(before: Long): String {
        require(validation == null && before >= 0 && SearchKind.ALL !in kinds && kinds.distinct() == kinds && tags.distinct() == tags && tags.size <= 64)
        val q = URLEncoder.encode(term, "UTF-8").replace("+", "%20")
        // Repeated kind and tag (explode form). One value reads exactly as before, so an older server still answers.
        // With a tag the term is optional, even for all kinds.
        val tagged = tags.joinToString("") { FerryJson.requireId(it); "&tag=$it" }
        val kind = (kinds.ifEmpty { listOf(SearchKind.ALL) }).joinToString("&") { "kind=${it.wire}" }
        return (if (term.isEmpty() && tags.isNotEmpty()) "" else "q=$q&") + "$kind&before=$before&limit=${FerryJson.HISTORY_LIMIT}$tagged"
    }
}

/** Chat filter button labels, as on the Web: `All`, one name, `Media +2`; `Tags`, one name, `2 tags`. */
internal fun typeFilterLabel(kinds: List<SearchKind>): String = when (kinds.size) {
    0 -> "All"; 1 -> kinds[0].label; else -> "${kinds[0].label} +${kinds.size - 1}"
}
internal fun tagFilterLabel(names: List<String>): String = when (names.size) {
    0 -> "Tags"; 1 -> names[0]; else -> "${names.size} tags"
}
/** Checking an entry adds it to that filter's alternatives; the list keeps the menu's order. */
internal fun <T> toggledFilter(chosen: List<T>, value: T, order: List<T>): List<T> {
    val next = if (value in chosen) chosen - value else chosen + value
    return order.filter { it in next }
}

data class SearchPage(val messages: List<FerryMessage>, val nextBefore: Long, val favoriteChanges: List<FavoriteChange> = emptyList())

enum class History(val wire: String) { TIMELINE("timeline"), FAVORITES("favorites") }

data class HistoryPage(val rows: SearchPage, val nextCursor: Long, val nextRetractionCursor: Long,
                       val nextEditCursor: Long, val nextFavoriteCursor: Long,
                       // Absent from a server before tags. Rows' tags are as of [nextTagCursor].
                       val nextTagCursor: Long? = null, val tagsRevision: String? = null)

// null: not loaded, positive: exclusive continuation, zero: a confirmed end.
data class PagePosition(val before: Long? = null, val loading: Boolean = false, val error: String? = null)

/** [group]: highlight the group holding [id] (a quoted send), not the file. */
data class SearchJump(val id: String, val request: Long, val group: Boolean = false)

data class ChatSearch(
    val query: SearchQuery = SearchQuery(),
    val hits: List<FerryMessage> = emptyList(),
    val nextBefore: Long = 0,
    val searched: Boolean = false,
    val changed: Boolean = false,
    val loading: Boolean = false,
    val locating: String? = null,
    val jump: SearchJump? = null,
    val error: String? = null,
    // An inline content-type filter of the chat rather than the Search dialog.
    val filter: Boolean = false,
) {
    val busy: Boolean get() = loading || locating != null

    // The server owns matching. Drop obsolete hits rather than guessing whether an edit still matches.
    fun invalidate(id: String, version: Long? = null): ChatSearch {
        if (hits.none { it.id == id && (version == null || version > it.version) }) return this
        return copy(hits = hits.filterNot { it.id == id }, changed = true)
    }
}
