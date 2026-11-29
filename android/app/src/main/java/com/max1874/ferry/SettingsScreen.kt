package com.max1874.ferry

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** The same soft green and red as the Web and iOS Settings. */
private val connectorOnline = Color(0xFF6FCF97)
private val connectorOffline = Color(0xFFF28B82)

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
        Text("Local app lock", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        Text("${if (state.lockConfigured) "On" else "Off"} · Locks this app on each opening. This is not disk encryption or a server password.")
        key(state.serverAddress, state.currentDevice?.id, state.lockConfigured) {
            LocalPasswordControl(state.lockConfigured, state.lockBusy, model::changeLock)
        }
        if (state.lockBusy) Text("Checking…")
        state.lockError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        HorizontalDivider()
        Text("Shared access password", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        Text("If set, new devices need it to join this server. It does not lock this app.")
        Text(state.serverAddress)
        if (state.currentDevice == null) Text("Connect to a server to manage access.") else {
            Text(when { panel.busy -> "Checking server…"; panel.required == null -> "Access setting unavailable"; panel.required -> "Join password enabled"; else -> "No join password" })
            panel.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            TextButton({ model.requestAccess() }, enabled = !panel.busy) { Text("Retry password status") }
            panel.required?.let { configured -> key(state.serverAddress, state.currentDevice.id, configured) {
                SharedPasswordControl(configured, model)
            } }
        }
    }
}

/** One task group, visually separated from the next. [scope] says who the settings apply to. */
@Composable
private fun SettingsGroup(title: String, scope: String?, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge)
            scope?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
        }
    }
}

@Composable
private fun SectionTitle(text: String) = Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)

@Composable
internal fun SettingsScreen(state: FerryUiState, model: FerryViewModel, pickPhoto: () -> Unit) {
    val display = state.display; val panel = state.access ?: return
    LaunchedEffect(state.currentDevice?.id) {
        if (state.currentDevice != null && panel.required == null && !panel.busy && panel.error == null) model.requestAccess()
    }
    BackHandler(onBack = model::closeSettings)
    state.integrations.manager?.let { TokenDialog(it, state, model) }
    Column(Modifier.fillMaxSize().imePadding().padding(horizontal = 20.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Settings", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
            TextButton(model::closeSettings) { Text("Done") }
        }
        state.settingsMessage?.let { Text(it) }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            SettingsGroup("Profile & appearance", "This device") {
                SectionTitle("Local profile")
                Text("The name and photo are shown to the other devices on this server. Device names stay as they are.", style = MaterialTheme.typography.bodySmall)
                LocalProfileAvatar(display.photo, 96.dp)
                var alias by remember(display.alias) { mutableStateOf(display.alias) }
                OutlinedTextField(alias, { if (it.length <= 64) alias = it }, label = { Text("Display name") }, singleLine = true,
                    placeholder = { Text(state.currentDevice?.name ?: "Ferry") }, modifier = Modifier.fillMaxWidth())
                TextButton({ model.updateDisplay(display.copy(alias = alias.trim())) }, enabled = alias != display.alias) { Text("Save name") }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(pickPhoto) { Text("Choose photo") }
                    if (display.photo != null) OutlinedButton(model::removeHeaderPhoto) { Text("Remove photo") }
                }
                Text("A raster photo under 8 MiB. A small copy is kept on this device and shared with this server.", style = MaterialTheme.typography.bodySmall)
                HorizontalDivider()
                SectionTitle("Appearance")
                Choice("Theme", display.theme.name, ThemeChoice.entries.map { it.name }) { model.updateDisplay(display.copy(theme = ThemeChoice.entries[it])) }
                Choice("Message text size", display.size.name, MessageSize.entries.map { it.name }) { model.updateDisplay(display.copy(size = MessageSize.entries[it])) }
                Choice("Timeline spacing", display.spacing.name, Spacing.entries.map { it.name }) { model.updateDisplay(display.copy(spacing = Spacing.entries[it])) }
                CheckOption("Show storage indicator", display.showStorageIndicator) { model.updateDisplay(display.copy(showStorageIndicator = it)) }
                Choice("Indicator style", display.storageStyle.label, StorageStyle.entries.map { it.label }, enabled = display.showStorageIndicator) {
                    model.updateDisplay(display.copy(storageStyle = StorageStyle.entries[it]))
                }
                Text("Interface language: English", style = MaterialTheme.typography.bodySmall)
                AppearancePreview(display)
            }
            SettingsGroup("Timeline & sending", "This device · All timelines") {
                SectionTitle("Timeline content")
                CheckOption("Group files from the same send", display.groupFiles) { model.updateDisplay(display.copy(groupFiles = it)) }
                CheckOption("Show a play bar while audio or video plays", display.playBar) { model.updateDisplay(display.copy(playBar = it)) }
                Text("Playback continues above every screen while you scroll or move around. Off: scrolling its message away or leaving the screen stops it.",
                    style = MaterialTheme.typography.bodySmall)
                Choice("Inline images", if (display.automaticImages) "Preview automatically" else "Tap to preview", listOf("Preview automatically", "Tap to preview")) {
                    model.updateDisplay(display.copy(automaticImages = it == 0))
                }
                Choice("Supported links", if (display.linkCards) "Automatic previews" else "Address only", listOf("Automatic previews", "Address only")) {
                    model.updateDisplay(display.copy(linkCards = it == 0))
                }
                CheckOption("Show YouTube video previews", display.automaticYouTubeThumbnails) {
                    model.updateDisplay(display.copy(automaticYouTubeThumbnails = it))
                }
                Text("Ferry contacts linked sites for previews; this device loads YouTube thumbnails.", style = MaterialTheme.typography.bodySmall)
                var limits by remember { mutableStateOf(false) }
                TextButton({ limits = !limits }) { Text(if (limits) "Hide preview limits & privacy" else "Preview limits & privacy") }
                if (limits) Text("Images over 8 MiB are download-only. For a visible link, the site sees your server’s IP address and the requested path and query. " +
                    "Choose Address only to skip preview requests. For YouTube videos, Ferry looks up the title and this device requests the thumbnail from Google, " +
                    "sharing your IP address and the video ID.", style = MaterialTheme.typography.bodySmall)
                TimelineContentPreview(display)
                HorizontalDivider()
                SectionTitle("Writing and sending")
                CheckOption("Offer .txt for long pasted text", display.offerTextFile) { model.updateDisplay(display.copy(offerTextFile = it)) }
                if (display.offerTextFile) {
                    val pasteChoices = listOf("Ask before queuing a .txt", "Queue a .txt directly")
                    Choice("Pasted text over 64 KiB", pasteChoices[display.paste.ordinal], pasteChoices) { model.updateDisplay(display.copy(paste = PasteChoice.entries[it])) }
                }
                Text("Pasting never sends. Files are searchable by name only.", style = MaterialTheme.typography.bodySmall)
                HorizontalDivider()
                SectionTitle("Notifications")
                NotificationSettings(state, model)
            }
            SettingsGroup("Access & integrations", null) {
                SectionTitle("Authentication")
                AuthenticationSettings(state, panel, model)
                HorizontalDivider()
                SectionTitle("Integrations")
                IntegrationsSettings(state, model)
            }
        }
    }
}

/** Local to this installation. Turning an option on may show Android's prompt; a refusal is only reported. */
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
        Choice("Timelines", scopes[prefs.timelines.ordinal], scopes) { set(prefs.copy(timelines = NotifyScope.entries[it])) }
        if (prefs.timelines == NotifyScope.Selected) {
            val catalog = state.timelines.ifEmpty { listOf(TimelineInfo(ServerEndpoint.DEFAULT_TIMELINE, "Default")) }
            for (timeline in catalog) {
                CheckOption(if (timeline.protected) "${timeline.name} · Managed" else timeline.name, timeline.id in prefs.selected) { on ->
                    set(prefs.copy(selected = if (on) prefs.selected + timeline.id else prefs.selected - timeline.id))
                }
            }
        }
        val kinds = listOf("Messages and files", "Files only")
        Choice("Notify for", kinds[if (prefs.filesOnly) 1 else 0], kinds) { set(prefs.copy(filesOnly = it == 1)) }
    }
    CheckOption("Show message preview", prefs.showPreview) { set(prefs.copy(showPreview = it)) }
    if (prefs.showPreview && state.lockConfigured) Text("Previews stay hidden while the local app lock is set.", style = hint)
    Text("In the background Android checks about every 15 minutes.", style = hint)
    if (panel.blocked) Text("Notifications are blocked. Allow them in Android settings.",
        Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
}

@Composable
private fun IntegrationsSettings(state: FerryUiState, model: FerryViewModel) {
    val panel = state.integrations
    val connected = state.currentDevice != null
    Text("API tokens", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
    Text("Give apps access to shared timelines. Manage tokens on the issuing device.")
    OutlinedButton({ model.openTokens() }, enabled = connected && !state.lockBusy) { Text("Manage API tokens") }
    HorizontalDivider()
    Text("Agent timeline", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
    Text("Allow a connector on the shared Agent timeline. Enabling this won’t issue a token or send a prompt.")
    val ai = panel.ai
    if (!panel.aiSupported) Text("AI compatibility is not available on this server.") else {
        Row(Modifier.fillMaxWidth().toggleable(ai?.enabled == true, enabled = ai?.canOperate == true && !panel.aiBusy, role = Role.Checkbox) {
            model.refreshAi(enabled = it)
        }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Checkbox(ai?.enabled == true, onCheckedChange = null, enabled = ai?.canOperate == true && !panel.aiBusy); Text("AI compatibility")
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            // A soft green or red dot beside a confirmed online/offline connector; the text still says which.
            if (!panel.aiBusy && ai?.enabled == true) Box(Modifier.size(8.dp).background(if (ai.online) connectorOnline else connectorOffline, CircleShape))
            Text(when {
                panel.aiBusy -> "Updating…"
                ai == null -> panel.aiError ?: if (connected) "Checking AI compatibility…" else "Connect to a server to manage AI compatibility."
                else -> (if (ai.enabled) "${ai.timelineName} · Connector ${if (ai.online) "online" else "offline"}" else "Off") +
                    if (ai.canOperate) "" else " · Use an authorized device to change this setting."
            }, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val bound = ai?.takeIf { it.timelineId.isNotEmpty() }
            val binding = bound?.takeIf { it.enabled && it.canOperate }
            if (bound != null && panel.aiTokenOwned != null && (binding != null || panel.aiTokenOwned == true)) OutlinedButton({ model.openTokens(bound.timelineId) },
                enabled = !panel.aiBusy && !state.lockBusy) { Text(if (panel.aiTokenOwned == false) "Generate AI token" else "Manage AI token") }
            if (ai?.enabled == true && state.timelines.any { it.id == ai.timelineId }) OutlinedButton(model::openAgent, enabled = !panel.aiBusy) {
                Text("Open ${ai.timelineName}")
            }
            if (connected) OutlinedButton({ model.refreshAi(); model.loadTimelines() }, enabled = !panel.aiBusy) { Text("Refresh status") }
        }
    }
    panel.notice?.let { Text(it) }
}

@Composable
private fun TokenDialog(manager: TokenManager, state: FerryUiState, model: FerryViewModel) {
    // Inputs live only while this dialog shows; pausing the app closes the manager and drops any secret.
    var name by remember(manager.action) { mutableStateOf("") }
    var scope by remember(manager.action) { mutableStateOf(TokenScope.Read) }
    var password by remember(manager.action, manager.status) { mutableStateOf("") }
    var shown by remember(manager.issued) { mutableStateOf(manager.aiTimeline == null) }
    var copied by remember(manager.issued) { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val ai = manager.aiTimeline != null
    Dialog(onDismissRequest = { if (!manager.busy) model.closeTokens() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxWidth(0.94f), shape = MaterialTheme.shapes.large) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(manager.title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                    TextButton(model::closeTokens, enabled = !manager.busy) { Text("Close") }
                }
                val issued = manager.issued
                when {
                    issued != null -> {
                        OutlinedTextField(issued.secret, {}, readOnly = true, label = { Text("New token") }, modifier = Modifier.fillMaxWidth(),
                            visualTransformation = if (shown) androidx.compose.ui.text.input.VisualTransformation.None else PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password))
                        Text(if (ai) "Copy this token into your connector, not into chat. Ferry won’t show it again after you leave."
                            else "Save this token now. Ferry won’t show it again. Anyone with a copy can use its permissions.")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (ai) OutlinedButton({ shown = !shown }) { Text(if (shown) "Hide token" else "Show token") }
                            OutlinedButton({ copied = copySecret(context, issued.secret) }) { Text("Copy token") }
                            Button(model::finishTokenReveal) { Text("Done") }
                        }
                        copied?.let { Text(it) }
                    }
                    manager.action != null -> {
                        val target = manager.target
                        if (manager.action == TokenAction.Create && !ai) {
                            ScopeHelp()
                            OutlinedTextField(name, { if (it.length <= 64) name = it }, label = { Text("Token name") }, singleLine = true,
                                placeholder = { Text("e.g. Reading list") }, enabled = !manager.busy, modifier = Modifier.fillMaxWidth())
                            Choice("Access scope", scope.label, listOf(TokenScope.Read.label, TokenScope.ReadWrite.label), enabled = !manager.busy) {
                                scope = if (it == 0) TokenScope.Read else TokenScope.ReadWrite
                            }
                        }
                        Text(when (manager.action) {
                            TokenAction.Create -> if (ai) "Use this token in your AI connector to receive turns and reply in Agent." else "Choose the least access your integration needs."
                            TokenAction.Regenerate -> "${target?.name} · ${target?.scope?.label} · Ending in ${target?.last4}. The current token will stop working. " +
                                "Update ${if (ai) "your connector" else "your integration"} with the new token."
                            TokenAction.Revoke -> "${target?.name} · ${target?.scope?.label} · Ending in ${target?.last4}. This token will stop working. This cannot be undone."
                        })
                        if (state.lockConfigured) {
                            Secret("Current local app password", password) { password = it }
                            Text("Checked only on this device. Not sent to Ferry.", style = MaterialTheme.typography.bodySmall)
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(model::cancelTokenReview, enabled = !manager.busy && !manager.sent) { Text("Cancel") }
                            val label = manager.title
                            Button({ model.applyToken(name, scope, password); password = "" },
                                enabled = !manager.busy && (manager.action != TokenAction.Create || ai || name.isNotBlank()) &&
                                    (!state.lockConfigured || password.isNotEmpty())) {
                                Text(label)
                            }
                        }
                    }
                    else -> {
                        if (!ai) ScopeHelp()
                        manager.rows?.forEach { row ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(row.name, style = MaterialTheme.typography.titleSmall)
                                    Text("${row.scope.label} · Ending in ${row.last4}", style = MaterialTheme.typography.bodySmall)
                                }
                                val canRegenerate = !ai || (state.integrations.ai?.let { it.enabled && it.canOperate && it.timelineId == row.timelineId } == true)
                                TextButton({ model.reviewToken(TokenAction.Regenerate, row) }, enabled = canRegenerate,
                                    modifier = Modifier.semantics { contentDescription = "Regenerate ${row.name} ending in ${row.last4}" }) { Text("Regenerate") }
                                TextButton({ model.reviewToken(TokenAction.Revoke, row) },
                                    modifier = Modifier.semantics { contentDescription = "Revoke ${row.name} ending in ${row.last4}" }) {
                                    Text("Revoke", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val rows = manager.rows
                            if (rows != null && (!ai || (rows.isEmpty() && state.integrations.ai?.let { it.enabled && it.canOperate } == true))) {
                                OutlinedButton({ model.reviewToken(TokenAction.Create) }) { Text(if (ai) "Generate AI token" else "Generate API token") }
                            }
                            OutlinedButton({ model.loadTokens() }, enabled = !manager.loading) { Text("Refresh list") }
                        }
                    }
                }
                manager.status?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
            }
        }
    }
}

@Composable
private fun ScopeHelp() {
    Text("Read only can read and search messages across all shared timelines and read files and export manifests directly.", style = MaterialTheme.typography.bodySmall)
    Text("Read and write can also post text and files, edit text, add or remove shared favorites, and recall individual messages.", style = MaterialTheme.typography.bodySmall)
    Text("Neither scope can manage devices, settings or timelines, or issue download tickets.", style = MaterialTheme.typography.bodySmall)
}

/** The user's explicit Copy. Marked sensitive so the system clipboard preview hides it. */
private fun copySecret(context: android.content.Context, secret: String): String {
    val clipboard = context.getSystemService(android.content.ClipboardManager::class.java) ?: return "Select the token and use your device’s Copy command."
    val clip = android.content.ClipData.newPlainText("Ferry token", secret)
    clip.description.extras = android.os.PersistableBundle().apply {
        putBoolean(if (android.os.Build.VERSION.SDK_INT >= 33) android.content.ClipDescription.EXTRA_IS_SENSITIVE else "android.content.extra.IS_SENSITIVE", true)
    }
    clipboard.setPrimaryClip(clip)
    return "Token copied."
}
