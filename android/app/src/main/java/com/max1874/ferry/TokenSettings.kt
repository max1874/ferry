package com.max1874.ferry
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentDataType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

private val usedFormat = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withZone(ZoneId.systemDefault())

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
internal fun TokenDialog(manager: TokenManager, state: FerryUiState, model: FerryViewModel) {
    // Inputs live only while this dialog shows; pausing the app closes the manager and drops any secret.
    var name by remember(manager.action) { mutableStateOf("") }
    var scope by remember(manager.action) { mutableStateOf(TokenScope.Read) }
    var password by remember(manager.action, manager.status) { mutableStateOf("") }
    var copied by remember(manager.issued) { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val ai = manager.aiTimeline != null
    var shown by remember(manager.issued) { mutableStateOf(!ai) }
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
                        OutlinedTextField(issued.secret, {}, readOnly = true, label = { Text("New token") },
                            modifier = Modifier.fillMaxWidth().semantics { contentDataType = ContentDataType.None },
                            visualTransformation = if (shown) androidx.compose.ui.text.input.VisualTransformation.None else PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password))
                        Text(if (ai) "Copy this token into your connector, not into chat. Ferry won’t show it again after you leave." else "Save this token now. Ferry won’t show it again. Anyone with a copy can use its permissions.")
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
                                "Update your integration with the new token."
                            TokenAction.Revoke -> "${target?.name} · ${target?.scope?.label} · Ending in ${target?.last4}" +
                                (if (target == null || target.deviceId == state.currentDevice?.id) "" else " · Issued by ${target.deviceName}") +
                                ". This token will stop working. This cannot be undone."
                        })
                        if (state.lockConfigured) {
                            LocalSecret("Current local app password", password, !manager.busy) { password = it }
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
                            // Only the issuing device regenerates a token; every device may revoke it.
                            val own = row.deviceId == state.currentDevice?.id
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(row.name, style = MaterialTheme.typography.titleSmall)
                                    Text(listOf(row.scope.label, "Ending in ${row.last4}", if (own) "This device" else "Issued by ${row.deviceName}",
                                        row.lastUsedAt?.let { "Last used ${usedFormat.format(it)}" } ?: "Never used").joinToString(" · "),
                                        style = MaterialTheme.typography.bodySmall)
                                }
                                if (own && (!ai || state.integrations.ai?.let { it.enabled && it.canOperate && it.timelineId == row.timelineId } == true)) {
                                    TextButton({ model.reviewToken(TokenAction.Regenerate, row) },
                                        modifier = Modifier.semantics { contentDescription = "Regenerate ${row.name} ending in ${row.last4}" }) { Text("Regenerate") }
                                }
                                TextButton({ model.reviewToken(TokenAction.Revoke, row) },
                                    modifier = Modifier.semantics { contentDescription = "Revoke ${row.name} ending in ${row.last4}" }) {
                                    Text("Revoke", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val rows = manager.rows
                            if (rows != null && (!ai || rows.isEmpty() && state.integrations.ai?.let { it.enabled && it.canOperate } == true)) {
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
    Text("Read and write can also post text and files, edit text, add or remove shared favorites, and delete individual messages.", style = MaterialTheme.typography.bodySmall)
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
