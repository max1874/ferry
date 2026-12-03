package com.max1874.ferry

internal const val MAX_TEXT_BYTES = 64 * 1024

/** Fast paths avoid allocating a second huge clipboard string just to decide whether to offer a file. */
internal fun exceedsMessageLimit(text: String): Boolean = when {
    text.length > MAX_TEXT_BYTES -> true
    text.length <= MAX_TEXT_BYTES / 3 -> false
    else -> text.toByteArray(Charsets.UTF_8).size > MAX_TEXT_BYTES
}

/** A long paste awaiting the user's choice, with the draft and selection it was made over. */
data class PasteOffer(val text: String, val draft: String, val start: Int, val end: Int)
