package com.max1874.ferry

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestOutputStream
import java.util.UUID

private const val MARKER = ".ferry-export-v1"
internal const val EXPORT_TRANSCRIPT = "conversation.txt"
private const val WORK = "@unfinished" // private receipt slot, not a public filename

internal class ExportManager(private val api: ExportApi, private val receipts: ExportReceipts, private val cache: File) {
    companion object { private val writer = Mutex() }

    suspend fun run(tree: ExportTree, endpoint: ServerEndpoint, token: String, progress: (String) -> Unit): String {
        check(writer.tryLock()) { "Another export is still finishing. Retry in a moment." }
        // One private transcript spool; truncate on every attempt, including after process death.
        val spool = File(cache, "ferry-export-transcript.tmp")
        try {
            var page = api.exportPage(endpoint, token, 0, null)
            val archive = page.archiveId
            val rev = page.revision
            val rootName = "Ferry-$archive"
            val root = directory(tree, tree.parent, rootName)
            val markerBytes = "Ferry export v1\n$archive\n".toByteArray()
            val marker = ownRoot(tree, root, markerBytes)
            val files = directory(tree, root.handle, "files")
            val output = Publisher(tree, receipts)
            output.recover(root.handle, transcriptFolder = true)
            output.recover(files.handle, transcriptFolder = false)
            // A repeat export lists the directory once, not once per receipt. Recheck the
            // concrete handles at the end, and check fresh listings around every mutation.
            val existingFiles = ExportIndex(tree.children(files.handle))
            val done = mutableMapOf<String, ExportNode>()
            val ids = mutableSetOf<String>()
            var saved = 0
            var skipped = 0
            val textDigest = sha256()
            DigestOutputStream(spool.outputStream().buffered(), textDigest).use { text ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    check(page.archiveId == archive && page.revision == rev) { "The export changed. Retry from the beginning." }
                    for (item in page.items) {
                        check(ids.add(item.id)) { "Duplicate item in the export manifest." }
                        val file = item.file
                        if (file != null) {
                            progress("$saved saved · $skipped already saved · Checking ${file.leaf}")
                            val existing = output.confirmed(files.handle, existingFiles.named(file.leaf), file.size)
                            done[file.leaf] = if (existing != null) {
                                skipped++
                                existing.first.copy(size = file.size)
                            } else {
                                progress("$saved saved · $skipped already saved · Saving ${file.leaf}")
                                output.publish(files.handle, file.leaf, file.size, null) { sink ->
                                    api.exportBytes(endpoint, token, file, sink)
                                }.also { saved++ }
                            }
                        }
                        text.write(item.entry.encodeToByteArray(throwOnInvalidSequence = true))
                    }
                    if (!page.more) break
                    page = api.exportPage(endpoint, token, page.next, rev)
                }
            }
            progress("$saved saved · $skipped already saved · Checking $EXPORT_TRANSCRIPT…")
            // The final download may have taken minutes. Don't publish a stale single-page export either.
            val fence = api.exportPage(endpoint, token, page.next, rev)
            check(fence.archiveId == archive && fence.revision == rev && fence.items.isEmpty() && !fence.more) {
                "The export changed. Retry to refresh the transcript."
            }
            suspend fun checkFolder() {
                requireNode(tree, tree.parent, root)
                requireNode(tree, root.handle, marker)
                checkBytes(tree, marker, markerBytes)
                requireNode(tree, root.handle, files)
                val actual = ExportIndex(tree.children(files.handle))
                for ((name, node) in done) {
                    val doc = actual.named(name)
                    if (doc?.handle != node.handle || doc.directory || (doc.size != null && doc.size != node.size)) conflict(name)
                }
            }
            checkFolder()
            val old = output.confirmed(root.handle, tree.children(root.handle).named(EXPORT_TRANSCRIPT), null)
            val transcript = if (old != null && old.second == digestString(textDigest.digest())) old.first
                else output.publish(root.handle, EXPORT_TRANSCRIPT, spool.length(), old) { sink ->
                    spool.inputStream().use { copy(it, sink, spool.length()) }
                }
            checkFolder()
            requireNode(tree, root.handle, transcript)
            currentCoroutineContext().ensureActive()
            return "$rootName/$EXPORT_TRANSCRIPT updated. $saved attachment(s) saved, $skipped already saved."
        } finally {
            spool.delete()
            writer.unlock()
        }
    }

    private suspend fun directory(tree: ExportTree, parent: String, name: String): ExportNode {
        val doc = tree.children(parent).named(name) ?: tree.createExact(parent, name, true)
        if (!doc.directory) conflict(name)
        return doc
    }

    private suspend fun ownRoot(tree: ExportTree, root: ExportNode, bytes: ByteArray): ExportNode {
        val children = tree.children(root.handle)
        val marker = children.named(MARKER) ?: run {
            if (children.isNotEmpty()) conflict("${root.name} (non-empty, no $MARKER)")
            val doc = tree.createExact(root.handle, MARKER, false)
            if (tree.children(root.handle).singleOrNull()?.handle != doc.handle) conflict(root.name)
            tree.write(doc.handle) { it.write(bytes) }
            doc
        }
        if (marker.directory) conflict(MARKER)
        checkBytes(tree, marker, bytes)
        return marker
    }
}

private suspend fun checkBytes(tree: ExportTree, node: ExportNode, bytes: ByteArray) {
    tree.read(node.handle) { input ->
        for (b in bytes) if (input.read() != (b.toInt() and 255)) conflict(node.name)
        if (input.read() != -1) conflict(node.name)
    }
}

private suspend fun requireNode(tree: ExportTree, parent: String, node: ExportNode) {
    val current = tree.children(parent).named(node.name)
    if (current?.handle != node.handle || current.directory != node.directory) conflict(node.name)
}

private suspend fun copy(input: InputStream, output: OutputStream, limit: Long): Long {
    val buffer = ByteArray(128 * 1024)
    var count = 0L
    while (true) {
        currentCoroutineContext().ensureActive()
        val n = input.read(buffer)
        if (n == -1) return count
        count += n
        check(count <= limit) { "Local export file is larger than expected." }
        output.write(buffer, 0, n)
    }
}

private class Publisher(private val tree: ExportTree, private val receipts: ExportReceipts) {
    // A crash can leave a scratch document, even one with the right length (including zero).
    // Delete only our recorded scratch handle. Never infer completion from it.
    private suspend fun cleanWork(parent: String) {
        val work = receipts.get(parent, WORK) ?: return
        tree.children(parent).named(work.value)?.let {
            if (it.handle != work.handle || it.directory) conflict(it.name)
            tree.remove(it.handle)
        }
        receipts.forget(parent, WORK)
    }

    private suspend fun hash(doc: ExportNode, size: Long?): String {
        if (doc.directory || (size != null && doc.size != null && doc.size != size)) conflict(doc.name)
        val digest = sha256()
        tree.read(doc.handle) { input ->
            val sink = object : OutputStream() {
                override fun write(b: Int) = digest.update(b.toByte())
                override fun write(b: ByteArray, off: Int, len: Int) = digest.update(b, off, len)
            }
            val count = copy(input, sink, size ?: Long.MAX_VALUE)
            if (size != null && count != size) conflict(doc.name)
        }
        return digestString(digest.digest())
    }

    suspend fun confirmed(parent: String, doc: ExportNode?, size: Long?): Pair<ExportNode, String>? {
        if (doc == null) return null
        val name = doc.name
        val receipt = receipts.get(parent, name)
        if (receipt == null || receipt.handle != doc.handle || hash(doc, size) != receipt.value) conflict(name)
        return doc to receipt.value
    }

    suspend fun publish(parent: String, name: String, size: Long, replace: Pair<ExportNode, String>?,
                        write: suspend (OutputStream) -> Unit): ExportNode {
        val work = tree.createExact(parent, "Ferry-part-${UUID.randomUUID()}.bin", false)
        receipts.put(parent, WORK, work.handle, work.name)
        val digest = sha256()
        // The tree owns and CLOSES the actual provider stream. Don't commit from a flush,
        // metadata length, or completion callback inside this block.
        tree.write(work.handle) { sink -> write(DigestOutputStream(sink, digest)) }
        val expected = digestString(digest.digest())
        val staged = tree.children(parent).named(work.name) ?: conflict(work.name)
        if (staged.handle != work.handle || hash(staged, size) != expected) conflict(work.name)
        val old = tree.children(parent).named(name)
        if (replace != null) {
            if (old?.handle != replace.first.handle || hash(old, null) != replace.second) conflict(name)
            // SAF has no atomic replace. Save a verified private copy before touching the old transcript.
            val backupDigest = sha256()
            receipts.backup(parent).outputStream().use { backup ->
                tree.read(old.handle) { copy(it, DigestOutputStream(backup, backupDigest), Long.MAX_VALUE) }
                backup.fd.sync()
            }
            if (digestString(backupDigest.digest()) != replace.second) conflict(name)
        } else if (old != null) conflict(name)
        val plan = JSONObject().put("name", name).put("stage", work.name).put("size", size).put("hash", expected)
            .put("previous", replace?.first?.handle).put("previousHash", replace?.second)
        receipts.put(parent, INTENT, staged.handle, plan.toString())
        try {
            currentCoroutineContext().ensureActive()
            if (old != null) {
                requireNode(tree, parent, old)
                tree.remove(old.handle)
            }
            return finishRename(parent, staged, plan)
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive() // No rollback transfers in the background. Next foreground attempt recovers.
            if (error !is CancellationException && replace != null && tree.children(parent).named(name) == null) {
                try { restore(parent, plan) } catch (rollback: Exception) {
                    throw IllegalStateException("Transcript replacement failed; its previous copy is kept privately. Retry in this folder. ${rollback.message}", error)
                }
            }
            throw error
        }
    }

    private suspend fun finishRename(parent: String, staged: ExportNode, plan: JSONObject): ExportNode {
        val name = plan.getString("name")
        val before = tree.children(parent)
        if (before.named(name) != null || before.named(staged.name)?.handle != staged.handle) conflict(name)
        val result = tree.rename(staged.handle, name)
        // Persist even an unexpected return: recovery must not later accept a different handle as that result.
        val reusedHandle = before.any { it.handle == result && it.handle != staged.handle } || result == parent
        plan.put("returned", result).put("reusedHandle", reusedHandle)
        receipts.put(parent, INTENT, staged.handle, plan.toString())
        val after = tree.children(parent)
        val actual = after.named(name)
        if (actual == null || actual.handle != result || after.named(staged.name) != null || reusedHandle) {
            error("The provider did not publish the exact file $name. Choose a local folder that supports exact names and rename.")
        }
        return confirmRename(parent, actual, plan)
    }

    private suspend fun confirmRename(parent: String, doc: ExportNode, plan: JSONObject): ExportNode {
        val size = plan.getLong("size")
        val expected = plan.getString("hash")
        if (plan.optBoolean("reusedHandle") || (plan.has("returned") && doc.handle != plan.getString("returned")) ||
            hash(doc, size) != expected) conflict(doc.name)
        requireNode(tree, parent, doc)
        currentCoroutineContext().ensureActive()
        receipts.put(parent, doc.name, doc.handle, expected)
        clearIntent(parent)
        return doc.copy(size = size)
    }

    private fun clearIntent(parent: String) {
        receipts.forget(parent, WORK)
        receipts.forget(parent, INTENT)
        receipts.backup(parent).delete()
    }

    // Reconcile only an intent written AFTER the staged stream closed and passed full readback.
    // If rename changed the document ID and the process died inside the binder call, the consumed
    // source + exact destination + matching digest are the proof; mere existence is never enough.
    suspend fun recover(parent: String, transcriptFolder: Boolean) {
        val intent = receipts.get(parent, INTENT)
        if (intent == null) {
            cleanWork(parent)
            receipts.backup(parent).delete()
            return
        }
        val plan = JSONObject(intent.value)
        val name = plan.getString("name")
        // The old basename is recognized only in an existing journal. Never publish a
        // staged revision there or transfer its receipt to the new transcript name.
        if (transcriptFolder != (name == EXPORT_TRANSCRIPT || name == "conversa.txt")) conflict(name)
        val children = tree.children(parent)
        val staged = children.named(plan.getString("stage"))
        val actual = children.named(name)
        if (staged != null && (staged.handle != intent.handle || hash(staged, plan.getLong("size")) != plan.getString("hash"))) conflict(staged.name)
        val replacing = transcriptFolder && plan.has("previous")
        when {
            replacing && (actual == null || plan.optString("restoring") == actual.handle) -> {
                restore(parent, plan); return
            }
            // Recovery itself can die after discarding the stage but before clearing the intent.
            replacing && actual != null && actual.handle == plan.getString("previous") &&
                hash(actual, null) == plan.getString("previousHash") -> Unit
            actual != null && staged == null && !plan.has("restoring") -> {
                confirmRename(parent, actual, plan); return
            }
            actual != null -> conflict(name)
            !transcriptFolder && staged != null -> { finishRename(parent, staged, plan); return }
        }
        // A staged transcript may be an obsolete revision. Rebuild from page zero, never append.
        cleanWork(parent)
        clearIntent(parent)
    }

    private suspend fun restore(parent: String, plan: JSONObject) {
        val backup = receipts.backup(parent)
        val expected = plan.getString("previousHash")
        val digest = sha256()
        backup.inputStream().use { input ->
            val buf = ByteArray(128 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buf)
                if (n == -1) break
                digest.update(buf, 0, n)
            }
        }
        check(digestString(digest.digest()) == expected) { "The private transcript backup could not be verified." }
        val name = plan.getString("name")
        val existing = tree.children(parent).named(name)
        val doc = if (existing == null) tree.createExact(parent, name, false) else {
            if (plan.optString("restoring") != existing.handle || existing.directory) conflict(name)
            // Even a path-based provider may recycle a handle. Never truncate a changed document.
            tree.read(existing.handle) { local -> DataInputStream(backup.inputStream()).use { original ->
                val current = ByteArray(128 * 1024)
                val previous = ByteArray(current.size)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = local.read(current)
                    if (n == -1) break
                    try { original.readFully(previous, 0, n) } catch (_: EOFException) { conflict(name) }
                    for (i in 0 until n) if (current[i] != previous[i]) conflict(name)
                }
            } }
            existing
        }
        plan.put("restoring", doc.handle)
        val intent = checkNotNull(receipts.get(parent, INTENT))
        receipts.put(parent, INTENT, intent.handle, plan.toString())
        tree.write(doc.handle) { sink -> backup.inputStream().use { copy(it, sink, backup.length()) } }
        val final = tree.children(parent).named(name) ?: conflict(name)
        if (final.handle != doc.handle || hash(final, backup.length()) != expected) conflict(name)
        receipts.put(parent, name, doc.handle, expected)
        cleanWork(parent)
        clearIntent(parent)
    }

    companion object { private const val INTENT = "@publishing" }
}
