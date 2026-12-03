package com.max1874.ferry

import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.ln
import kotlin.math.pow

/**
 * The server-wide maximum file size as people read and edit it. Web, iOS and Android share these rules:
 * binary units (1 KB = 1024 B), the server names the limit the same way in its 413 message.
 */
internal object FileLimitFormat {
    enum class SizeUnit(val label: String, val factor: Long) { B("B", 1), KB("KB", 1L shl 10), MB("MB", 1L shl 20), GB("GB", 1L shl 30) }

    private val units = SizeUnit.entries
    private val number = Regex("^[0-9]+(\\.[0-9]+)?$")
    private val maxLog = ln(FerryFileLimit.MAX_BYTES.toDouble())

    /** The largest unit with a value of at least 1, at most two decimals, trailing zeros trimmed: "1.46 KB", "512 MB". */
    fun formatLimit(bytes: Long): String {
        val unit = units.last { it == SizeUnit.B || bytes >= it.factor }
        val value = BigDecimal.valueOf(bytes).divide(BigDecimal.valueOf(unit.factor), 2, RoundingMode.HALF_UP).stripTrailingZeros()
        return "${value.toPlainString()} ${unit.label}"
    }

    /** The field's text and unit: the largest unit that divides [bytes] exactly, so no byte is lost by editing. */
    fun editable(bytes: Long): Pair<String, SizeUnit> {
        val unit = units.last { bytes % it.factor == 0L }
        return (bytes / unit.factor).toString() to unit
    }

    /** Bytes for a plain decimal [text] in [unit], or null when it is not one or falls outside 1 B…[FerryFileLimit.MAX_BYTES]. */
    fun parse(text: String, unit: SizeUnit): Long? {
        val trimmed = text.trim()
        if (trimmed.length > 32 || !number.matches(trimmed)) return null
        val bytes = BigDecimal(trimmed).multiply(BigDecimal.valueOf(unit.factor)).setScale(0, RoundingMode.HALF_UP)
        return bytes.takeIf { it >= BigDecimal.ONE && it <= BigDecimal.valueOf(FerryFileLimit.MAX_BYTES) }?.toLong()
    }

    /** The log slider: [fraction] 0…1 maps to 1 B…MAX, snapped to a whole number of the largest unit at or below it. */
    fun bytesAt(fraction: Double): Long {
        val raw = FerryFileLimit.MAX_BYTES.toDouble().pow(fraction.coerceIn(0.0, 1.0))
        val unit = units.last { it == SizeUnit.B || raw >= it.factor }
        return (Math.round(raw / unit.factor) * unit.factor).coerceIn(1L, FerryFileLimit.MAX_BYTES)
    }

    fun fractionFor(bytes: Long): Double = (ln(bytes.coerceIn(1L, FerryFileLimit.MAX_BYTES).toDouble()) / maxLog).coerceIn(0.0, 1.0)
}
