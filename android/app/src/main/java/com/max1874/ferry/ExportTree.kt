package com.max1874.ferry

import java.io.InputStream
import java.io.OutputStream

// Handles are opaque. A display name is never used as a URI or a document ID.
internal data class ExportNode(val name: String, val handle: String, val directory: Boolean, val size: Long?)

internal interface ExportTree {
    val parent: String
    suspend fun children(parent: String): List<ExportNode>
    suspend fun create(parent: String, name: String, directory: Boolean): String
    suspend fun rename(handle: String, name: String): String
    suspend fun remove(handle: String)
    suspend fun read(handle: String, block: suspend (InputStream) -> Unit)
    suspend fun write(handle: String, block: suspend (OutputStream) -> Unit)
}

internal class ExportIndex(nodes: List<ExportNode>) {
    private val byName = nodes.groupBy { it.name.lowercase() }
    private val handles = nodes.groupingBy { it.handle }.eachCount()

    fun named(name: String): ExportNode? {
        val candidates = byName[name.lowercase()] ?: return null
        val doc = candidates.singleOrNull() ?: conflict(name)
        if (doc.name != name || handles[doc.handle] != 1) conflict(name)
        return doc
    }
}

internal fun List<ExportNode>.named(name: String): ExportNode? {
    val same = filter { it.name.equals(name, ignoreCase = true) }
    if (same.isEmpty()) return null
    val doc = same.singleOrNull()?.takeIf { it.name == name } ?: conflict(name)
    if (count { it.handle == doc.handle } != 1) conflict(name)
    return doc
}

internal fun conflict(name: String): Nothing = throw IllegalStateException(
    "Conflict at $name. Move the conflicting item aside or choose a different parent folder, then retry.",
)

internal suspend fun ExportTree.createExact(parent: String, name: String, directory: Boolean): ExportNode {
    val before = children(parent)
    if (before.named(name) != null) conflict(name)
    val handle = create(parent, name, directory)
    val actual = children(parent).named(name)
    if (actual == null || actual.handle != handle || actual.directory != directory || handle == parent || before.any { it.handle == handle }) {
        throw IllegalStateException("The provider did not create the exact name $name. Choose a local folder that supports exact names and dotfiles.")
    }
    return actual
}
