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
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.layout.LayoutBoundsHolder
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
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

/** One explicitly started attachment player at a time, kept outside the rows that show it: a row can scroll out
 * of view and be disposed, and the user can move to another screen, without ending playback. [NowPlayingBar] carries
 * its controls. [FerryViewModel.playAttachment] ends it with the session, timeline, lock or the message's recall;
 * [PlaybackHost] when the activity pauses. */
@Stable
internal class InlinePlaybackController(private val scope: CoroutineScope, private val play: suspend (ActivePlayback, String) -> Unit) {
    var current by mutableStateOf<ActivePlayback?>(null); private set
    /** The message ID and surface of the row whose last attempt failed, until the next start. */
    var failed by mutableStateOf<Pair<String, PreviewSurface>?>(null); private set
    /** With the bar, the name of a file whose playback failed, shown there until Close or the next start: the row
     * that reports it may be on another screen. */
    var failedName by mutableStateOf<String?>(null); private set
    fun dismissFailure() { failedName = null }

    /** The play bar preference. Off, playback stays with the row that started it, as before the bar. Turning it off
     * ends playback, since it is changed on a screen where no row shows it. */
    var bar by mutableStateOf(true)
        private set
    fun showBar(value: Boolean) { if (bar && !value) stop(); bar = value }

    /** The inline players preference. Turning it off ends playback: no row shows a player any more. */
    var inline by mutableStateOf(true)
        private set
    fun showInline(value: Boolean) { if (inline && !value) stop(); inline = value }

    /** With the bar, any row of the playing message shows its controls, whichever surface started it. */
    fun session(message: FerryMessage.File, surface: PreviewSurface): ActivePlayback? =
        current?.takeIf { it.message.id == message.id && (bar || it.surface == surface) }

    fun start(message: FerryMessage.File, kind: PlaybackKind, surface: PreviewSurface, model: FerryViewModel, foreground: () -> Boolean) {
        if (session(message, surface) != null || !foreground()) return
        stop()
        val session = ActivePlayback(message, kind, surface)
        current = session; failed = null; failedName = null
        session.job = scope.launch {
            try {
                model.playAttachment(message, surface, foreground) { play(session, it) }
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { currentCoroutineContext().ensureActive(); failed = message.id to surface; if (bar) failedName = message.file.name } // Never display capability URLs or transport errors.
            finally { if (current === session) current = null }
        }
    }

    fun stop() { failedName = null; current?.let { current = null; it.job?.cancel() } }
    fun stop(session: ActivePlayback) { if (current === session) stop() }
}

@Stable
internal class ActivePlayback(val message: FerryMessage.File, val kind: PlaybackKind, val surface: PreviewSurface) {
    internal val player = RowPlayer()
    internal var job: Job? = null
}

internal val LocalInlinePlayback = staticCompositionLocalOf<InlinePlaybackController?> { null }

/** Owns the controller for the whole app, so playback outlives every screen change; pausing the activity ends it. */
@Composable
internal fun PlaybackHost(bar: Boolean, inline: Boolean = true, content: @Composable () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current.applicationContext
    val controller = remember(scope, context) {
        InlinePlaybackController(scope) { session, url -> session.player.play(context, url, session.message.file.size, session.kind) }
    }
    LifecycleResumeEffect(controller) { onPauseOrDispose { controller.stop() } }
    SideEffect { controller.showBar(bar); controller.showInline(inline) }
    CompositionLocalProvider(LocalInlinePlayback provides controller, content = content)
}

/** The same blue in light and dark themes; white text keeps AA contrast on it. */
private val playBarBlue = Color(0xFF0066CC)

/** Above every screen's top bar while an attachment opens or plays, whichever screen is shown. Paused playback
 * keeps it, so it can resume; it goes when playback ends, is closed or the player is ended for another reason.
 * Full-screen dialogs that cover it (Search) show their own copy. */
@Composable
internal fun NowPlayingBar(model: FerryViewModel) {
    val controller = LocalInlinePlayback.current?.takeIf { it.bar } ?: return
    val active = controller.current
    if (active == null) { controller.failedName?.let { FailedPlayBar(it, controller::dismissFailure) }; return }
    val name = active.message.file.name
    val white = Color.White
    val scope = rememberCoroutineScope()
    var revealing by remember(active) { mutableStateOf(false) }
    var issue by remember(active) { mutableStateOf<String?>(null) }
    CompositionLocalProvider(LocalContentColor provides white) {
        // A full-width strip at the top of the screen, above the screen's own top bar.
        Row(Modifier.fillMaxWidth().background(playBarBlue).padding(start = 16.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.semantics { contentDescription = "Now playing: $name" })
                issue?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                PlaybackControls(active, onBlue = true)
            }
            // Back to the playing message in the chat, from any screen.
            IconButton({
                if (!revealing) { revealing = true; issue = null; scope.launch {
                    try { if (!model.revealMessage(active.message)) issue = "The message is unavailable in this session." }
                    catch (error: CancellationException) { throw error }
                    catch (error: Exception) { issue = error.message ?: "Could not open the message." }
                    finally { revealing = false }
                } }
            }, enabled = !revealing, modifier = Modifier.semantics { contentDescription = "Go to message: $name" }) {
                StrokeIcon(goToMessageIconPaths, white, size = 22.dp)
            }
            IconButton({ controller.stop(active) }, modifier = Modifier.semantics { contentDescription = "Close $name" }) {
                StrokeIcon(closeIconPaths, white, size = 22.dp)
            }
        }
    }
}

/** The bar after playback failed on another screen: the file and a Close, until the next start. */
@Composable
private fun FailedPlayBar(name: String, close: () -> Unit) {
    CompositionLocalProvider(LocalContentColor provides Color.White) {
        Row(Modifier.fillMaxWidth().background(playBarBlue).padding(start = 16.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
                Text("Cannot play this file. Try again from the message or save the original.", style = MaterialTheme.typography.bodySmall)
            }
            IconButton(close, modifier = Modifier.semantics { contentDescription = "Close $name" }) {
                StrokeIcon(closeIconPaths, Color.White, size = 22.dp)
            }
        }
    }
}

private val goToMessageIconPaths = listOf("M9 14l-4-4 4-4", "M5 10h11a4 4 0 1 1 0 8h-1")
private val closeIconPaths = listOf("M6 6l12 12", "M18 6L6 18")

/** The audio bar's controls: Play/Pause, seek and time. [NowPlayingBar] shows them all; a row has Play/Pause
 * in its file bar ([MediaPlayButton]) and only seek and time below it ([toggle] false). */
@Composable
private fun PlaybackControls(active: ActivePlayback, onBlue: Boolean = false, toggle: Boolean = true) {
    val player = active.player
    val name = active.message.file.name
    val buttons = if (onBlue) ButtonDefaults.textButtonColors(contentColor = Color.White, disabledContentColor = Color.White.copy(alpha = .7f))
        else ButtonDefaults.textButtonColors()
    // Same button slot as Play and Pause, so the control doesn't shift while the file opens.
    if (!player.ready) { if (toggle) TextButton({}, enabled = false, colors = buttons) { Text("Opening ${if (active.kind == PlaybackKind.Audio) "audio" else "video"}…") } }
    else {
        var seeking by remember(active) { mutableStateOf<Float?>(null) }
        // Under a row: inset from the card or bubble edge, so the thumb never touches it.
        if (toggle || player.duration > 0) Row(Modifier.padding(horizontal = if (onBlue) 0.dp else 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (toggle) TextButton({ player.command(PlaybackCommand.Toggle) }, colors = buttons) { Text(if (player.playing) "Pause" else "Play") }
            if (player.duration > 0) {
                val value = seeking ?: player.position.toFloat()
                val change = { it: Float -> seeking = it }
                val finish = { seeking?.let { player.command(PlaybackCommand.Seek(it.toLong())) }; seeking = null }
                val range = 0f..player.duration.toFloat()
                val seek = Modifier.weight(1f).semantics { contentDescription = "Seek in $name" }
                if (onBlue) Slider(value = value, onValueChange = change, onValueChangeFinished = finish, valueRange = range, modifier = seek,
                    colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White, inactiveTrackColor = Color.White.copy(alpha = .35f)))
                else RowSeekSlider(value, change, finish, range, seek)
                Text("${mediaTime(seeking?.toInt() ?: player.position)} / ${mediaTime(player.duration)}",
                    Modifier.padding(start = if (onBlue) 0.dp else 8.dp), style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

/** The seek bar under a playing row. Material 3's default Slider draws a 4dp-wide, 44dp-tall vertical bar as its
 * thumb, a stop dot at the track's end, and its inactive track in secondaryContainer, which is the own-bubble
 * colour and next to the others'-bubble colour: on a bubble the track vanished and only the thumb bar (at the far
 * left early in a file) and the dot showed. Here the track is 4dp, onSurface at 30% for the rest and primary for
 * the played part, with a round 16dp primary thumb and no stop dot. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RowSeekSlider(value: Float, onChange: (Float) -> Unit, onFinished: () -> Unit, range: ClosedFloatingPointRange<Float>, modifier: Modifier) {
    val played = MaterialTheme.colorScheme.primary
    val rest = MaterialTheme.colorScheme.onSurface.copy(alpha = .3f)
    Slider(value = value, onValueChange = onChange, modifier = modifier, onValueChangeFinished = onFinished,
        colors = SliderDefaults.colors(thumbColor = played, activeTrackColor = played, inactiveTrackColor = rest),
        thumb = { Box(Modifier.size(16.dp).background(played, CircleShape)) },
        track = { state ->
            val span = state.valueRange.endInclusive - state.valueRange.start
            val fraction = if (span > 0f) ((state.value - state.valueRange.start) / span).coerceIn(0f, 1f) else 0f
            Canvas(Modifier.fillMaxWidth().height(4.dp)) {
                val y = size.height / 2
                drawLine(rest, Offset(0f, y), Offset(size.width, y), size.height, StrokeCap.Round)
                if (fraction > 0f) drawLine(played, Offset(0f, y), Offset(size.width * fraction, y), size.height, StrokeCap.Round)
            }
        },
        valueRange = range)
}

/** What the Play control at the end of a media file bar shows. It never moves: Play, then the opening
 * state, then Pause (and Play again while paused), all in the same slot. */
internal enum class PlaySlot { Play, Opening, Pause, Resume }

internal fun playSlot(active: Boolean, ready: Boolean, playing: Boolean): PlaySlot = when {
    !active -> PlaySlot.Play
    !ready -> PlaySlot.Opening
    playing -> PlaySlot.Pause
    else -> PlaySlot.Resume
}

internal fun PlaySlot.description(kind: PlaybackKind, name: String): String {
    val media = if (kind == PlaybackKind.Audio) "audio" else "video"
    return when (this) {
        PlaySlot.Play -> "Play $media: $name"
        PlaySlot.Opening -> "Opening $media: $name"
        PlaySlot.Pause -> "Pause $name"
        PlaySlot.Resume -> "Play $name"
    }
}

/** The glyph the Play control draws for each state: no text label, its content description names the action. */
internal enum class PlayGlyph { Play, Spinner, Pause }

internal val PlaySlot.glyph: PlayGlyph get() = when (this) {
    PlaySlot.Play, PlaySlot.Resume -> PlayGlyph.Play
    PlaySlot.Opening -> PlayGlyph.Spinner
    PlaySlot.Pause -> PlayGlyph.Pause
}

/** The compact Play control at the end of a media file bar: a 40dp circle in a tonal tint of the theme's primary
 * colour (translucent, so it reads on the file row and on a bubble alike), with the glyph in primary. The tint and
 * size never change across Play, opening and Pause. [onClick] null: shown but not a button, so a row in bulk
 * selection keeps its own toggle gesture. */
@Composable
private fun MediaPlayButton(slot: PlaySlot, description: String, onClick: (() -> Unit)?) {
    val accent = MaterialTheme.colorScheme.primary
    Box(Modifier.size(40.dp).clip(CircleShape).background(accent.copy(alpha = .18f))
        .semantics(mergeDescendants = true) { contentDescription = description }
        .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier),
        contentAlignment = Alignment.Center) {
        when (slot.glyph) {
            PlayGlyph.Spinner -> CircularProgressIndicator(Modifier.size(20.dp), color = accent, strokeWidth = 2.dp)
            PlayGlyph.Play -> Canvas(Modifier.size(18.dp)) {
                // Nudged right of centre, as a triangle's visual centre sits left of its box's.
                drawPath(Path().apply {
                    moveTo(size.width * .24f, size.height * .1f); lineTo(size.width * .92f, size.height * .5f)
                    lineTo(size.width * .24f, size.height * .9f); close()
                }, accent)
            }
            PlayGlyph.Pause -> Canvas(Modifier.size(18.dp)) {
                val bar = Size(size.width * .24f, size.height * .8f)
                val corner = CornerRadius(size.width * .06f)
                drawRoundRect(accent, Offset(size.width * .18f, size.height * .1f), bar, corner)
                drawRoundRect(accent, Offset(size.width * .58f, size.height * .1f), bar, corner)
            }
        }
    }
}

/** A media file row: [bar] draws the file bar with the Play control this passes it; the picture (video), the
 * seek bar and errors go below it. With [compact] off (Settings), the earlier layout: the bar has no control and
 * Play is its own button below it, then Play/Pause, seek and time once it opens. */
@Composable
internal fun InlinePlayback(message: FerryMessage.File, kind: PlaybackKind, model: FerryViewModel, surface: PreviewSurface,
                            enabled: Boolean, viewport: LayoutBoundsHolder?, compact: Boolean = true,
                            bar: @Composable ((@Composable () -> Unit)?) -> Unit) {
    val controller = LocalInlinePlayback.current ?: return bar(null)
    OnScreen(viewport) { visible ->
        val active = controller.session(message, surface)
        // Without the bar, the row is the only control: scrolling it away, leaving or covering its surface ends it.
        if (!controller.bar && active != null) {
            if (!visible || !enabled) SideEffect { controller.stop(active) }
            DisposableEffect(active) { onDispose { if (!controller.bar) controller.stop(active) } }
        }
        val slot = playSlot(active != null, active?.player?.ready == true, active?.player?.playing == true)
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        // Don't consume the parent row's selection gesture. Off screen or while selecting, the play bar carries the controls.
        // While the file opens the control takes taps without acting, so they don't fall through to the bar's Save.
        val start = { controller.start(message, kind, surface, model) { playbackForeground(lifecycle.currentState) } }
        if (compact) {
            val tap: (() -> Unit)? = if (!visible || !enabled) null else if (slot == PlaySlot.Opening) { {} }
                else if (active == null) start
                else { { active.player.command(PlaybackCommand.Toggle) } }
            bar { MediaPlayButton(slot, slot.description(kind, message.file.name), tap) }
        } else {
            bar(null)
            // The layout before the compact control (b0bb6be), from git history: Play as its own button under the file bar.
            val label = if (kind == PlaybackKind.Audio) "Play audio" else "Play video"
            if (!visible || !enabled) Box(Modifier.heightIn(min = 48.dp).padding(horizontal = 12.dp), contentAlignment = Alignment.CenterStart) { Text(label) }
            else if (active == null) TextButton(onClick = start, modifier = Modifier.semantics { contentDescription = "$label: ${message.file.name}" }) { Text(label) }
        }
        if (visible && enabled && active == null) {
            if (controller.failed == (message.id to surface)) ErrorText("Cannot play this file. Try again or save the original.")
        } else if (visible && enabled && active != null) {
            if (kind == PlaybackKind.Video) Box(Modifier.fillMaxWidth().height(192.dp).background(Color.Black), contentAlignment = Alignment.Center) {
                AndroidEmbeddedExternalSurface(Modifier.aspectRatio(active.player.aspect)) {
                    onSurface { output, _, _ ->
                        active.player.attach(output)
                        // Scrolled away: keep the sound, drop the picture. Before it starts, end it instead.
                        output.onDestroyed { if (!active.player.detach(output)) controller.stop(active) }
                    }
                }
            }
            PlaybackControls(active, toggle = !compact)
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

/** Gives a started player its picture back. After [MediaPlayer.setSurface] with null, Android's player shuts the video
 * decoder down; a new surface brings it back with a seek of the whole player to the previous sync frame, which for a
 * clip with sparse keyframes is its start (frameworks/av NuPlayer, kWhatSetVideoSurface). Read the position first and
 * seek back to it frame-exactly afterwards, as a user seek does; the player applies that seek after its own. */
internal fun <S> reattach(surface: S, position: () -> Int, setSurface: (S) -> Unit, seekExact: (Long) -> Unit) {
    val at = position()
    setSurface(surface)
    seekExact(at.toLong())
}

internal sealed interface PlaybackCommand {
    data object Toggle : PlaybackCommand
    data object Update : PlaybackCommand
    data object End : PlaybackCommand
    data class Seek(val millis: Long) : PlaybackCommand
}

/** One foreground decoder per explicit activation. Use inline native Compose controls instead
 * of MediaController's separate focusable popup. Playback stops when its activity pauses (see
 * [playbackForeground]), not when another window takes focus. */
internal class RowPlayer {
    private val firstSurface = CompletableDeferred<Surface>()
    private val commands = Channel<PlaybackCommand>(Channel.UNLIMITED)
    private val lock = Any()
    /** Guarded by [lock]: the started player and its picture, for main-thread surface changes. */
    private var started: MediaPlayer? = null
    private var output: Surface? = null
    var ready by mutableStateOf(false); private set
    var playing by mutableStateOf(false); private set
    var duration by mutableIntStateOf(0); private set
    var position by mutableIntStateOf(0); private set
    var aspect by mutableFloatStateOf(16f / 9f); private set
    fun command(action: PlaybackCommand) { commands.trySend(action) }

    /** Main thread, from a row's surface callback. A returning row shows the picture again, from where the sound is. */
    fun attach(surface: Surface) {
        if (firstSurface.complete(surface)) return
        synchronized(lock) {
            output = surface
            started?.let { media -> runCatching { reattach(surface, { media.currentPosition }, media::setSurface) { media.seekTo(it, MediaPlayer.SEEK_CLOSEST) } } }
        }
    }

    /** Main thread, before [surface] is released. A started player keeps the sound without a picture, synchronously,
     * so it never draws into a released surface. Before that, setDataSource may still hold the player while it
     * probes remote bytes: return false so the caller ends playback instead of blocking the UI on it. */
    fun detach(surface: Surface): Boolean = synchronized(lock) {
        val media = started ?: return false
        if (output === surface) { output = null; runCatching { media.setSurface(null) } }
        true
    }

    suspend fun play(context: Context, url: String, size: Long, kind: PlaybackKind) {
        val output = if (kind == PlaybackKind.Video) withTimeoutOrNull(15_000) { firstSurface.await() } ?: throw IOException("Video surface unavailable") else null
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
            .setOnAudioFocusChangeListener({ if (it < 0) command(PlaybackCommand.End) }, handler).build()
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
            media.setOnCompletionListener { command(PlaybackCommand.End) }
            media.setOnSeekCompleteListener { command(PlaybackCommand.Update) }
            media.setOnVideoSizeChangedListener { _, w, h -> if (w > 0 && h > 0) aspect = w.toFloat() / h }
            media.setSource()
            currentCoroutineContext().ensureActive()
            media.prepareAsync()
            if (withTimeoutOrNull(30_000) { prepared.await(); true } != true) throw IOException("Playback timed out")
            hasFocus = audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            if (!hasFocus) throw IOException("Audio focus unavailable")
            duration = media.duration
            media.start()
            synchronized(lock) { started = media; this.output = output }
            playing = true; ready = true
            while (currentCoroutineContext().isActive) {
                val action = if (playing) withTimeoutOrNull(300) { commands.receive() } else commands.receive()
                when (action) {
                    is PlaybackCommand.Seek -> media.seekTo(action.millis, MediaPlayer.SEEK_CLOSEST)
                    PlaybackCommand.Toggle -> { if (playing) media.pause() else media.start(); playing = !playing }
                    PlaybackCommand.End -> break
                    PlaybackCommand.Update, null -> Unit
                }
                position = media.currentPosition.coerceIn(0, duration.coerceAtLeast(0))
            }
        } finally {
            synchronized(lock) { if (started === media) { started = null; this.output = null } }
            if (hasFocus) audio.abandonAudioFocusRequest(focus)
            media.release()
        }
    }
}
