package com.max1874.ferry

/**
 * The original chosen with Reply. [message] is the row as chosen: Send names only its ID and the server resolves the
 * quote. In the Agent timeline the operator reviewed exactly this version, so an edit invalidates it there.
 */
data class PendingReply(val id: String, val message: FerryMessage, val agent: Boolean, val timeline: String)

/** Derived from the chat: null while the reply can be sent, else why not (the Web's reply-quote invalidate()). */
internal fun pendingReplyProblem(reply: PendingReply, messages: List<FerryMessage>): String? {
    val current = messages.find { it.id == reply.id }
    val reason = when {
        current == null -> if (reply.agent) "The original changed or was removed." else "The original message was removed."
        reply.agent && current != reply.message -> "The original changed or was removed."
        else -> return null
    }
    return "$reason Choose “Reply” again or cancel the reply."
}

/** The preview above the composer: who and what the reply quotes, from the current row (an ordinary edit is just a newer excerpt). */
internal fun FerryUiState.replyPreview(): Pair<String, String>? {
    val pending = reply ?: return null
    if (replyProblem != null) return null
    val current = messages.find { it.id == pending.id } ?: return null
    return "Replying to ${current.replySender}" to current.replyExcerpt
}
