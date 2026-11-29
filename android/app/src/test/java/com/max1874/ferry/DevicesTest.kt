package com.max1874.ferry

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DevicesTest {
    private val me = FerryDevice("0123456789abcdef0123456789abcdef", "Pixel", DeviceKind.ANDROID, "2026-08-30T10:00:00Z")
    private val mac = FerryDevice("fedcba9876543210fedcba9876543210", "Mac", DeviceKind.MAC, "2026-08-31T10:00:00Z")
    private val phone = FerryDevice("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "iPhone", DeviceKind.IPHONE, "2026-09-01T10:00:00Z")

    // ---- JSON and HTTP contract ------------------------------------------------------------------

    @Test fun decodesTheDeviceListAndRejectsMalformedRows() {
        fun row(id: String, kind: String = "mac", created: String = "2026-08-31T10:00:00Z") =
            """{"id":"$id","name":"Mac","kind":"$kind","created_at":"$created"}"""
        val list = FerryJson.devices("""{"devices":[${row(me.id, "android")},${row(mac.id)}]}""".toByteArray())
        assertEquals(listOf(me.id, mac.id), list.map { it.id })
        assertEquals(listOf(DeviceKind.ANDROID, DeviceKind.MAC), list.map { it.kind })
        assertEquals("2026-08-31T10:00:00Z", list[1].createdAt)
        assertEquals(emptyList<FerryDevice>(), FerryJson.devices("""{"devices":[]}""".toByteArray()))
        for (invalid in listOf("""{}""", """{"devices":{}}""", """{"devices":[${row(mac.id)},${row(mac.id)}]}""",
            """{"devices":[${row("not-an-id")}]}""", """{"devices":[${row(mac.id, kind = "toaster")}]}""",
            """{"devices":[${row(mac.id, created = "yesterday")}]}""", """{"devices":[{"id":"${mac.id}","kind":"mac","created_at":"2026-08-31T10:00:00Z"}]}""",
            "not json")) {
            assertThrows(invalid, FerryProtocolException::class.java) { FerryJson.devices(invalid.toByteArray()) }
        }
    }

    @Test fun lastSeenIsMeasuredOnTheServersClockAndUnrecordedIsDistinctFromUnreported() {
        val rows = """[{"id":"${me.id}","name":"Pixel","kind":"android","created_at":"2026-08-30T10:00:00Z","last_seen_at":"2026-11-28T18:57:30.5Z"},""" +
            """{"id":"${mac.id}","name":"Mac","kind":"mac","created_at":"2026-08-31T10:00:00Z"},""" +
            """{"id":"${phone.id}","name":"iPhone","kind":"iphone","created_at":"2026-09-01T10:00:00Z","last_seen_at":"2026-11-28T19:00:09Z"}]"""
        val list = FerryJson.devices("""{"devices":$rows,"server_time":"2026-11-28T19:00:00Z"}""".toByteArray())
        assertEquals(listOf(LastSeen.Ago(149_500), LastSeen.Unrecorded, LastSeen.Ago(0)), list.map { it.lastSeen }) // never negative
        // An older server reports neither, so the screen shows the join date alone.
        assertEquals(listOf(null, null, null), FerryJson.devices("""{"devices":$rows}""".toByteArray()).map { it.lastSeen })
        assertThrows(FerryProtocolException::class.java) { FerryJson.devices("""{"devices":$rows,"server_time":"soon"}""".toByteArray()) }
        assertThrows(FerryProtocolException::class.java) {
            FerryJson.devices("""{"devices":[{"id":"${me.id}","name":"Pixel","kind":"android","created_at":"2026-08-30T10:00:00Z","last_seen_at":"later"}],"server_time":"2026-11-28T19:00:00Z"}""".toByteArray())
        }
    }

    @Test fun lastSeenReadsInSecondsMinutesHoursDaysMonthsAndYears() {
        val s = 1_000L; val m = 60 * s; val h = 60 * m; val d = 24 * h
        for ((age, text) in listOf(-5L to "just now", 4_999L to "just now", 5 * s to "5 seconds ago", 59 * s + 999 to "59 seconds ago",
            m to "1 minute ago", 59 * m to "59 minutes ago", h to "1 hour ago", 23 * h to "23 hours ago", d to "1 day ago",
            29 * d to "29 days ago", 30 * d to "1 month ago", 60 * d to "2 months ago", 364 * d to "11 months ago",
            365 * d to "1 year ago", 3 * 365 * d + 10 * d to "3 years ago")) assertEquals("$age ms", text, lastSeenText(age))
        assertNull(presenceText(null, 0)); assertEquals("Not seen since the server update", presenceText(LastSeen.Unrecorded, 0))
        assertEquals("Last seen 1 minute ago", presenceText(LastSeen.Ago(55 * s), 10 * s)) // time since the list counts too
    }

    @Test fun clientListsAndRevokesServerWideWithDeviceAuthentication() = runBlocking {
        val body = """{"devices":[{"id":"${mac.id}","name":"Mac","kind":"mac","created_at":"2026-08-31T10:00:00Z"}]}"""
        val requests = mutableListOf<Pair<String, Connection>>()
        var next = Connection(200, body, "application/json")
        val client = FerryClient(NoContent, openConnection = { url -> next.also { requests += url.toString() to it } })
        // A timeline scope must not leak into server-wide routes.
        val endpoint = ServerEndpoint.parse("http://10.0.0.2:42817").scoped("11".repeat(16))

        assertEquals(listOf(mac), client.devices(endpoint, "device-token"))
        next = Connection(204, "", "")
        client.revokeDevice(endpoint, "device-token", mac.id)

        assertEquals(listOf("http://10.0.0.2:42817/api/v1/devices", "http://10.0.0.2:42817/api/v1/devices/${mac.id}"), requests.map { it.first })
        assertEquals(listOf("GET", "DELETE"), requests.map { it.second.requestMethod })
        assertTrue(requests.all { it.second.getRequestProperty("Authorization") == "Bearer device-token" })
        assertTrue(requests.all { it.second.disconnected })
    }

    @Test fun clientMapsRevokeRefusalsAndNeverSendsAnInvalidId() = runBlocking {
        val endpoint = ServerEndpoint.parse("http://10.0.0.2:42817")
        val refused = """{"error":{"code":"cannot_revoke_device","message":"the current or last device cannot be revoked"}}"""
        val client = FerryClient(NoContent, openConnection = { Connection(409, refused, "application/json") })
        val error = runCatching { client.revokeDevice(endpoint, "device-token", me.id) }.exceptionOrNull() as FerryApiException
        assertEquals(409, error.status); assertEquals("cannot_revoke_device", error.code)

        // Any status other than 204 is a failure, even a 2xx one.
        val ok = FerryClient(NoContent, openConnection = { Connection(200, "{}", "application/json") })
        assertEquals(200, (runCatching { ok.revokeDevice(endpoint, "device-token", mac.id) }.exceptionOrNull() as FerryApiException).status)

        var opened = false
        val guarded = FerryClient(NoContent, openConnection = { opened = true; Connection(204, "", "") })
        assertTrue(runCatching { guarded.revokeDevice(endpoint, "device-token", "../settings") }.exceptionOrNull() is FerryProtocolException)
        assertFalse(opened)
    }

    @Test fun loopbackAddressesGetTheLocalOnlyHint() {
        for (local in listOf("http://localhost:42817", "http://ferry.localhost", "http://127.0.0.1:42817", "http://[::1]:42817", "http://0.0.0.0"))
            assertTrue(local, isLocalOnlyAddress(local))
        for (lan in listOf("http://192.168.1.20:42817", "https://ferry.example", "http://[fd00::1]:42817", "http://10.0.2.2:42817"))
            assertFalse(lan, isLocalOnlyAddress(lan))
    }

    // ---- View model ------------------------------------------------------------------------------

    @Test fun openingListsDevicesFromTheSessionOriginAndBackCloses() = runTest {
        val peer = Peer().apply { list = { listOf(me, mac) } }
        val model = connected(peer)

        model.openDevices()
        assertEquals(true, model.state.value.devices?.loading)
        runCurrent()

        val panel = model.state.value.devices!!
        assertEquals("http://10.0.0.2:42817", panel.address)
        assertEquals(listOf(me, mac), panel.devices)
        assertFalse(panel.busy); assertNull(panel.error)
        assertEquals(listOf("default"), peer.listScopes.distinct()) // never a timeline-scoped endpoint

        model.refreshDevices(); runCurrent()
        assertEquals(2, peer.listScopes.size) // a return to the screen reads again
        model.closeDevices()
        assertNull(model.state.value.devices)
        model.disconnect()
    }

    @Test fun aPeriodicReadKeepsButtonsAndRevokeErrorsAndReportsItsOwnFailureSeparately() = runTest {
        val seen = mac.copy(lastSeen = LastSeen.Ago(2_000))
        val peer = Peer().apply { list = { listOf(me, seen) } }
        val model = connected(peer)
        model.openDevices(); runCurrent()
        val first = model.state.value.devices!!
        assertEquals(testScheduler.currentTime, first.listedAt)
        // A failed revoke's message stays through a successful periodic read; nothing turns busy.
        peer.revoke = { throw FerryApiException(500, "internal", "boom") }
        model.requestRevokeDevice(seen); model.confirmRevokeDevice(); runCurrent()
        val revokeError = model.state.value.devices!!.error!!
        advanceTimeBy(10_000)
        peer.list = { listOf(me, seen.copy(lastSeen = LastSeen.Ago(1_000))) }
        model.refreshDevices(quiet = true)
        assertFalse(model.state.value.devices!!.busy) // Revoke stays enabled while it reads
        runCurrent()
        val after = model.state.value.devices!!
        assertEquals(LastSeen.Ago(1_000), after.devices!![1].lastSeen); assertEquals(testScheduler.currentTime, after.listedAt)
        assertEquals(revokeError, after.error); assertNull(after.refreshError)
        // Its own failure keeps the list and says it may be out of date; the next list clears it.
        peer.list = { throw FerryApiException(503, "unavailable", "busy") }
        model.refreshDevices(quiet = true); runCurrent()
        assertTrue(model.state.value.devices!!.refreshError!!.startsWith("Could not refresh devices"))
        assertEquals(after.devices, model.state.value.devices!!.devices)
        peer.list = { listOf(me, seen) }
        model.refreshDevices(quiet = true); runCurrent()
        assertNull(model.state.value.devices!!.refreshError)
        model.disconnect()
    }

    @Test fun revokeAsksFirstThenDeletesAndReloadsTheServerList() = runTest {
        val peer = Peer().apply { list = { listOf(me, mac, phone) } }
        val model = connected(peer)
        model.openDevices(); runCurrent()

        model.requestRevokeDevice(mac)
        assertEquals(mac, model.state.value.devices?.confirm)
        model.cancelRevokeDevice()
        assertNull(model.state.value.devices?.confirm)
        assertTrue(peer.revoked.isEmpty())

        val delete = CompletableDeferred<Unit>()
        peer.revoke = { delete.await() }
        model.requestRevokeDevice(mac)
        model.confirmRevokeDevice(); runCurrent()
        assertEquals(mac.id, model.state.value.devices?.revoking)
        assertNull(model.state.value.devices?.confirm)
        model.requestRevokeDevice(phone) // one operation at a time
        assertNull(model.state.value.devices?.confirm)

        peer.list = { listOf(me, phone) }
        advanceTimeBy(7_000) // the reloaded list's ages start again from when it arrived
        delete.complete(Unit); runCurrent()
        assertEquals(testScheduler.currentTime, model.state.value.devices!!.listedAt)
        assertEquals(listOf(mac.id), peer.revoked)
        val panel = model.state.value.devices!!
        assertEquals(listOf(me, phone), panel.devices)
        assertFalse(panel.busy); assertNull(panel.error)
        assertEquals(2, peer.listScopes.size) // open, then the reload after 204
        model.disconnect()
    }

    @Test fun conflictKeepsTheRowAndExplainsTheRefusal() = runTest {
        val peer = Peer().apply {
            list = { listOf(me, mac) }
            revoke = { throw FerryApiException(409, "cannot_revoke_device", "the current or last device cannot be revoked") }
        }
        val model = connected(peer)
        model.openDevices(); runCurrent()
        model.requestRevokeDevice(mac); model.confirmRevokeDevice(); runCurrent()

        val panel = model.state.value.devices!!
        assertEquals(listOf(mac.id), peer.revoked)
        assertEquals(listOf(me, mac), panel.devices)
        assertEquals("Ferry can’t revoke “Mac”: it is this device or the last joined device.", panel.error)
        assertFalse(panel.busy)
        assertEquals(ConnectionPhase.CONNECTED, model.state.value.phase)
        model.disconnect()
    }

    @Test fun otherFailuresAreVisibleAndAMissingDeviceLeavesTheList() = runTest {
        val peer = Peer().apply {
            list = { listOf(me, mac, phone) }
            revoke = { throw FerryProtocolException("Ferry Server returned HTTP 500") }
        }
        val model = connected(peer)
        model.openDevices(); runCurrent()
        model.requestRevokeDevice(mac); model.confirmRevokeDevice(); runCurrent()
        assertEquals("Revoke of “Mac” not confirmed: Ferry Server returned HTTP 500 Refresh the list to check.", model.state.value.devices?.error)
        assertEquals(1, peer.listScopes.size) // a failure is reported, never retried or reloaded behind the user's back

        peer.revoke = { throw FerryApiException(404, "not_found", "device was not found") }
        peer.list = { listOf(me, phone) }
        model.requestRevokeDevice(mac); model.confirmRevokeDevice(); runCurrent()
        assertEquals(listOf(me, phone), model.state.value.devices?.devices)
        assertEquals("“Mac” is no longer connected.", model.state.value.devices?.error)

        peer.list = { throw FerryProtocolException("Invalid Ferry response") }
        model.refreshDevices(); runCurrent()
        assertEquals("Could not load devices: Invalid Ferry response", model.state.value.devices?.error)
        assertEquals(listOf(me, phone), model.state.value.devices?.devices) // the last confirmed list stays
        assertFalse(model.state.value.devices!!.busy)
        model.disconnect()
    }

    @Test fun aFailedReloadAfterAConfirmedRevokeIsNotReportedAsAnUnconfirmedRevoke() = runTest {
        val peer = Peer().apply { list = { listOf(me, mac) } }
        val model = connected(peer)
        model.openDevices(); runCurrent()
        peer.list = { throw FerryProtocolException("Invalid Ferry response") }
        model.requestRevokeDevice(mac); model.confirmRevokeDevice(); runCurrent()

        val panel = model.state.value.devices!!
        assertEquals(listOf(mac.id), peer.revoked)
        assertEquals(listOf(me), panel.devices) // the 204 already confirmed it
        assertEquals("Could not load devices: Invalid Ferry response", panel.error)
        assertFalse(panel.busy)
        model.disconnect()
    }

    @Test fun theCurrentDeviceIsNeverRevoked() = runTest {
        val peer = Peer().apply { list = { listOf(me, mac) } }
        val model = connected(peer)
        model.openDevices(); runCurrent()

        model.requestRevokeDevice(me)
        assertNull(model.state.value.devices?.confirm)
        model.confirmRevokeDevice(); runCurrent()
        // A row the list does not show cannot be targeted either.
        model.requestRevokeDevice(phone)
        assertNull(model.state.value.devices?.confirm)
        assertTrue(peer.revoked.isEmpty())
        model.disconnect()
    }

    @Test fun unauthorizedListUsesTheSessionHandling() = runTest {
        val peer = Peer().apply { list = { throw FerryApiException(401, "invalid_token", "expired") } }
        val model = connected(peer)
        model.openDevices(); runCurrent()

        assertEquals(ConnectionPhase.SETUP, model.state.value.phase)
        assertEquals("This device is no longer connected.", model.state.value.statusMessage)
        assertNull(model.state.value.devices)
        assertNull(model.state.value.currentDevice)
    }

    @Test fun unauthorizedRevokeUsesTheSessionHandling() = runTest {
        val peer = Peer().apply {
            list = { listOf(me, mac) }
            revoke = { throw FerryApiException(401, "invalid_token", "revoked elsewhere") }
        }
        val model = connected(peer)
        model.openDevices(); runCurrent()
        model.requestRevokeDevice(mac); model.confirmRevokeDevice(); runCurrent()

        assertEquals(ConnectionPhase.SETUP, model.state.value.phase)
        assertEquals("This device is no longer connected.", model.state.value.statusMessage)
        assertNull(model.state.value.devices)
    }

    @Test fun staleResponsesAfterDisconnectOrReconnectAreDropped() = runTest {
        val first = CompletableDeferred<List<FerryDevice>>()
        // A reply that still arrives after its request was abandoned, as a late network read can.
        val peer = Peer().apply { list = { withContext(NonCancellable) { first.await() } } }
        val model = connected(peer)
        model.openDevices(); runCurrent()

        model.disconnect(); runCurrent()
        assertNull(model.state.value.devices)
        model.updateServerAddress("http://10.0.0.2:42817"); model.connect(); runCurrent()
        assertEquals(ConnectionPhase.CONNECTED, model.state.value.phase)
        assertNull(model.state.value.devices) // a new session starts without the old screen

        val second = CompletableDeferred<List<FerryDevice>>()
        peer.list = { second.await() }
        model.openDevices(); runCurrent()
        first.complete(listOf(me, mac, phone)); runCurrent()
        assertEquals(null, model.state.value.devices?.devices) // the old session's list never lands
        assertEquals(true, model.state.value.devices?.loading)
        second.complete(listOf(me)); runCurrent()
        assertEquals(listOf(me), model.state.value.devices?.devices)
        model.disconnect()
    }

    @Test fun aTimelineChangeDropsTheResponseVisiblyAndTheNextOpenReplacesIt() = runTest {
        val work = TimelineInfo("11".repeat(16), "Work")
        val pending = CompletableDeferred<List<FerryDevice>>()
        val peer = Peer().apply { list = { pending.await() }; catalog = listOf(TimelineInfo(ServerEndpoint.DEFAULT_TIMELINE, "Default"), work) }
        val model = connected(peer)
        model.openDevices(); runCurrent()

        model.requestTimeline(work); runCurrent()
        assertEquals(work.id, model.state.value.timelineId)
        pending.complete(listOf(me, mac)); runCurrent()
        val panel = model.state.value.devices!!
        assertNull(panel.devices)
        assertFalse(panel.busy) // never stuck loading
        assertEquals("Device list interrupted. Refresh to check.", panel.error)

        peer.list = { listOf(me) }
        model.refreshDevices(); runCurrent()
        assertEquals(listOf(me), model.state.value.devices?.devices)
        assertNull(model.state.value.devices?.error)
        model.disconnect()
    }

    @Test fun closingDropsALateResponse() = runTest {
        val pending = CompletableDeferred<List<FerryDevice>>()
        val peer = Peer().apply { list = { withContext(NonCancellable) { pending.await() } } }
        val model = connected(peer)
        model.openDevices(); runCurrent()
        model.closeDevices()
        pending.complete(listOf(me, mac)); runCurrent()
        assertNull(model.state.value.devices)
        peer.list = { CompletableDeferred<List<FerryDevice>>().await() }
        model.openDevices(); runCurrent()
        assertEquals(true, model.state.value.devices?.loading) // a fresh read, not the closed screen's result
        assertNull(model.state.value.devices?.devices)
        model.disconnect()
    }

    // ---- Fixtures --------------------------------------------------------------------------------

    private fun TestScope.connected(peer: Peer): FerryViewModel {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val model = FerryViewModel(peer, Credentials(), Settings(), NoContent, "Android", this, dispatcher,
            elapsedMillis = { testScheduler.currentTime })
        model.updateServerAddress("http://10.0.0.2:42817")
        model.connect()
        runCurrent()
        assertEquals(ConnectionPhase.CONNECTED, model.state.value.phase)
        return model
    }

    private inner class Peer : FerryService {
        var list: suspend () -> List<FerryDevice> = { error("unexpected device list") }
        var revoke: suspend () -> Unit = { }
        var catalog: List<TimelineInfo>? = null
        val listScopes = mutableListOf<String>()
        val revoked = mutableListOf<String>()
        override suspend fun devices(endpoint: ServerEndpoint, token: String): List<FerryDevice> {
            listScopes += endpoint.timeline; return list()
        }
        override suspend fun revokeDevice(endpoint: ServerEndpoint, token: String, id: String) {
            revoked += id; revoke()
        }
        override suspend fun timelines(endpoint: ServerEndpoint, token: String) =
            catalog ?: throw FerryApiException(404, "not_found", "old server")
        override suspend fun join(endpoint: ServerEndpoint, deviceName: String, password: String) = AccessClaim(me, "token")
        override suspend fun history(endpoint: ServerEndpoint, token: String, kind: History, before: Long) =
            HistoryPage(SearchPage(emptyList(), 0L), 0L, 0L, 0L, 0L)
        override suspend fun messages(endpoint: ServerEndpoint, token: String, after: Long, afterRetraction: Long, afterEdit: Long, afterFavorite: Long?, afterTag: Long?) =
            MessagesPage(emptyList(), after, nextRetractionCursor = afterRetraction, nextEditCursor = afterEdit, nextFavoriteCursor = afterFavorite)
        override suspend fun access(endpoint: ServerEndpoint, token: String, newPassword: String?): Boolean = error("unexpected")
        override suspend fun session(endpoint: ServerEndpoint, token: String): FerryDevice = error("unexpected")
        override suspend fun serverStorage(endpoint: ServerEndpoint, token: String): ServerStorage = error("unexpected")
        override suspend fun search(endpoint: ServerEndpoint, token: String, query: SearchQuery, before: Long): SearchPage = error("unexpected")
        override suspend fun liveMessage(endpoint: ServerEndpoint, token: String, id: String, sequence: Long, afterRetraction: Long): FerryMessage? = error("unexpected")
        override suspend fun linkPreview(endpoint: ServerEndpoint, token: String, id: String, url: String): LinkPreview = error("unexpected")
        override suspend fun setFavorite(endpoint: ServerEndpoint, token: String, id: String, favorite: Boolean): FavoriteChange = error("unexpected")
        override suspend fun editText(endpoint: ServerEndpoint, token: String, id: String, text: String, expectedEditSequence: Long): FerryMessage.Text = error("unexpected")
        override suspend fun retract(endpoint: ServerEndpoint, token: String, id: String) = error("unexpected")
        override suspend fun sendText(endpoint: ServerEndpoint, token: String, text: String): FerryMessage = error("unexpected")
        override suspend fun sendFile(endpoint: ServerEndpoint, token: String, file: SelectedContent, batchId: String?): FerryMessage = error("unexpected")
        override suspend fun download(endpoint: ServerEndpoint, token: String, file: FerryFile, destinationUri: String, onProgress: (Long) -> Unit) = error("unexpected")
        override suspend fun playbackUrl(endpoint: ServerEndpoint, token: String, message: FerryMessage.File): String = error("unexpected")
        override suspend fun attachment(endpoint: ServerEndpoint, token: String, file: FerryFile): ByteArray = error("unexpected")
    }

    private class Credentials : CredentialStore {
        val values = mutableMapOf<String, String>()
        override fun token(origin: String) = values[origin]
        override fun save(origin: String, token: String) { values[origin] = token }
        override fun remove(origin: String) { values.remove(origin) }
    }

    private class Settings(
        override var origin: String? = null,
        override var deviceName: String? = null,
        override var display: DisplayOptions = DisplayOptions(),
    ) : SettingsStore {
        override fun read(): String? = null
        override fun replace(record: String?) = Unit
    }

    private object NoContent : ContentStore {
        override suspend fun describe(uri: String) = SelectedContent(uri, "file", "application/octet-stream", 0)
        override fun open(uri: String) = ByteArrayInputStream(ByteArray(0))
        override fun create(uri: String) = ByteArrayOutputStream()
        override fun delete(uri: String) = true
    }

    private class Connection(private val status: Int, body: String, private val type: String) : HttpURLConnection(URL("http://127.0.0.1")) {
        private val bytes = body.toByteArray()
        var disconnected = false
        override fun connect() = Unit
        override fun disconnect() { disconnected = true }
        override fun usingProxy() = false
        override fun getResponseCode() = status
        override fun getContentType() = type
        override fun getInputStream(): java.io.InputStream = ByteArrayInputStream(bytes)
        override fun getErrorStream() = if (status in 200..299) null else ByteArrayInputStream(bytes)
        override fun getOutputStream(): java.io.OutputStream = ByteArrayOutputStream()
    }
}
