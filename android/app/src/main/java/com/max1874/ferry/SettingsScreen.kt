package com.max1874.ferry

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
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

@Composable
private fun Secret(label: String, value: String, configured: Boolean = false, set: (String) -> Unit) {
    // Keep the hint visible even when unfocused. It is never a field value.
    if (configured) Text(label, style = MaterialTheme.typography.labelLarge)
    OutlinedTextField(value, set, Modifier.fillMaxWidth().then(if (configured) Modifier.semantics { contentDescription = label } else Modifier),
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
private fun Choice(label: String, selected: String, options: List<String>, choose: (Int) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Box {
            OutlinedButton({ menu = true }) { Text(selected) }
            DropdownMenu(menu, { menu = false }) { options.forEachIndexed { i, name ->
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
            Text("On this device", style = MaterialTheme.typography.titleMedium)
            Text("Your display alias and photo appear only in this header. Sent messages keep their device name.")
            var alias by remember(display.alias) { mutableStateOf(display.alias) }
            OutlinedTextField(alias, { if (it.length <= 64) alias = it }, label = { Text("Display alias") }, singleLine = true)
            TextButton({ model.updateDisplay(display.copy(alias = alias.trim())) }, enabled = alias != display.alias) { Text("Save alias") }
            Row {
                OutlinedButton(pickPhoto) { Text("Choose header photo") }
                if (display.photo != null) TextButton({ model.updateDisplay(display.copy(photo = null)) }) { Text("Remove photo") }
            }
            HorizontalDivider()
            Text("Local opening password", style = MaterialTheme.typography.titleMedium)
            Text("${if (state.lockConfigured) "On" else "Off"} · Locks this app on each opening. This is not disk encryption or a server password.")
            var current by remember { mutableStateOf("") }; var next by remember { mutableStateOf("") }
            var repeat by remember { mutableStateOf("") }
            if (state.lockConfigured) Secret("Current local password", current, configured = true) { current = it }
            Secret("New local password", next) { next = it }; Secret("Confirm new local password", repeat) { repeat = it }
            val ready = !state.lockBusy && (!state.lockConfigured || current.isNotEmpty())
            Row {
                TextButton({ model.changeLock(current, next); current = ""; next = ""; repeat = "" },
                    enabled = ready && next.isNotEmpty() && next == repeat) { Text(if (state.lockConfigured) "Change lock" else "Set lock") }
                if (state.lockConfigured) TextButton({ model.changeLock(current, null); current = ""; next = ""; repeat = "" }, enabled = ready) { Text("Remove") }
            }
            if (state.lockBusy) Text("Checking…")
            state.lockError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            HorizontalDivider()
            Text("Appearance", style = MaterialTheme.typography.titleMedium)
            Choice("Theme", display.theme.name, ThemeChoice.entries.map { it.name }) { model.updateDisplay(display.copy(theme = ThemeChoice.entries[it])) }
            Choice("Message text size", display.size.name, MessageSize.entries.map { it.name }) { model.updateDisplay(display.copy(size = MessageSize.entries[it])) }
            Choice("Message spacing", display.spacing.name, Spacing.entries.map { it.name }) { model.updateDisplay(display.copy(spacing = Spacing.entries[it])) }
            AppearancePreview(display)
            TextButton({}, enabled = false) { Text("Language — TO-DO") }
            Choice("Image previews", if (display.automaticImages) "Automatic" else "Tap to load", listOf("Automatic", "Tap to load")) { model.updateDisplay(display.copy(automaticImages = it == 0)) }
            Choice("Links", if (display.linkCards) "Local cards" else "Address only", listOf("Local cards", "Address only")) { model.updateDisplay(display.copy(linkCards = it == 0)) }
            CheckOption("Group files", display.groupFiles) { model.updateDisplay(display.copy(groupFiles = it)) }
            CheckOption("Offer .txt for long pastes", display.offerTextFile) { model.updateDisplay(display.copy(offerTextFile = it)) }
            if (display.offerTextFile) {
                val pasteChoices = listOf("Ask first", "Queue .txt directly")
                Choice("On long paste", pasteChoices[display.paste.ordinal], pasteChoices) { model.updateDisplay(display.copy(paste = PasteChoice.entries[it])) }
            }
            Text("Over 64 KiB, offer to queue pasted text as a .txt file or queue it directly. Only Send publishes it. Search finds the filename, not the contents.")
            HorizontalDivider()
            Text("Shared server access", style = MaterialTheme.typography.titleMedium)
            Text("This password controls new devices joining the server. It does not lock this app.")
            Text(state.serverAddress)
            if (state.currentDevice == null) Text("Connect to a server to manage access.") else {
                var shared by remember { mutableStateOf("") }
                Text(when { panel.busy -> "Checking server…"; panel.required == null -> "Access setting unavailable"; panel.required -> "Join password enabled"; else -> "No join password" })
                panel.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                TextButton({ model.requestAccess() }, enabled = !panel.busy) { Text("Refresh access") }
                if (panel.required != null) {
                    Secret("New shared join password", shared) { shared = it }
                    Row {
                        TextButton({ model.requestAccess(shared); shared = "" }, enabled = !panel.busy && shared.isNotEmpty()) { Text("Save join password") }
                        if (panel.required) TextButton({ model.requestAccess(""); shared = "" }, enabled = !panel.busy) { Text("Disable join password") }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}
