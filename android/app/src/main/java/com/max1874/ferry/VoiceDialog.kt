package com.max1874.ferry

import android.Manifest.permission.RECORD_AUDIO
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

private val mic = listOf("M9 6a3 3 0 0 1 6 0v6a3 3 0 0 1-6 0z", "M5 11v1a7 7 0 0 0 14 0v-1", "M12 19v3", "M9 22h6")

@Composable
internal fun VoiceButton(enabled: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(52.dp, 48.dp).semantics {
        contentDescription = "Record voice message"
    }) { StrokeIcon(mic, LocalContentColor.current, size = 22.dp) }
}

@Composable
internal fun VoiceDialog(take: VoiceTake, model: FerryViewModel) = key(take.ticket) {
    val ticket = take.ticket
    DisposableEffect(model, ticket) { onDispose { model.discardVoice(ticket) } }
    AlertDialog(onDismissRequest = { model.discardVoice(ticket) },
        title = { Text(if (take.recording) "Recording voice message" else "Microphone permission") },
        text = {
            if (!take.recording) {
                VoicePermission(ticket, model)
                Text("Allow microphone access to record a voice message.")
            } else {
                // A system window or another split-screen app may cover us without onPause.
                val focused = LocalWindowInfo.current.isWindowFocused
                LaunchedEffect(focused) { if (!focused) model.interruptVoice(ticket) }
                val start = remember { SystemClock.elapsedRealtime() }
                var seconds by remember { mutableLongStateOf(0L) }
                LaunchedEffect(start) { while (true) { seconds = (SystemClock.elapsedRealtime() - start) / 1000; delay(1000) } }
                Text("${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')} recorded. Stops and queues at 10 minutes. Only Send shares it.")
            }
        },
        confirmButton = { if (take.recording) TextButton({ model.finishVoice(ticket) }) { Text("Stop and queue") } },
        dismissButton = { TextButton({ model.discardVoice(ticket) }) { Text(if (take.recording) "Discard" else "Cancel") } },
    )
}

/** Runs inside the dialog's window. Wait for it to regain focus and for the activity to
 * resume after the OS prompt. A Stop, lock, rotation or session change invalidates the take. */
@Composable
private fun VoicePermission(ticket: Long, model: FerryViewModel) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val window = LocalWindowInfo.current
    var result by remember { mutableStateOf<Boolean?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { result = it }
    LaunchedEffect(ticket) {
        snapshotFlow { window.isWindowFocused }.first { it }
        lifecycle.withResumed {
            if (model.state.value.voice?.ticket == ticket) {
                if (context.checkSelfPermission(RECORD_AUDIO) == PERMISSION_GRANTED) result = true
                else try { permission.launch(RECORD_AUDIO) } catch (_: RuntimeException) {
                    model.discardVoice(ticket, "Could not request microphone access. Check Android app settings.")
                }
            }
        }
    }
    val focused = window.isWindowFocused
    result?.let { granted -> LaunchedEffect(ticket, granted, focused) {
        if (!granted || focused) lifecycle.withResumed {
            if (!granted || window.isWindowFocused) {
                model.voicePermission(ticket, granted && context.checkSelfPermission(RECORD_AUDIO) == PERMISSION_GRANTED) {
                    recordVoice(context, it)
                }
            }
        }
    } }
}
