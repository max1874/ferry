package com.max1874.ferry

import android.text.format.Formatter
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlin.math.roundToInt

internal val menuIconPaths = listOf("M4 6h16", "M4 12h16", "M4 18h16")
internal val filterIconPaths = listOf("M4 5h16l-6 7.5V19l-4 1.5v-8z")

/** Chat top bar: menu, local profile with the server storage ring, then filter, search and more actions. */
@Composable
internal fun ChatHeader(state: FerryUiState, model: FerryViewModel, covered: Boolean, openMenu: () -> Unit) {
    val style = state.display.storageStyle.takeIf { state.display.showStorageIndicator }
    val sample = state.serverStorage.takeIf { state.phase == ConnectionPhase.CONNECTED }
    var detail by remember(style, state.currentDevice, state.serverAddress) { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    if (!covered && state.canReadStorage && LocalWindowInfo.current.isWindowFocused) {
        LifecycleResumeEffect(model) {
            model.setStorageHeaderVisible(true)
            onPauseOrDispose { model.setStorageHeaderVisible(false) }
        }
    }
    LifecycleResumeEffect(Unit) { onPauseOrDispose { detail = false; menu = false } }
    val showDetail = { detail = true }
    // Also allow taps directly on the line/segments. The profile button provides the
    // same action as a single named accessibility target, independent of meter size.
    val tapMeter = Modifier.clearAndSetSemantics {}.clickable(onClick = showDetail)
    val name = state.display.alias.ifBlank { state.currentDevice?.name ?: "FerryDrop" }
    val canBrowse = state.timelinePage.before != null && !state.incompatible
    val filtering = state.search?.filter == true
    Box(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 8.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(openMenu, Modifier.semantics { contentDescription = "Open menu" }) {
                StrokeIcon(menuIconPaths, LocalContentColor.current, size = 22.dp)
            }
            TimelineFilters(state, model, enabled = canBrowse && state.bulkRecall == null && (state.search == null || filtering))
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                // With an indicator the photo is its control: tap for capacity, or the profile from there.
                val action = Modifier.clip(CircleShape).clickable(role = Role.Button, onClick = { if (style == null) model.openSettings() else showDetail() })
                    .semantics { contentDescription = if (style == null) "Open profile settings" else "Server storage and profile" }
                Box(Modifier.fillMaxSize().then(action), contentAlignment = Alignment.Center) {
                    LocalProfileAvatar(state.display.photo, if (style == StorageStyle.Ring) 32.dp else 36.dp, decorative = true)
                    if (style == StorageStyle.Ring) StorageMeter(style, sample, Modifier.size(42.dp))
                }
                DropdownMenu(detail && style != null, { detail = false }, modifier = Modifier.semantics { paneTitle = "Server storage" }) {
                    val context = LocalContext.current
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                        if (sample == null) Text("Server storage unavailable") else {
                            val free = Formatter.formatShortFileSize(context, sample.availableBytes)
                            val total = Formatter.formatShortFileSize(context, sample.totalBytes)
                            Text("$free free of $total", fontWeight = FontWeight.SemiBold)
                            Text("Server storage · ${sample.usedPercent.roundToInt()}% used", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    HorizontalDivider()
                    DropdownMenuItem({ Text("Local profile") }, { detail = false; model.openSettings() })
                }
            }
            Column(Modifier.weight(1f).clip(MaterialTheme.shapes.small).clickable(onClickLabel = "Open profile settings", onClick = model::openSettings)
                .padding(horizontal = 6.dp, vertical = 2.dp)) {
                Text(name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                TimelineSubtitle(state.currentTimeline)
            }
            if (style == StorageStyle.Segments) Box(Modifier.size(width = 48.dp, height = 48.dp).then(tapMeter), contentAlignment = Alignment.Center) {
                StorageMeter(style, sample, Modifier.size(width = 46.dp, height = 9.dp))
            }
            // Favorites, Search and ⋮ (Select messages, Auto-cleanup, Clear history) don't apply to a
            // filter's results (type or tag); they return with All, as on Web.
            if (!filtering) {
                IconButton(model::openFavorites, Modifier.semantics { contentDescription = "Favorites" }, enabled = canBrowse && state.bulkRecall == null) {
                    StrokeIcon(starIconPaths, LocalContentColor.current, size = 20.dp)
                }
                IconButton(model::openSearch, Modifier.semantics { contentDescription = "Search history" }, enabled = canBrowse && state.bulkRecall == null) {
                    StrokeIcon(searchIconPaths, LocalContentColor.current, size = 20.dp)
                }
            }
            if (!filtering) Box {
                IconButton({ menu = true }, Modifier.semantics { contentDescription = "More options" }) {
                    Text("⋮", style = MaterialTheme.typography.titleLarge)
                }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem({ Text("Select messages") }, { menu = false; model.startRecallSelection() },
                        leadingIcon = { StrokeIcon(selectIconPaths, LocalContentColor.current, size = 18.dp) },
                        enabled = state.messages.isNotEmpty() && state.recalling.isEmpty() && !state.isSending && !state.preparingFile)
                    AutoCleanupMenuItem(state) { menu = false; model.openAutoCleanup() }
                    DropdownMenuItem({ Text("Clear history", color = MaterialTheme.colorScheme.error) }, { menu = false; model.openClearHistory() },
                        leadingIcon = { StrokeIcon(trashIconPaths, MaterialTheme.colorScheme.error, size = 18.dp) },
                        enabled = state.phase == ConnectionPhase.CONNECTED && !state.incompatible && !state.timelineBusy)
                }
            }
        }
        if (style == StorageStyle.Line) Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = 16.dp)
            .height(12.dp).then(tapMeter), contentAlignment = Alignment.BottomCenter) {
            StorageMeter(style, sample, Modifier.fillMaxWidth().height(4.dp))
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

/** The type and tag filters, side by side as on the Web, then Reset filters while either is applied. Each menu
 * stays open while entries are toggled; the view model owns what is applied and the buttons only paint it. */
@Composable
private fun TimelineFilters(state: FerryUiState, model: FerryViewModel, enabled: Boolean) {
    val query = state.search?.takeIf { it.filter }?.query
    val kinds = query?.kinds.orEmpty()
    val chosenTags = query?.tags.orEmpty()
    val available = state.tags.catalog?.availableIn(state.timelineId).orEmpty()
    var typeOpen by remember { mutableStateOf(false) }
    var tagOpen by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) { onPauseOrDispose { typeOpen = false; tagOpen = false } }
    if (!enabled) { typeOpen = false; tagOpen = false }
    Box {
        val types = kinds.map { it.label }
        FilterButton(typeFilterLabel(kinds), "Filter by type: " + (if (types.isEmpty()) "all" else types.joinToString(", ")),
            kinds.isNotEmpty(), enabled) { typeOpen = true }
        DropdownMenu(typeOpen, { typeOpen = false }) {
            FilterEntry("All", kinds.isEmpty(), toggle = model::clearTypeFilter)
            SearchKind.filters.forEach { kind -> FilterEntry(kind.label, kind in kinds) { model.toggleTypeFilter(kind) } }
        }
    }
    if (available.isNotEmpty()) Box {
        val names = chosenTags.map { id -> available.firstOrNull { it.id == id }?.name ?: "Tag" }
        FilterButton(tagFilterLabel(names), "Filter by tag: " + (if (names.isEmpty()) "all tags" else names.joinToString(", ")),
            chosenTags.isNotEmpty(), enabled) { tagOpen = true }
        DropdownMenu(tagOpen, { tagOpen = false }) {
            FilterEntry("All tags", chosenTags.isEmpty(), toggle = model::clearTagFilter)
            available.forEach { tag -> FilterEntry(tag.name, tag.id in chosenTags, dot = tag.color) { model.toggleTagFilter(tag.id) } }
        }
    }
    if (query != null) IconButton(model::resetFilters, Modifier.size(36.dp).semantics { contentDescription = "Reset filters" }, enabled = enabled) {
        StrokeIcon(listOf("M6 6l12 12", "M18 6 6 18"), LocalContentColor.current, size = 18.dp)
    }
}

@Composable
private fun FilterButton(text: String, name: String, applied: Boolean, enabled: Boolean, open: () -> Unit) {
    val color = if (applied) MaterialTheme.colorScheme.primary else LocalContentColor.current
    TextButton(open, Modifier.heightIn(min = 40.dp).widthIn(max = 116.dp).semantics { contentDescription = name }, enabled = enabled,
        contentPadding = PaddingValues(horizontal = 6.dp), colors = ButtonDefaults.textButtonColors(contentColor = color)) {
        StrokeIcon(filterIconPaths, if (enabled) color else LocalContentColor.current, size = 16.dp)
        Spacer(Modifier.width(3.dp))
        Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun FilterEntry(text: String, checked: Boolean, dot: TagColor? = null, toggle: () -> Unit) {
    DropdownMenuItem({ Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis) }, toggle,
        leadingIcon = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Checkbox(checked, onCheckedChange = null)
                if (dot != null) TagDot(dot)
            }
        },
        modifier = Modifier.semantics { role = Role.Checkbox; selected = checked })
}
