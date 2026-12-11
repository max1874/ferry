package com.max1874.ferry

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** The newest shared photo revision and display name read for one device. Every read carries the current values. */
data class SenderSeen(val photo: String? = null, val name: String? = null)

/** Every read row's sender profile replaces the device's earlier one, as the Web's note(). */
internal fun Map<String, SenderSeen>.note(rows: Collection<FerryMessage>): Map<String, SenderSeen> {
    var next = this
    for (row in rows) {
        val profile = row.profile ?: continue
        if (row.agent) continue
        val seen = SenderSeen(profile.photo, profile.displayName)
        if (next[profile.id] != seen) next = next + (profile.id to seen)
    }
    return next
}

/** What the first row of a run shows outside its bubble. */
data class SenderMark(val device: String?, val photo: String?, val name: String, val agent: Boolean, val mine: Boolean) {
    val initial: String get() = name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
    val photoKey: String? get() = if (device != null && photo != null) "$device:$photo" else null
}

/** One sender: the connector by name, a joined device by ID, else an older message by its stored name and kind. */
internal fun FerryMessage.senderKey(): String = when {
    agent -> "agent\n$senderName"
    profile != null -> "device\n${profile!!.id}"
    else -> "name\n$senderName\n${senderKind.wire}"
}

internal fun FerryMessage.senderMark(latest: Map<String, SenderSeen>): SenderMark {
    val device = if (agent) null else profile?.id
    val seen = device?.let { latest[it] ?: SenderSeen(profile?.photo, profile?.displayName) } ?: SenderSeen()
    return SenderMark(device, seen.photo, seen.name ?: senderName.ifBlank { "Unknown device" }, agent, isCurrentDevice)
}

private fun TimelineEntry.lead(): FerryMessage = when (this) {
    is TimelineEntry.Item -> message
    is TimelineEntry.Batch -> members.first()
}

/**
 * Chat timeline only: consecutive rows from one sender form a run, and the run's first row carries its mark.
 * Computed from the whole ordered list, so appends, history pages, recalls and regrouping all agree.
 * Returns entry key to mark for run starts only.
 */
internal fun senderRunStarts(rows: List<TimelineEntry>, latest: Map<String, SenderSeen>): Map<String, SenderMark> {
    val starts = HashMap<String, SenderMark>()
    var previous: String? = null
    for (row in rows) {
        val lead = row.lead()
        val key = lead.senderKey()
        if (key != previous) starts[row.key] = lead.senderMark(latest)
        previous = key
    }
    return starts
}

private val AVATAR = 28.dp
private val GUTTER = AVATAR + 8.dp

/** A chat row with its sender column: the photo outside the bubble (start for others, end for this device),
 * level with the name line above the run's first bubble. Later rows of the run keep the same inset. */
@Composable
internal fun SenderRunRow(mark: SenderMark?, mine: Boolean, state: FerryUiState, model: FerryViewModel, content: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!mine) Box(Modifier.width(AVATAR)) { mark?.let { SenderAvatar(it, state, model) } }
        Column(Modifier.weight(1f), horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
            mark?.let {
                Text(it.name, Modifier.height(AVATAR).wrapContentHeight(Alignment.CenterVertically).padding(horizontal = 4.dp)
                    .clearAndSetSemantics { }, // The row's metadata already reads the sender to assistive technology.
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            content()
        }
        if (mine) Box(Modifier.width(AVATAR)) { mark?.let { SenderAvatar(it, state, model) } }
    }
}

/** The fallback initial (or the robot for the Agent) stays until the photo decodes; a failure leaves it. */
@Composable
private fun SenderAvatar(mark: SenderMark, state: FerryUiState, model: FerryViewModel) {
    val key = mark.photoKey
    if (key != null) LaunchedEffect(key) { model.requestSenderPhoto(checkNotNull(mark.device), checkNotNull(mark.photo)) }
    val photo: Bitmap? = key?.let { state.senderPhotos[it] }
    var showingPhoto by remember(key) { mutableStateOf(false) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, key) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) showingPhoto = false }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(state.locked, photo) { if (state.locked || photo == null) showingPhoto = false }
    if (showingPhoto && photo != null && !state.locked) ProfilePhotoViewer(photo, mark.name) { showingPhoto = false }
    val action = if (photo != null) Modifier.clickable(enabled = !state.locked, role = Role.Button,
        onClickLabel = "View profile photo") { showingPhoto = true }.semantics { contentDescription = "View profile photo of ${mark.name}" }
    else Modifier.clearAndSetSemantics { }
    Box(Modifier.size(AVATAR).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer).then(action),
        contentAlignment = Alignment.Center) {
        when {
            photo != null -> Image(photo.asImageBitmap(), null, Modifier.size(AVATAR), contentScale = ContentScale.Crop)
            mark.agent -> StrokeIcon(robotIconPaths, MaterialTheme.colorScheme.onSecondaryContainer, size = 18.dp)
            else -> Text(mark.initial, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSecondaryContainer)
        }
    }
}

/** The Web's AGENT_ICON_PATHS: a small robot drawn like the other stroke icons. */
internal val robotIconPaths = listOf("M6 6a2 2 0 0 1 2-2h8a2 2 0 0 1 2 2v4a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2V6", "M12 2v2", "M9 12v9", "M15 12v9",
    "M5 16l4-2", "M15 14l4 2", "M9 18h6", "M10 8v.01", "M14 8v.01")
