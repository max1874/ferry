package com.max1874.ferry

import android.content.ActivityNotFoundException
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
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

@Composable
internal fun MessageText(message: FerryMessage.Text, display: DisplayOptions, modifier: Modifier = Modifier, interactive: Boolean = true) {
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
        if (display.linkCards) for (link in remember(links) { links.localCards() }) key(link) {
            SiteLinkCard(link, style, interactive, open)
        }
        if (openFailed) ErrorText("No app could open this link. You can still copy the message.")
    }
}

@Composable
private fun SiteLinkCard(link: SiteLink, style: SpanStyle, interactive: Boolean, open: (String) -> Unit) {
    Surface(modifier = Modifier.padding(top = 6.dp), shape = RoundedCornerShape(16.dp), tonalElevation = 2.dp) {
        Column(Modifier.padding(12.dp)) {
            Text(when (link) {
                is SiteLink.Website -> "Website"
                is SiteLink.YouTube -> "YouTube video"
                is SiteLink.GitHub -> "GitHub repository"
            }, style = MaterialTheme.typography.labelLarge)
            val label = when (link) {
                is SiteLink.Website -> link.address
                is SiteLink.GitHub -> "Open ${link.owner}/${link.repo} on GitHub"
                is SiteLink.YouTube -> "Open ${link.id} on YouTube"
            }
            Text(buildAnnotatedString {
                append(label)
                if (interactive) addLink(LinkAnnotation.Url(link.openUrl, TextLinkStyles(style)) { open(link.openUrl) }, 0, length)
                else addStyle(style, 0, length)
            }, modifier = Modifier.padding(vertical = 6.dp))
            if (link is SiteLink.YouTube) VideoThumbnail(link, interactive)
        }
    }
}

@Composable
private fun VideoThumbnail(video: SiteLink.YouTube, interactive: Boolean) {
    val scope = rememberCoroutineScope()
    val request = remember(scope, video) { ThumbnailRequest(scope) { YouTubeThumbnail().load(video) } }
    LifecycleStartEffect(request) { onStopOrDispose { request.release() } }
    when (val state = request.state.collectAsState().value) {
        is ThumbnailState.Ready -> Image(state.value.asImageBitmap(), "YouTube thumbnail for ${video.id}",
            modifier = Modifier.sizeIn(maxWidth = 260.dp, maxHeight = 195.dp))
        ThumbnailState.Loading -> Text("Loading thumbnail…")
        else -> {
            if (state == ThumbnailState.Failed) Text("Thumbnail unavailable. You can still open the video.")
            Text("Loading shares your IP address and this video ID with Google.", style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = request::load, enabled = interactive) { Text(if (state == ThumbnailState.Failed) "Retry thumbnail" else "Load thumbnail") }
        }
    }
}

internal sealed interface ThumbnailState<out T> {
    data object Idle : ThumbnailState<Nothing>
    data object Loading : ThumbnailState<Nothing>
    data object Failed : ThumbnailState<Nothing>
    data class Ready<T>(val value: T) : ThumbnailState<T>
}

/** Owned by a visible card. Neither receipt, foregrounding nor a failed request authorizes another fetch. */
internal class ThumbnailRequest<T>(private val scope: CoroutineScope, private val fetch: suspend () -> T) {
    private val mutable = MutableStateFlow<ThumbnailState<T>>(ThumbnailState.Idle)
    val state = mutable.asStateFlow()
    private var job: Job? = null

    fun load() {
        if (mutable.value != ThumbnailState.Idle && mutable.value != ThumbnailState.Failed) return
        mutable.value = ThumbnailState.Loading
        job = scope.launch {
            try {
                val value = fetch()
                ensureActive()
                mutable.value = ThumbnailState.Ready(value)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                ensureActive()
                mutable.value = ThumbnailState.Failed
            }
        }
    }

    fun release() {
        job?.cancel()
        job = null
        mutable.value = ThumbnailState.Idle
    }
}
