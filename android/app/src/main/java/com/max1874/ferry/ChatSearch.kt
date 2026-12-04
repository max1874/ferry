package com.max1874.ferry

import java.net.URLEncoder

enum class SearchKind(val wire: String, val label: String) {
    ALL("all", "All"), MEDIA("media", "Media"), DOCUMENT("document", "Files"), LINK("link", "Links"),
    MUSIC("music", "Music"), VOICE("voice", "Voice"), GIF("gif", "GIFs")
}
data class SearchQuery(val text: String = "", val kind: SearchKind = SearchKind.ALL, val tag: String? = null) {
    val kinds: List<SearchKind> get() = if (kind == SearchKind.ALL) emptyList() else listOf(kind)
    val tags: List<String> get() = listOfNotNull(tag)
    fun withTag(tag: String?) = copy(tag = tag)
    fun withKind(kind: SearchKind) = copy(kind = kind)
    val term: String get() = text.trim()
    val validation: String? get() = when {
        term.isEmpty() && kind == SearchKind.ALL && tag == null -> "Enter a search term or choose a type."
        term.length > 256 || term.toByteArray(Charsets.UTF_8).size > 256 -> "Search terms can be at most 256 UTF-8 bytes."
        !Charsets.UTF_8.newEncoder().canEncode(term) -> "Enter valid Unicode text."
        else -> null
    }
    internal fun parameters(before: Long): String {
        require(validation == null && before >= 0)
        val q = URLEncoder.encode(term, "UTF-8").replace("+", "%20")
        val tagged = tag?.let { FerryJson.requireId(it); "&tag=$it" }.orEmpty()
        return (if (term.isEmpty() && tag != null) "" else "q=$q&") + "kind=${kind.wire}&before=$before&limit=${FerryJson.HISTORY_LIMIT}$tagged"
    }
}
data class SearchPage(val messages: List<FerryMessage>, val nextBefore: Long, val favoriteChanges: List<FavoriteChange> = emptyList())
data class SearchJump(val id: String, val request: Long)
data class ChatSearch(val query: SearchQuery = SearchQuery(), val hits: List<FerryMessage> = emptyList(), val nextBefore: Long = 0,
    val searched: Boolean = false, val changed: Boolean = false, val loading: Boolean = false, val locating: String? = null,
    val error: String? = null, val filter: Boolean = false) {
    val busy: Boolean get() = loading || locating != null
    fun invalidate(id: String): ChatSearch = if (hits.none { it.id == id }) this
        else copy(hits = hits.filterNot { it.id == id }, changed = true)
}

enum class History(val wire: String) { TIMELINE("timeline"), FAVORITES("favorites") }
data class HistoryPage(val rows: SearchPage, val nextCursor: Long, val nextRetractionCursor: Long,
    val nextEditCursor: Long, val nextFavoriteCursor: Long, val nextTagCursor: Long? = null, val tagsRevision: String? = null)
data class PagePosition(val before: Long? = null, val loading: Boolean = false, val error: String? = null)
