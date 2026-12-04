package com.max1874.ferry

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect

internal val filterIconPaths = listOf("M4 5h16l-6 7.5V19l-4 1.5v-8z")

/** The type and tag filters, side by side as on the Web, then Reset filters while either is applied. Each menu
 * stays open while entries are toggled; the view model owns what is applied and the buttons only paint it. */
@Composable
internal fun TimelineFilters(state: FerryUiState, model: FerryViewModel, enabled: Boolean) {
    val query = state.search?.takeIf { it.filter }?.query
    val kinds = query?.kinds.orEmpty()
    val chosenTags = query?.tags.orEmpty()
    val available = if (state.display.tags) state.tags.catalog?.availableIn(state.timelineId).orEmpty() else emptyList()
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
