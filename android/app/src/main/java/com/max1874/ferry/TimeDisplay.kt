package com.max1874.ferry

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.text.Normalizer
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/** One display zone for every screen and dialog. Wire dates and stored instants never use it. */
internal val LocalDisplayTimeZone = staticCompositionLocalOf<ZoneId> { ZoneId.systemDefault() }
internal val LocalSystemTimeZone = staticCompositionLocalOf<ZoneId> { ZoneId.systemDefault() }

/** Follow Android's own zone, including changes while Ferry is open or away. */
@Composable
internal fun rememberSystemTimeZone(): ZoneId {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var zone by remember { mutableStateOf(ZoneId.systemDefault()) }
    DisposableEffect(context, lifecycle) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_TIMEZONE_CHANGED) zone = ZoneId.systemDefault()
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) zone = ZoneId.systemDefault()
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(Intent.ACTION_TIMEZONE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        lifecycle.addObserver(observer)
        zone = ZoneId.systemDefault()
        onDispose {
            lifecycle.removeObserver(observer)
            context.unregisterReceiver(receiver)
        }
    }
    return zone
}

internal object FerryTimeZones {
    val available: List<String> by lazy { (ZoneId.getAvailableZoneIds() + "UTC").filter { it == "UTC" || '/' in it && !it.startsWith("SystemV/") }.sorted() }

    /** Preserve a saved IANA choice even when this Android version cannot resolve it yet. */
    fun validId(id: String): Boolean = id == "UTC" || id.length in 3..128 && '/' in id &&
        id.split('/').all { it.isNotEmpty() && it != "." && it != ".." } &&
        id.all { it.isLetterOrDigit() && it.code < 128 || it in "/_+-." }

    fun supported(id: String): Boolean = zone(id) != null
    fun zone(id: String): ZoneId? = if (validId(id)) runCatching { ZoneId.of(id) }.getOrNull() else null
    fun deviceDefault(): String = ZoneId.systemDefault().id.takeIf(::supported) ?: "UTC"
    fun effective(display: DisplayOptions, system: ZoneId = ZoneId.systemDefault()): ZoneId =
        if (display.customTimeZone) zone(display.deviceTimeZone) ?: system else system

    fun label(id: String): String = id.replace('_', ' ')
    fun searchKey(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFD)
        .replace(Regex("""\p{M}+"""), "").replace('_', ' ').lowercase(Locale.ROOT)
    fun matching(ids: List<String>, query: String): List<String> {
        val terms = searchKey(query).trim().split(Regex("""\s+""")).filter(String::isNotEmpty)
        return ids.filter { id -> terms.all { it in searchKey(id) } }
    }

    /** A supported saved alias remains selectable even when a catalogue or search omits it. */
    fun choices(selected: String, query: String, ids: List<String> = available): List<String> {
        val matches = matching(ids, query)
        return if (supported(selected) && selected !in matches) listOf(selected) + matches else matches
    }

    fun offset(id: String, now: Instant): String =
        zone(id)?.rules?.getOffset(now)?.id?.let { if (it == "Z") "UTC" else "UTC$it" } ?: "Unavailable on this device"
}

private val clockTime = DateTimeFormatter.ofPattern("HH:mm")
private val displayDate = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
private val displayDateTime = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)

internal fun formatTime(value: String, zone: ZoneId = ZoneId.systemDefault()): String = runCatching {
    clockTime.withZone(zone).format(Instant.parse(value))
}.getOrDefault("")

internal fun formatDisplayDate(value: String, zone: ZoneId): String = runCatching {
    displayDate.withZone(zone).format(Instant.parse(value))
}.getOrDefault("")

internal fun formatDisplayDateTime(value: String, zone: ZoneId): String = runCatching {
    formatDisplayDateTime(Instant.parse(value), zone)
}.getOrDefault("")

internal fun formatDisplayDateTime(value: Instant, zone: ZoneId): String = displayDateTime.withZone(zone).format(value)
