package com.max1874.ferry

import org.json.JSONObject

/** A confirmed Settings read owns its CAS value; background refreshes never rewrite it. */
data class TimeZonePanel(
    val expected: String? = null,
    val busy: Boolean = false,
    val saving: Boolean = false,
    val error: String? = null,
    val notice: String? = null,
)

internal object TimeZoneSetting {
    /** Accept a newer server's IANA ID even if this Android version cannot render it yet. */
    fun validId(id: String): Boolean = id == "UTC" || id.length in 3..128 && '/' in id &&
        id.split('/').all { it.isNotEmpty() && it != "." && it != ".." } &&
        id.all { it.isLetterOrDigit() && it.code < 128 || it in "/_+-." }

    fun decode(bytes: ByteArray, optional: Boolean = false): String? = try {
        val root = JSONObject(bytes.toString(Charsets.UTF_8))
        if (optional && !root.has("time_zone")) null
        else (root.get("time_zone") as? String)?.takeIf(::validId)
            ?: throw FerryProtocolException("Invalid server time zone.")
    } catch (error: FerryProtocolException) { throw error }
      catch (error: Exception) { throw FerryProtocolException("Invalid server time zone.", error) }

    fun body(value: String, expected: String): ByteArray {
        require(validId(value) && validId(expected))
        return JSONObject().put("time_zone", value).put("expected_time_zone", expected)
            .toString().toByteArray(Charsets.UTF_8)
    }
}
