package com.max1874.ferry

import android.content.ActivityNotFoundException
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutBoundsHolder
import androidx.compose.ui.layout.layoutBounds
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch

internal val LocalPreviewViewport = staticCompositionLocalOf<LayoutBoundsHolder?> { null }
internal val LocalPreviewSurface = staticCompositionLocalOf { PreviewSurface.Timeline }

internal val LocalThumbnailLoader = staticCompositionLocalOf<suspend (YouTubeVideo) -> Bitmap> { YouTubeThumbnail()::load }

/** [text] with its links styled and, when [interactive], tappable; [failed] reports whether the last open found no app. */
@Composable
private fun linkedBody(text: String, links: List<MessageLink>, interactive: Boolean, failed: (Boolean) -> Unit): androidx.compose.ui.text.AnnotatedString {
    val handler = LocalUriHandler.current
    val report by rememberUpdatedState(failed)
    val open: (String) -> Unit = remember(text, handler) { { url ->
        report(false)
        try { handler.openUri(url) }
        catch (_: IllegalArgumentException) { report(true) }
        catch (_: ActivityNotFoundException) { report(true) }
        catch (_: SecurityException) { report(true) }
    } }
    val style = SpanStyle(color = MaterialTheme.colorScheme.primary, textDecoration = TextDecoration.Underline)
    return remember(text, links, style, open, interactive) {
        buildAnnotatedString {
            append(text)
            for (link in links) {
                if (interactive) addLink(LinkAnnotation.Url(link.url, TextLinkStyles(style)) { open(link.url) }, link.start, link.end)
                else addStyle(style, link.start, link.end)
            }
        }
    }
}

/** The Agent's live answer in the Working… bubble, drawn as its reply will be in the timeline: the same text size
 * and tappable links. No link cards here: a preview is read for a posted message, which this text is not yet. The
 * reply gets them once it is posted, under this server's link preview setting like any other message. */
@Composable
internal fun AgentLiveText(text: String, display: DisplayOptions) {
    val links = remember(text) { messageLinks(text) }
    var openFailed by remember(text) { mutableStateOf(false) }
    val body = linkedBody(text, links, interactive = true) { openFailed = it }
    Column {
        Text(body, fontSize = display.size.sp.sp, lineHeight = (display.size.sp + 7).sp)
        if (openFailed) ErrorText("No app could open this link.")
    }
}

@Composable
internal fun MessageText(message: FerryMessage.Text, display: DisplayOptions, viewport: LayoutBoundsHolder?, modifier: Modifier,
                         interactive: Boolean, surface: PreviewSurface, model: FerryViewModel) {
    val links = remember(message.text) { messageLinks(message.text) }
    var openFailed by remember(message.text) { mutableStateOf(false) }
    val body = linkedBody(message.text, links, interactive) { openFailed = it }
    val candidates = remember(links, message.dismissedPreviews, display.linkCards, display.automaticYouTubeThumbnails) {
        links.filter { it.enabled(display) && !previewIsDismissed(it, message.dismissedPreviews) }.groupBy { it.url }.values.take(3)
    }
    Column(modifier) {
        if (viewport == null || candidates.isEmpty()) {
            Text(body, fontSize = display.size.sp.sp, lineHeight = (display.size.sp + 7).sp)
        } else {
            val position = remember { LayoutBoundsHolder() }
            var layout by remember(body) { mutableStateOf<TextLayoutResult?>(null) }
            Text(body, Modifier.layoutBounds(position), fontSize = display.size.sp.sp, lineHeight = (display.size.sp + 7).sp,
                onTextLayout = { layout = it })
            for (occurrences in candidates) key(message, surface, occurrences.first().url) {
                val ranges = remember(layout, occurrences) { layout?.let { text -> occurrences.map {
                    text.getPathForRange(it.start, it.end).getBounds()
                } }.orEmpty() }
                LinkDetails(message, occurrences.first(), ranges, position, viewport, surface, interactive, model)
            }
        }
        if (openFailed) ErrorText("No app could open this link. You can still copy the message.")
    }
}

/** A composed row (or even the top of its text) need not contain a visible URL. Intersect the
 * actual token ranges with this vertical list, not an extra placeholder underneath the message. */
@Composable
private fun LinkDetails(message: FerryMessage.Text, link: MessageLink, ranges: List<Rect>, position: LayoutBoundsHolder,
                        viewport: LayoutBoundsHolder, surface: PreviewSurface, interactive: Boolean, model: FerryViewModel) {
    val window = LocalWindowInfo.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val visible by remember(ranges, position, viewport, window) { derivedStateOf {
        val origin = position.bounds?.positionInRoot
        val clip = viewport.bounds?.boundsInRoot
        window.isWindowFocused && origin != null && clip != null && ranges.any {
            it.top + origin.y < clip.bottom && it.bottom + origin.y > clip.top &&
                it.left + origin.x < clip.right && it.right + origin.x > clip.left
        }
    } }
    val live by rememberUpdatedState { visible && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) }
    var details by remember { mutableStateOf<LinkPreview?>(null) }
    var thumbnail by remember { mutableStateOf<Bitmap?>(null) }
    val load = LocalThumbnailLoader.current
    val state by model.state.collectAsState()
    val allowed = state.activePreviewSurface == surface && link.enabled(state.display)
    if (visible && allowed) LaunchedEffect(lifecycle, model) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            launch { details = model.loadLinkPreview(message, link.url, surface) { live() } }
            if (link.video != null) launch { thumbnail = model.loadVideoThumbnail(message, link.url, surface, { live() }, load) }
        }
    }
    var openFailed by remember(link.url) { mutableStateOf(false) }
    val title = details?.title
    val description = details?.description.takeIf { link.video == null }
    val image = if (link.video == null) details?.image else thumbnail
    if (title != null || description != null || image != null) Surface(Modifier.padding(top = 6.dp), shape = MaterialTheme.shapes.medium, tonalElevation = 2.dp) {
        Column(Modifier.padding(12.dp)) {
            title?.let { title ->
                Text(linkedBody(title, listOf(link.copy(start = 0, end = title.length)), interactive) { openFailed = it },
                    style = MaterialTheme.typography.titleSmall)
            }
            if (openFailed) ErrorText("No app could open this link.")
            description?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            image?.let { bitmap -> Image(remember(bitmap) { bitmap.asImageBitmap() }, if (link.video == null) "Link preview image" else "YouTube thumbnail",
                Modifier.sizeIn(maxWidth = 260.dp, maxHeight = 195.dp)) }
        }
    }
}

/** Attachment previews have their own opt-in, load and failure behavior. */
@Composable
internal fun VisibleCard(viewport: LayoutBoundsHolder?, content: @Composable (Boolean) -> Unit) {
    var visible by remember(viewport) { mutableStateOf(false) }
    val modifier = if (viewport != null) Modifier.onVisibilityChanged(minFractionVisible = 0f, viewportBounds = viewport) { visible = it } else Modifier
    Column(modifier) { content(visible && LocalWindowInfo.current.isWindowFocused) }
}
