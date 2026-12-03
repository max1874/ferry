package com.max1874.ferry

import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64

internal fun digestString(digest: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
internal fun sha256(): MessageDigest = MessageDigest.getInstance("SHA-256")

// App-private recovery metadata. The shared root marker identifies an archive, not the
// origin, document ID or contents of a particular local file. Never adopt a name/size match.
internal class ExportReceipts(private val dir: File) {
    data class Receipt(val handle: String, val value: String)

    private fun path(parent: String, key: String): File =
        File(dir, digestString(sha256().digest("$parent\u0000$key".toByteArray())))

    fun backup(parent: String): File = path(parent, "@previous-transcript")

    fun get(parent: String, key: String): Receipt? {
        val file = path(parent, key)
        if (!file.exists()) return null
        val json = JSONObject(file.readText())
        return Receipt(json.getString("handle"), json.getString("value"))
    }

    fun put(parent: String, key: String, handle: String, value: String) {
        if (!dir.isDirectory && !dir.mkdirs()) error("Cannot store local export receipts.")
        val bytes = JSONObject().put("handle", handle).put("value", value).toString().toByteArray()
        val tmp = File(dir, "pending") // ExportManager serializes writers, including cancellation cleanup.
        tmp.outputStream().use { it.write(bytes); it.fd.sync() }
        Files.move(tmp.toPath(), path(parent, key).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    fun forget(parent: String, key: String) { Files.deleteIfExists(path(parent, key).toPath()) }
}
