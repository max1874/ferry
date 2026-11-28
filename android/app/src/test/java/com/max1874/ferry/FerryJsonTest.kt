package com.max1874.ferry

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    @Test fun fileMetadataAcceptsTheFileLimitInclusive() {
        fun message(size: Long) = """{"id":"$id1","sequence":1,"sender_name":"Mac","sender_kind":"mac","created_at":"2026-08-30T10:00:00Z","kind":"file",
            "file":{"name":"large.jpg","media_type":"image/jpeg","size":$size,"download_url":"/api/v1/files/$id1"}}""".toByteArray()
        val cap = FerryFileLimit.MAX_BYTES
        assertEquals(cap, (FerryJson.message(message(cap)) as FerryMessage.File).file.size)
        assertThrows(FerryProtocolException::class.java) { FerryJson.message(message(cap + 1)) }
    }

    @Test fun rejectsPayloadConfusionAndUntrustedDownloadPaths() {
        val confused = """{"id":"$id1","sequence":1,"sender_name":"x","sender_kind":"android","created_at":"2026-08-30T10:00:00Z","kind":"text","text":"x","file":{}}"""
        assertThrows(FerryProtocolException::class.java) { FerryJson.message(confused.toByteArray()) }

        val redirected = """{"id":"$id1","sequence":1,"sender_name":"x","sender_kind":"browser","created_at":"2026-08-30T10:00:00Z","kind":"file","file":{"name":"x","media_type":"text/plain","size":1,"download_url":"//attacker.test/x"}}"""
        assertThrows(FerryProtocolException::class.java) { FerryJson.message(redirected.toByteArray()) }
    }

    @Test fun editStreamUsesItsOwnVersionOrderAndLegacyMessagesHaveNoEditedLabel() {
        fun text(id: String, sequence: Long, metadata: String) = """{"id":"$id","sequence":$sequence,"sender_name":"Mac","sender_kind":"mac","created_at":"2026-08-30T10:00:00Z","kind":"text","text":"hi"$metadata}"""
        val legacy = text(id1, 1, "")
        val original = FerryJson.messages("""{"messages":[$legacy],"next_cursor":1}""".toByteArray())
        assertTrue(original.editedMessages.isEmpty())
        assertEquals(0L, original.nextEditCursor)
        assertEquals(null, (original.messages.single() as FerryMessage.Text).editLabel)
        val newer = text(id1, 1, ""","edit_sequence":8,"edited_by":"Laptop"""")
        val older = text(id2, 2, ""","edit_sequence":4,"edited_by":"Tablet"""")
        fun page(updates: String) = FerryJson.messages("""{"messages":[],"next_cursor":2,"edited_messages":[$updates],"next_edit_cursor":8}""".toByteArray())
        assertEquals(listOf("Edited by Tablet", "Edited by Laptop"), page("$older,$newer").editedMessages.map { (it as FerryMessage.Text).editLabel })
        assertThrows(FerryProtocolException::class.java) { page("$newer,$older") }
        assertThrows(FerryProtocolException::class.java) { page(legacy) }
    }

    @Test fun favoritesDistinguishAbsentStreamFromEmptyAndValidateVersions() {
        val yes = """{"id":"$id1","favorite":true,"sequence":4}"""
        val no = """{"id":"$id2","favorite":false,"sequence":7}"""
        fun page(fields: String) = FerryJson.messages("""{"messages":[],"next_cursor":0$fields}""".toByteArray())
        fun fields(rows: String, next: Long) = """, "favorite_changes":[$rows], "next_favorite_cursor":$next"""
        assertEquals(null, page("").nextFavoriteCursor); assertEquals(0L, page(fields("", 0)).nextFavoriteCursor)
        val supported = page(fields("$yes,$no", 7))
        assertEquals(listOf(FavoriteChange(id1, true, 4), FavoriteChange(id2, false, 7)), supported.favoriteChanges)
        for (bad in listOf(fields("$no,$yes", 7), fields("$yes,$no", 4), fields(no.replace(":7", ":0"), 0),
            fields(yes.replace("true", "\"true\""), 4), fields(yes.replace(":4", ":4.5"), 4), fields(yes.replace(id1, "bad"), 4),
            """, "next_favorite_cursor":0""", """, "favorite_changes":[]""")) {
            assertThrows(FerryProtocolException::class.java) { page(bad) }
        }
    }

    @Test fun convertsMalformedErrorBodiesToBoundedGenericError() {
        val error = FerryJson.error("not-json".toByteArray(), 502)
        assertEquals(502, error.status)
        assertEquals("http_error", error.code)
        assertTrue(error.message!!.contains("502"))
    }

    @Test fun rejectsCredentialsThatDoNotMatchTheServerContract() {
        val device = """{"id":"$id1","name":"Pixel","kind":"android","created_at":"2026-08-30T10:00:00Z"}"""
        listOf("short", "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPB").forEach { token ->
            assertThrows(FerryProtocolException::class.java) {
                FerryJson.accessClaim("""{"device":$device,"token":"$token"}""".toByteArray())
            }
        }
    }

    @Test fun agentRepliesCarryAValidatedOneShotMenuAndFileMenuEditsAreAccepted() {
        val id = "0123456789abcdef0123456789abcdef"
        fun row(extra: String, kind: String = "text") = """{"id":"$id","sequence":3,"kind":"$kind","sender_name":"Agent","sender_kind":"browser",
            "is_current_device":false,"created_at":"2026-08-30T10:00:00Z",""" + (if (kind == "text") "\"text\":\"Pick\"" else
            "\"file\":{\"name\":\"a.png\",\"media_type\":\"image/png\",\"size\":3,\"download_url\":\"/api/v1/files/$id\"}") + extra + "}"
        val menu = ""","agent":true,"reply_markup":{"inline_keyboard":[[{"text":"Yes","callback_data":"${"e".repeat(32)}"},{"text":"No","callback_data":"${"f".repeat(32)}"}]]}"""
        val text = FerryJson.message(row(menu).toByteArray())
        assertTrue(text.agent)
        assertEquals(listOf(listOf("Yes", "No")), text.replyMarkup?.map { line -> line.map { it.text } })
        val duplicate = ""","agent":true,"reply_markup":{"inline_keyboard":[[{"text":"Yes","callback_data":"${"e".repeat(32)}"},{"text":"No","callback_data":"${"e".repeat(32)}"}]]}"""
        assertNull(FerryJson.message(row(duplicate).toByteArray()).replyMarkup) // Shown as plain output, never partial buttons.
        assertThrows(FerryProtocolException::class.java) { FerryJson.message(row(""","reply_markup":{"inline_keyboard":[]}""").toByteArray()) }
        val page = { file: String -> """{"messages":[],"next_cursor":0,"edited_messages":[$file],"next_edit_cursor":9}""".toByteArray() }
        val edited = FerryJson.messages(page(row(""","agent":true,"edit_sequence":9""" + menu.removePrefix(""","agent":true"""), "file")))
        assertEquals(9L, edited.editedMessages.single().version)
        assertThrows(FerryProtocolException::class.java) { FerryJson.messages(page(row(""","edit_sequence":9""", "file"))) }
    }

    @Test fun aiStatusCarriesItsCommandCatalogueAndMediaVersion() {
        val status = IntegrationJson.ai("""{"enabled":true,"timeline_id":"${"a".repeat(32)}","timeline_name":"Agent","revision":"${"b".repeat(32)}",
            "can_operate":true,"online":true,"media_version":1,"commands":[{"command":"status","description":"Show"},{"command":"/queue","description":"Q"}]}""".toByteArray())
        assertEquals(listOf("/status", "/queue"), status.commands.map { it.command })
        assertEquals(1, status.mediaVersion)
        assertThrows(FerryProtocolException::class.java) {
            IntegrationJson.ai("""{"enabled":true,"timeline_id":"${"a".repeat(32)}","timeline_name":"Agent","revision":"r","can_operate":true,"online":true,
                "commands":[{"command":"status","description":""},{"command":"/status","description":""}]}""".toByteArray())
        }
        assertTrue(AgentCommands.isCommand(status, "/status"))
        assertTrue(!AgentCommands.isCommand(status, "/status now"))
        assertTrue(!AgentCommands.isCommand(status, "/queue clear")) // Only the expanded catalogue (with /next) has it.
        assertTrue(!AgentCommands.isCommand(status, "/pick abc"))
    }
}
