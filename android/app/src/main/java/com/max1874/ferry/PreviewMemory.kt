package com.max1874.ferry

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Session-local and main-thread confined. One cancellable lane; a second instance keeps native
 * thumbnails independent of Ferry metadata. Remember empty/error too, but never cache cancellation. */
internal class PreviewMemory<T>(private val imageBytes: (T) -> Int) {
    private data class Key(val message: FerryMessage.Text, val url: String)
    private val recent = LinkedHashMap<Key, T?>(16, .75f, true)
    private val lane = Mutex()

    suspend fun load(message: FerryMessage.Text, url: String, live: () -> Boolean, fetch: suspend () -> T): T? = lane.withLock {
        fun requireLive() { if (!live()) throw CancellationException("Preview is no longer visible") }
        requireLive() // Visibility, settings and membership can change while waiting in line.
        val key = Key(message, url)
        if (recent.containsKey(key)) return@withLock recent[key]
        val result = try { fetch() } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
        currentCoroutineContext().ensureActive()
        requireLive()
        recent[key] = result
        var bytes = recent.values.sumOf { it?.let(imageBytes) ?: 0 }
        val oldest = recent.entries.iterator()
        while (recent.size > 96 || bytes > 8 * 1024 * 1024) {
            bytes -= oldest.next().value?.let(imageBytes) ?: 0
            oldest.remove()
        }
        result
    }

    fun peek(message: FerryMessage.Text, url: String): T? = recent[Key(message, url)]

    fun forget(id: String) { recent.keys.removeAll { it.message.id == id } }
    fun clear() = recent.clear()
}
