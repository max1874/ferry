package com.max1874.ferry

data class UploadProgress(val ticket: Long, val position: Int, val count: Int, val name: String, val done: Long, val written: Long,
                          val size: Long?, val total: Long?) {
    val percent: Int? get() = total?.let { if (it > 0) (((done + written).coerceIn(0, it) * 100) / it).toInt() else 0 }
    val label: String get() = "Sending $position of $count: $name"
    /** Every byte of the file in flight is out: the server may already hold it even if no answer arrives. */
    val bodySent: Boolean get() = size != null && written >= size

    /** The next file of the queue; the previous one is confirmed. */
    fun next(name: String, size: Long?) = copy(position = position + 1, name = name, done = done + (this.size ?: written), written = 0, size = size)
}
