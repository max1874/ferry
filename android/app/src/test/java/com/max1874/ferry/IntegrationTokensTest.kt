package com.max1874.ferry

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class IntegrationTokensTest {
    private val id = "a".repeat(32)
    private val secret = "ferry_int_" + "b".repeat(43)
    private fun row() = JSONObject().put("id", id).put("name", "Reader").put("scope", "read").put("last4", "bbbb")

    @Test fun metadataRejectsLeakedSecretsAndDuplicateIdentities() {
        val entry = row().put("token", secret)
        assertTrue(runCatching { IntegrationJson.list("""{"tokens":[$entry]}""".toByteArray()) }.isFailure)
        val clean = row()
        assertTrue(runCatching { IntegrationJson.list("""{"tokens":[$clean,$clean]}""".toByteArray()) }.isFailure)
        assertEquals(TokenScope.Read, IntegrationJson.list("""{"tokens":[$clean]}""".toByteArray()).single().scope)
    }

    @Test fun issuedSecretsMustMatchMetadataAndStayOutOfDiagnostics() {
        val issued = IntegrationJson.issued(row().put("token", secret).toString().toByteArray())
        assertFalse(issued.toString().contains(secret))
        assertTrue(runCatching { IntegrationJson.issued(row().put("last4", "cccc").put("token", secret).toString().toByteArray()) }.isFailure)
        assertEquals("[redacted]", IntegrationJson.redact(secret))
    }
}
