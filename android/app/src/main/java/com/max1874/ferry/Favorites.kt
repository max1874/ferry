package com.max1874.ferry

// Keep false entries too: their versions prevent a delayed acknowledgment from restoring a star.
data class Favorites(
    val versions: Map<String, FavoriteChange> = emptyMap(),
    val pending: Set<String> = emptySet(),
    val errors: Map<String, String> = emptyMap(),
    val pollCursor: Long? = 0L, // null once a joined server omits the optional stream.
    val caughtUp: Boolean = false,
) {
    fun starred(id: String): Boolean = versions[id]?.favorite == true
    fun canSet(id: String): Boolean = pollCursor != null && (caughtUp || id in versions) && id !in pending

    fun rows(timeline: List<FerryMessage>): List<FerryMessage> = timeline.asReversed().filter { starred(it.id) }

    fun merge(change: FavoriteChange): Favorites {
        if (change.sequence <= (versions[change.id]?.sequence ?: -1L)) return this
        return copy(versions = versions + (change.id to change), errors = errors - change.id)
    }

    fun remove(id: String): Favorites = if (id !in versions && id !in pending && id !in errors) this
        else copy(versions = versions - id, pending = pending - id, errors = errors - id)
}
