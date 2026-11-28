package com.max1874.ferry

internal data class BatchLine(val files: List<FerryMessage.File>, val tile: Boolean)

// Pack adjacent photos from the newest end. Adding older photos/documents must
// not repartition already visible files or resize the existing incomplete row.
internal fun batchLines(members: List<FerryMessage.File>, columns: Int, prepend: Boolean,
                        photo: (FerryMessage.File) -> Boolean): List<BatchLine> {
    val lines = mutableListOf<BatchLine>()
    val photos = mutableListOf<FerryMessage.File>()
    fun flush() {
        if (photos.isEmpty()) return
        lines += BatchLine(if (prepend) photos.reversed() else photos.toList(), tile = true)
        photos.clear()
    }
    for (file in if (prepend) members.asReversed() else members) {
        if (photo(file)) {
            photos += file
            if (photos.size == columns) flush()
        } else {
            flush()
            lines += BatchLine(listOf(file), tile = false)
        }
    }
    flush()
    return if (prepend) lines.asReversed() else lines
}
