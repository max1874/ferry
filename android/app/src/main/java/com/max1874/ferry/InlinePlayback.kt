package com.max1874.ferry

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import androidx.compose.foundation.AndroidEmbeddedExternalSurface
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutBoundsHolder
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.*
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import java.io.FileDescriptor
import java.io.IOException

/** The row's own half of the playback gate, from UI state alone: it is on the active surface, not
 * in bulk selection and not being recalled. [FerryViewModel.playAttachment] cancels a player once the
 * same conditions (or the session) fail. Menus, popups, the drawer and in-app dialogs that leave the
 * row on its surface are deliberately not inputs. */
internal fun FerryUiState.playbackRowActive(id: String, surface: PreviewSurface): Boolean =
    bulkRecall == null && id !in recalling && activePreviewSurface == surface

/** Foreground is the resumed activity, never window focus. Compose DropdownMenus and Dialogs take
 * focus from the activity window, as do the notification shade and other system overlays, so focus
 * cannot tell "the user opened a menu" from "something covers Ferry". A permission prompt, picker,
 * another app or the lock screen pauses the activity; calls, alarms and other media take audio
 * focus, which ends [RowPlayer]. */
internal fun playbackForeground(lifecycle: Lifecycle.State): Boolean = lifecycle.isAtLeast(Lifecycle.State.RESUMED)

/** Whether this row intersects [viewport] (the window while there is none). Geometry only, unlike
 * [VisibleCard]: a playing row must survive window-focus changes. The node stays attached when the
 * viewport changes, so the value is recomputed in place instead of resetting to "off screen". */
@Composable
private fun OnScreen(viewport: LayoutBoundsHolder?, content: @Composable (Boolean) -> Unit) {
    var onScreen by remember { mutableStateOf(false) }
    Column(Modifier.onVisibilityChanged(minFractionVisible = 0f, viewportBounds = viewport) { onScreen = it }) { content(onScreen) }
}

@Composable
internal fun InlinePlayback(message: FerryMessage.File, kind: PlaybackKind, model: FerryViewModel, surface: PreviewSurface,
                            enabled: Boolean, viewport: LayoutBoundsHolder?) {
    OnScreen(viewport) { visible ->
        val label = if (kind == PlaybackKind.Audio) "Play audio" else "Play video"
        if (!visible || !enabled) {
            // Don't consume the parent row's selection gesture.
            Box(Modifier.heightIn(min = 48.dp).padding(horizontal = 12.dp), contentAlignment = Alignment.CenterStart) { Text(label) }
        } else key(message, surface) {
            val scope = rememberCoroutineScope()
            val lifecycle = LocalLifecycleOwner.current.lifecycle
            val context = LocalContext.current.applicationContext
            var player by remember { mutableStateOf<RowPlayer?>(null) }
            var request by remember { mutableStateOf<Job?>(null) }
            var failed by remember { mutableStateOf(false) }
            LifecycleResumeEffect(lifecycle) { onPauseOrDispose { request?.cancel() } }
            val active = player
            if (active == null) {
                TextButton(onClick = {
                    if (player == null && playbackForeground(lifecycle.currentState)) {
                        val session = RowPlayer()
                        player = session; failed = false
                        request = scope.launch {
                            try {
                                model.playAttachment(message, surface, { playbackForeground(lifecycle.currentState) }) {
                                    session.play(context, it, message.file.size, kind)
                                }
                            } catch (error: CancellationException) { throw error }
                            catch (_: Exception) { currentCoroutineContext().ensureActive(); failed = true } // Never display capability URLs or transport errors.
                            finally { player = null }
                        }
                    }
                }, modifier = Modifier.semantics { contentDescription = "$label: ${message.file.name}" }) { Text(label) }
                if (failed) ErrorText("Cannot play this file. Try again or save the original.")
            } else {
                if (kind == PlaybackKind.Video) Box(Modifier.fillMaxWidth().height(192.dp).background(Color.Black), contentAlignment = Alignment.Center) {
                    AndroidEmbeddedExternalSurface(Modifier.aspectRatio(active.aspect)) {
                        onSurface { output, _, _ ->
                            active.surface.complete(output)
                            output.onDestroyed { if (player === active) request?.cancel() }
                        }
                    }
                }
                // Same button slot as Play and Pause, so the control doesn't shift while the file opens.
                if (!active.ready) TextButton({}, enabled = false) { Text("Opening ${if (kind == PlaybackKind.Audio) "audio" else "video"}…") }
                else {
                    var seeking by remember(active) { mutableStateOf<Float?>(null) }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton({ active.command(Command.Toggle) }) { Text(if (active.playing) "Pause" else "Play") }
                        if (active.duration > 0) {
                            Slider(value = seeking ?: active.position.toFloat(), onValueChange = { seeking = it },
                                onValueChangeFinished = { seeking?.let { active.command(Command.Seek(it.toLong())) }; seeking = null },
                                valueRange = 0f..active.duration.toFloat(), modifier = Modifier.weight(1f).semantics { contentDescription = "Seek in ${message.file.name}" })
                            Text("${mediaTime(seeking?.toInt() ?: active.position)} / ${mediaTime(active.duration)}", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }
    }
}

/** Local-only preview: Android duplicates the descriptor. No upload or playback ticket. */
@Composable
internal fun VoicePreviewButton(name: String, descriptor: FileDescriptor) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var session by remember(descriptor) { mutableStateOf<RowPlayer?>(null) }
    var request by remember { mutableStateOf<Job?>(null) }
    var failed by remember { mutableStateOf(false) }
    fun close() { request?.cancel(); session = null }
    LifecycleResumeEffect(descriptor) { onPauseOrDispose { close() } }
    TextButton({
        if (session == null && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            val player = RowPlayer()
            session = player; failed = false
            request = scope.launch {
                try { player.playLocal(context, descriptor); if (session === player) session = null }
                catch (error: CancellationException) { throw error }
                catch (_: Exception) { if (session === player) failed = true }
            }
        }
    }, modifier = Modifier.semantics { contentDescription = "Preview $name" }) { Text("Listen") }
    session?.let { player ->
        AlertDialog(onDismissRequest = ::close, title = { Text(name) },
            text = { Text(if (failed) "Cannot preview this recording. It is still queued."
                else if (player.ready) "${mediaTime(player.position)} / ${mediaTime(player.duration)}" else "Opening recording…") },
            confirmButton = { TextButton(::close) { Text("Close preview") } })
    }
}

private fun mediaTime(ms: Int): String = "${ms / 60_000}:${(ms / 1000 % 60).toString().padStart(2, '0')}"

private sealed interface Command {
    data object Toggle : Command
    data object Update : Command
    data object End : Command
    data class Seek(val millis: Long) : Command
}

/** One foreground decoder per explicit activation. Use inline native Compose controls instead
 * of MediaController's separate focusable popup. The row stops when its activity pauses (see
 * [playbackForeground]), not when another window takes focus. */
private class RowPlayer {
    val surface = CompletableDeferred<Surface>()
    private val commands = Channel<Command>(Channel.UNLIMITED)
    var ready by mutableStateOf(false); private set
    var playing by mutableStateOf(false); private set
    var duration by mutableIntStateOf(0); private set
    var position by mutableIntStateOf(0); private set
    var aspect by mutableFloatStateOf(16f / 9f); private set
    fun command(action: Command) { commands.trySend(action) }

    suspend fun play(context: Context, url: String, size: Long, kind: PlaybackKind) {
        val output = if (kind == PlaybackKind.Video) withTimeoutOrNull(15_000) { surface.await() } ?: throw IOException("Video surface unavailable") else null
        val source = PlaybackDataSource(url, size)
        // setDataSource can synchronously probe remote bytes. Construct, drive and release
        // the player on a single Looper off the UI thread, including its native callbacks.
        val thread = HandlerThread("Ferry playback").apply { start() }
        val handler = Handler(thread.looper)
        try {
            coroutineScope {
                val decoder = async(handler.asCoroutineDispatcher()) { decode(context, handler, output) { setDataSource(source) } }
                try { decoder.await() } finally { source.close() } // interrupt blocked range reads before joining the decoder
            }
        } finally { commands.close(); thread.quitSafely() }
    }

    suspend fun playLocal(context: Context, fd: FileDescriptor) {
        try { decode(context, Handler(Looper.getMainLooper()), null) { setDataSource(fd) } }
        finally { commands.close() }
    }

    private suspend fun decode(context: Context, handler: Handler, output: Surface?, setSource: MediaPlayer.() -> Unit) {
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(if (output == null) AudioAttributes.CONTENT_TYPE_MUSIC else AudioAttributes.CONTENT_TYPE_MOVIE).build()
        val audio = context.getSystemService(AudioManager::class.java) ?: throw IOException("Audio unavailable")
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener({ if (it < 0) command(Command.End) }, handler).build()
        var hasFocus = false
        val media = MediaPlayer()
        try {
            val prepared = CompletableDeferred<Unit>()
            fun fail() { val error = IOException("Playback unavailable"); prepared.completeExceptionally(error); commands.close(error) }
            media.setAudioAttributes(attributes)
            if (output != null) media.setSurface(output)
            media.setOnPreparedListener { prepared.complete(Unit) }
            media.setOnErrorListener { _, _, _ -> fail(); true }
            media.setOnInfoListener { _, what, _ ->
                if (what == MediaPlayer.MEDIA_INFO_VIDEO_NOT_PLAYING || what == MediaPlayer.MEDIA_INFO_AUDIO_NOT_PLAYING) fail()
                false
            }
            media.setOnCompletionListener { command(Command.End) }
            media.setOnSeekCompleteListener { command(Command.Update) }
            media.setOnVideoSizeChangedListener { _, w, h -> if (w > 0 && h > 0) aspect = w.toFloat() / h }
            media.setSource()
            currentCoroutineContext().ensureActive()
            media.prepareAsync()
            if (withTimeoutOrNull(30_000) { prepared.await(); true } != true) throw IOException("Playback timed out")
            hasFocus = audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            if (!hasFocus) throw IOException("Audio focus unavailable")
            duration = media.duration
            media.start(); playing = true; ready = true
            while (currentCoroutineContext().isActive) {
                val action = if (playing) withTimeoutOrNull(300) { commands.receive() } else commands.receive()
                when (action) {
                    is Command.Seek -> media.seekTo(action.millis, MediaPlayer.SEEK_CLOSEST)
                    Command.Toggle -> { if (playing) media.pause() else media.start(); playing = !playing }
                    Command.End -> break
                    Command.Update, null -> Unit
                }
                position = media.currentPosition.coerceIn(0, duration.coerceAtLeast(0))
            }
        } finally {
            if (hasFocus) audio.abandonAudioFocusRequest(focus)
            media.release()
        }
    }
}
