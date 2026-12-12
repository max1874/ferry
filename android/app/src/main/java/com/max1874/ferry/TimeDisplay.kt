package com.max1874.ferry

import androidx.compose.runtime.staticCompositionLocalOf
import java.text.Normalizer
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/** One display zone for every screen and dialog. Wire dates and stored instants never use it. */
internal val LocalDisplayTimeZone = staticCompositionLocalOf<ZoneId> { ZoneOffset.UTC }

internal object FerryTimeZones {
    val available: List<String> by lazy { (ZoneId.getAvailableZoneIds() + "UTC").filter { it == "UTC" || '/' in it && !it.startsWith("SystemV/") }.sorted() }

    fun supported(id: String): Boolean = id in available
    fun zone(id: String): ZoneId? = if (supported(id)) runCatching { ZoneId.of(id) }.getOrNull() else null
    fun deviceDefault(): String = ZoneId.systemDefault().id.takeIf(::supported) ?: "UTC"
    fun effective(server: String, display: DisplayOptions): ZoneId =
        zone(if (display.customTimeZone) display.deviceTimeZone else server) ?: ZoneOffset.UTC

    fun label(id: String): String = id.replace('_', ' ')
    fun searchKey(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFD)
        .replace(Regex("""\p{M}+"""), "").replace('_', ' ').lowercase(Locale.ROOT)
    fun matching(ids: List<String>, query: String): List<String> {
        val terms = searchKey(query).trim().split(Regex("""\s+""")).filter(String::isNotEmpty)
        return ids.filter { id -> terms.all { it in searchKey(id) } }
    }

    fun offset(id: String, now: Instant): String =
        zone(id)?.rules?.getOffset(now)?.id?.let { if (it == "Z") "UTC" else "UTC$it" } ?: "Unavailable on this device"
}

private val clockTime = DateTimeFormatter.ofPattern("HH:mm")
private val displayDate = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
private val displayDateTime = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)

internal fun formatTime(value: String, zone: ZoneId = ZoneOffset.UTC): String = runCatching {
    clockTime.withZone(zone).format(Instant.parse(value))
}.getOrDefault("")

internal fun formatDisplayDate(value: String, zone: ZoneId): String = runCatching {
    displayDate.withZone(zone).format(Instant.parse(value))
}.getOrDefault("")

internal fun formatDisplayDateTime(value: String, zone: ZoneId): String = runCatching {
    formatDisplayDateTime(Instant.parse(value), zone)
}.getOrDefault("")

internal fun formatDisplayDateTime(value: Instant, zone: ZoneId): String = displayDateTime.withZone(zone).format(value)
