package com.max1874.ferry

import java.io.Closeable
import java.io.File
import java.io.DataInputStream
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.InputStream
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

/** The same capture ticket stays pending while an accepted original is copied into the queue. */
data class PendingCamera(val ticket: String, val preparing: Boolean = false)

internal enum class CameraKind(val label: String, val suffix: String) { Photo("Photo", "jpg"), Video("Video", "mp4") }

// The manifest exposes only this directory, never the cache root or queued snapshots.
internal class CameraFiles(private val cache: File) {
    private val directory = File(cache, "camera-output")

    fun create(kind: CameraKind, revoke: (File) -> Unit): CameraShot {
        Files.createDirectories(directory.toPath())
        val ticket = UUID.randomUUID().toString()
        val file = File(directory, "$ticket.${kind.suffix}")
        synchronized(live) {
            Files.createFile(file.toPath())
            live.add(file.name)
        }
        return CameraShot(ticket, kind, file, cache, revoke)
    }

    fun cleanOrphans(revoke: (File) -> Unit) {
        if (!directory.isDirectory) return
        Files.newDirectoryStream(directory.toPath()).use { entries ->
            for (path in entries) {
                val name = path.fileName.toString()
                if (outputName.matches(name) && synchronized(live) { name !in live }) {
                    revoke(path.toFile())
                    Files.deleteIfExists(path)
                }
            }
        }
    }

    companion object {
        // One process owns the provider and all activities. After death the set starts empty.
        // Serialize provider opens with retirement so a late open("w") cannot recreate a path.
        private val live = mutableSetOf<String>()
        private val outputName = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.(?:jpg|mp4)")

        fun retire(file: File) = synchronized(live) { live.remove(file.name) }
        fun <T> openLive(name: String?, open: () -> T): T = synchronized(live) {
            if (name !in live) throw FileNotFoundException("This camera output has expired.")
            open()
        }
    }
}

internal class CameraShot(val ticket: String, private val kind: CameraKind, val file: File,
                          private val cache: File, private val revoke: (File) -> Unit) : Closeable {
    override fun close() {
        CameraFiles.retire(file)
        try { revoke(file) } finally { Files.deleteIfExists(file.toPath()) }
    }

    // Revoke and unlink immediately on result, even behind the opening lock. An outstanding
    // camera FD can still write the old inode; never give that inode to the send/retry queue.
    fun detach(): FileInputStream {
        val input = try { file.inputStream() } catch (e: Exception) { close(); throw e }
        try { close(); return input } catch (e: Exception) { input.close(); throw e }
    }

    suspend fun snapshot(input: FileInputStream, limit: Long): SelectedContent {
        val size = input.channel.size()
        require(size > 0) { "The camera returned no ${kind.label.lowercase()}. Nothing was queued." }
        val staged = SelectedContent("", kind.label, "application/octet-stream", size).diskSnapshot(cache, limit) { input }
        try {
            val (suffix, type) = staged.droppedFile!!.open().use { format(it, size) }
            val time = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH-mm-ss"))
            return staged.copy(name = "${kind.label} $time.$suffix", mediaType = type)
        } catch (e: Throwable) { staged.droppedFile!!.close(); throw e }
    }

    // Read the snapshot, not the extension we suggested to the camera. Recognize containers,
    // not codecs; don't label arbitrary ftyp boxes (e.g. HEIC) as MP4 video.
    private fun format(input: InputStream, size: Long): Pair<String, String> {
        val b = ByteArray(16)
        val n = minOf(size, b.size.toLong()).toInt()
        DataInputStream(input).readFully(b, 0, n)
        if (kind == CameraKind.Photo) {
            if (n >= 3 && b[0] == (-1).toByte() && b[1] == 0xd8.toByte() && b[2] == (-1).toByte()) return "jpg" to "image/jpeg"
            if (n >= 8 && b.copyOf(8).contentEquals(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10))) return "png" to "image/png"
        }
        if (n == 16 && String(b, 4, 4, Charsets.US_ASCII) == "ftyp" && java.nio.ByteBuffer.wrap(b).int.toLong() in 16..size) {
            val brand = String(b, 8, 4, Charsets.US_ASCII)
            if (kind == CameraKind.Photo) {
                when (brand) {
                    "heic", "heix" -> return "heic" to "image/heic"
                    "mif1" -> return "heif" to "image/heif"
                    "avif" -> return "avif" to "image/avif"
                }
            } else {
                if (brand in setOf("mp41", "mp42", "isom", "avc1", "M4V ", "MSNV") ||
                    (brand.startsWith("iso") && brand.last() in '2'..'9')) return "mp4" to "video/mp4"
                if (brand.startsWith("3gp") && brand.last().isDigit()) return "3gp" to "video/3gpp"
                if (brand == "qt  ") return "mov" to "video/quicktime"
            }
        }
        throw IllegalArgumentException("Unrecognized ${kind.label.lowercase()} format. Nothing was queued.")
    }
}
