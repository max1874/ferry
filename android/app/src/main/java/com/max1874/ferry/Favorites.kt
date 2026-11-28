package com.max1874.ferry

// Keep false entries too: their versions prevent a delayed acknowledgment from restoring a star.
data class Favorites(
    val versions: Map<String, FavoriteChange> = emptyMap(),
    val pending: Set<String> = emptySet(),
    val errors: Map<String, String> = emptyMap(),
    val pollCursor: Long? = null, // Set only by a confirmed snapshot, then the forward stream.
) {
    fun starred(id: String): Boolean = versions[id]?.favorite == true
    fun canSet(id: String): Boolean = pollCursor != null && id !in pending

    fun remove(id: String): Favorites = if (id !in versions && id !in pending && id !in errors) this
        else copy(versions = versions - id, pending = pending - id, errors = errors - id)
}
