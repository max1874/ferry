package com.max1874.ferry

import java.io.File
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal const val MAX_COMPOSER_DRAFT_BYTES = 1024 * 1024

internal fun composerCredentialFingerprint(credential: String): String = MessageDigest.getInstance("SHA-256")
    .digest(credential.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

private data class DraftOwner(val device: String, val credentialFingerprint: String)

data class ComposerDraftScope(val origin: String, val device: String, val timeline: String)

/** Only composer text is durable. Queues, replies, edits and Agent submission state stay transient. */
interface ComposerDraftStore {
    fun read(scope: ComposerDraftScope): String?
    fun write(scope: ComposerDraftScope, text: String)
    fun activate(origin: String, device: String, credentialFingerprint: String)
    fun hasDrafts(origin: String, device: String? = null, credentialFingerprint: String? = null): Boolean
    /** Without a known device, retire only the identity authenticated with this exact credential. */
    fun retire(origin: String, device: String? = null, credentialFingerprint: String? = null)
}

private fun draftBytes(text: String): ByteArray {
    require(text.length <= MAX_COMPOSER_DRAFT_BYTES) { "Drafts up to 1 MiB can be saved on this device." }
    val encoded = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(text))
    require(encoded.remaining() <= MAX_COMPOSER_DRAFT_BYTES) { "Drafts up to 1 MiB can be saved on this device." }
    return ByteArray(encoded.remaining()).also { encoded.get(it) }
}

internal class MemoryComposerDraftStore : ComposerDraftStore {
    private val values = mutableMapOf<ComposerDraftScope, String>()
    private val owners = mutableMapOf<String, DraftOwner>()
    override fun read(scope: ComposerDraftScope) = values[scope]
    override fun write(scope: ComposerDraftScope, text: String) {
        draftBytes(text)
        if (text.isEmpty()) values.remove(scope) else values[scope] = text
    }
    override fun activate(origin: String, device: String, credentialFingerprint: String) {
        owners[origin] = DraftOwner(device, credentialFingerprint)
    }
    override fun hasDrafts(origin: String, device: String?, credentialFingerprint: String?): Boolean {
        val owner = device ?: owners[origin]?.takeIf { credentialFingerprint != null && it.credentialFingerprint == credentialFingerprint }?.device ?: return false
        return values.any { (scope, text) -> scope.origin == origin && scope.device == owner && text.isNotEmpty() }
    }
    override fun retire(origin: String, device: String?, credentialFingerprint: String?) {
        val active = owners[origin]
        val owner = device ?: active?.takeIf { credentialFingerprint != null && it.credentialFingerprint == credentialFingerprint }?.device ?: return
        values.keys.removeAll { it.origin == origin && it.device == owner }
        if (active?.device == owner) owners.remove(origin)
    }
}

/** Private, excluded from Android backup. The opening password remains an interface gate, not encryption. */
internal class FileComposerDraftStore(directory: File) : ComposerDraftStore {
    private val root = File(directory, "composer-drafts").toPath()
    private fun hash(value: String) = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    private fun originPath(origin: String) = root.resolve(hash(origin))
    private fun devicePath(origin: String, device: String) = originPath(origin).resolve(hash(device))
    private fun textPath(scope: ComposerDraftScope) = devicePath(scope.origin, scope.device).resolve(hash(scope.timeline) + ".txt")

    override fun read(scope: ComposerDraftScope): String? = readBounded(textPath(scope), MAX_COMPOSER_DRAFT_BYTES)

    override fun write(scope: ComposerDraftScope, text: String) {
        val bytes = draftBytes(text)
        val path = textPath(scope)
        if (text.isEmpty()) Files.deleteIfExists(path) else replace(path, bytes)
    }

    override fun activate(origin: String, device: String, credentialFingerprint: String) {
        require(device.matches(Regex("[0-9a-f]{32}")) && credentialFingerprint.matches(Regex("[0-9a-f]{64}")))
        val path = originPath(origin).resolve("active-device")
        val record = "v1\n$device\n$credentialFingerprint"
        if (readBounded(path, 256) != record) replace(path, record.toByteArray(Charsets.UTF_8))
    }

    override fun hasDrafts(origin: String, device: String?, credentialFingerprint: String?): Boolean {
        val owner = device ?: savedOwner(originPath(origin).resolve("active-device"))
            ?.takeIf { credentialFingerprint != null && it.credentialFingerprint == credentialFingerprint }?.device ?: return false
        return try {
            Files.newDirectoryStream(devicePath(origin, owner), "*.txt").use { files -> files.any { Files.size(it) > 0 } }
        } catch (_: NoSuchFileException) { false }
    }

    private fun savedOwner(path: Path): DraftOwner? {
        val fields = readBounded(path, 256)?.split('\n')
        return fields?.takeIf { it.size == 3 && it[0] == "v1" && it[1].matches(Regex("[0-9a-f]{32}")) && it[2].matches(Regex("[0-9a-f]{64}")) }
            ?.let { DraftOwner(it[1], it[2]) }
    }

    override fun retire(origin: String, device: String?, credentialFingerprint: String?) {
        val active = originPath(origin).resolve("active-device")
        val saved = savedOwner(active)
        val owner = device ?: saved?.takeIf { credentialFingerprint != null && it.credentialFingerprint == credentialFingerprint }?.device ?: return
        val directory = devicePath(origin, owner)
        if (Files.exists(directory)) {
            Files.newDirectoryStream(directory).use { files -> files.forEach { Files.delete(it) } }
            Files.delete(directory)
        }
        if (saved?.device == owner) Files.deleteIfExists(active)
    }

    private fun readBounded(path: Path, limit: Int): String? = try {
        Files.newInputStream(path).use { input ->
            val bytes = ByteArray(limit + 1)
            var count = 0
            while (count < bytes.size) {
                val read = input.read(bytes, count, bytes.size - count)
                if (read < 0) break
                count += read
            }
            require(count <= limit) { "The saved draft exceeds the local storage limit." }
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes, 0, count)).toString()
        }
    } catch (_: NoSuchFileException) { null }

    private fun replace(path: Path, bytes: ByteArray) {
        Files.createDirectories(path.parent)
        val pending = Files.createTempFile(path.parent, "draft-", ".tmp")
        try {
            pending.toFile().outputStream().use { it.write(bytes); it.fd.sync() }
            Files.move(pending, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { Files.deleteIfExists(pending) }
    }
}
