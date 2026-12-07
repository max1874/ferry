package com.max1874.ferry

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FerryClientTest {
    private val id = "0123456789abcdef0123456789abcdef"

    @Test fun favoritesRejectMismatchedAcknowledgmentsAndPartialOrUnorderedStreams() = runBlocking {
        for ((answerId, favorite) in listOf("a".repeat(32) to true, id to false)) {
            val response = JSONObject().put("id", answerId).put("favorite", favorite).put("sequence", 1).toString()
            val connection = FakeConnection(200, response.toByteArray(), "application/json")
            val client = FerryClient(MemoryContentStore(), openConnection = { connection })
            assertTrue(runCatching { client.setFavorite(ServerEndpoint.parse("http://ferry.local"), "token", id, true) }.exceptionOrNull() is FerryProtocolException)
        }
        val first = JSONObject().put("id", id).put("favorite", true).put("sequence", 2)
        val second = JSONObject().put("id", id).put("favorite", false).put("sequence", 1)
        val root = JSONObject().put("messages", JSONArray()).put("next_cursor", 0).put("favorite_changes", JSONArray().put(first))
        assertTrue(runCatching { FerryJson.messages(root.toString().toByteArray()) }.isFailure)
        root.put("next_favorite_cursor", 2)
        assertEquals(2L, FerryJson.messages(root.toString().toByteArray()).nextFavoriteCursor)
        root.getJSONArray("favorite_changes").put(second)
        assertTrue(runCatching { FerryJson.messages(root.toString().toByteArray()) }.isFailure)
    }

    @Test fun joinUsesAndroidIdentityAndExactJsonContract() {
        val token = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQ"
        val response = """{"device":{"id":"$id","name":"Pixel","kind":"android","created_at":"2026-08-30T10:00:00Z"},"token":"$token"}"""
        val connection = FakeConnection(200, response.toByteArray(), "application/json")
        val client = FerryClient(MemoryContentStore(), openConnection = { connection })

        val claim = runBlocking {
            client.join(ServerEndpoint.parse("http://10.0.0.2:42817"), "Pixel", "secret")
        }

        assertEquals("POST", connection.requestMethod)
        assertEquals(false, connection.instanceFollowRedirects)
        assertEquals("android", connection.getRequestProperty("X-Ferry-Device-Kind"))
        val body = JSONObject(connection.sent.toString(Charsets.UTF_8))
        assertEquals(setOf("device_name", "password"), body.keys().asSequence().toSet())
        assertEquals("Pixel", body.getString("device_name"))
        assertEquals("secret", body.getString("password"))
        assertEquals(DeviceKind.ANDROID, claim.device.kind)
        assertEquals(token, claim.token)
    }

    @Test fun messageForwardCapabilityRequiresTheExplicitSessionHeader() = runBlocking {
        val response = """{"device":{"id":"$id","name":"Pixel","kind":"android","created_at":"2026-08-30T10:00:00Z"}}""".toByteArray()
        for (header in listOf(null, "0", "true", "1")) {
            val connection = object : FakeConnection(200, response, "application/json") {
                override fun getHeaderField(name: String): String? = if (name == "X-Ferry-Message-Forward") header else null
            }
            val client = FerryClient(MemoryContentStore(), openConnection = { connection })
            assertEquals(header == "1", client.sessionInfo(ServerEndpoint.parse("http://ferry.local"), "token").features.messageForward)
        }
    }

    @Test fun forwardCopiesUseOnlySourceReferencesAndPreserveTextAndFileVersions() = runBlocking {
        val text = FerryMessage.Text(id, 3, "Browser", DeviceKind.BROWSER, "2026-08-30T10:00:00Z", "**exact text**", editSequence = 12)
        val file = FerryMessage.File(id, 4, "Browser", DeviceKind.BROWSER, "2026-08-30T10:00:00Z",
            FerryFile("photo.png", "image/png", 5L shl 30, "/api/v1/files/$id"), menuSequence = 87)
        for (source in listOf(text, file)) for (destination in listOf("default", "c".repeat(32))) {
            val connection = FakeConnection(201, forwardResponse(source).toString().toByteArray(), "application/json")
            val client = FerryClient(MemoryContentStore(), openConnection = { url ->
                assertEquals(if (destination == "default") "/api/v1/messages/forward" else "/api/v1/timelines/$destination/messages/forward", url.path)
                connection
            })
            val sourceTimeline = if (destination == "default") "b".repeat(32) else "default"
            val copied = client.forwardMessage(ServerEndpoint.parse("http://ferry.local").scoped(destination), "token", sourceTimeline, source)
            assertEquals("POST", connection.requestMethod)
            assertEquals(false, connection.instanceFollowRedirects)
            assertEquals("Bearer token", connection.getRequestProperty("Authorization"))
            assertEquals("application/json", connection.getRequestProperty("Content-Type"))
            assertEquals(if (source is FerryMessage.File) 75_000 else 15_000, connection.readTimeout)
            val body = JSONObject(connection.sent.toString(Charsets.UTF_8))
            assertEquals(setOf("source_timeline_id", "source_message_id", "source_edit_sequence"), body.keys().asSequence().toSet())
            assertEquals(sourceTimeline, body.getString("source_timeline_id"))
            assertEquals(id, body.getString("source_message_id"))
            assertEquals(if (source is FerryMessage.Text) 12L else 0L, body.getLong("source_edit_sequence"))
            assertEquals("a".repeat(32), copied.id)
            if (copied is FerryMessage.File) assertEquals("/api/v1/files/" + copied.id, copied.file.downloadUrl)
        }
    }

    @Test fun forwardsRejectUnconfirmedStatusReusedIdsAndMismatchedCopiedContent() = runBlocking {
        val source = FerryMessage.File(id, 1, "Browser", DeviceKind.BROWSER, "2026-08-30T10:00:00Z",
            FerryFile("photo.png", "image/png", 4, "/api/v1/files/$id"))
        val answers = listOf(
            200 to forwardResponse(source),
            201 to forwardResponse(source, id),
            201 to forwardResponse(source).apply { getJSONObject("file").put("name", "wrong.png") },
            201 to forwardResponse(source).apply { getJSONObject("file").put("media_type", "application/octet-stream") },
            201 to forwardResponse(source).apply { getJSONObject("file").put("size", 5) },
            201 to forwardResponse(source).apply { getJSONObject("file").put("download_url", source.file.downloadUrl) },
            201 to forwardResponse(source).apply { remove("file"); put("kind", "text"); put("text", "wrong kind") },
        )
        for ((status, body) in answers) {
            val connection = FakeConnection(status, body.toString().toByteArray(), "application/json")
            val client = FerryClient(MemoryContentStore(), openConnection = { connection })
            assertTrue(runCatching { client.forwardMessage(ServerEndpoint.parse("http://ferry.local"), "token", "default", source) }
                .exceptionOrNull() is FerryProtocolException)
        }
        val text = FerryMessage.Text(id, 1, "Browser", DeviceKind.BROWSER, "2026-08-30T10:00:00Z", "literal")
        val connection = FakeConnection(201, forwardResponse(text).put("text", "changed").toString().toByteArray(), "application/json")
        val client = FerryClient(MemoryContentStore(), openConnection = { connection })
        assertTrue(runCatching { client.forwardMessage(ServerEndpoint.parse("http://ferry.local"), "token", "default", text) }
            .exceptionOrNull() is FerryProtocolException)
    }

    private fun forwardResponse(source: FerryMessage, copyId: String = "a".repeat(32)): JSONObject =
        JSONObject().put("id", copyId).put("sequence", 5).put("sender_name", "Pixel").put("sender_kind", "android")
            .put("created_at", "2026-08-30T10:00:00Z").apply {
                when (source) {
                    is FerryMessage.Text -> { put("kind", "text"); put("text", source.text) }
                    is FerryMessage.File -> {
                        put("kind", "file")
                        put("file", JSONObject().put("name", source.file.name).put("media_type", source.file.mediaType)
                            .put("size", source.file.size).put("download_url", "/api/v1/files/$copyId"))
                    }
                }
            }

    @Test fun accessSettingsUseAuthenticatedReadsAndExplicitPasswordWrites() = runBlocking {
        for (password in listOf(null, " secret ", "")) {
            val connection = FakeConnection(200, """{"password_required":true}""".toByteArray(), "application/json")
            val client = FerryClient(MemoryContentStore(), openConnection = { url ->
                assertEquals("/api/v1/settings/access", url.path)
                connection
            })
            assertTrue(client.access(ServerEndpoint.parse("http://10.0.0.2:42817"), "token", password))
            assertEquals(if (password == null) "GET" else "PUT", connection.requestMethod)
            assertEquals("Bearer token", connection.getRequestProperty("Authorization"))
            if (password == null) assertEquals(0, connection.sent.size())
            else assertEquals(password, JSONObject(connection.sent.toString(Charsets.UTF_8)).getString("password"))
        }
        for (invalid in listOf("{}", """{"password_required":"false"}""")) {
            assertTrue(runCatching { FerryJson.accessRequired(invalid.toByteArray()) }.exceptionOrNull() is FerryProtocolException)
        }
    }

    @Test fun modernFeedKeepsLargeMetadataAndFileLimitWritesUseCompareAndSet() = runBlocking {
        val size = 5L shl 30
        assertEquals(64L shl 20, FerryJson.sessionFileLimit("{}".toByteArray()))
        assertEquals(size, FerryJson.sessionFileLimit("""{"max_file_bytes":$size}""".toByteArray()))
        val response = """{"messages":[{"id":"$id","sequence":1,"kind":"file","sender_name":"Pixel","sender_kind":"android","created_at":"2026-08-30T10:00:00Z","file":{"name":"large.bin","media_type":"application/octet-stream","size":$size,"download_url":"/api/v1/files/$id"}}],"next_cursor":1,"edited_messages":[],"next_edit_cursor":0}"""
        val feed = FakeConnection(200, response.toByteArray(), "application/json")
        var requested: URL? = null
        val client = FerryClient(MemoryContentStore(), openConnection = { requested = it; feed })
        val page = client.messages(ServerEndpoint.parse("http://10.0.0.2:42817"), "token", 0)
        assertTrue(requested!!.query.split('&').contains("after_edit=0"))
        assertTrue(requested!!.query.split('&').contains("live_only=1"))
        assertEquals(size, (page.messages.single() as FerryMessage.File).file.size)
        val setting = FakeConnection(200, """{"max_file_bytes":$size}""".toByteArray(), "application/json")
        val settingsClient = FerryClient(MemoryContentStore(), openConnection = { requested = it; setting })
        assertEquals(size, settingsClient.setFileLimit(ServerEndpoint.parse("http://10.0.0.2:42817"), "token", size, 1024))
        assertEquals("/api/v1/settings/file-limit", requested!!.path)
        assertEquals("PUT", setting.requestMethod)
        val body = JSONObject(setting.sent.toString(Charsets.UTF_8))
        assertEquals(size, body.getLong("max_file_bytes"))
        assertEquals(1024, body.getLong("expected_max_file_bytes"))
        val oversized = FerryFile("large.png", "image/png", size, "/api/v1/files/$id")
        val noFetch = FerryClient(MemoryContentStore(), openConnection = { error("oversized preview must not be fetched") })
        assertTrue(runCatching { noFetch.attachment(ServerEndpoint.parse("http://10.0.0.2:42817"), "token", oversized) }
            .exceptionOrNull() is FerryProtocolException)
    }

    @Test fun devicesUseAuthenticatedListAndTolerateMissingOrMalformedLastSeen() = runBlocking {
        val base = """{"id":"$id","name":"Pixel","kind":"android","created_at":"2026-08-30T10:00:00Z"}"""
        for (seen in listOf(null, "not-a-time", "2026-08-30T10:05:00Z")) {
            val device = JSONObject(base).apply { if (seen != null) put("last_seen_at", seen) }
            val connection = FakeConnection(200, """{"devices":[$device]}""".toByteArray(), "application/json")
            val client = FerryClient(MemoryContentStore(), openConnection = { url ->
                assertEquals("/api/v1/devices", url.path)
                connection
            })
            val devices = client.devices(ServerEndpoint.parse("http://10.0.0.2:42817"), "token")
            assertEquals(if (seen == "not-a-time") null else seen, devices.single().lastSeenAt)
            assertEquals("Bearer token", connection.getRequestProperty("Authorization"))
            assertEquals("GET", connection.requestMethod)
        }
    }

    @Test fun serverStorageIsAnAuthenticatedBoundedIntegerMeasurement() = runBlocking {
        val connection = FakeConnection(200, """{"available_bytes":5368709120,"total_bytes":10737418240}""".toByteArray(), "application/json")
        val client = FerryClient(MemoryContentStore(), openConnection = { url ->
            assertEquals("/api/v1/server/storage", url.path)
            connection
        })
        assertEquals(ServerStorage(5L shl 30, 10L shl 30), client.serverStorage(ServerEndpoint.parse("http://10.0.0.2:42817"), "token"))
        assertEquals("Bearer token", connection.getRequestProperty("Authorization"))
        for ((free, total) in listOf("0" to "0", "-1" to "1", "2" to "1", "0.5" to "1", "\"0\"" to "1")) {
            assertTrue(runCatching { FerryJson.serverStorage("""{"available_bytes":$free,"total_bytes":$total}""".toByteArray()) }
                .exceptionOrNull() is FerryProtocolException)
        }
        assertEquals(0.0, ServerStorage(100, 100).usedPercent, 0.0)
        val prefs = DisplayOptions(showStorageIndicator = false, storageStyle = StorageStyle.Segments)
        assertEquals(prefs, DisplayOptions.decode(prefs.encode()))
    }

    @Test fun textEditsSendTheReviewedVersionAndRejectAnUnconfirmedResponse() = runBlocking {
        fun response(text: String, version: Any): JSONObject = JSONObject().put("id", id).put("sequence", 1)
            .put("sender_name", "Browser").put("sender_kind", "browser").put("created_at", "2026-08-30T10:00:00Z")
            .put("kind", "text").put("text", text).put("edit_sequence", version).put("edited_by", "Pixel")
        val connection = FakeConnection(200, response("updated", 3).toString().toByteArray(), "application/json")
        val client = FerryClient(MemoryContentStore(), openConnection = { url ->
            assertEquals("/api/v1/messages/$id/text", url.path)
            connection
        })
        val updated = client.editText(ServerEndpoint.parse("http://10.0.0.2:42817"), "token", id, "updated", 2)
        assertEquals("Edited by Pixel", updated.editLabel)
        assertEquals("PUT", connection.requestMethod)
        assertEquals("Bearer token", connection.getRequestProperty("Authorization"))
        val body = JSONObject(connection.sent.toString(Charsets.UTF_8))
        assertEquals(setOf("text", "expected_edit_sequence"), body.keys().asSequence().toSet())
        assertEquals(2L, body.getLong("expected_edit_sequence"))
        for ((text, version) in listOf("updated" to 2, "wrong" to 3, "updated" to "3")) {
            val bad = FakeConnection(200, response(text, version).toString().toByteArray(), "application/json")
            val badClient = FerryClient(MemoryContentStore(), openConnection = { bad })
            assertTrue(runCatching { badClient.editText(ServerEndpoint.parse("http://10.0.0.2:42817"), "token", id, "updated", 2) }
                .exceptionOrNull() is FerryProtocolException)
        }
        for (text in listOf("\u00a0", "\ud800", "é".repeat(MAX_TEXT_BYTES / 2) + "x")) {
            assertTrue(MessageEdit(id, 0, text).validation != null)
        }
        assertEquals(null, MessageEdit(id, 0, "é".repeat(MAX_TEXT_BYTES / 2)).validation)
    }

    @Test fun profilePhotosUseTheRasterBodyAndAuthenticatedDeviceRoute() = runBlocking {
        val revision = "0123456789abcdef"
        val connection = FakeConnection(200, """{"photo":"$revision"}""".toByteArray(), "application/json")
        val client = FerryClient(MemoryContentStore(), openConnection = { url ->
            assertEquals("/api/v1/devices/$id/photo", url.path)
            connection
        })
        val png = byteArrayOf(1, 2, 3)
        assertEquals(revision, client.setDevicePhoto(ServerEndpoint.parse("http://10.0.0.2:42817"), "token", id, png))
        assertEquals("image/png", connection.getRequestProperty("Content-Type"))
        assertEquals("Bearer token", connection.getRequestProperty("Authorization"))
        assertTrue(png.contentEquals(connection.sent.toByteArray()))
    }

    @Test fun authenticatedDownloadWritesOnlyTheDeclaredPayload() {
        val connection = FakeConnection(200, "hello".toByteArray(), "application/octet-stream")
        val store = MemoryContentStore()
        val client = FerryClient(store, openConnection = { connection })
        val file = FerryFile("hello.txt", "text/plain", 5, "/api/v1/files/$id")

        runBlocking {
            client.download(ServerEndpoint.parse("http://10.0.0.2:42817"), "token", file, "destination")
        }

        assertEquals("Bearer token", connection.getRequestProperty("Authorization"))
        assertEquals("hello", store.saved.toString(Charsets.UTF_8))
        assertTrue(store.deleted.isEmpty())
    }

    @Test fun sizeMismatchDeletesThePartialDestination() {
        val connection = FakeConnection(200, "short".toByteArray(), "application/octet-stream")
        val store = MemoryContentStore()
        val client = FerryClient(store, openConnection = { connection })
        val file = FerryFile("file.bin", "application/octet-stream", 9, "/api/v1/files/$id")

        runCatching {
            runBlocking {
                client.download(ServerEndpoint.parse("http://10.0.0.2:42817"), "token", file, "destination")
            }
        }.onSuccess { error("Expected a protocol failure") }

        assertEquals(listOf("destination"), store.deleted)
    }

    @Test fun failedCleanupIsPartOfTheVisibleDownloadError() {
        val connection = FakeConnection(200, "short".toByteArray(), "application/octet-stream")
        val client = FerryClient(MemoryContentStore(deleteSucceeds = false), openConnection = { connection })
        val file = FerryFile("file.bin", "application/octet-stream", 9, "/api/v1/files/$id")

        val error = runCatching {
            runBlocking {
                client.download(ServerEndpoint.parse("http://10.0.0.2:42817"), "token", file, "destination")
            }
        }.exceptionOrNull()

        assertTrue(error is FerryProtocolException)
        assertTrue(error!!.message!!.contains("incomplete destination file could not be removed"))
    }

    @Test fun unauthorizedDownloadPreservesTheCleanupFailureFlag() {
        val body = """{"error":{"code":"invalid_token","message":"expired"}}""".toByteArray()
        val connection = FakeConnection(401, body, "application/json")
        val client = FerryClient(MemoryContentStore(deleteSucceeds = false), openConnection = { connection })
        val file = FerryFile("file.bin", "application/octet-stream", 9, "/api/v1/files/$id")

        val error = runCatching {
            runBlocking {
                client.download(ServerEndpoint.parse("http://10.0.0.2:42817"), "token", file, "destination")
            }
        }.exceptionOrNull()

        assertTrue(error is FerryApiException)
        assertEquals(true, (error as FerryApiException).cleanupFailed)
    }

    @Test fun unknownMetadataCannotBypassTheStreamingUploadLimit() {
        val connection = DiscardConnection()
        val client = FerryClient(OversizedContentStore(1025), openConnection = { connection })

        val error = runCatching {
            runBlocking {
                client.sendFile(
                    ServerEndpoint.parse("http://10.0.0.2:42817"),
                    "token",
                    SelectedContent("content", "large.bin", "application/octet-stream", null),
                    limit = 1024,
                )
            }
        }.exceptionOrNull()

        assertTrue(error is FerryApiException)
        assertEquals(413, (error as FerryApiException).status)
    }

    // The clipboard's read grant can be gone by the time the user sends, so a
    // pasted image must upload from the bytes taken at paste time.
    @Test fun pastedImageUploadsItsSnapshotWithoutReopeningTheUri() {
        val response = """{"id":"$id","sequence":1,"kind":"file","sender_name":"Pixel","sender_kind":"android","created_at":"2026-08-30T10:00:00Z",""" +
            """"file":{"name":"shot.png","media_type":"image/png","size":3,"download_url":"/api/v1/files/$id"}}"""
        val connection = FakeConnection(201, response.toByteArray(), "application/json")
        val store = ClipboardContentStore { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
        val client = FerryClient(store, openConnection = { connection })

        val pasted = runBlocking { store.snapshot("content://clipboard/1") }
        runBlocking { client.sendFile(ServerEndpoint.parse("http://10.0.0.2:42817"), "token", pasted) }

        assertEquals(3L, pasted.size)
        val body = connection.sent.toByteArray()
        val header = "filename=\"shot.png\"\r\nContent-Type: image/png\r\n\r\n".toByteArray()
        val start = (0..body.size - header.size).first { body.copyOfRange(it, it + header.size).contentEquals(header) } + header.size
        assertTrue(body.copyOfRange(start, start + 3).contentEquals(byteArrayOf(1, 2, 3)))
    }

    @Test fun oversizedPasteIsRejectedWhenItIsRead() {
        val store = ClipboardContentStore { OversizedContentStore().open(it) }

        val error = runCatching { runBlocking { store.snapshot("content://clipboard/1") } }.exceptionOrNull()

        assertEquals(413, (error as FerryApiException).status)
    }

    @Test fun boundsFullCreationAndEditPagesOfMaximallyEscapedText() {
        fun row(index: Int) = JSONObject().put("id", (index + 1).toString(16).padStart(32, '0')).put("sequence", index + 1)
            .put("sender_name", "Pixel").put("sender_kind", "android").put("created_at", "2026-08-30T10:00:00Z")
            .put("kind", "text").put("text", "\u0000".repeat(MAX_TEXT_BYTES))
        val body = JSONObject().put("messages", JSONArray((0 until FerryJson.MESSAGE_PAGE_LIMIT).map(::row)))
            .put("next_cursor", 2).put("edited_messages", JSONArray((0 until FerryJson.MESSAGE_PAGE_LIMIT).map { row(it).put("edit_sequence", it + 1) }))
            .put("next_edit_cursor", 2).toString().toByteArray()
        val connection = FakeConnection(200, body, "application/json")
        var requestedUrl = ""
        val client = FerryClient(MemoryContentStore(), openConnection = { requestedUrl = it.toString(); connection })
        val page = runBlocking { client.messages(ServerEndpoint.parse("http://10.0.0.2:42817"), "token", 0) }
        assertTrue(requestedUrl.endsWith("after=0&after_retraction=0&after_edit=0&limit=2"))
        assertEquals(FerryJson.MESSAGE_PAGE_LIMIT, page.messages.size)
        assertEquals(FerryJson.MESSAGE_PAGE_LIMIT, page.editedMessages.size)
        assertTrue(page.editedMessages.all { (it as FerryMessage.Text).text.length == MAX_TEXT_BYTES })
        assertTrue(body.size < FerryJson.MAX_JSON_BYTES)
    }

    @Test fun cancellationDisconnectsBlockingNetworkIo() = runBlocking {
        val connection = BlockingConnection()
        val client = FerryClient(MemoryContentStore(), openConnection = { connection })
        val request = launch(Dispatchers.IO) {
            client.messages(ServerEndpoint.parse("http://10.0.0.2:42817"), "token", 0)
        }
        assertTrue(connection.started.await(2, TimeUnit.SECONDS))

        request.cancelAndJoin()

        assertTrue(connection.disconnected.await(2, TimeUnit.SECONDS))
    }

    private open class FakeConnection(
        private val status: Int,
        val response: ByteArray,
        private val responseType: String,
    ) : HttpURLConnection(URL("http://127.0.0.1")) {
        val sent = ByteArrayOutputStream()
        val disconnected = CountDownLatch(1)
        override fun connect() = Unit
        override fun disconnect() { disconnected.countDown() }
        override fun usingProxy() = false
        override fun getResponseCode() = status
        override fun getContentType() = responseType
        override fun getInputStream(): java.io.InputStream = ByteArrayInputStream(response)
        override fun getErrorStream() = if (status in 200..299) null else ByteArrayInputStream(response)
        override fun getOutputStream(): java.io.OutputStream = sent
    }

    private class BlockingConnection : FakeConnection(200, ByteArray(0), "application/json") {
        val started = CountDownLatch(1)
        override fun getInputStream() = object : java.io.InputStream() {
            override fun read(): Int {
                started.countDown()
                disconnected.await(2, TimeUnit.SECONDS)
                return -1
            }
        }
    }

    private class DiscardConnection : FakeConnection(200, ByteArray(0), "application/json") {
        override fun getOutputStream() = object : java.io.OutputStream() {
            override fun write(value: Int) = Unit
            override fun write(value: ByteArray, offset: Int, length: Int) = Unit
        }
    }

    private class MemoryContentStore(private val deleteSucceeds: Boolean = true) : ContentStore {
        var saved = ByteArray(0)
        val deleted = mutableListOf<String>()
        override suspend fun describe(uri: String) = SelectedContent(uri, "file", "application/octet-stream", null)
        override fun open(uri: String) = ByteArrayInputStream(ByteArray(0))
        override fun create(uri: String) = object : ByteArrayOutputStream() {
            override fun close() {
                saved = toByteArray()
                super.close()
            }
        }
        override fun delete(uri: String): Boolean { deleted += uri; return deleteSucceeds }
    }

    /** A clipboard image whose URI may be opened once, at paste time. */
    private class ClipboardContentStore(private val bytes: (String) -> java.io.InputStream) : ContentStore {
        private var opened = 0
        override suspend fun describe(uri: String) = SelectedContent(uri, "shot.png", "image/png", null)
        override fun open(uri: String): java.io.InputStream {
            if (opened++ > 0) error("the URI was reopened after paste")
            return bytes(uri)
        }
        override fun create(uri: String) = error("unexpected")
        override fun delete(uri: String) = true
    }

    private class OversizedContentStore(private val length: Long = MAX_PASTED_IMAGE_BYTES + 1) : ContentStore {
        override suspend fun describe(uri: String) = error("unexpected")
        override fun open(uri: String) = object : java.io.InputStream() {
            var remaining = length
            override fun read(): Int = if (remaining-- > 0) 0 else -1
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (remaining == 0L) return -1
                val count = minOf(remaining, length.toLong()).toInt()
                java.util.Arrays.fill(buffer, offset, offset + count, 0)
                remaining -= count
                return count
            }
        }
        override fun create(uri: String) = error("unexpected")
        override fun delete(uri: String) = true
    }
}
