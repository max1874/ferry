package com.max1874.ferry

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FerryJsonTest {
    private val id1 = "0123456789abcdef0123456789abcdef"
    private val id2 = "fedcba9876543210fedcba9876543210"

    @Test fun encodesJoinWithoutChangingUserInput() {
        val body = JSONObject(FerryJson.joinBody("Pixel 9", "secret").toString(Charsets.UTF_8))
        assertEquals(setOf("device_name", "password"), body.keys().asSequence().toSet())
        assertEquals("Pixel 9", body.getString("device_name"))
        assertEquals("secret", body.getString("password"))
    }

    @Test fun decodesOrderedTextAndFileMessages() {
        val page = FerryJson.messages(
            """{"messages":[
              {"id":"$id1","sequence":1,"sender_name":"iPhone","sender_kind":"iphone","created_at":"2026-08-30T10:00:00Z","kind":"text","text":"hello"},
              {"id":"$id2","sequence":2,"sender_name":"Mac","sender_kind":"mac","created_at":"2026-08-30T10:00:01Z","kind":"file","file":{"name":"a.png","media_type":"image/png","size":12,"download_url":"/api/v1/files/$id2"}}
            ],"next_cursor":2}""".toByteArray(),
        )
        assertEquals(2, page.messages.size)
        assertEquals("hello", (page.messages[0] as FerryMessage.Text).text)
        assertEquals("a.png", (page.messages[1] as FerryMessage.File).file.name)
        assertEquals(2, page.nextCursor)
    }

    @Test fun rejectsPayloadConfusionAndUntrustedDownloadPaths() {
        val confused = """{"id":"$id1","sequence":1,"sender_name":"x","sender_kind":"android","created_at":"2026-08-30T10:00:00Z","kind":"text","text":"x","file":{}}"""
        assertThrows(FerryProtocolException::class.java) { FerryJson.message(confused.toByteArray()) }

        val redirected = """{"id":"$id1","sequence":1,"sender_name":"x","sender_kind":"browser","created_at":"2026-08-30T10:00:00Z","kind":"file","file":{"name":"x","media_type":"text/plain","size":1,"download_url":"//attacker.test/x"}}"""
        assertThrows(FerryProtocolException::class.java) { FerryJson.message(redirected.toByteArray()) }
    }

    @Test fun optionalProfilesAndLocalDisplayOptionsRemainBackwardCompatible() {
        val device = """{"id":"$id1","name":"Pixel","kind":"android","created_at":"2026-08-30T10:00:00Z"}"""
        val session = FerryJson.session("""{"device":$device}""".toByteArray())
        assertEquals(null, session.displayName)
        assertEquals(null, session.photo)
        val own = JSONObject(device).put("display_name", "Desk").put("photo", "0123456789abcdef")
        val peer = JSONObject(device).put("id", id2).put("display_name", "Other device")
        val parsed = FerryJson.deviceProfile("""{"devices":[$peer,$own]}""".toByteArray(), id1)
        assertEquals("Desk", parsed.displayName)
        assertEquals("0123456789abcdef", parsed.photo)
        assertThrows(FerryProtocolException::class.java) {
            FerryJson.deviceProfile("""{"devices":[$peer]}""".toByteArray(), id1)
        }
        val message = """{"id":"$id1","sequence":1,"sender_name":"Pixel","sender_kind":"android","created_at":"2026-08-30T10:00:00Z","kind":"text","text":"hello","sender_id":"$id2","sender_display_name":"Desk","sender_photo":"0123456789abcdef"}"""
        assertEquals(SenderProfile(id2, "0123456789abcdef", "Desk"), FerryJson.message(message.toByteArray()).profile)
        val malformed = JSONObject(message).put("sender_id", "bad").toString().toByteArray()
        assertEquals(null, FerryJson.message(malformed).profile)
        val prefs = DisplayOptions(alias = "Desk", theme = ThemeChoice.Dark, size = MessageSize.Large, spacing = Spacing.Compact,
            automaticImages = false, aliasConfigured = true)
        assertEquals(prefs, DisplayOptions.decode(prefs.encode()))
        assertEquals(DisplayOptions(), DisplayOptions.decode("{}"))
        assertTrue(validProfileName("é".repeat(32)))
        assertTrue(!validProfileName("é".repeat(33)))
    }

    @Test fun convertsMalformedErrorBodiesToBoundedGenericError() {
        val error = FerryJson.error("not-json".toByteArray(), 502)
        assertEquals(502, error.status)
        assertEquals("http_error", error.code)
        assertTrue(error.message!!.contains("502"))
    }

    @Test fun devicePresenceUsesTheServerClockAndKeepsOlderListsCompatible() {
        val device = JSONObject().put("id", id1).put("name", "Phone").put("kind", "iphone")
            .put("created_at", "2000-01-01T00:00:00Z").put("last_seen_at", "2000-01-01T00:01:00Z")
        val envelope = JSONObject().put("devices", org.json.JSONArray().put(device))
        assertEquals(null, FerryJson.devices(envelope.toString().toByteArray()).single().lastSeen)
        envelope.put("server_time", "2000-01-01T00:03:00Z")
        val seen = FerryJson.devices(envelope.toString().toByteArray()).single().lastSeen
        assertEquals(LastSeen.Ago(120_000L), seen)
        assertEquals("Last seen 3 minutes ago", presenceText(seen, 60_000L))
        device.put("last_seen_at", "2000-01-01T00:04:00Z")
        assertEquals("Last seen just now", presenceText(FerryJson.devices(envelope.toString().toByteArray()).single().lastSeen, 0L))
        device.remove("last_seen_at")
        assertEquals(LastSeen.Unrecorded, FerryJson.devices(envelope.toString().toByteArray()).single().lastSeen)
        envelope.put("server_time", "invalid")
        assertThrows(FerryProtocolException::class.java) { FerryJson.devices(envelope.toString().toByteArray()) }
    }

    @Test fun rejectsCredentialsThatDoNotMatchTheServerContract() {
        val device = """{"id":"$id1","name":"Pixel","kind":"android","created_at":"2026-08-30T10:00:00Z"}"""
        listOf("short", "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPB").forEach { token ->
            assertThrows(FerryProtocolException::class.java) {
                FerryJson.accessClaim("""{"device":$device,"token":"$token"}""".toByteArray())
            }
        }
    }
}
