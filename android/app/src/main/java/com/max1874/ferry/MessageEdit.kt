package com.max1874.ferry

/** The draft is never rebound to polling results. Only an explicit review advances its base. */
data class MessageEdit(
    val id: String,
    val base: Long,
    val draft: String,
    val saving: Boolean = false,
    val conflict: Boolean = false,
    val error: String? = null,
    val dismissedPreviews: Set<String> = emptySet(),
    val history: TextEditHistory = TextEditHistory(),
    val context: MessageActionContext? = null,
) {
    val validation: String? = when {
        draft.all { it in '\t'..'\r' || it == '\u0085' || Character.isSpaceChar(it) } -> "Enter some non-whitespace text."
        exceedsMessageLimit(draft) ->
            "Text must be 64 KiB or smaller in UTF-8."
        !Charsets.UTF_8.newEncoder().canEncode(draft) -> "Text must be valid Unicode."
        else -> null
    }

    fun canSave(latest: FerryMessage.Text) = !saving && !conflict && validation == null &&
        id == latest.id && base == latest.editSequence &&
        (draft != latest.text || !latest.dismissedPreviews.containsAll(dismissedPreviews))
}
