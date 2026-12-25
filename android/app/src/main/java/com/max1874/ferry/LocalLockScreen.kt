package com.max1874.ferry

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.autofill.ContentDataType
import androidx.compose.ui.semantics.contentDataType
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect

@Composable
internal fun LocalSecret(label: String, value: String, enabled: Boolean, modifier: Modifier = Modifier.fillMaxWidth(),
    configured: Boolean = false, change: (String) -> Unit) {
    OutlinedTextField(value, change, modifier.semantics { contentDataType = ContentDataType.None; contentDescription = label },
        label = if (configured) null else { { Text(label) } }, placeholder = if (configured) { { Text("********") } } else null,
        singleLine = true, enabled = enabled, visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false))
}

@Composable
internal fun OpeningScreen(state: FerryUiState, model: FerryViewModel) {
    var password by remember { mutableStateOf("") }
    LifecycleResumeEffect(Unit) { onPauseOrDispose { password = "" } }
    Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.Center) {
        Text("Unlock FerryDrop", style = MaterialTheme.typography.headlineMedium)
        Text("Enter the local password for this device.")
        LocalSecret("Local password", password, !state.lockBusy) { password = it }
        state.lockError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Button(onClick = { model.unlock(password); password = "" }, enabled = !state.lockBusy && password.isNotEmpty()) {
            Text(if (state.lockBusy) "Checking…" else "Unlock")
        }
    }
}

private sealed interface LocalProof {
    data object Remove : LocalProof
    data class Change(val replacement: String) : LocalProof
}

@Composable
internal fun LocalPasswordSettings(state: FerryUiState, model: FerryViewModel) {
    var input by remember { mutableStateOf("") }
    var proof by remember { mutableStateOf<LocalProof?>(null) }
    fun clear() { input = ""; proof = null }
    LifecycleResumeEffect(Unit) { onPauseOrDispose { clear() } }
    BackHandler(enabled = proof != null) { clear() }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingsSectionTitle("Local app lock", "This device")
        Text("${if (state.lockConfigured) "On" else "Off"} · Locks this app on each opening. This is not disk encryption or a server password.")
        Text("With this lock set, creating, regenerating or revoking tokens requires the local password again. Notification previews stay hidden when notifications are available.",
            style = MaterialTheme.typography.bodySmall)
        val label = if (proof == null) "New local password" else "Current local password"
        if (state.lockConfigured) Text(label, style = MaterialTheme.typography.labelLarge)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LocalSecret(label, input, !state.lockBusy, Modifier.weight(1f), state.lockConfigured) { input = it }
            if (proof != null) TextButton(onClick = { clear() }) { Text("Cancel") }
            else if (state.lockConfigured) TextButton(onClick = { input = ""; proof = LocalProof.Remove }, enabled = !state.lockBusy,
                modifier = Modifier.semantics { contentDescription = "Remove local opening password" }) { Text("Remove") }
        }
        TextButton(onClick = {
            val pending = proof
            if (state.lockConfigured && pending == null) { proof = LocalProof.Change(input); input = "" }
            else {
                if (pending == null) model.changeLock("", input)
                else model.changeLock(input, (pending as? LocalProof.Change)?.replacement)
                clear()
            }
        }, enabled = !state.lockBusy && input.isNotEmpty()) {
            Text(when (proof) {
                LocalProof.Remove -> "Confirm removal"
                is LocalProof.Change -> "Confirm change"
                null -> if (state.lockConfigured) "Change lock" else "Set lock"
            })
        }
        if (state.lockBusy) Text("Checking…")
        state.lockNotice?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        state.lockError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}
