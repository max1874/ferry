package com.max1874.ferry

import android.text.format.Formatter
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlin.math.roundToInt

/** The profile and storage details at the top of the navigation menu. */
@Composable
internal fun ServerProfileHeader(state: FerryUiState, model: FerryViewModel, visible: Boolean, openProfile: () -> Unit) {
    val style = state.display.storageStyle.takeIf { state.display.showStorageIndicator && !state.legacyFeed }
    val sample = state.serverStorage.takeIf { state.phase == ConnectionPhase.CONNECTED }
    if (visible && state.canReadStorage && LocalWindowInfo.current.isWindowFocused) {
        LifecycleResumeEffect(model) {
            model.setStorageHeaderVisible(true)
            onPauseOrDispose { model.setStorageHeaderVisible(false) }
        }
    }
    val device = state.currentDevice
    val deviceName = device?.name ?: state.deviceName.ifBlank { "This device" }
    val name = if (state.display.aliasConfigured) state.display.alias.ifBlank { deviceName }
        else device?.displayName ?: deviceName
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small)
            .clickable(onClickLabel = "Open profile settings", onClick = openProfile)
            .padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                SenderAvatar(device?.let { SenderProfile(it.id, it.photo, it.displayName) }, state.display,
                    state.senderPhotos, if (style == StorageStyle.Ring) 34.dp else 40.dp, model::requestSenderPhoto)
                if (style == StorageStyle.Ring) StorageMeter(style, sample, Modifier.size(46.dp))
            }
            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                Text(name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                TimelineSubtitle(state.timeline, cleanup = state.display.autoCleanup)
            }
        }
        if (style != null) Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)
            .semantics(mergeDescendants = true) {}) {
            when (style) {
                StorageStyle.Line -> StorageMeter(style, sample, Modifier.fillMaxWidth().height(4.dp))
                StorageStyle.Segments -> StorageMeter(style, sample, Modifier.size(width = 92.dp, height = 9.dp))
                StorageStyle.Ring -> Unit
            }
            if (style != StorageStyle.Ring) Spacer(Modifier.height(6.dp))
            if (sample == null) Text("Server storage unavailable", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            else {
                val free = Formatter.formatShortFileSize(context, sample.availableBytes)
                val total = Formatter.formatShortFileSize(context, sample.totalBytes)
                Text("$free free of $total", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                Text("Server storage · ${sample.usedPercent.roundToInt()}% used", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun StorageMeter(style: StorageStyle, sample: ServerStorage?, modifier: Modifier) {
    val track = MaterialTheme.colorScheme.outlineVariant
    val percent = sample?.usedPercent
    val signal = percent?.let { Color(storageArgb(it)) }
    Canvas(modifier) {
        val fraction = percent?.let { (it / 100).toFloat() }
        // A measured zero has a solid, empty track. No measurement has a broken
        // neutral track (or hollow segments), never a numeric zero or signal color.
        val dashes = if (fraction == null && style != StorageStyle.Segments)
            PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx())) else null
        when (style) {
            StorageStyle.Ring -> {
                val stroke = Stroke(3.dp.toPx(), cap = if (dashes == null) StrokeCap.Round else StrokeCap.Butt, pathEffect = dashes)
                val radius = (size.minDimension - stroke.width) / 2
                drawCircle(track, radius, style = stroke)
                if (signal != null && fraction != null && fraction > 0) drawArc(signal, -90f, 360 * fraction, false,
                    Offset(stroke.width / 2, stroke.width / 2), Size(radius * 2, radius * 2), style = stroke)
            }
            StorageStyle.Line -> {
                val corners = CornerRadius(size.height / 2)
                if (dashes == null) drawRoundRect(track, cornerRadius = corners)
                else drawLine(track, Offset(0f, center.y), Offset(size.width, center.y), size.height, pathEffect = dashes)
                if (signal != null && fraction != null && fraction > 0) drawRoundRect(signal, size = Size(size.width * fraction, size.height), cornerRadius = corners)
            }
            StorageStyle.Segments -> {
                val gap = 1.5.dp.toPx()
                val w = (size.width - 8 * gap) / 9
                val corners = CornerRadius(1.dp.toPx())
                repeat(9) { i ->
                    val left = (w + gap) * i
                    val top = Offset(left, 0f); val segment = Size(w, size.height)
                    if (fraction == null) {
                        val hairline = 1.dp.toPx()
                        drawRoundRect(track, Offset(left + hairline / 2, hairline / 2), Size(w - hairline, size.height - hairline),
                            corners, style = Stroke(hairline))
                    } else drawRoundRect(track, top, segment, corners)
                    if (signal != null && fraction != null && fraction * 9 > i) {
                        clipRect(left = left, right = left + w * (fraction * 9 - i).coerceAtMost(1f)) {
                            drawRoundRect(signal, top, segment, corners)
                        }
                    }
                }
            }
        }
    }
}
