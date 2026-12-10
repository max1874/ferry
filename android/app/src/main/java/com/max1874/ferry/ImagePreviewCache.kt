package com.max1874.ferry

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Encoded previews only. Originals and decoded images never enter this store.
 * One private, backup-excluded directory is bounded across all server/device namespaces. */
internal class ImagePreviewDisk(
    private val directory: File?,
    private val now: () -> Long = System::currentTimeMillis,
    private val byteBudget: Long = MAX_BYTES,
    private val entryBudget: Int = MAX_ENTRIES,
) {
    companion object {
        const val MAX_ENTRY_BYTES = 384 * 1024
        const val MAX_AGE_SECONDS = 60L * 24 * 60 * 60
        const val MAX_BYTES = 128L * 1024 * 1024
        const val MAX_ENTRIES = 1024
        private const val HEADER_BYTES = 24L
        private val ID = Regex("[0-9a-f]{32}")
        private val NAME = Regex("[0-9a-f]{64}_[0-9a-f]{32}\\.preview")
        fun scope(origin: String, credential: String): String =
            MessageDigest.getInstance("SHA-256").digest((origin + "\u0000" + credential).toByteArray())
                .joinToString("") { "%02x".format(it) }
    }
    private data class Header(val saved: Long, val expires: Long, val size: Int)
    private fun path(scope: String, id: String): File? {
        require(scope.matches(Regex("[0-9a-f]{64}")) && ID.matches(id))
        return directory?.resolve("${scope}_$id.preview")
    }
    private fun header(file: File): Header? = try {
        DataInputStream(file.inputStream().buffered()).use { input ->
            if (input.readInt() != 1) return null
            val saved = input.readLong(); val expires = input.readLong(); val size = input.readInt()
            val current = now()
            if (size !in 1..MAX_ENTRY_BYTES || file.length() != HEADER_BYTES + size ||
                saved > current || expires <= current || expires <= saved ||
                expires - saved > MAX_AGE_SECONDS * 1000) null else Header(saved, expires, size)
        }
    } catch (_: Exception) { null }

    private fun delete(file: File) {
        check(!file.exists() || file.delete()) { "Could not remove an image preview cache entry." }
    }
    @Synchronized fun prune() {
        val files = directory?.listFiles()?.filter { NAME.matches(it.name) }.orEmpty()
        val live = files.filter { file -> if (header(file) != null) true else { delete(file); false } }
            .sortedByDescending { it.lastModified() }
        var bytes = 0L
        live.forEachIndexed { index, file ->
            bytes += file.length()
            if (index >= entryBudget || bytes > byteBudget) delete(file)
        }
        // Interrupted atomic writes have no readable entry and cannot accumulate indefinitely.
        directory?.listFiles()?.filter { it.name.endsWith(".tmp") && now() - it.lastModified() > 3_600_000 }
            ?.forEach(::delete)
    }
    @Synchronized fun ids(scope: String): Set<String> {
        prune()
        return directory?.listFiles()?.filter { NAME.matches(it.name) && it.name.startsWith(scope + "_") }
            ?.map { it.name.removePrefix(scope + "_").removeSuffix(".preview") }?.toSet().orEmpty()
    }
    @Synchronized fun expires(scope: String, id: String): Long? = path(scope, id)?.let { header(it)?.expires }
    fun nowMillis(): Long = now()
    @Synchronized fun read(scope: String, id: String): ByteArray? {
        val file = path(scope, id) ?: return null
        val meta = header(file) ?: run { delete(file); return null }
        return try {
            DataInputStream(file.inputStream().buffered()).use { input ->
                input.skipBytes(HEADER_BYTES.toInt())
                ByteArray(meta.size).also { input.readFully(it); file.setLastModified(now()) }
            }
        } catch (_: Exception) { delete(file); null }
    }
    @Synchronized fun write(scope: String, id: String, bytes: ByteArray, maxAgeSeconds: Long) {
        require(bytes.size in 1..MAX_ENTRY_BYTES && maxAgeSeconds in 1..MAX_AGE_SECONDS)
        val target = path(scope, id) ?: return
        val root = checkNotNull(directory)
        check(root.isDirectory || root.mkdirs()) { "Could not create image preview cache." }
        val temporary = root.resolve(UUID.randomUUID().toString() + ".tmp")
        try {
            val saved = now()
            DataOutputStream(temporary.outputStream().buffered()).use {
                it.writeInt(1); it.writeLong(saved); it.writeLong(saved + maxAgeSeconds * 1000)
                it.writeInt(bytes.size); it.write(bytes)
            }
            check(temporary.renameTo(target)) { "Could not store image preview." }
            target.setLastModified(saved)
            prune()
        } finally { temporary.delete() }
    }
    @Synchronized fun remove(scope: String, id: String) { path(scope, id)?.let(::delete) }
    @Synchronized fun clear(scope: String) { ids(scope).forEach { remove(scope, it) } }
}

internal data class ImagePreviewBytes(val bytes: ByteArray, val maxAgeSeconds: Long)

/** One cancellable foreground network lane; invalidation cannot be undone by an older response. */
internal class ImagePreviewCache(private val disk: ImagePreviewDisk) {
    private val lane = Mutex()
    private var revision = 0L
    private val validated = mutableSetOf<String>()
    private var activeRead: Pair<String, String>? = null
    private var activeReadRemoved = false
    private val expirations = mutableMapOf<String, MutableMap<String, Long>>()
    fun maintenance() = disk.prune()
    @Synchronized fun pause() { revision++; validated.clear() }
    @Synchronized fun forget(scope: String, id: String) {
        validated.remove(scope)
        expirations[scope]?.remove(id)
        if (activeRead == (scope to id)) activeReadRemoved = true
        disk.remove(scope, id)
    }
    @Synchronized fun retire(scope: String) {
        revision++; validated.remove(scope); expirations.remove(scope); disk.clear(scope)
    }
    @Synchronized private fun ticket() = revision
    @Synchronized private fun beginRead(scope: String, id: String): Long {
        activeRead = scope to id; activeReadRemoved = false
        return revision
    }
    @Synchronized private fun endRead() { activeRead = null; activeReadRemoved = false }
    @Synchronized private fun ready(scope: String) = scope in validated
    @Synchronized private fun check(ticket: Long, scope: String, id: String? = null) {
        if (ticket != revision || id != null && activeRead == (scope to id) && activeReadRemoved)
            throw CancellationException("Image preview request was invalidated.")
    }
    private suspend fun reconcile(scope: String, extra: Set<String>, validate: suspend (List<String>) -> Set<String>): Set<String> {
        val ticket = ticket()
        val expired = synchronized(this) { expirations[scope].orEmpty().filterValues { it <= disk.nowMillis() }.keys.toSet() }
        val ids = disk.ids(scope) + extra
        val valid = mutableSetOf<String>()
        for (batch in ids.chunked(256)) {
            currentCoroutineContext().ensureActive()
            val reply = validate(batch)
            if (!batch.containsAll(reply)) throw FerryProtocolException("Invalid image preview validation.")
            valid.addAll(reply)
            check(ticket, scope)
        }
        currentCoroutineContext().ensureActive()
        synchronized(this) {
            check(ticket, scope)
            (ids - valid + expired).forEach { disk.remove(scope, it); expirations[scope]?.remove(it) }
            expirations[scope]?.keys?.retainAll(ids)
            validated.add(scope)
        }
        return ids - valid + expired
    }
    suspend fun reconcile(scope: String, ids: Set<String>, validate: suspend (List<String>) -> Set<String>, force: Boolean): Set<String> =
        lane.withLock { if (force || !ready(scope)) reconcile(scope, ids, validate) else emptySet() }

    suspend fun load(scope: String, id: String, validate: suspend (List<String>) -> Set<String>,
                     fetch: suspend () -> ImagePreviewBytes): ByteArray = lane.withLock {
        if (!ready(scope)) reconcile(scope, emptySet(), validate)
        val ticket = beginRead(scope, id)
        try {
            check(ticket, scope, id)
            disk.read(scope, id)?.let { bytes ->
                synchronized(this) {
                    check(ticket, scope, id)
                    disk.expires(scope, id)?.let { expirations.getOrPut(scope) { mutableMapOf() }[id] = it }
                }
                return@withLock bytes
            }
            val preview = fetch()
            currentCoroutineContext().ensureActive()
            synchronized(this) {
                check(ticket, scope, id)
                disk.write(scope, id, preview.bytes, preview.maxAgeSeconds)
                expirations.getOrPut(scope) { mutableMapOf() }[id] = disk.nowMillis() + preview.maxAgeSeconds * 1000
            }
            preview.bytes
        } finally { endRead() }
    }
}
