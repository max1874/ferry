package com.max1874.ferry

import java.time.Instant
import org.json.JSONObject

enum class TokenScope(val wire: String, val label: String) {
    Read("read", "Read only"), ReadWrite("read_write", "Read and write"), Ai("ai_bridge", "AI token")
}

/** Metadata only. A token row never carries its secret. A listed row names its issuing device and last use;
 *  an issued token is this device's own. */
data class IntegrationToken(val id: String, val name: String, val scope: TokenScope, val last4: String, val timelineId: String? = null,
    val deviceId: String? = null, val deviceName: String? = null, val lastUsedAt: Instant? = null)

/** Returned once, on creation or regeneration. Held in memory by the open manager only; never logged or saved. */
class IssuedToken(val token: IntegrationToken, val secret: String) {
    override fun toString() = "IssuedToken(${token.id})" // Keep the secret out of logs and crash reports.
}

/** The server's AI binding as seen by this joined device. Readiness comes from here, not from a timeline name. */
data class LocalAiStatus(val enabled: Boolean, val timelineId: String, val timelineName: String, val revision: String,
                         val canOperate: Boolean, val online: Boolean,
                         val commands: List<AiCommand> = emptyList(), val mediaVersion: Int? = null)

/** A command the live connector advertises. Choosing one fills the draft; only Send submits it. */
data class AiCommand(val command: String, val description: String)

/** A turn's server state. Only the issuing device can read its receipt. */
data class AiReceipt(val id: String, val state: String)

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
        if (!hex.matches(id) || name.isBlank() || scope == null || !last4.matches(tail) || (scope == TokenScope.Ai) != (timeline != null) || (timeline != null && !hex.matches(timeline))) {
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
        require(name.isNotBlank() && redact(name) == name && (scope == TokenScope.Ai) == (timeline != null) && (timeline == null || hex.matches(timeline)))
        return JSONObject().put("name", name).put("scope", scope.wire).apply { if (timeline != null) put("timeline_id", timeline) }
            .toString().toByteArray()
    }

    fun ai(bytes: ByteArray): LocalAiStatus = decode(bytes) { root ->
        val enabled = root.get("enabled") as? Boolean ?: throw FerryProtocolException("Invalid AI settings")
        val id = root.get("timeline_id") as? String ?: ""
        val name = root.get("timeline_name") as? String ?: ""
        val revision = root.get("revision") as? String ?: ""
        val operate = root.get("can_operate") as? Boolean ?: throw FerryProtocolException("Invalid AI settings")
        val online = root.get("online") as? Boolean ?: throw FerryProtocolException("Invalid AI settings")
        if (revision.isEmpty() || (if (id.isEmpty()) enabled else !hex.matches(id) || name.isBlank()) || root.optJSONArray("commands") == null) {
            throw FerryProtocolException("Invalid AI settings")
        }
        val list = root.getJSONArray("commands")
        val seen = mutableSetOf<String>()
        val commands = List(list.length()) {
            val entry = list.getJSONObject(it)
            val raw = entry.get("command") as? String ?: ""
            val description = entry.get("description") as? String ?: throw FerryProtocolException("Invalid command list")
            if (!command.matches(raw)) throw FerryProtocolException("Invalid command list")
            val name = "/" + raw.removePrefix("/")
            if (!seen.add(name)) throw FerryProtocolException("Duplicate command")
            AiCommand(name, description)
        }
        val media = if (root.has("media_version")) (root.get("media_version") as? Int)?.takeIf { it == 1 }
            ?: throw FerryProtocolException("Invalid media version") else null
        LocalAiStatus(enabled, id, name, revision, operate, online, commands, media)
    }

    private val command = Regex("^/?[a-z][a-z0-9_]*$")
    private val states = setOf("queued", "claimed", "completed", "failed", "cancelled", "unknown")

    fun receipt(bytes: ByteArray, expected: String): AiReceipt = decode(bytes) { root ->
        val id = root.get("id") as? String
        val state = root.get("state") as? String
        if (id != expected || state !in states) throw FerryProtocolException("Invalid interaction receipt.")
        AiReceipt(id, state!!)
    }

    /** kind is prompt, command or action. An action carries only its opaque choice; a file prompt carries IDs in order. */
    fun interactionBody(id: String, revision: String, kind: String, text: String?, callback: String?, files: List<String>,
                        replyTo: String? = null, replyGroup: Boolean = false): ByteArray {
        require(hex.matches(id) && kind in setOf("prompt", "command", "action") && (kind == "action") == (callback != null) && (text == null) == (callback != null))
        // A reply is a text prompt only: the server derives the connector's reference text from reply_to.
        require(replyTo == null || (hex.matches(replyTo) && kind == "prompt" && files.isEmpty()))
        require(!replyGroup || replyTo != null)
        return JSONObject().put("id", id).put("revision", revision).put("kind", kind).apply {
            if (text != null) put("text", text)
            if (replyTo != null) put("reply_to", replyTo)
            if (replyGroup) put("reply_to_group", true)
            if (callback != null) put("callback_data", callback)
            if (files.isNotEmpty()) put("file_ids", org.json.JSONArray(files))
        }.toString().toByteArray()
    }

    fun aiBody(enabled: Boolean, revision: String): ByteArray =
        JSONObject().put("enabled", enabled).put("revision", revision).toString().toByteArray()
}

data class IntegrationsPanel(
    val ai: LocalAiStatus? = null,
    val aiSupported: Boolean = true,
    val aiBusy: Boolean = false,
    val aiError: String? = null,
    /** Whether this server has an AI token for the bound timeline; null until known. */
    val aiTokenExists: Boolean? = null,
    val manager: TokenManager? = null,
    val notice: String? = null,
)

enum class TokenAction { Create, Regenerate, Revoke }

data class TokenManager(
    /** Null manages API tokens; otherwise the managed timeline whose AI token this is. */
    val aiTimeline: String? = null,
    val rows: List<IntegrationToken>? = null,
    val loading: Boolean = true,
    val action: TokenAction? = null,
    val target: IntegrationToken? = null,
    val busy: Boolean = false,
    /** A write was sent; its outcome is unknown until the reply. Never replay it. */
    val sent: Boolean = false,
    val issued: IssuedToken? = null,
    val status: String? = null,
) {
    val title: String get() = when {
        issued != null -> "${if (aiTimeline != null) "AI" else "API"} token for ${issued.token.name}"
        action != null -> "${when (action) { TokenAction.Create -> "Generate"; TokenAction.Regenerate -> "Regenerate"; TokenAction.Revoke -> "Revoke" }} " +
            (if (aiTimeline != null) "AI token" else "API token")
        aiTimeline != null -> "AI token"
        else -> "API tokens"
    }
}
