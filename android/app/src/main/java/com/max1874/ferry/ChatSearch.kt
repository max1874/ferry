package com.max1874.ferry

import java.net.URLEncoder

enum class SearchKind(val wire: String, val label: String) {
    ALL("all", "All"), TEXT("text", "Text"), LINK("link", "Links"), IMAGE("image", "Images"), FILE("file", "Files"),
    // Content-type partitions used by the chat filter. The server classifies by stored MIME, then name.
    MEDIA("media", "Media"), GIF("gif", "GIFs"), VOICE("voice", "Voice"), MUSIC("music", "Music"), DOCUMENT("document", "Files");

    companion object {
        /** The chat filter, in menu order; All messages restores the chat. */
        val filters = listOf(MEDIA, GIF, LINK, VOICE, MUSIC, DOCUMENT, ALL)
        /** The search dialog offers the filter's types, All messages first as the default. The server
         * still accepts the legacy text, image and file wire values; no client view offers them. */
        val search = listOf(ALL) + filters.filterNot { it == ALL }
    }
}

internal val SearchKind.filterLabel: String get() = if (this == SearchKind.ALL) "All messages" else label

data class SearchQuery(val text: String = "", val kind: SearchKind = SearchKind.ALL, val tag: String? = null) {
    val term = text.trim()
    val validation = when {
        term.isEmpty() && kind == SearchKind.ALL && tag == null -> "Enter a search term or choose a type."
        term.length > 256 || term.toByteArray().size > 256 -> "Search terms can be at most 256 UTF-8 bytes."
        !Charsets.UTF_8.newEncoder().canEncode(term) -> "Enter valid Unicode text."
        else -> null
    }

    internal fun parameters(before: Long): String {
        require(validation == null && before >= 0)
        val q = URLEncoder.encode(term, "UTF-8").replace("+", "%20")
        // With a tag the term is optional, even for all kinds; the tag ID is sent once.
        val tagged = tag?.let { FerryJson.requireId(it); "&tag=$it" }.orEmpty()
        return (if (term.isEmpty() && tag != null) "" else "q=$q&") + "kind=${kind.wire}&before=$before&limit=${FerryJson.HISTORY_LIMIT}$tagged"
    }
}

data class SearchPage(val messages: List<FerryMessage>, val nextBefore: Long, val favoriteChanges: List<FavoriteChange> = emptyList())

enum class History(val wire: String) { TIMELINE("timeline"), FAVORITES("favorites") }

data class HistoryPage(val rows: SearchPage, val nextCursor: Long, val nextRetractionCursor: Long,
                       val nextEditCursor: Long, val nextFavoriteCursor: Long,
                       // Absent from a server before tags. Rows' tags are as of [nextTagCursor].
                       val nextTagCursor: Long? = null, val tagsRevision: String? = null)

// null: not loaded, positive: exclusive continuation, zero: a confirmed end.
data class PagePosition(val before: Long? = null, val loading: Boolean = false, val error: String? = null)

data class SearchJump(val id: String, val request: Long)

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
