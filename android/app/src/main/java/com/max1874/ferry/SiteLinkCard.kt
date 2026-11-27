package com.max1874.ferry

import android.content.ActivityNotFoundException
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.LayoutBoundsHolder
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal val LocalThumbnailLoader = staticCompositionLocalOf<suspend (SiteLink.YouTube) -> Bitmap> { YouTubeThumbnail()::load }

@Composable
internal fun MessageText(message: FerryMessage.Text, display: DisplayOptions, viewport: LayoutBoundsHolder?, modifier: Modifier,
                         interactive: Boolean, loadPreview: suspend (String) -> LinkPreview) {
    val links = remember(message.text) { messageLinks(message.text) }
    val handler = LocalUriHandler.current
    var openFailed by remember(message.text) { mutableStateOf(false) }
    val open: (String) -> Unit = remember(message.text, handler) { { url ->
        openFailed = false
        try { handler.openUri(url) }
        catch (_: IllegalArgumentException) { openFailed = true }
        catch (_: ActivityNotFoundException) { openFailed = true }
        catch (_: SecurityException) { openFailed = true }
    } }
    val style = SpanStyle(color = MaterialTheme.colorScheme.primary, textDecoration = TextDecoration.Underline)
    val body = remember(message.text, links, style, open, interactive) {
        buildAnnotatedString {
            append(message.text)
            for (link in links) {
                if (interactive) addLink(LinkAnnotation.Url(link.url, TextLinkStyles(style)) { open(link.url) }, link.start, link.end)
                else addStyle(style, link.start, link.end)
            }
        }
    }
    Column(modifier) {
        Text(body, fontSize = display.size.sp.sp, lineHeight = (display.size.sp + 7).sp)
        if (display.linkCards) {
            val providers = remember(links) { links.localCards() }
            for (link in providers) key(message.id, link) {
                SiteLinkCard(link, style, interactive, open, viewport, display.automaticYouTubeThumbnails)
            }
            val urls = remember(links) { links.asSequence().filter { it.canRequestPreview }.map { it.url }.distinct().take(3 - providers.size).toList() }
            for ((index, url) in urls.withIndex()) key(message.id, message.editSequence, message.text, url) {
                VisibleCard(viewport) { visible -> GenericPreview(url, if (urls.size == 1) "Load preview" else "Load preview ${index + 1}",
                    visible, interactive) { loadPreview(url) } }
            }
        }
        if (openFailed) ErrorText("No app could open this link. You can still copy the message.")
    }
}

/** Precomposition is not visibility: even a placed message can have a card below a long text body. */
@Composable
internal fun VisibleCard(viewport: LayoutBoundsHolder?, content: @Composable (Boolean) -> Unit) {
    var visible by remember(viewport) { mutableStateOf(false) }
    val modifier = if (viewport != null) Modifier.onVisibilityChanged(minFractionVisible = 0f, viewportBounds = viewport) { visible = it } else Modifier
    Column(modifier) { content(visible && LocalWindowInfo.current.isWindowFocused) }
}

@Composable
private fun SiteLinkCard(link: SiteLink, style: SpanStyle, interactive: Boolean, open: (String) -> Unit,
                         viewport: LayoutBoundsHolder?, automatic: Boolean) {
    VisibleCard(viewport) { visible ->
        Surface(modifier = Modifier.padding(top = 6.dp), shape = RoundedCornerShape(16.dp), tonalElevation = 2.dp) {
            Column(Modifier.padding(12.dp)) {
                Text(when (link) {
                    is SiteLink.YouTube -> "YouTube video"
                    is SiteLink.GitHub -> "GitHub repository"
                }, style = MaterialTheme.typography.labelLarge)
                val label = when (link) {
                    is SiteLink.GitHub -> "Open ${link.owner}/${link.repo} on GitHub"
                    is SiteLink.YouTube -> "Open ${link.id} on YouTube"
                }
                Text(buildAnnotatedString {
                    append(label)
                    if (interactive) addLink(LinkAnnotation.Url(link.openUrl, TextLinkStyles(style)) { open(link.openUrl) }, 0, length)
                    else addStyle(style, 0, length)
                }, modifier = Modifier.padding(vertical = 6.dp))
                if (link is SiteLink.YouTube) VideoThumbnail(link, interactive, visible, automatic)
            }
        }
    }
}

@Composable
private fun VideoThumbnail(video: SiteLink.YouTube, interactive: Boolean, visible: Boolean, automatic: Boolean) {
    val load = LocalThumbnailLoader.current
    val request = rememberCardRequest(visible, automatic) { load(video) }
    when (val state = request.state.collectAsState().value) {
        is CardState.Ready -> Image(state.value.asImageBitmap(), "YouTube thumbnail for ${video.id}",
            modifier = Modifier.sizeIn(maxWidth = 260.dp, maxHeight = 195.dp))
        CardState.Loading -> Text("Loading thumbnail…")
        CardState.Idle if automatic -> Text("Video thumbnail", style = MaterialTheme.typography.bodySmall)
        else -> {
            if (state == CardState.Failed) Text("Thumbnail unavailable. You can still open the video.")
            Text("Loading shares your IP address and this video ID with Google.", style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = request::load, enabled = interactive && visible) { Text(if (state == CardState.Failed) "Retry thumbnail" else "Load thumbnail") }
        }
    }
}

@Composable
private fun GenericPreview(url: String, label: String, visible: Boolean, interactive: Boolean, load: suspend () -> LinkPreview) {
    val request = rememberCardRequest(visible, automatic = false, fetch = load)
    when (val state = request.state.collectAsState().value) {
        is CardState.Ready -> Surface(shape = MaterialTheme.shapes.medium, tonalElevation = 2.dp) {
            Column(Modifier.padding(12.dp)) {
                state.value.title?.let { Text(it, style = MaterialTheme.typography.titleSmall) }
                state.value.description?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                state.value.image?.let { Image(it.asImageBitmap(), "Link preview image", Modifier.sizeIn(maxWidth = 260.dp, maxHeight = 195.dp)) }
            }
        }
        CardState.Loading -> Text("Loading preview…")
        else -> {
            if (state == CardState.Failed) Text("Preview unavailable. You can still open the link.")
            val action = if (state == CardState.Failed) "Retry preview" else label
            TextButton(request::load, Modifier.semantics { contentDescription = "$action for $url" }, enabled = interactive && visible) { Text(action) }
        }
    }
}
