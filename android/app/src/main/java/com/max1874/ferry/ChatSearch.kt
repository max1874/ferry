package com.max1874.ferry

import java.net.URLEncoder

enum class SearchKind(val wire: String, val label: String) {
    ALL("all", "All"), TEXT("text", "Text"), LINK("link", "Links"), IMAGE("image", "Images"), FILE("file", "Files")
}

data class SearchQuery(val text: String = "", val kind: SearchKind = SearchKind.ALL) {
    val term = text.trim()
    val validation = when {
        term.isEmpty() && kind == SearchKind.ALL -> "Enter a search term or choose a type."
        term.length > 256 || term.toByteArray().size > 256 -> "Search terms can be at most 256 UTF-8 bytes."
        !Charsets.UTF_8.newEncoder().canEncode(term) -> "Enter valid Unicode text."
        else -> null
    }

    internal fun parameters(before: Long): String {
        require(validation == null && before >= 0)
        val q = URLEncoder.encode(term, "UTF-8").replace("+", "%20")
        return "q=$q&kind=${kind.wire}&before=$before&limit=${FerryJson.MESSAGE_PAGE_LIMIT}"
    }
}

data class SearchPage(val messages: List<FerryMessage>, val nextBefore: Long)

data class SearchHit(val id: String, val sequence: Long, val snippet: String, val device: String, val time: String, val version: Long)

internal fun FerryMessage.hit(q: String): SearchHit {
    val snippet = when (this) {
        is FerryMessage.File -> file.name
        is FerryMessage.Text -> {
            val match = if (q.isEmpty()) 0 else text.indexOf(q, ignoreCase = true)
            var start = (match - 36).coerceAtLeast(0)
            if (start > 0 && text[start].isLowSurrogate()) start--
            var end = minOf(text.length, start + maxOf(180, q.length + 72))
            if (end < text.length && text[end].isLowSurrogate()) end--
            (if (start > 0) "…" else "") + text.substring(start, end).replace('\n', ' ').replace('\r', ' ') +
                (if (end < text.length) "…" else "")
        }
    }
    return SearchHit(id, sequence, snippet, senderName, createdAt, (this as? FerryMessage.Text)?.editSequence ?: 0L)
}

data class SearchJump(val id: String, val request: Long)

data class ChatSearch(
    val query: SearchQuery = SearchQuery(),
    val hits: List<SearchHit> = emptyList(),
    val nextBefore: Long = 0,
    val searched: Boolean = false,
    val changed: Boolean = false,
    val loading: Boolean = false,
    val locating: String? = null,
    val jump: SearchJump? = null,
    val error: String? = null,
) {
    val busy: Boolean get() = loading || locating != null

    // The server owns matching. Drop obsolete snippets rather than guessing whether an edit still matches.
    fun invalidate(id: String, version: Long? = null): ChatSearch {
        if (hits.none { it.id == id && (version == null || version > it.version) }) return this
        return copy(hits = hits.filterNot { it.id == id }, changed = true)
    }
}
