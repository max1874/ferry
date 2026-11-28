package com.max1874.ferry

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect

@Composable
private fun Secret(label: String, value: String, modifier: Modifier = Modifier.fillMaxWidth(), configured: Boolean = false, set: (String) -> Unit) {
    // The fixed hint is never a field value.
    OutlinedTextField(value, set, modifier.then(if (configured) Modifier.semantics { contentDescription = label } else Modifier),
        label = if (configured) null else { { Text(label) } }, placeholder = if (configured) { { Text("********") } } else null, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        visualTransformation = PasswordVisualTransformation())
}

@Composable
internal fun OpeningScreen(state: FerryUiState, model: FerryViewModel) {
    var password by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.Center) {
        Text("Unlock FerryDrop", style = MaterialTheme.typography.headlineMedium)
        Text("Enter the local password for this device.")
        Secret("Local password", password) { password = it }
        state.lockError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Button(onClick = { model.unlock(password); password = "" }, enabled = !state.lockBusy && password.isNotEmpty()) {
            Text(if (state.lockBusy) "Checking…" else "Unlock")
        }
    }
}

@Composable
private fun Choice(label: String, selected: String, options: List<String>, enabled: Boolean = true, choose: (Int) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Box {
            OutlinedButton({ menu = true }, enabled = enabled) { Text(selected) }
            DropdownMenu(menu && enabled, { menu = false }) { options.forEachIndexed { i, name ->
                DropdownMenuItem({ Text(name) }, { menu = false; choose(i) })
            } }
        }
    }
}

@Composable
private fun CheckOption(label: String, selected: Boolean, set: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(selected, role = Role.Checkbox, onValueChange = set).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Checkbox(selected, onCheckedChange = null); Text(label)
    }
}

// null = editing a new value; a pending change holds the replacement only until proof or cancellation.
private sealed interface LocalProof {
    data object Remove : LocalProof
    class Change(val replacement: String) : LocalProof
}

@Composable
private fun LocalPasswordControl(configured: Boolean, busy: Boolean, change: (String, String?) -> Unit) {
    var input by remember { mutableStateOf("") }
    var proof by remember { mutableStateOf<LocalProof?>(null) }
    fun clear() { input = ""; proof = null }
    LifecycleResumeEffect(Unit) { onPauseOrDispose { clear() } }
    BackHandler(enabled = proof != null) { clear() }
    val label = if (proof == null) "New local password" else "Current local password"
    if (configured) Text(label, style = MaterialTheme.typography.labelLarge)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Secret(label, input, Modifier.weight(1f), configured) { input = it }
        if (proof != null) TextButton({ clear() }) { Text("Cancel") }
        else if (configured) TextButton({ input = ""; proof = LocalProof.Remove },
            Modifier.semantics { contentDescription = "Remove local opening password" }, enabled = !busy) { Text("Remove") }
    }
    val pending = proof
    TextButton({
        if (configured && pending == null) { proof = LocalProof.Change(input); input = "" }
        else {
            if (pending == null) change("", input) else change(input, (pending as? LocalProof.Change)?.replacement)
            clear()
        }
    }, enabled = !busy && input.isNotEmpty()) { Text(when (pending) {
        LocalProof.Remove -> "Confirm removal"
        is LocalProof.Change -> "Confirm change"
        null -> if (configured) "Change lock" else "Set lock"
    }) }
}

@Composable
private fun SharedPasswordControl(configured: Boolean, model: FerryViewModel) {
    var input by remember { mutableStateOf("") }
    var confirming by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) { onPauseOrDispose { input = ""; confirming = false } }
    if (configured) Text("New shared join password", style = MaterialTheme.typography.labelLarge)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Secret("New shared join password", input, Modifier.weight(1f), configured) { input = it }
        if (configured) TextButton({ input = ""; confirming = true }, Modifier.semantics { contentDescription = "Remove shared join password" }) { Text("Remove") }
    }
    TextButton({ model.setSharedPassword(input); input = "" }, enabled = input.isNotBlank()) { Text(if (configured) "Change join password" else "Set join password") }
    if (confirming) AlertDialog(onDismissRequest = { confirming = false }, title = { Text("Remove shared join password?") },
        text = { Text("New devices will be able to join this server without a password. This device’s local opening password will not change.") },
        confirmButton = { TextButton({ confirming = false; model.removeSharedPassword() }) { Text("Remove password") } },
        dismissButton = { TextButton({ confirming = false }) { Text("Cancel") } })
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
private fun AuthenticationSettings(state: FerryUiState, panel: AccessPanel, model: FerryViewModel) {
    Column(Modifier.fillMaxWidth().semantics { isTraversalGroup = true }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Authentication", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        Text("Local app lock", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        Text("${if (state.lockConfigured) "On" else "Off"} · Locks this app on each opening. This is not disk encryption or a server password.")
        key(state.serverAddress, state.currentDevice?.id, state.lockConfigured) {
            LocalPasswordControl(state.lockConfigured, state.lockBusy, model::changeLock)
        }
        if (state.lockBusy) Text("Checking…")
        state.lockError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        HorizontalDivider()
        Text("Shared access password", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        Text("This password controls new devices joining the server. It does not lock this app.")
        Text(state.serverAddress)
        if (state.currentDevice == null) Text("Connect to a server to manage access.") else {
            Text(when { panel.busy -> "Checking server…"; panel.required == null -> "Access setting unavailable"; panel.required -> "Join password enabled"; else -> "No join password" })
            panel.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            TextButton({ model.requestAccess() }, enabled = !panel.busy) { Text("Refresh access") }
            panel.required?.let { configured -> key(state.serverAddress, state.currentDevice.id, configured) {
                SharedPasswordControl(configured, model)
            } }
        }
    }
}

@Composable
internal fun SettingsScreen(state: FerryUiState, model: FerryViewModel, pickPhoto: () -> Unit) {
    val display = state.display; val panel = state.access ?: return
    LaunchedEffect(state.currentDevice?.id) {
        if (state.currentDevice != null && panel.required == null && !panel.busy && panel.error == null) model.requestAccess()
    }
    BackHandler(onBack = model::closeSettings)
    Column(Modifier.fillMaxSize().imePadding().padding(horizontal = 20.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Settings", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
            TextButton(model::closeSettings) { Text("Done") }
        }
        state.settingsMessage?.let { Text(it) }
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Local profile", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            LocalProfileAvatar(display.photo, 96.dp)
            Text("Your alias and photo stay on this device. Sent messages keep their device name.")
            var alias by remember(display.alias) { mutableStateOf(display.alias) }
            OutlinedTextField(alias, { if (it.length <= 64) alias = it }, label = { Text("Display alias") }, singleLine = true)
            TextButton({ model.updateDisplay(display.copy(alias = alias.trim())) }, enabled = alias != display.alias) { Text("Save alias") }
            FlowRow {
                OutlinedButton(pickPhoto) { Text("Choose header photo") }
                if (display.photo != null) TextButton(model::removeHeaderPhoto) { Text("Remove photo") }
            }
            HorizontalDivider()
            AuthenticationSettings(state, panel, model)
            HorizontalDivider()
            Text("Appearance", style = MaterialTheme.typography.titleMedium)
            Choice("Theme", display.theme.name, ThemeChoice.entries.map { it.name }) { model.updateDisplay(display.copy(theme = ThemeChoice.entries[it])) }
            Choice("Message text size", display.size.name, MessageSize.entries.map { it.name }) { model.updateDisplay(display.copy(size = MessageSize.entries[it])) }
            Choice("Message spacing", display.spacing.name, Spacing.entries.map { it.name }) { model.updateDisplay(display.copy(spacing = Spacing.entries[it])) }
            Row(Modifier.fillMaxWidth().toggleable(display.showStorageIndicator, role = Role.Switch) {
                model.updateDisplay(display.copy(showStorageIndicator = it))
            }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Show storage indicator", Modifier.weight(1f))
                Switch(display.showStorageIndicator, onCheckedChange = null)
            }
            Choice("Indicator style", display.storageStyle.label, StorageStyle.entries.map { it.label }, enabled = display.showStorageIndicator) {
                model.updateDisplay(display.copy(storageStyle = StorageStyle.entries[it]))
            }
            AppearancePreview(display)
            HorizontalDivider()
            Text("Timeline content", style = MaterialTheme.typography.titleMedium)
            TimelineContentPreview(display)
            Choice("Image previews", if (display.automaticImages) "Automatic" else "Tap to load", listOf("Automatic", "Tap to load")) { model.updateDisplay(display.copy(automaticImages = it == 0)) }
            Choice("Links", if (display.linkCards) "Automatic previews" else "Address only", listOf("Automatic previews", "Address only")) { model.updateDisplay(display.copy(linkCards = it == 0)) }
            CheckOption("Show YouTube video previews", display.automaticYouTubeThumbnails) {
                model.updateDisplay(display.copy(automaticYouTubeThumbnails = it))
            }
            Text("For visible public links, your Ferry server fetches published previews. For YouTube videos, Ferry looks up the title and this device requests the thumbnail from Google, sharing your IP address and the video ID. Turn video previews off to skip both. Address only skips all link previews.", style = MaterialTheme.typography.bodySmall)
            CheckOption("Group files", display.groupFiles) { model.updateDisplay(display.copy(groupFiles = it)) }
            HorizontalDivider()
            Text("Writing and sending", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            CheckOption("Offer .txt for long pastes", display.offerTextFile) { model.updateDisplay(display.copy(offerTextFile = it)) }
            if (display.offerTextFile) {
                val pasteChoices = listOf("Ask first", "Queue .txt directly")
                Choice("On long paste", pasteChoices[display.paste.ordinal], pasteChoices) { model.updateDisplay(display.copy(paste = PasteChoice.entries[it])) }
            }
            Text("Over 64 KiB, offer to queue pasted text as a .txt file or queue it directly. Only Send publishes it. Search finds the filename, not the contents.")
            HorizontalDivider()
            Text("General", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            TextButton({}, enabled = false) { Text("Language — TO-DO: English") }
            Spacer(Modifier.height(16.dp))
        }
    }
}
