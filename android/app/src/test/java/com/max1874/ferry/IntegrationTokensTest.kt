package com.max1874.ferry

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class IntegrationTokensTest {
    private val id = "a".repeat(32)
    private val secret = "ferry_int_" + "b".repeat(43)
    private fun row() = JSONObject().put("id", id).put("name", "Reader").put("scope", "read").put("last4", "bbbb")
    private fun listed() = row().put("device_id", "c".repeat(32)).put("device_name", "Old Phone")

    @Test fun metadataRejectsLeakedSecretsAndDuplicateIdentities() {
        val entry = listed().put("token", secret)
        assertTrue(runCatching { IntegrationJson.list("""{"tokens":[$entry]}""".toByteArray()) }.isFailure)
        val clean = listed()
        assertTrue(runCatching { IntegrationJson.list("""{"tokens":[$clean,$clean]}""".toByteArray()) }.isFailure)
        assertTrue(runCatching { IntegrationJson.list("""{"tokens":[${row()}]}""".toByteArray()) }.isFailure)
        val single = IntegrationJson.list("""{"tokens":[$clean]}""".toByteArray()).single()
        assertEquals(TokenScope.Read, single.scope)
        assertEquals("Old Phone", single.deviceName)
        assertNull(single.lastUsedAt)
        val used = listed().put("last_used_at", "2026-12-04T13:40:00.123456789Z")
        assertEquals(java.time.Instant.parse("2026-12-04T13:40:00.123456789Z"), IntegrationJson.list("""{"tokens":[$used]}""".toByteArray()).single().lastUsedAt)
    }

    @Test fun issuedSecretsMustMatchMetadataAndStayOutOfDiagnostics() {
        val issued = IntegrationJson.issued(row().put("token", secret).toString().toByteArray())
        assertFalse(issued.toString().contains(secret))
        assertTrue(runCatching { IntegrationJson.issued(row().put("last4", "cccc").put("token", secret).toString().toByteArray()) }.isFailure)
        assertEquals("[redacted]", IntegrationJson.redact(secret))
    }
    @Test fun aiTokenSharesGlobalIssuerMetadataAndRequiresItsBinding() {
        val timeline = "d".repeat(32)
        val entry = listed().put("scope", "ai_bridge").put("timeline_id", timeline)
        val listed = IntegrationJson.list("""{"tokens":[$entry]}""".toByteArray()).single()
        assertEquals(TokenScope.Ai, listed.scope)
        assertEquals("c".repeat(32), listed.deviceId)
        assertEquals(timeline, listed.timelineId)
        val body = JSONObject(String(IntegrationJson.createBody("AI connector", TokenScope.Ai, timeline)))
        assertEquals("ai_bridge", body.getString("scope"))
        assertEquals(timeline, body.getString("timeline_id"))
        assertTrue(runCatching { IntegrationJson.createBody("AI", TokenScope.Ai, null) }.isFailure)
        assertTrue(runCatching { IntegrationJson.createBody("Reader", TokenScope.Read, timeline) }.isFailure)
    }

}
