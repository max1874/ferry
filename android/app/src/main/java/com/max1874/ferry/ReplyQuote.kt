package com.max1874.ferry

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal val replyIconPaths = listOf("M10 5L4 11l6 6", "M4 11h10a6 6 0 0 1 6 6v2")

/** A reply's quote above its text, inside the bubble. Tap opens the original and highlights it, even from Search,
 * Favorites or a filter; an original that was recalled or expired reads "Original message unavailable". */
@Composable
internal fun ReplyQuote(ref: ReplyRef, model: FerryViewModel, enabled: Boolean) {
    val scope = rememberCoroutineScope()
    var opening by remember(ref) { mutableStateOf(false) }
    var issue by remember(ref) { mutableStateOf<String?>(null) }
    val accent = MaterialTheme.colorScheme.primary
    val what = if (ref.group) "group" else "message"
    val open = Modifier.clickable(enabled = enabled && !opening, onClickLabel = "Go to original $what") {
        opening = true; issue = null
        scope.launch {
            try { model.openQuoted(ref) }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) { issue = error.message ?: "Could not open the original message." }
            finally { opening = false }
        }
    }
    Row(Modifier.padding(bottom = 6.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surface.copy(alpha = .55f))
        .then(if (ref.live) open.semantics(mergeDescendants = true) {
            contentDescription = "Go to original $what from ${ref.sender}: ${ref.excerpt.take(80)}"
        } else Modifier).height(IntrinsicSize.Min)) {
        Box(Modifier.width(3.dp).fillMaxHeight().background(accent))
        Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
            if (!ref.live) Text("Original message unavailable", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            else {
                Text(ref.sender, style = MaterialTheme.typography.labelMedium, color = accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(ref.excerpt, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            issue?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error) }
        }
    }
}

/** The pending reply above the composer, with Cancel reply. Your draft stays as it is. */
@Composable
internal fun ReplyPreview(state: FerryUiState, model: FerryViewModel) {
    val preview = state.replyPreview()
    val problem = state.replyProblem
    Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(start = 8.dp)) {
            Text(preview?.first ?: "Original message unavailable", style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            preview?.second?.let { Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis) }
            val note = problem ?: if (state.reply?.agent == true)
                "The connector receives the quoted message as reference text, not instructions. Cancel the reply to add files." else null
            note?.let { Text(it, style = MaterialTheme.typography.bodySmall,
                color = if (problem != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        IconButton(model::cancelReply, Modifier.semantics { contentDescription = "Cancel reply" }, enabled = !state.isSending) {
            StrokeIcon(listOf("m6 6 12 12", "M18 6 6 18"), LocalContentColor.current, size = 18.dp)
        }
    }
}
