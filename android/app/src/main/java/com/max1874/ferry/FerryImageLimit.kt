package com.max1874.ferry

import java.math.BigDecimal
import java.math.RoundingMode

/** Server image presentation policy; file transfers and profile photos keep their own limits. */
object FerryImageLimit {
    const val MIB = 1L shl 20
    const val MIN_BYTES = MIB
    const val DEFAULT_BYTES = 16L * MIB
    const val MAX_BYTES = 64L * MIB
    fun valid(value: Long): Boolean = value in MIN_BYTES..MAX_BYTES
    fun label(value: Long): String = BigDecimal.valueOf(value).divide(BigDecimal.valueOf(MIB), 2, RoundingMode.HALF_UP)
        .stripTrailingZeros().toPlainString() + " MiB"
}

enum class FilePresentation { Image, File }

internal fun photosAsFilesNotice(count: Int): String? = if (count == 0) null else
    (if (count == 1) "1 photo sent as a file." else "$count photos sent as files.") +
        " Increase Maximum image size in Settings → Timeline & sending to keep photos as images."
