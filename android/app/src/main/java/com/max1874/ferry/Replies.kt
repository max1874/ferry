package com.max1874.ferry

/**
 * The original chosen with Reply. [message] is the row as chosen: Send names only its ID and the server resolves the
 * quote. In the Agent timeline the operator reviewed exactly this version, so an edit invalidates it there.
 */
data class PendingReply(val id: String, val message: FerryMessage, val agent: Boolean, val timeline: String,
                        /** Above zero: [id] is the first file of a group's menu with this many files, and the reply quotes that whole send. */
                        val group: Int = 0)

/** The file a group's Reply names: its first, by send order. A group needs at least two files. */
internal fun groupReplyTarget(members: List<FerryMessage.File>): FerryMessage.File? =
    if (members.size < 2 || members.first().batchId == null || members.any { it.batchId != members.first().batchId }) null else members.minBy { it.sequence }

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
    val excerpt = if (pending.group > 0 && current is FerryMessage.File) groupReplyExcerpt(pending.group, current.file.name) else current.replyExcerpt
    return "Replying to ${current.replySender}" to excerpt
}
