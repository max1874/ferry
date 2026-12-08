package com.max1874.ferry

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import java.net.URI
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/** The Web Devices page: the address other devices open, and the joined devices. No QR code:
 * Android has no system QR encoder and Ferry adds no dependency for one. */
@Composable
internal fun DevicesScreen(state: FerryUiState, model: FerryViewModel) {
    Dialog(onDismissRequest = model::closeDevices,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
            securePolicy = if (state.lockConfigured) SecureFlagPolicy.SecureOn else SecureFlagPolicy.SecureOff)) {
        Surface(Modifier.fillMaxSize().safeDrawingPadding(), color = MaterialTheme.colorScheme.background) {
            DevicesContent(state, model)
        }
    }
}

@Composable
private fun DevicesContent(state: FerryUiState, model: FerryViewModel) {
    val panel = state.devices ?: return
    BackHandler(onBack = model::closeDevices)
    // Opening and every return to the screen read the list again.
    LifecycleResumeEffect(Unit) {
        model.refreshDevices()
        onPauseOrDispose { }
    }
    // While shown: last-seen times tick every second, and the list is read again every ten so a device in use
    // doesn't look idle.
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var ticks = 0
            while (true) {
                delay(1_000); now = SystemClock.elapsedRealtime()
                if (++ticks % 10 == 0) model.refreshDevices(quiet = true)
            }
        }
    }
    panel.confirm?.let { target ->
        AlertDialog(onDismissRequest = model::cancelRevokeDevice, title = { Text("Revoke “${target.name}”?") },
            text = { Text("It will be disconnected from this server and must join again to use Ferry. API tokens it issued will stop working.") },
            confirmButton = { TextButton(model::confirmRevokeDevice, enabled = !panel.busy) { Text("Revoke device", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(model::cancelRevokeDevice) { Text("Cancel") } })
    }
    val context = LocalContext.current
    // Feedback for the last Copy or Share tap: text, and whether it failed.
    var connectNote by remember(panel.address) { mutableStateOf<Pair<String, Boolean>?>(null) }
    Column(Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Devices", Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
            TextButton(model::closeDevices) { Text("Back to timeline") }
        }
        state.currentDevice?.let {
            Text("Current device: ${it.name}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(top = 12.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Connect another device", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                    Text("Open this address in a browser on your phone or another computer. That device must be on the same private network; no app is needed.")
                    OutlinedTextField(panel.address, {}, readOnly = true, singleLine = true, label = { Text("Ferry server address") },
                        modifier = Modifier.fillMaxWidth())
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton({
                            connectNote = if (copyAddress(context, panel.address)) "Address copied." to false
                                else "Copy failed. Select the address and copy it yourself." to true
                        }) { Text("Copy") }
                        OutlinedButton({
                            connectNote = if (shareAddress(context, panel.address)) null else "No app can share the address." to true
                        }) { Text("Share") }
                    }
                    connectNote?.let { (note, failed) ->
                        Text(note, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall,
                            color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (isLocalOnlyAddress(panel.address)) Text("This app uses an address only this device can reach. Connect to Ferry through the server’s " +
                        "LAN IP, such as http://192.168.1.20:42817, then connect other devices from there.", style = MaterialTheme.typography.bodySmall)
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Connected devices", Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                    if (panel.error != null || panel.refreshError != null) TextButton({ model.refreshDevices() }, enabled = !panel.busy) { Text("Refresh list") }
                }
                val devices = panel.devices
                if (devices == null && panel.loading) Text("Loading devices…")
                devices?.forEach { device -> DeviceRow(device, mine = device.id == state.currentDevice?.id, panel, model,
                    elapsed = (now - panel.listedAt).coerceAtLeast(0L)) }
                (panel.error ?: panel.refreshError)?.let { Box(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) { ErrorText(it) } }
            }
        }
    }
}

@Composable
private fun DeviceRow(device: FerryDevice, mine: Boolean, panel: DevicesPanel, model: FerryViewModel, elapsed: Long) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(Modifier.size(40.dp), shape = CircleShape, color = MaterialTheme.colorScheme.surfaceVariant) {
            Box(contentAlignment = Alignment.Center) { DeviceIcon(device.kind, MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        Column(Modifier.weight(1f)) {
            Text(buildAnnotatedString {
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(device.name) }
                device.displayName?.let { append(" · $it") }
            }, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val presence = presenceText(device.lastSeen, elapsed)
            Text(if (mine) "This device" else "Connected ${joinedDate(device.createdAt)}" + (presence?.let { " · $it" } ?: ""),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        // The current device is never offered: revoking it would end this session, and the server refuses it.
        if (!mine) TextButton({ model.requestRevokeDevice(device) }, enabled = !panel.busy,
            modifier = Modifier.semantics { contentDescription = "Revoke ${device.name}" }) {
            Text(if (panel.revoking == device.id) "Revoking…" else "Revoke", color = if (panel.busy) Color.Unspecified else MaterialTheme.colorScheme.error)
        }
    }
}

/** Null when the server doesn't report presence; [elapsed] is the time since the list arrived. */
internal fun presenceText(lastSeen: LastSeen?, elapsed: Long): String? = when (lastSeen) {
    null -> null
    LastSeen.Unrecorded -> "Not seen since the server update"
    is LastSeen.Ago -> "Last seen ${lastSeenText(lastSeen.millis + elapsed)}"
}

/** Seconds, minutes, hours, days, months (30 days) or years (365 days); under five seconds is "just now",
 * since an open device polls every couple of seconds. The same wording as the Web and iOS apps. */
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

private fun joinedDate(createdAt: String): String =
    DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withZone(ZoneId.systemDefault()).format(Instant.parse(createdAt))

/** Only on the user's Copy tap. The address carries no password or token. */
private fun copyAddress(context: Context, address: String): Boolean {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return false
    clipboard.setPrimaryClip(ClipData.newPlainText("Ferry server address", address))
    return true
}

/** The system share sheet with the address as the only shared text. */
private fun shareAddress(context: Context, address: String): Boolean {
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, address)
    return try {
        context.startActivity(Intent.createChooser(send, "Share server address"))
        true
    } catch (_: ActivityNotFoundException) {
        false
    }
}

/** The Web page's loopback rule: such an address cannot join another device. */
internal fun isLocalOnlyAddress(origin: String): Boolean {
    val host = runCatching { URI(origin).host }.getOrNull()?.removePrefix("[")?.removeSuffix("]")?.lowercase(Locale.ROOT) ?: return false
    return host == "localhost" || host.endsWith(".localhost") || host.startsWith("127.") || host == "0.0.0.0" ||
        host == "::1" || host == "::" || host.startsWith("::ffff:7f") || host.startsWith("::ffff:127.")
}

/** The Devices screen. [devices] is null until the first list arrives. [confirm] is a revoke awaiting consent. */
data class DevicesPanel(
    val address: String,
    val devices: List<FerryDevice>? = null,
    /** [elapsedRealtime][android.os.SystemClock.elapsedRealtime] when [devices] arrived; last-seen ages grow from it. */
    val listedAt: Long = 0L,
    /** The last periodic read failed; [devices] may be out of date. */
    val refreshError: String? = null,
    val loading: Boolean = false,
    val revoking: String? = null,
    val confirm: FerryDevice? = null,
    val error: String? = null,
) {
    val busy: Boolean get() = loading || revoking != null
}
