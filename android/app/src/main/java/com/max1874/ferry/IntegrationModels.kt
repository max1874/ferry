package com.max1874.ferry

import java.time.Instant
import org.json.JSONObject

enum class TokenScope(val wire: String, val label: String) {
    Read("read", "Read only"), ReadWrite("read_write", "Read and write")
}

/** Metadata only. A token row never carries its secret. A listed row names its issuing device and last use;
 *  an issued token is this device's own. */
data class IntegrationToken(val id: String, val name: String, val scope: TokenScope, val last4: String, val timelineId: String? = null,
    val deviceId: String? = null, val deviceName: String? = null, val lastUsedAt: Instant? = null)

/** Returned once, on creation or regeneration. Held in memory by the open manager only; never logged or saved. */
class IssuedToken(val token: IntegrationToken, val secret: String) {
    override fun toString() = "IssuedToken(${token.id})" // Keep the secret out of logs and crash reports.
}

internal object IntegrationJson {
    private val hex = Regex("^[0-9a-f]{32}$")
    private val last4 = Regex("^[A-Za-z0-9_-]{4}$")
    private val secret = Regex("^ferry_int_[A-Za-z0-9_-]{43}$")
    private val embedded = Regex("ferry_int_[A-Za-z0-9_-]{43}")

    private fun <T> decode(bytes: ByteArray, block: (JSONObject) -> T): T = try {
        block(JSONObject(bytes.toString(Charsets.UTF_8)))
    } catch (error: FerryProtocolException) { throw error } catch (error: Exception) {
        throw FerryProtocolException("Invalid token details", error)
    }

    fun redact(name: String) = name.replace(embedded, "[redacted]")

    private fun token(value: JSONObject): IntegrationToken {
        val id = value.get("id") as? String ?: ""
        val name = value.get("name") as? String ?: ""
        val scope = TokenScope.entries.firstOrNull { it.wire == value.get("scope") }
        val tail = value.get("last4") as? String ?: ""
        val timeline = if (value.has("timeline_id")) value.get("timeline_id") as? String else null
        if (!hex.matches(id) || name.isBlank() || scope == null || !last4.matches(tail) || timeline != null) {
            throw FerryProtocolException("Invalid token details")
        }
        val device = if (value.has("device_id")) value.get("device_id") as? String ?: "" else null
        val deviceName = if (value.has("device_name")) value.get("device_name") as? String else null
        val used = if (value.has("last_used_at")) Instant.parse(value.get("last_used_at") as? String ?: "") else null
        if (device != null && !hex.matches(device)) throw FerryProtocolException("Invalid token details")
        return IntegrationToken(id, redact(name), scope, tail, timeline, device, deviceName, used)
    }

    fun list(bytes: ByteArray): List<IntegrationToken> = decode(bytes) { root ->
        val rows = root.getJSONArray("tokens")
        List(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            if (row.has("token")) throw FerryProtocolException("A token list must not contain secrets")
            token(row).also { if (it.deviceId == null || it.deviceName == null) throw FerryProtocolException("A token row names its device") }
        }.also { if (it.distinctBy { row -> row.id }.size != it.size) throw FerryProtocolException("Duplicate token") }
    }

    fun issued(bytes: ByteArray): IssuedToken = decode(bytes) { root ->
        val meta = token(root)
        val value = root.get("token") as? String ?: ""
        if (!secret.matches(value) || !value.endsWith(meta.last4)) throw FerryProtocolException("Invalid issued token")
        IssuedToken(meta, value)
    }

    fun createBody(name: String, scope: TokenScope, timeline: String?): ByteArray {
        require(name.isNotBlank() && redact(name) == name && timeline == null)
        return JSONObject().put("name", name).put("scope", scope.wire)
            .toString().toByteArray()
    }

}

data class IntegrationsPanel(val manager: TokenManager? = null, val notice: String? = null)
enum class TokenAction { Create, Regenerate, Revoke }
data class TokenManager(val rows: List<IntegrationToken>? = null, val loading: Boolean = true,
    val action: TokenAction? = null, val target: IntegrationToken? = null, val busy: Boolean = false,
    val sent: Boolean = false, val issued: IssuedToken? = null, val status: String? = null) {
    val title: String get() = issued?.let { "API token for ${it.token.name}" } ?: when (action) {
        TokenAction.Create -> "Generate API token"; TokenAction.Regenerate -> "Regenerate API token"
        TokenAction.Revoke -> "Revoke API token"; null -> "API tokens"
    }
}
