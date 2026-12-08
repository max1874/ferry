package com.max1874.ferry

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun DeviceSettings(state: FerryUiState, model: FerryViewModel, onPickPhoto: () -> Unit) {
    val display = state.display
    var alias by remember(display.alias) { mutableStateOf(display.alias) }
    var imageLimitDraft by remember(state.serverAddress, state.currentDevice?.id, state.maxImageBytes, state.imageLimit.loaded) {
        mutableStateOf<Long?>(null)
    }
    SettingsGroup("Profile & appearance") {
        SettingsSectionTitle("Local profile", "This device")
        Text("The name and photo are shown to the other devices on this server. Device names stay as they are.", style = MaterialTheme.typography.bodySmall)
        if (state.currentDevice != null && !state.features.senderNames && !state.features.senderPhotos) {
            Text("Profile sharing is unavailable on this server. Your name and photo are saved only on this device.", style = MaterialTheme.typography.bodySmall)
        } else if (state.currentDevice != null && !state.features.senderNames) {
            Text("Name sharing is unavailable on this server. Your name is saved only on this device.", style = MaterialTheme.typography.bodySmall)
        } else if (state.currentDevice != null && !state.features.senderPhotos) {
            Text("Photo sharing is unavailable on this server. Your photo is saved only on this device.", style = MaterialTheme.typography.bodySmall)
        }
        LocalProfileAvatar(display.photo, 96.dp)
        OutlinedTextField(alias, { alias = it }, label = { Text("Display name") }, singleLine = true,
            placeholder = { Text(state.currentDevice?.name ?: "FerryDrop") },
            isError = !validProfileName(alias.trim()), modifier = Modifier.fillMaxWidth())
        if (!validProfileName(alias.trim())) Text("Use at most 64 UTF-8 bytes without control characters.", color = MaterialTheme.colorScheme.error)
        TextButton(onClick = { model.updateDisplay(display.copy(alias = alias.trim(), aliasConfigured = true)) },
            enabled = validProfileName(alias.trim()) && (alias.trim() != display.alias || !display.aliasConfigured)) { Text("Save name") }
        Text("Leave the name empty to use the joined device name.", style = MaterialTheme.typography.bodySmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onPickPhoto, enabled = !state.photoBusy) { Text(if (state.photoBusy) "Preparing…" else "Choose photo") }
            if (display.photo != null || state.currentDevice?.photo != null) OutlinedButton(onClick = model::removeHeaderPhoto) { Text("Remove photo") }
        }
        Text("A raster photo under 8 MiB. A small copy is kept on this device and shared with this server.", style = MaterialTheme.typography.bodySmall)
        if (state.profileBusy) Text("Updating shared profile…")
        if (state.profileError != null) {
            Text(state.profileError, color = MaterialTheme.colorScheme.error)
            TextButton(onClick = model::retryProfile) { Text("Retry profile") }
        }
        HorizontalDivider()
        SettingsSectionTitle("Appearance", "This device")
        SettingsChoice("Theme", display.theme, ThemeChoice.entries) { model.updateDisplay(display.copy(theme = it)) }
        SettingsChoice("Message text size", display.size, MessageSize.entries) { model.updateDisplay(display.copy(size = it)) }
        SettingsChoice("Timeline spacing", display.spacing, Spacing.entries) { model.updateDisplay(display.copy(spacing = it)) }
        CheckOption("Show storage indicator", display.showStorageIndicator) { model.updateDisplay(display.copy(showStorageIndicator = it)) }
        SettingsChoice("Indicator style", display.storageStyle, StorageStyle.entries, enabled = display.showStorageIndicator, labelFor = { it.label }) {
            model.updateDisplay(display.copy(storageStyle = it))
        }
        Text("Interface language: English", style = MaterialTheme.typography.bodySmall)
        AppearancePreview(display)
    }
    SettingsGroup("Timeline & sending") {
        SettingsSectionTitle("Timeline content", "This device · All timelines")
        CheckOption("Group files sent together", display.groupFiles) { model.updateDisplay(display.copy(groupFiles = it)) }
        SettingsChoice("Inline images", display.automaticImages, listOf(true, false),
            labelFor = { if (it) "Preview automatically" else "Tap to preview" }) {
            model.updateDisplay(display.copy(automaticImages = it))
        }
        var previewLimits by remember { mutableStateOf(false) }
        TextButton({ previewLimits = !previewLimits }) { Text("Preview limits & privacy") }
        if (previewLimits) Text("Photos sent as images can preview up to 64 MiB; older photos keep the 8 MiB preview limit. Photos sent as files remain downloads. With link previews on for this server, it fetches website previews and video titles. Video thumbnails load from i.ytimg.com, sharing this device’s network address and video ID.",
            style = MaterialTheme.typography.bodySmall)
        // Link previews themselves are a server setting (LinkPreviewSettings); thumbnails are this device's own request.
        if (display.linkCards) {
            CheckOption("Load YouTube thumbnails on this device", display.automaticYouTubeThumbnails) {
                model.updateDisplay(display.copy(automaticYouTubeThumbnails = it))
            }
            Text("Thumbnails load from i.ytimg.com, which receives this device's network address and the video ID.", style = MaterialTheme.typography.bodySmall)
        }
        TimelineContentPreview(display, imageLimitDraft ?: if (state.features.imageLimit) state.maxImageBytes else FerryFile.LEGACY_INLINE_IMAGE_BYTES)
        Text("The example uses 2 MiB and 24 MiB photos. Change Maximum image size below to preview future sends.", style = MaterialTheme.typography.bodySmall)
        HorizontalDivider()
        SettingsSectionTitle("Timeline features", "This device · All timelines")
        Text("Off hides a feature on this device only. Nothing changes on the server.", style = MaterialTheme.typography.bodySmall)
        CheckOption("Favorites", display.favorites) { model.updateDisplay(display.copy(favorites = it)) }
        Text("Off hides stars and the Favorites screen here. Other devices still see your stars.", style = MaterialTheme.typography.bodySmall)
        CheckOption("Tags", display.tags) { model.updateDisplay(display.copy(tags = it)) }
        Text("Off hides tag pills, Tags menus, the Tags screen and the tag filter here. Tags stay on the server.", style = MaterialTheme.typography.bodySmall)
        CheckOption("Inline audio and video", display.inlineMedia) { model.updateDisplay(display.copy(inlineMedia = it)) }
        Text("Off shows audio and video as plain files to save, without a player.", style = MaterialTheme.typography.bodySmall)
        CheckOption("Play bar", display.playBar) { model.updateDisplay(display.copy(playBar = it)) }
        Text("Playback continues above every screen while you scroll or move around. Off: scrolling its message away or leaving the screen stops it.", style = MaterialTheme.typography.bodySmall)
        CheckOption("Compact media controls", display.compactMedia) { model.updateDisplay(display.copy(compactMedia = it)) }
        Text("Off puts Play in its own button under the file instead of a circle at the end of its bar.", style = MaterialTheme.typography.bodySmall)
        CheckOption("Expiring messages", display.expiringMessages) { model.updateDisplay(display.copy(expiringMessages = it)) }
        Text("Off hides the expiry timer, so new messages don’t expire. Badges stay on expiring messages: the server still deletes them.", style = MaterialTheme.typography.bodySmall)
        CheckOption("Auto-cleanup", display.autoCleanup) { model.updateDisplay(display.copy(autoCleanup = it)); if (!it) model.closeAutoCleanup() }
        Text("Off hides Auto-cleanup in ⋮ and beside the timeline name. Auto-cleanup set on the server keeps running.", style = MaterialTheme.typography.bodySmall)
        HorizontalDivider()
        SettingsSectionTitle("Notifications", "This device")
        NotificationSettings(state, model)
        HorizontalDivider()
        SettingsSectionTitle("Writing and sending", "This device · All timelines")
        CheckOption("Offer .txt for long pasted text", display.offerTextFile) { model.updateDisplay(display.copy(offerTextFile = it)) }
        if (display.offerTextFile) SettingsChoice("Pasted text over 64 KiB", display.paste, PasteChoice.entries,
            labelFor = { if (it == PasteChoice.Ask) "Ask before queuing a .txt" else "Queue a .txt directly" }) {
            model.updateDisplay(display.copy(paste = it))
        }
        Text("Pasting never sends. Choosing a file keeps the existing draft.", style = MaterialTheme.typography.bodySmall)
        HorizontalDivider()
        FileLimitSettings(state, model)
        HorizontalDivider()
        ImageLimitSettings(state, model, imageLimitDraft) { imageLimitDraft = it }
        HorizontalDivider()
        LinkPreviewSettings(state, model)
    }
}

/** The switch stays unavailable until this opening has read a confirmed server value. */
data class LinkPreviewPanel(val loaded: Boolean = false, val busy: Boolean = false, val error: String? = null)

/** The server-wide switch, read again whenever Settings opens: another device may have changed it. */
@Composable
fun LinkPreviewSettings(state: FerryUiState, model: FerryViewModel) {
    val panel = state.linkPreviewPanel
    val editable = panel.loaded && !panel.busy && !state.locked
    var confirming by remember(state.serverAddress, state.currentDevice?.id) { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(editable) { if (!editable) confirming = false }
    if (confirming && editable) androidx.compose.material3.AlertDialog(onDismissRequest = { confirming = false },
        title = { Text("Turn on link previews for this server?") },
        text = { Text("Ferry Server will contact the sites that visible links point to, for links sent from any device on this server. Those sites can see the server’s network address and the requested path and query, and a one-time link, such as a sign-in or password-reset link, may be used up by the preview request. Your original messages stay unchanged.") },
        confirmButton = { TextButton({ confirming = false; model.linkPreviews(true) }) { Text("Turn on for every device") } },
        dismissButton = { TextButton({ confirming = false }) { Text("Cancel") } })
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingsSectionTitle("Link previews", "Server")
        Text("Applies to every device on this server. Off (the default) shows link addresses only.")
        if (state.currentDevice == null) Text("Connect to a server to manage link previews.")
        else {
            CheckOption("Show link previews", state.display.linkCards, enabled = editable) {
                if (it) confirming = true else model.linkPreviews(false)
            }
            if (panel.busy) Text(if (panel.loaded) "Saving server setting…" else "Checking server…")
            panel.error?.let {
                Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
            }
            if (!panel.loaded && !panel.busy || panel.error != null)
                TextButton({ model.linkPreviews() }, enabled = !panel.busy) { Text("Retry link preview status") }
        }
    }
}

@Composable
private fun CheckOption(label: String, selected: Boolean, enabled: Boolean = true, set: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(selected, enabled = enabled, role = Role.Checkbox, onValueChange = set),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Checkbox(selected, onCheckedChange = null, enabled = enabled)
        Text(label)
    }
}

@Composable
private fun AppearancePreview(display: DisplayOptions) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(12.dp)) {
            Text("Appearance preview", style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.height(8.dp))
            Text("The ferry leaves at noon.", fontSize = display.size.sp.sp, lineHeight = (display.size.sp + 7).sp)
            Spacer(Modifier.height(display.spacing.gap.dp))
            Surface(Modifier.align(Alignment.End), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceVariant) {
                Text("I’ll bring the map.", Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    fontSize = display.size.sp.sp, lineHeight = (display.size.sp + 7).sp)
            }
        }
    }
}

@Composable
internal fun <T> SettingsChoice(label: String, selected: T, choices: List<T>, enabled: Boolean = true,
    labelFor: (T) -> String = { it.toString() }, choose: (T) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Box {
            OutlinedButton(onClick = { menu = true }, enabled = enabled) { Text(labelFor(selected)) }
            DropdownMenu(menu && enabled, { menu = false }) {
                choices.forEach { value -> DropdownMenuItem({ Text(labelFor(value)) }, { menu = false; choose(value) }) }
            }
        }
    }
}

@Composable
private fun NotificationSettings(state: FerryUiState, model: FerryViewModel) {
    val panel by model.notificationPanel.collectAsStateWithLifecycle()
    val prefs = panel.prefs
    val set = model::updateNotifications
    val hint = MaterialTheme.typography.bodySmall
    CheckOption("Agent replies", prefs.agentReplies) { set(prefs.copy(agentReplies = it)) }
    Text("Notify when the Agent replies and you aren’t viewing its timeline.", style = hint)
    CheckOption("New messages", prefs.newMessages) { set(prefs.copy(newMessages = it)) }
    Text("Notify for messages from your other devices.", style = hint)
    if (prefs.newMessages) Column(Modifier.fillMaxWidth().padding(start = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val scopes = listOf("All timelines", "Selected timelines")
        SettingsChoice("Timelines", scopes[prefs.timelines.ordinal], scopes) { set(prefs.copy(timelines = NotifyScope.entries[scopes.indexOf(it)])) }
        if (prefs.timelines == NotifyScope.Selected) {
            val catalog = state.timelines.ifEmpty { listOf(TimelineInfo(ServerEndpoint.DEFAULT_TIMELINE, "Default")) }
            for (timeline in catalog) {
                CheckOption(if (timeline.protected) "${timeline.name} · Managed" else timeline.name,
                    timeline.id in prefs.selected && !prefs.isMuted(timeline.id, state.serverAddress)) { on ->
                    set(prefs.copy(selected = if (on) prefs.selected + timeline.id else prefs.selected - timeline.id,
                        muted = if (on) prefs.muted - "${state.serverAddress}|${timeline.id}" else prefs.muted))
                }
            }
        }
        val kinds = listOf("Messages and files", "Files only")
        SettingsChoice("Notify for", kinds[if (prefs.filesOnly) 1 else 0], kinds) { set(prefs.copy(filesOnly = it == kinds[1])) }
    }
    CheckOption("Show message preview", prefs.showPreview) { set(prefs.copy(showPreview = it)) }
    if (prefs.showPreview && state.lockConfigured) Text("Previews stay hidden while the local app lock is set.", style = hint)
    Text("In the background Android checks about every 15 minutes.", style = hint)
    if (panel.blocked) Text("Notifications are blocked. Allow them in Android settings.",
        Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
}
