package com.max1874.ferry

internal sealed interface TimelineEntry {
    val key: String
    data class Batch(val batch: String, val members: List<FerryMessage.File>) : TimelineEntry { override val key = "batch:$batch" }
    data class Item(val message: FerryMessage) : TimelineEntry { override val key = message.id }

    fun containsMessage(id: String) = when (this) {
        is Batch -> members.any { it.id == id }
        is Item -> message.id == id
    }
}

internal fun timelineEntries(messages: List<FerryMessage>, group: Boolean): List<TimelineEntry> {
    if (!group) return messages.map { TimelineEntry.Item(it) }
    val batches = messages.filterIsInstance<FerryMessage.File>().filter { it.batchId != null }.groupBy { it.batchId }
    return buildList {
        for (message in messages) {
            val batch = (message as? FerryMessage.File)?.batchId
            val members = batch?.let { batches[it] }
            // Anchor the bubble at its newest member in either sort direction. An
            // older sibling must not move the bubble across intervening messages.
            // A lone listed member of an explicit batch already has its final layout.
            if (batch == null || members == null) add(TimelineEntry.Item(message))
            else if (message.sequence == maxOf(members.first().sequence, members.last().sequence)) {
                add(TimelineEntry.Batch(batch, members))
            }
        }
    }
}
