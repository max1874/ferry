package com.max1874.ferry

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

data class DevicesPanel(val items: List<FerryDevice>? = null, val loading: Boolean = false, val error: String? = null,
    val listedAt: Long = 0L)

/** Relative ages use the server's clock and tick only while this screen is resumed. */
@Composable
internal fun DevicesScreen(state: FerryUiState, model: FerryViewModel) {
    val panel = state.devices ?: return
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var ticks = 0
            while (true) {
                delay(1_000)
                now = SystemClock.elapsedRealtime()
                if (++ticks % 10 == 0) model.refreshDevices(quiet = true)
            }
        }
    }
    Dialog(onDismissRequest = model::closeDevices,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
            securePolicy = if (state.lockConfigured) SecureFlagPolicy.SecureOn else SecureFlagPolicy.SecureOff)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(model::closeDevices) { Text("Back") }
                    Text("Devices", Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
                    TextButton({ model.refreshDevices() }, enabled = !panel.loading) { Text("Refresh") }
                }
                Text("Last seen is the latest activity recorded by this server. It does not indicate whether a device is online.")
                if (panel.loading) Text("Loading devices…")
                panel.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (panel.items?.isEmpty() == true) Text("No devices returned by the server.")
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                    items(panel.items.orEmpty(), key = { it.id }) { device ->
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(device.displayName?.let { "$it · ${device.name}" } ?: device.name, style = MaterialTheme.typography.titleMedium)
                            Text(if (device.id == state.currentDevice?.id) "This device" else device.kind.wire,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                            Text("Joined ${deviceDateTime(device.createdAt)}", style = MaterialTheme.typography.bodySmall)
                            if (device.id != state.currentDevice?.id) presenceText(device.lastSeen, (now - panel.listedAt).coerceAtLeast(0L))?.let {
                                Text(it, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun presenceText(lastSeen: LastSeen?, elapsed: Long): String? = when (lastSeen) {
    null -> null
    LastSeen.Unrecorded -> "Not seen since the server update"
    is LastSeen.Ago -> "Last seen ${lastSeenText(lastSeen.millis + elapsed)}"
}

internal fun lastSeenText(millis: Long): String {
    val seconds = maxOf(0L, millis) / 1000
    if (seconds < 5) return "just now"
    val days = seconds / 86_400
    val (count, unit) = when {
        days >= 365 -> days / 365 to "year"
        days >= 30 -> minOf(11L, days / 30) to "month"
        days >= 1 -> days to "day"
        seconds >= 3_600 -> seconds / 3_600 to "hour"
        seconds >= 60 -> seconds / 60 to "minute"
        else -> seconds to "second"
    }
    return "$count $unit${if (count == 1L) "" else "s"} ago"
}

private fun deviceDateTime(timestamp: String): String = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM)
    .withZone(ZoneId.systemDefault()).format(Instant.parse(timestamp))
