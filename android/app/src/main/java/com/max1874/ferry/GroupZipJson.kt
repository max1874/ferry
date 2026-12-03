package com.max1874.ferry

import org.json.JSONArray
import org.json.JSONObject

internal object GroupZipJson {
    fun body(ids: List<String>, batch: String): ByteArray {
        require(ids.isNotEmpty() && ids.size <= 200 && ids.distinct().size == ids.size)
        FerryJson.requireId(batch); ids.forEach(FerryJson::requireId)
        return JSONObject().put("batch_id", batch).put("message_ids", JSONArray(ids)).toString().toByteArray(Charsets.UTF_8)
    }
    fun path(bytes: ByteArray): String {
        val root = JSONObject(bytes.toString(Charsets.UTF_8))
        val path = root.getString("url")
        if (!Regex("^/api/v1/export/downloads/[A-Za-z0-9_-]{43}$").matches(path) || root.opt("expires_at") !is String)
            throw FerryProtocolException("Invalid ZIP ticket")
        return path
    }
}
