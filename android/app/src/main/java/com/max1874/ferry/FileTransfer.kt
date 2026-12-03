package com.max1874.ferry

import java.io.InputStream
import java.io.OutputStream
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ensureActive

internal fun fileTooLargeMessage(name: String?, limit: Long) = (if (name.isNullOrBlank()) "This file" else "“$name”") +
    " is too large. The limit on this server is ${FileLimitFormat.formatLimit(limit)} per file."

/** [limit] is the server's maximum file size as this device last read it; the server still enforces its own. */
internal fun checkUploadSize(bytes: Long?, limit: Long, name: String? = null) {
    if (bytes != null && bytes !in 0..limit) {
        throw FerryApiException(413, "payload_too_large", fileTooLargeMessage(name, limit))
    }
}

/** Same byte boundary when spooling a drop and when writing a multipart file part. */
internal fun InputStream.copyUploadTo(output: OutputStream, declared: Long?, limit: Long, name: String?, context: CoroutineContext,
                                      onProgress: (Long) -> Unit = {}): Long {
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        context.ensureActive()
        val count = read(buffer)
        if (count < 0) break
        total += count
        checkUploadSize(total, limit, name)
        require(declared == null || total <= declared) { "The file’s size changed. Select it again." }
        output.write(buffer, 0, count)
        onProgress(total)
    }
    require(declared == null || total == declared) { "The file’s size changed. Select it again." }
    return total
}
