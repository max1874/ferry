package com.max1874.ferry

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

// Exercise the actual HTTP client, pager, file writer and on-disk journal. Only the HTTP
// connection and the SAF provider are fakes. A fresh manager opens the same receipts on each press.
class ExportManagerTest {
    @get:Rule val tmp = TemporaryFolder()
    private var archive = "a".repeat(32)
    private val root = "Ferry-$archive"
    private val tree = Tree()
    private val transcript = "conversation.txt"
    private val legacyName = "conversa.txt"
    private val receipts get() = ExportReceipts(tmp.root.resolve("receipts"))
    private val manifest = mutableListOf<JSONObject>()
    private val payloads = mutableMapOf<String, ByteArray>()
    private val reads = mutableListOf<String>()
    private val queries = mutableListOf<String>()
    private var revision = "opaque-1_A"
    private var stale = false
    private var header: String? = null
    private fun id(n: Int) = n.toString(16).padStart(32, '0')
    private fun leaf(n: Int) = "${id(n)}-a_b.txt"
    private fun row(n: Int, entry: String) = JSONObject().put("sequence", n).put("id", id(n)).put("entry", entry)
    private fun file(n: Int, bytes: String) {
        val url = "/api/v1/files/${id(n)}"
        payloads[url] = bytes.toByteArray()
        manifest += row(n, "文件 files/${leaf(n)}\r\n").put("file", JSONObject().put("name", "a🛶b.txt")
            .put("path", "files/${leaf(n)}").put("size", bytes.toByteArray().size).put("download_url", url))
    }

    private fun press() = runBlocking { export() }
    private suspend fun export(): String {
        val client = FerryClient(object : ContentStore {
            override suspend fun describe(uri: String): SelectedContent = error("unexpected")
            override fun create(uri: String): OutputStream = error("unexpected")
            override fun open(uri: String): InputStream = error("unexpected")
            override fun delete(uri: String): Boolean = error("unexpected")
        }, Dispatchers.Unconfined, ::connection)
        return ExportManager(client, receipts, tmp.root).run(tree,
            ServerEndpoint.parse("http://ferry.local"), "device-token") {}
    }

    private fun connection(url: URL): HttpURLConnection {
        assertEquals("ferry.local", url.host)
        val page = url.path == "/api/v1/export"
        var status = 200
        val body = if (page) {
            queries += url.query
            val after = url.query.substringAfter("after=").substringBefore('&').toLong()
            assertEquals("after=$after&limit=${ExportManifest.PAGE}" + (if (url.query.contains("revision=")) "&revision=$revision" else ""), url.query)
            if (stale && url.query.contains("revision=")) {
                status = 409
                """{"error":{"code":"export_changed","message":"Timeline changed"}}""".toByteArray()
            } else {
                val tail = manifest.filter { it.getLong("sequence") > after }
                val items = tail.take(2)
                JSONObject().put("archive_id", archive).put("revision", revision).put("items", JSONArray(items))
                    .put("next_cursor", items.lastOrNull()?.getLong("sequence") ?: after)
                    .put("has_more", tail.size > 2).toString().toByteArray()
            }
        } else { reads += url.path; payloads.getValue(url.path) }
        return object : HttpURLConnection(url) {
            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun usingProxy() = false
            override fun getResponseCode(): Int {
                assertEquals("Bearer device-token", getRequestProperty("Authorization"))
                assertFalse(instanceFollowRedirects)
                assertEquals("GET", requestMethod)
                return status
            }
            override fun getHeaderField(name: String?) = if (!page && name == "Content-Length") header else null
            override fun getInputStream() = body.inputStream()
            override fun getErrorStream() = body.inputStream()
            override fun getContentType() = if (page) "application/json" else "application/octet-stream"
        }
    }

    @Test fun rerunAndRestartReadNoCompletedFilesThenOnlyTheNewAttachmentAndRefreshOneTranscript() {
        manifest += row(1, "  hello\n\n")
        file(2, "binary"); file(3, "")
        press()
        assertEquals(listOf("after=0&limit=${ExportManifest.PAGE}", "after=2&limit=${ExportManifest.PAGE}&revision=$revision", "after=3&limit=${ExportManifest.PAGE}&revision=$revision"), queries)
        assertEquals(2, reads.size)
        assertEquals("Ferry export v1\n$archive\n", tree.text(root, ".ferry-export-v1"))
        assertEquals(0, tree.node(root, "files", leaf(3)).bytes.size)
        val before = tree.node(root, transcript).handle
        reads.clear(); press()
        assertTrue(reads.isEmpty()); assertEquals(before, tree.node(root, transcript).handle)
        revision = "edited"
        manifest[0].put("entry", "  edited 💬\r\n"); manifest.removeAt(1); file(4, "new")
        press()
        assertEquals(listOf("/api/v1/files/${id(4)}"), reads)
        assertEquals(manifest.joinToString("") { it.getString("entry") }, tree.text(root, transcript))
        assertEquals("binary", tree.text(root, "files", leaf(2))) // recall doesn't erase a backup
        assertEquals(setOf(".ferry-export-v1", "files", transcript), tree.names(root))
        manifest.clear(); reads.clear(); press(); assertEquals("", tree.text(root, transcript)); assertTrue(reads.isEmpty())
    }

    // Seed the previous release's public layout and private journal directly, without running today's writer.
    private fun recordedFile(parent: String, name: String, text: String) = tree.add(parent, name, false).also {
        it.bytes = text.toByteArray()
        receipts.put(parent, name, it.handle, digestString(sha256().digest(it.bytes)))
    }

    private fun legacyFolder(): String {
        val folder = tree.add(tree.parent, root, true).handle
        tree.add(folder, ".ferry-export-v1", false).bytes = "Ferry export v1\n$archive\n".toByteArray()
        file(1, "binary")
        recordedFile(tree.add(folder, "files", true).handle, leaf(1), "binary")
        return folder
    }

    private fun pendingLegacy(folder: String, previous: Doc? = null): Doc {
        val stage = tree.add(folder, "Ferry-part-pending.bin", false)
        stage.bytes = "staged revision".toByteArray()
        val plan = JSONObject().put("name", legacyName).put("stage", stage.name)
            .put("size", stage.bytes.size).put("hash", digestString(sha256().digest(stage.bytes)))
        if (previous != null) {
            plan.put("previous", previous.handle).put("previousHash", digestString(sha256().digest(previous.bytes)))
            receipts.backup(folder).writeBytes(previous.bytes)
        }
        receipts.put(folder, "@unfinished", stage.handle, stage.name)
        receipts.put(folder, "@publishing", stage.handle, plan.toString())
        return stage
    }

    @Test fun upgradeReusesAttachmentReceiptsWithoutAdoptingEitherTranscriptByNameOrBytes() {
        val folder = legacyFolder()
        val files = tree.node(root, "files").handle
        val attachment = receipts.get(files, leaf(1))!!
        val legacy = recordedFile(folder, legacyName, "previous export")
        val proof = receipts.get(folder, legacyName)!!
        legacy.bytes = "personal edits".toByteArray()
        val neighbor = tree.add(folder, "personal.txt", false).also { it.bytes = "keep me".toByteArray() }
        val entry = manifest.single().getString("entry")
        val collision = tree.add(folder, transcript, false).also { it.bytes = entry.toByteArray() }
        assertTrue(runCatching { press() }.exceptionOrNull()?.message.orEmpty().contains("Conflict at $transcript"))
        assertSame(collision, tree.node(root, transcript)); assertEquals(entry, tree.text(root, transcript))
        assertNull(receipts.get(folder, transcript))

        tree.docs.remove(collision.handle) // the user moves the conflicting file aside
        press(); assertEquals(entry, tree.text(root, transcript))
        manifest += row(2, "new text\n")
        press(); assertEquals(entry + "new text\n", tree.text(root, transcript))
        assertSame(legacy, tree.node(root, legacyName)); assertEquals("personal edits", tree.text(root, legacyName))
        assertEquals(proof, receipts.get(folder, legacyName))
        assertSame(neighbor, tree.node(root, "personal.txt")); assertEquals("keep me", tree.text(root, "personal.txt"))
        assertEquals(attachment, receipts.get(files, leaf(1))); assertTrue(reads.isEmpty())
    }

    @Test fun interruptedLegacyFirstPublishDiscardsTheStageWithoutGeneratingTheOldName() {
        val folder = legacyFolder()
        pendingLegacy(folder)
        press()
        assertEquals(setOf(".ferry-export-v1", "files", transcript), tree.names(root))
        assertEquals(manifest.single().getString("entry"), tree.text(root, transcript))
        assertNull(receipts.get(folder, legacyName)); assertTrue(reads.isEmpty())
    }

    @Test fun interruptedLegacyReplacementRestoresOnlyThePreviousBytesAndDoesNotClobberAConflict() {
        val folder = legacyFolder()
        val legacy = recordedFile(folder, legacyName, "last good copy")
        val stage = pendingLegacy(folder, legacy)
        tree.docs.remove(legacy.handle) // the previous process died between delete and rename
        val personal = tree.add(folder, legacyName, false).also { it.bytes = stage.bytes.copyOf() }
        assertTrue(runCatching { press() }.exceptionOrNull()?.message.orEmpty().contains("Conflict at $legacyName"))
        assertEquals("staged revision", tree.text(root, legacyName)); assertSame(personal, tree.node(root, legacyName))
        assertEquals("last good copy", receipts.backup(folder).readText())
        tree.docs.remove(personal.handle)
        press()
        assertEquals("last good copy", tree.text(root, legacyName))
        assertEquals(manifest.single().getString("entry"), tree.text(root, transcript)); assertTrue(reads.isEmpty())
        assertEquals(setOf(".ferry-export-v1", "files", legacyName, transcript), tree.names(root))
    }

    @Test fun interruptedLegacyRollbackWithStageAlreadyRemovedKeepsTheUntouchedOriginal() {
        val folder = legacyFolder()
        val legacy = recordedFile(folder, legacyName, "original")
        val proof = receipts.get(folder, legacyName)!!
        val stage = pendingLegacy(folder, legacy)
        tree.docs.remove(stage.handle) // recovery discarded the stale stage, then died before clearing the intent
        press()
        assertSame(legacy, tree.node(root, legacyName)); assertEquals("original", tree.text(root, legacyName))
        assertEquals(proof, receipts.get(folder, legacyName)); assertNull(receipts.get(folder, "@publishing"))
        assertEquals(manifest.single().getString("entry"), tree.text(root, transcript)); assertTrue(reads.isEmpty())
    }

    @Test fun newDatabaseAtSameOriginAndParentCannotReuseAnotherArchivesReceipt() {
        file(1, "one"); press(); reads.clear()
        archive = "b".repeat(32)
        payloads["/api/v1/files/${id(1)}"] = "two".toByteArray()
        press()
        assertEquals(listOf("/api/v1/files/${id(1)}"), reads)
        assertEquals("one", tree.text(root, "files", leaf(1)))
        assertEquals("two", tree.text("Ferry-$archive", "files", leaf(1)))
    }

    @Test fun shortOverlongAndWrongHeaderNeverBecomeReceiptsAndOnlyTheFailedSuffixIsRetried() {
        file(1, "saved"); file(2, "second")
        val url = "/api/v1/files/${id(2)}"
        for (body in listOf("short", "overlong", "second")) {
            reads.clear(); payloads[url] = body.toByteArray(); header = if (body == "second") "1" else null
            assertTrue(runCatching { press() }.exceptionOrNull() is FerryProtocolException)
            assertEquals(if (body == "short") 2 else 1, reads.size)
            assertFalse(leaf(2) in tree.names(root, "files")); assertFalse(transcript in tree.names(root))
        }
        reads.clear(); header = null; press(); assertEquals(listOf(url), reads)
    }

    @Test fun fullSizeAndZeroByteCloseFailureOrInterruptionMustDownloadAgain() {
        file(1, "first"); press(); file(2, ""); reads.clear()
        for (failure in listOf(IOException("provider close failed"), CancellationException("stopped"))) {
            tree.closeFailure = failure
            assertTrue(runCatching { press() }.isFailure)
            assertFalse(leaf(2) in tree.names(root, "files"))
            assertEquals(manifest.first().getString("entry"), tree.text(root, transcript))
        }
        tree.closeFailure = null; press()
        assertEquals(List(3) { "/api/v1/files/${id(2)}" }, reads)
    }

    @Test fun canceledSessionWithAllBytesReceivedButProviderWriteStillOpenIsNotCompleted() = runBlocking {
        file(1, "complete payload")
        val reachedClose = CompletableDeferred<Unit>()
        tree.beforeClose = { if (it.startsWith("Ferry-part")) { reachedClose.complete(Unit); awaitCancellation() } }
        val job = launch { export() }; reachedClose.await(); job.cancelAndJoin()
        assertEquals(1, reads.size); assertFalse(leaf(1) in tree.names(root, "files"))
        tree.beforeClose = {}; export(); assertEquals(2, reads.size)
        reads.clear(); export(); assertTrue(reads.isEmpty())
    }

    @Test fun processDeathInsideRenameAfterProviderChangedTheIdRecoversWithoutAnyNewFileGet() {
        file(1, "closed and verified")
        tree.afterRename = { if (it == leaf(1)) throw ProcessDied() }
        assertTrue(runCatching { press() }.exceptionOrNull() is ProcessDied)
        assertEquals("closed and verified", tree.text(root, "files", leaf(1)))
        tree.afterRename = {}; reads.clear(); press(); assertTrue(reads.isEmpty())
        assertEquals(manifest.single().getString("entry"), tree.text(root, transcript))
    }

    @Test fun consumedStageDoesNotAuthorizeChangedFinalContent() {
        file(1, "xxxx"); tree.afterRename = { throw ProcessDied() }; runCatching { press() }
        tree.node(root, "files", leaf(1)).bytes = "user".toByteArray()
        tree.afterRename = {}; reads.clear(); assertTrue(runCatching { press() }.isFailure)
        assertTrue(reads.isEmpty()); assertEquals("user", tree.text(root, "files", leaf(1)))
    }

    @Test fun failedTranscriptRenameRestoresPreviousBytesAndRecoveryDoesNotClobberNeighbors() {
        manifest += row(1, "good\n"); press()
        tree.add(tree.node(root).handle, "personal", false).bytes = "mine".toByteArray()
        manifest[0].put("entry", "new version\n")
        tree.beforeRename = { if (it == transcript) throw IOException("cannot rename") }
        assertTrue(runCatching { press() }.isFailure)
        assertEquals("good\n", tree.text(root, transcript)); assertEquals("mine", tree.text(root, "personal"))
        tree.beforeRename = {}; press(); assertEquals("new version\n", tree.text(root, transcript))
    }

    @Test fun deathAfterRemovingTranscriptRestoresPrivateCopyOnNextPressEvenWhenServerRevisionIsStale() {
        manifest += row(1, "first"); press(); manifest[0].put("entry", "second")
        tree.beforeRename = { if (it == transcript) throw ProcessDied() }
        assertTrue(runCatching { press() }.exceptionOrNull() is ProcessDied)
        stale = true; tree.beforeRename = {}; assertTrue(runCatching { press() }.exceptionOrNull() is FerryApiException)
        assertEquals("first", tree.text(root, transcript))
        stale = false; press(); assertEquals("second", tree.text(root, transcript))
    }

    @Test fun unmarkedOrMismarkedNonemptyRootsAndUnreceiptedFilesAreNeverAdopted() {
        file(1, "abc"); val folder = tree.add(tree.parent, root, true)
        tree.add(folder.handle, "personal", false)
        assertTrue(runCatching { press() }.isFailure); assertEquals(setOf("personal"), tree.names(root))
        val marker = tree.add(folder.handle, ".ferry-export-v1", false)
        assertTrue(runCatching { press() }.isFailure); assertTrue(reads.isEmpty())
        marker.bytes = "Ferry export v1\n$archive\n".toByteArray()
        val files = tree.add(folder.handle, "files", true)
        tree.add(files.handle, leaf(1), false).bytes = "abc".toByteArray()
        assertTrue(runCatching { press() }.isFailure); assertTrue(reads.isEmpty())
        assertEquals("abc", tree.text(root, "files", leaf(1)))
    }

    @Test fun sameSizeReplacementAndEditedTranscriptAreConflictsButMissingAttachmentIsFetchedAgain() {
        file(1, "abc"); press(); reads.clear(); tree.node(root, "files", leaf(1)).bytes = "xyz".toByteArray()
        assertTrue(runCatching { press() }.isFailure); assertTrue(reads.isEmpty())
        tree.docs.remove(tree.node(root, "files", leaf(1)).handle)
        tree.node(root, transcript).bytes = "personal".toByteArray()
        assertTrue(runCatching { press() }.isFailure); assertEquals(1, reads.size)
        assertEquals("personal", tree.text(root, transcript))
    }

    @Test fun renamedRootMarkerFilesDirectoryAndFinalOrWrongHandleAreNotSuccess() {
        for (wrong in listOf(root, ".ferry-export-v1", "files", transcript)) {
            tree.docs.clear(); tree.wrongName = wrong
            val error = runCatching { press() }.exceptionOrNull()
            assertNotNull(wrong, error); assertTrue(error!!.message!!.contains(wrong))
        }
        tree.docs.clear(); tree.wrongName = null; tree.wrongRenameHandle = true
        assertTrue(runCatching { press() }.isFailure); assertTrue(runCatching { press() }.isFailure)
    }

    @Test fun malformedFileMetadataAndStaleRevisionsCannotPublish() {
        file(1, ""); val metadata = manifest.single().getJSONObject("file")
        for ((key, bad) in listOf("path" to "files/../name", "path" to "files/${id(2)}-a_b.txt", "path" to "files/${id(1)}-other",
            "download_url" to "//other/files", "size" to -1, "size" to "0", "size" to 0.5)) {
            val old = metadata.get(key); metadata.put(key, bad)
            assertTrue(runCatching { press() }.exceptionOrNull() is FerryProtocolException); metadata.put(key, old)
        }
        assertTrue(tree.docs.isEmpty()); assertTrue(reads.isEmpty())
        stale = true; assertEquals(409, (runCatching { press() }.exceptionOrNull() as FerryApiException).status)
        assertFalse(transcript in tree.names(root)); reads.clear(); stale = false; press(); assertTrue(reads.isEmpty())
    }

    private class ProcessDied : Error()
    private data class Doc(val parent: String, val name: String, val handle: String, val dir: Boolean, var bytes: ByteArray = byteArrayOf())
    private class Tree : ExportTree {
        override val parent = "tree://picked"
        private var seq = 0
        val docs = mutableMapOf<String, Doc>()
        var closeFailure: Exception? = null
        var beforeClose: suspend (String) -> Unit = {}
        var beforeRename: (String) -> Unit = {}
        var afterRename: (String) -> Unit = {}
        var wrongName: String? = null
        var wrongRenameHandle = false
        fun add(parent: String, name: String, directory: Boolean) = Doc(parent, name, "doc:${++seq}", directory).also { docs[it.handle] = it }
        fun node(vararg path: String): Doc = docs.getValue(path.fold(parent) { p, n -> docs.values.single { it.parent == p && it.name == n }.handle })
        fun names(vararg path: String) = docs.values.filter { it.parent == node(*path).handle }.map { it.name }.toSet()
        fun text(vararg path: String) = node(*path).bytes.decodeToString()
        override suspend fun children(parent: String) = docs.values.filter { it.parent == parent }.map { ExportNode(it.name, it.handle, it.dir, it.bytes.size.toLong()) }
        override suspend fun create(parent: String, name: String, directory: Boolean) = add(parent, if (name == wrongName) "$name (1)" else name, directory).handle
        override suspend fun remove(handle: String) { assertNotNull(docs.remove(handle)) }
        override suspend fun rename(handle: String, name: String): String {
            beforeRename(name)
            val old = docs.remove(handle)!!
            val next = add(old.parent, if (wrongName == name) "$name (1)" else name, false)
            next.bytes = old.bytes; afterRename(name)
            return if (wrongRenameHandle) handle else next.handle
        }
        override suspend fun read(handle: String, block: suspend (InputStream) -> Unit) = docs.getValue(handle).bytes.inputStream().use { block(it) }
        override suspend fun write(handle: String, block: suspend (OutputStream) -> Unit) {
            val doc = docs.getValue(handle)
            object : ByteArrayOutputStream() {
                override fun close() {
                    doc.bytes = toByteArray()
                    if (doc.name.startsWith("Ferry-part")) closeFailure?.let { throw it }
                }
            }.use { block(it); beforeClose(doc.name) }
        }
    }
}
