package com.max1874.ferry

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Encoded previews only, accessed serially by the cache on its I/O dispatcher.
 * One private, backup-excluded directory is bounded across all server/device namespaces. */
internal class ImagePreviewDisk(
    private val directory: File?,
    private val now: () -> Long = System::currentTimeMillis,
    private val byteBudget: Long = MAX_BYTES,
    private val entryBudget: Int = MAX_ENTRIES,
) {
    companion object {
        const val MAX_EDGE = 2048
        const val MAX_ENTRY_BYTES = 384 * 1024
        const val MAX_AGE_SECONDS = 60L * 24 * 60 * 60
        const val MAX_BYTES = 128L * 1024 * 1024
        const val MAX_ENTRIES = 1024
        private const val FORMAT_VERSION = 2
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
            if (input.readInt() != FORMAT_VERSION) return null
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
    private fun files(): List<File> {
        val root = directory ?: return emptyList()
        if (!root.exists()) return emptyList()
        return checkNotNull(root.listFiles()) { "Could not list the image preview cache." }.asList()
    }
    fun prune() {
        val files = files()
        val live = files.filter { NAME.matches(it.name) }
            .filter { file -> if (header(file) != null) true else { delete(file); false } }
            .sortedByDescending { it.lastModified() }
        var bytes = 0L
        live.forEachIndexed { index, file ->
            bytes += file.length()
            if (index >= entryBudget || bytes > byteBudget) delete(file)
        }
        // Interrupted atomic writes have no readable entry and cannot accumulate indefinitely.
        files.filter { it.name.endsWith(".tmp") && now() - it.lastModified() > 3_600_000 }.forEach(::delete)
    }
    private fun scopedIds(scope: String): Set<String> =
        files().filter { NAME.matches(it.name) && it.name.startsWith(scope + "_") }
            .map { it.name.removePrefix(scope + "_").removeSuffix(".preview") }.toSet()

    fun ids(scope: String): Set<String> {
        prune()
        return scopedIds(scope)
    }
    fun expires(scope: String, id: String): Long? = path(scope, id)?.let { header(it)?.expires }
    fun nowMillis(): Long = now()
    fun read(scope: String, id: String): ByteArray? {
        val file = path(scope, id) ?: return null
        val meta = header(file) ?: run { delete(file); return null }
        return try {
            DataInputStream(file.inputStream().buffered()).use { input ->
                input.skipBytes(HEADER_BYTES.toInt())
                ByteArray(meta.size).also { input.readFully(it); file.setLastModified(now()) }
            }
        } catch (_: Exception) { delete(file); null }
    }
    fun write(scope: String, id: String, bytes: ByteArray, maxAgeSeconds: Long) {
        require(bytes.size in 1..MAX_ENTRY_BYTES && maxAgeSeconds in 1..MAX_AGE_SECONDS)
        val target = path(scope, id) ?: return
        val root = checkNotNull(directory)
        check(root.isDirectory || root.mkdirs()) { "Could not create image preview cache." }
        val temporary = root.resolve(UUID.randomUUID().toString() + ".tmp")
        try {
            val saved = now()
            DataOutputStream(temporary.outputStream().buffered()).use {
                it.writeInt(FORMAT_VERSION); it.writeLong(saved); it.writeLong(saved + maxAgeSeconds * 1000)
                it.writeInt(bytes.size); it.write(bytes)
            }
            check(temporary.renameTo(target)) { "Could not store image preview." }
            target.setLastModified(saved)
            prune()
        } finally { temporary.delete() }
    }
    fun remove(scope: String, id: String) { path(scope, id)?.let(::delete) }
    fun clear(scope: String) { scopedIds(scope).forEach { remove(scope, it) } }
}

internal data class ImagePreviewBytes(val bytes: ByteArray, val maxAgeSeconds: Long, val canPersist: Boolean)

/** Reads and validation share admission state, but validation never holds a thumbnail's network slot. */
internal class ImagePreviewCache(private val disk: ImagePreviewDisk, dispatcher: CoroutineDispatcher = Dispatchers.IO) {
    private val reads = Mutex()
    private val validation = Mutex()
    private val diskAccess = Mutex()
    private val cleanup = CoroutineScope(SupervisorJob() + dispatcher)
    private var revision = 0L
    private var admissionRevision = 0L
    private val validated = mutableSetOf<String>()
    private var activeRead: Pair<String, String>? = null
    private var activeReadRemoved = false
    private val expirations = mutableMapOf<String, MutableMap<String, Long>>()
    private val pendingDeletedIds = mutableMapOf<String, MutableSet<String>>()
    private val pendingRetirements = mutableMapOf<String, Long>()

    fun maintenance() {
        cleanup.launch { runCatching { diskAccess.withLock { disk.prune() } } }
    }

    @Synchronized fun pause() { revision++; validated.clear() }
    fun forget(scope: String, id: String) {
        synchronized(this) {
            admissionRevision++
            validated.remove(scope)
            expirations[scope]?.remove(id)
            if (activeRead == (scope to id)) activeReadRemoved = true
            pendingDeletedIds.getOrPut(scope) { mutableSetOf() }.add(id)
        }
        cleanup.launch { runCatching { flushRemovals(scope) } }
    }
    fun retire(scope: String): Deferred<Exception?> {
        synchronized(this) {
            pause()
            pendingRetirements[scope] = revision
            expirations.remove(scope)
        }
        return cleanup.async {
            try { flushRemovals(scope); null } catch (error: Exception) { error }
        }
    }

    private suspend fun flushRemovals(scope: String) = diskAccess.withLock {
        while (true) {
            val retirement = synchronized(this) { pendingRetirements[scope] } ?: break
            disk.clear(scope)
            synchronized(this) { if (pendingRetirements[scope] == retirement) pendingRetirements.remove(scope) }
        }
        while (true) {
            val ids = synchronized(this) { pendingDeletedIds.remove(scope) } ?: break
            try { ids.forEach { disk.remove(scope, it) } }
            catch (error: Exception) {
                synchronized(this) { pendingDeletedIds.getOrPut(scope) { mutableSetOf() }.addAll(ids) }
                throw error
            }
        }
    }

    @Synchronized private fun beginRead(scope: String, id: String): Long {
        activeRead = scope to id; activeReadRemoved = false
        return revision
    }
    @Synchronized private fun endRead() { activeRead = null; activeReadRemoved = false }
    @Synchronized private fun ready(scope: String) = scope in validated
    @Synchronized private fun isCurrent(ticket: Long, scope: String, id: String? = null) =
        ticket == revision && !(id != null && activeRead == (scope to id) && activeReadRemoved)

    private fun check(ticket: Long, scope: String, id: String? = null) {
        if (!isCurrent(ticket, scope, id))
            throw CancellationException("Image preview request was invalidated.")
    }

    private suspend fun performReconciliation(scope: String, extra: Set<String>, validate: suspend (List<String>) -> Set<String>): Set<String> {
        val (ticket, admission) = synchronized(this) { validated.remove(scope); revision to admissionRevision }
        flushRemovals(scope)
        val now = disk.nowMillis()
        val expired = synchronized(this) { expirations[scope].orEmpty().filterValues { it <= now }.keys.toSet() }
        val ids = diskAccess.withLock { disk.ids(scope) } + extra
        val valid = mutableSetOf<String>()
        for (batch in ids.chunked(256)) {
            currentCoroutineContext().ensureActive()
            val reply = validate(batch)
            if (!batch.containsAll(reply)) throw FerryProtocolException("Invalid image preview validation.")
            valid.addAll(reply)
            check(ticket, scope)
        }
        currentCoroutineContext().ensureActive()
        val missing = ids - valid
        val removed = missing + expired
        synchronized(this) {
            check(ticket, scope)
            val read = activeRead
            if (read != null && read.first == scope && read.second in missing) activeReadRemoved = true
            if (removed.isNotEmpty()) pendingDeletedIds.getOrPut(scope) { mutableSetOf() }.addAll(removed)
        }
        // Server-confirmed invalidations still apply to memory if disk cleanup must be retried.
        val cleaned = try { flushRemovals(scope); true }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { false }
        currentCoroutineContext().ensureActive()
        synchronized(this) {
            check(ticket, scope)
            expirations[scope]?.keys?.retainAll(ids)
            expirations[scope]?.keys?.removeAll(removed)
            if (cleaned && admission == admissionRevision) validated.add(scope)
        }
        return removed
    }

    suspend fun reconcile(scope: String, ids: Set<String>, validate: suspend (List<String>) -> Set<String>, force: Boolean): Set<String> =
        validation.withLock {
            if (!force && ready(scope)) return@withLock emptySet()
            val pending = synchronized(this) { activeRead?.takeIf { it.first == scope && !activeReadRemoved }?.second }
            performReconciliation(scope, if (pending == null) ids else ids + pending, validate)
        }

    suspend fun load(scope: String, id: String, validate: suspend (List<String>) -> Set<String>,
                     fetch: suspend () -> ImagePreviewBytes): ByteArray = reads.withLock {
        val ticket = beginRead(scope, id)
        try {
            val cached = validation.withLock {
                check(ticket, scope, id)
                // A recall elsewhere during validation withholds admission; validate once more.
                repeat(2) { if (!ready(scope)) performReconciliation(scope, emptySet(), validate) }
                diskAccess.withLock diskRead@ {
                    check(ticket, scope, id)
                    if (!ready(scope)) throw IllegalStateException("Image previews could not be validated.")
                    val bytes = disk.read(scope, id)
                    val expires = bytes?.let { disk.expires(scope, id) } ?: return@diskRead null
                    synchronized(this) {
                        check(ticket, scope, id)
                        expirations.getOrPut(scope) { mutableMapOf() }[id] = expires
                    }
                    bytes
                }
            }
            if (cached != null) return@withLock cached
            val preview = fetch()
            diskAccess.withLock {
                currentCoroutineContext().ensureActive()
                check(ticket, scope, id)
                try {
                    val expires = disk.nowMillis() + preview.maxAgeSeconds * 1000
                    if (preview.canPersist) disk.write(scope, id, preview.bytes, preview.maxAgeSeconds)
                    currentCoroutineContext().ensureActive()
                    synchronized(this) {
                        check(ticket, scope, id)
                        expirations.getOrPut(scope) { mutableMapOf() }[id] = expires
                    }
                } catch (error: Exception) {
                    if (error is CancellationException || !isCurrent(ticket, scope, id)) forget(scope, id)
                    throw error
                }
            }
            preview.bytes
        } finally { endRead() }
    }
}
