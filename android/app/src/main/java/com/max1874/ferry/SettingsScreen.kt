package com.max1874.ferry

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.platform.LocalAutofillManager
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.LifecycleResumeEffect

data class AccessPanel(
    val required: Boolean? = null,
    val busy: Boolean = false,
    val error: String? = null,
    val confirmingRemoval: Boolean = false,
)

@Composable
fun SettingsScreen(state: FerryUiState, model: FerryViewModel, onPickPhoto: () -> Unit) {
    val access = state.access ?: return
    val autofill = LocalAutofillManager.current
    var password by remember(state.serverAddress, state.currentDevice?.id) { mutableStateOf("") }
    LifecycleResumeEffect(Unit) {
        onPauseOrDispose {
            password = ""
            model.cancelSharedPasswordRemoval()
            model.closeTokens()
        }
    }
    // Keep the timeline composed underneath so returning preserves its reading position and draft.
    Dialog(onDismissRequest = model::closeSettings,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
            securePolicy = if (state.lockConfigured) SecureFlagPolicy.SecureOn else SecureFlagPolicy.SecureOff)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(horizontal = 20.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Settings", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                    TextButton(onClick = model::closeSettings) { Text("Done") }
                }
                state.settingsMessage?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
                    DeviceSettings(state, model, onPickPhoto)
                    SettingsGroup("Access & integrations", null) {
                        SettingsSectionTitle("Authentication")
                        LocalPasswordSettings(state, model)
                        HorizontalDivider()
                        Text("Shared access password", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                        Text(state.serverAddress, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("New devices use this password to join the server. Devices already connected stay connected.")
                        if (state.currentDevice == null) Text("Connect to a server to manage access.")
                        else {
                            Text(when {
                                access.busy -> "Loading…"
                                access.required == true -> "A password is required to join."
                                access.required == false -> "Devices can join without a password."
                                else -> "Password status is unavailable."
                            })
                            access.error?.let {
                                Text(it, color = MaterialTheme.colorScheme.error)
                                TextButton(onClick = model::requestAccess, enabled = !access.busy) { Text("Retry") }
                            }
                            if (access.required != null) {
                                if (access.required) Text("New shared join password", style = MaterialTheme.typography.labelLarge)
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedTextField(value = password, onValueChange = { password = it },
                                        label = if (access.required) null else { { Text("New shared join password") } },
                                        placeholder = if (access.required) { { Text("********") } } else null,
                                        singleLine = true, visualTransformation = PasswordVisualTransformation(),
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                                        enabled = !access.busy, modifier = Modifier.weight(1f).semantics {
                                            contentType = ContentType.NewPassword
                                            contentDescription = "New shared join password"
                                        })
                                    if (access.required) TextButton(enabled = !access.busy, onClick = {
                                        password = ""
                                        model.requestSharedPasswordRemoval()
                                    }, modifier = Modifier.semantics { contentDescription = "Remove shared join password" }) { Text("Remove") }
                                }
                                TextButton(enabled = password.isNotBlank() && !access.busy, onClick = {
                                    autofill?.commit()
                                    model.setSharedPassword(password)
                                    password = ""
                                }) { Text(if (access.required) "Change join password" else "Set join password") }
                            }
                        }

                        HorizontalDivider()
                        FileLimitSettings(state, model)
                        HorizontalDivider()
                        LinkPreviewSettings(state, model)
                        HorizontalDivider()
                        SettingsSectionTitle("Integrations")
                        Text("API tokens", style = MaterialTheme.typography.titleSmall)
                        Text("Give apps access to shared timelines. Every device sees and can revoke every token; only the device that issued one can regenerate it.")
                        androidx.compose.material3.OutlinedButton(model::openTokens, enabled = state.currentDevice != null && !state.lockBusy) {
                            Text("Manage API tokens")
                        }
                        state.integrations.notice?.let { Text(it) }
                    }
                }
            }
        }
        state.integrations.manager?.let { TokenDialog(it, state, model) }
        state.photoDraft?.let { PhotoEditorDialog(it, model, state.photoBusy) }
        if (access.confirmingRemoval) AlertDialog(
            onDismissRequest = model::cancelSharedPasswordRemoval,
            title = { Text("Remove shared access password?") },
            text = { Text("Anyone who can reach this server will be able to join without a password.") },
            confirmButton = { TextButton(onClick = model::removeSharedPassword) { Text("Remove password") } },
            dismissButton = { TextButton(onClick = model::cancelSharedPasswordRemoval) { Text("Cancel") } },
        )
    }
}

/** A task group and its scope, shared by the supported Settings sections. */
@Composable
internal fun SettingsGroup(title: String, scope: String?, content: @Composable ColumnScope.() -> Unit) {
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
internal fun SettingsSectionTitle(text: String) = Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
