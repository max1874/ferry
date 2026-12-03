package com.max1874.ferry

import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** Missing means never configured/explicitly disabled. A malformed or unreadable file is NOT missing. */
interface LockStore {
    fun read(): String?
    fun replace(record: String?)
}

internal class FileLockStore(directory: File) : LockStore {
    private val path = File(directory, "opening-lock").toPath()
    override fun read(): String? = try {
        Files.newInputStream(path).use { input ->
            val bytes = ByteArray(128)
            var count = 0
            while (count < bytes.size) {
                val next = input.read(bytes, count, bytes.size - count)
                if (next < 0) break
                count += next
            }
            require(count < bytes.size)
            String(bytes, 0, count, Charsets.US_ASCII)
        }
    } catch (_: NoSuchFileException) { null }

    override fun replace(record: String?) {
        if (record == null) { Files.delete(path); return }
        val temp = Files.createTempFile(path.parent, "lock-", ".tmp")
        try {
            temp.toFile().outputStream().use { it.write(record.toByteArray(Charsets.US_ASCII)); it.fd.sync() }
            Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { Files.deleteIfExists(temp) }
    }
}

internal object OpeningPassword {
    private val encoder = Base64.getEncoder().withoutPadding()
    private fun derive(password: String, salt: ByteArray): ByteArray {
        require(password.isNotEmpty() && password.length <= 1024) { "Use 1–1024 characters for the local password." }
        val chars = password.toCharArray()
        val spec = PBEKeySpec(chars, salt, 600_000, 256)
        chars.fill('\u0000')
        return try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
        finally { spec.clearPassword() }
    }
    fun create(password: String): String {
        val salt = ByteArray(16).also(SecureRandom()::nextBytes)
        return "v1:${encoder.encodeToString(salt)}:${encoder.encodeToString(derive(password, salt))}"
    }
    fun verify(record: String, password: String): Boolean {
        val fields = record.split(':')
        require(fields.size == 3 && fields[0] == "v1" && fields[1].length == 22 && fields[2].length == 43) { "Unreadable local lock." }
        val salt = Base64.getDecoder().decode(fields[1]); val hash = Base64.getDecoder().decode(fields[2])
        require(encoder.encodeToString(salt) == fields[1] && encoder.encodeToString(hash) == fields[2]) { "Unreadable local lock." }
        return MessageDigest.isEqual(hash, derive(password, salt))
    }
}
