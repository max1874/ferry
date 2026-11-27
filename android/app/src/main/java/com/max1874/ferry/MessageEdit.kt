package com.max1874.ferry

internal fun exceedsMessageLimit(text: String): Boolean = text.length > FerryJson.MAX_TEXT_BYTES ||
    (text.length > FerryJson.MAX_TEXT_BYTES / 3 && text.toByteArray(Charsets.UTF_8).size > FerryJson.MAX_TEXT_BYTES)

/** The draft is never rebound to polling results. Only an explicit review advances its base. */
data class MessageEdit(
    val id: String,
    val base: Long,
    val draft: String,
    val saving: Boolean = false,
    val conflict: Boolean = false,
    val error: String? = null,
) {
    val validation: String? = when {
        draft.all { it in '\t'..'\r' || it == '\u0085' || Character.isSpaceChar(it) } -> "Enter some non-whitespace text."
        exceedsMessageLimit(draft) ->
            "Text must be 64 KiB or smaller in UTF-8."
        !Charsets.UTF_8.newEncoder().canEncode(draft) -> "Text must be valid Unicode."
        else -> null
    }

    fun canSave(latest: FerryMessage.Text) = !saving && !conflict && validation == null &&
        id == latest.id && base == latest.editSequence && draft != latest.text
}
