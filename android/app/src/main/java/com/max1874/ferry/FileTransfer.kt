package com.max1874.ferry

import java.io.InputStream
import java.io.OutputStream
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ensureActive

internal fun checkUploadSize(bytes: Long?) {
    if (bytes != null && bytes !in 0..FerryJson.MAX_FILE_BYTES) {
        throw FerryApiException(413, "payload_too_large", "Files must be ${FerryFileLimit.MAX_MIB} MiB or smaller.")
    }
}

/** Same byte boundary when spooling a drop and when writing a multipart file part. */
internal fun InputStream.copyUploadTo(output: OutputStream, declared: Long?, context: CoroutineContext, onProgress: (Long) -> Unit = {}): Long {
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        context.ensureActive()
        val count = read(buffer)
        if (count < 0) break
        total += count
        checkUploadSize(total)
        require(declared == null || total <= declared) { "The file’s size changed. Select it again." }
        output.write(buffer, 0, count)
        onProgress(total)
    }
    require(declared == null || total == declared) { "The file’s size changed. Select it again." }
    return total
}
