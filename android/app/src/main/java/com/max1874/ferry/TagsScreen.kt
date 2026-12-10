package com.max1874.ferry

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.LifecycleResumeEffect

internal val tagIconPaths = listOf("M3 6v5.2a2 2 0 0 0 .6 1.4l7.7 7.7a2.4 2.4 0 0 0 3.4 0l5.6-5.6a2.4 2.4 0 0 0 0-3.4L12.6 3.6A2 2 0 0 0 11.2 3H6a3 3 0 0 0-3 3z",
    "M8.5 7.5a1 1 0 1 1-2 0a1 1 0 1 1 2 0")

private const val MAX_PILLS = 2
private const val PILL_CHARACTERS = 12

/** Each color: the swatch and dot, then pill text on a light and on a dark background. */
private class TagPalette(val base: Color, val light: Color, val dark: Color)

private val palette = mapOf(
    TagColor.GRAY to TagPalette(Color(0xFF8E8E93), Color(0xFF4A4A4F), Color(0xFFD1D1D6)),
    TagColor.RED to TagPalette(Color(0xFFE53935), Color(0xFFB71C1C), Color(0xFFFF8A80)),
    TagColor.ORANGE to TagPalette(Color(0xFFFB8C00), Color(0xFFA84300), Color(0xFFFFB74D)),
    TagColor.YELLOW to TagPalette(Color(0xFFFDD835), Color(0xFF7A5D00), Color(0xFFFFF176)),
    TagColor.GREEN to TagPalette(Color(0xFF43A047), Color(0xFF1B5E20), Color(0xFF81C784)),
    TagColor.TEAL to TagPalette(Color(0xFF00897B), Color(0xFF00574B), Color(0xFF4DD0C4)),
    TagColor.BLUE to TagPalette(Color(0xFF1E88E5), Color(0xFF0D47A1), Color(0xFF90CAF9)),
    TagColor.PURPLE to TagPalette(Color(0xFF8E24AA), Color(0xFF6A1B9A), Color(0xFFCE93D8)),
    TagColor.PINK to TagPalette(Color(0xFFD81B60), Color(0xFFAD1457), Color(0xFFF48FB1)),
    TagColor.SLATE to TagPalette(Color(0xFF5F7D95), Color(0xFF37505F), Color(0xFFB0C4D4)),
    TagColor.CORAL to TagPalette(Color(0xFFFF7043), Color(0xFFBF360C), Color(0xFFFFAB91)),
    TagColor.AMBER to TagPalette(Color(0xFFFFB300), Color(0xFF8A5A00), Color(0xFFFFD54F)),
    TagColor.LIME to TagPalette(Color(0xFFC0CA33), Color(0xFF5F6400), Color(0xFFE6EE9C)),
    TagColor.MINT to TagPalette(Color(0xFF4CC9A0), Color(0xFF00694A), Color(0xFF8FE3C6)),
    TagColor.CYAN to TagPalette(Color(0xFF00ACC1), Color(0xFF006064), Color(0xFF80DEEA)),
    TagColor.SKY to TagPalette(Color(0xFF4FC3F7), Color(0xFF01579B), Color(0xFFB3E5FC)),
    TagColor.VIOLET to TagPalette(Color(0xFF7C4DFF), Color(0xFF5E35B1), Color(0xFFB8A2FF)),
    TagColor.ROSE to TagPalette(Color(0xFFF06292), Color(0xFFC2185B), Color(0xFFF8BBD0)),
    TagColor.BROWN to TagPalette(Color(0xFF795548), Color(0xFF5D4037), Color(0xFFBCAAA4)),
    TagColor.MAROON to TagPalette(Color(0xFF8E1B2B), Color(0xFF7F1424), Color(0xFFEF9A9A)),
    TagColor.GOLD to TagPalette(Color(0xFFC9A227), Color(0xFF6D5600), Color(0xFFFFE082)),
    TagColor.OLIVE to TagPalette(Color(0xFF827717), Color(0xFF4F4A00), Color(0xFFD4CF6A)),
    TagColor.TAN to TagPalette(Color(0xFFC4A484), Color(0xFF6E5434), Color(0xFFE0C9A6)),
    TagColor.NAVY to TagPalette(Color(0xFF283593), Color(0xFF1A237E), Color(0xFF9FA8DA)),
    TagColor.INDIGO to TagPalette(Color(0xFF5C6BC0), Color(0xFF303F9F), Color(0xFFC5CAE9)),
    TagColor.LAVENDER to TagPalette(Color(0xFFB39DDB), Color(0xFF5E4A8A), Color(0xFFD1C4E9)),
    TagColor.MAGENTA to TagPalette(Color(0xFFD500F9), Color(0xFF9C00B0), Color(0xFFEA80FC)),
)

internal fun tagBaseColor(color: TagColor): Color = palette.getValue(color).base

/** A pill name: at most 12 characters, then an ellipsis. The full name stays in the accessible label. */
internal fun pillName(name: String): String =
    if (name.codePointCount(0, name.length) <= PILL_CHARACTERS) name else name.substring(0, name.offsetByCodePoints(0, PILL_CHARACTERS)) + "…"

internal fun tagsLabel(tags: List<TagInfo>): String = "Tags: " + tags.joinToString(", ") { it.name }

@Composable
internal fun TagDot(color: TagColor, size: Dp = 10.dp) {
    Box(Modifier.size(size).background(tagBaseColor(color), CircleShape))
}

internal data class TagPillColors(val background: Color, val content: Color)

/** Keep tag hues while making small labels readable over canvas, grouped bubbles and selection. */
internal fun tagPillColors(color: TagColor?, scheme: ColorScheme): TagPillColors {
    val dark = scheme.background.luminance() < 0.5f
    val colors = color?.let(palette::getValue)
    // An opaque composite prevents a parent's own tint from reducing contrast a second time.
    val background = colors?.base?.copy(alpha = if (dark) 0.20f else 0.16f)?.compositeOver(scheme.surface)
        ?: scheme.surfaceVariant
    val content = colors?.let { if (dark) it.dark else it.light } ?: scheme.onSurfaceVariant
    return TagPillColors(background, content)
}

@Composable
private fun Pill(text: String, color: TagColor?) {
    val colors = tagPillColors(color, MaterialTheme.colorScheme)
    Text(text, Modifier.background(colors.background, RoundedCornerShape(50)).padding(horizontal = 6.dp, vertical = 1.dp),
        color = colors.content, style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
}

/** Compact tag pills for a metadata line: two at most, then `+N`. One accessible label lists every name. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TagPills(tags: List<TagInfo>, modifier: Modifier = Modifier) {
    if (tags.isEmpty()) return
    val label = tagsLabel(tags)
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val tip = rememberTooltipState()
    Box(modifier.padding(horizontal = 4.dp)) {
        Row(Modifier.hoverable(source).clearAndSetSemantics { contentDescription = label },
            horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
            for (tag in tags.take(MAX_PILLS)) Pill(pillName(tag.name), tag.color)
            if (tags.size > MAX_PILLS) Pill("+${tags.size - MAX_PILLS}", null)
        }
        // As for the origin icon: a hover tooltip, composed only while hovered. Touch holds open the message menu.
        if (hovered || tip.isVisible) Box(Modifier.matchParentSize()) {
            LaunchedEffect(hovered) { if (hovered) tip.show() else tip.dismiss() }
            TooltipBox(positionProvider = TooltipDefaults.rememberTooltipPositionProvider(), tooltip = { PlainTooltip { Text(label) } },
                state = tip, enableUserInput = false, focusable = false) { Spacer(Modifier.fillMaxSize()) }
        }
    }
}

/** `Tags ▸` in a message or group menu. Opens [TagMenu] in its place. Disabled while the catalog failed to load,
 * hidden on a server without tags. */
@Composable
internal fun TagsMenuItem(state: FerryUiState, enabled: Boolean, open: () -> Unit) {
    if (!state.display.tags || state.tags.catalog == null && state.tags.error == null) return
    DropdownMenuItem({ Text("Tags") }, open, enabled = enabled && state.tags.canSet,
        leadingIcon = { ActionMenuIcon(tagIconPaths) },
        trailingIcon = { Text("▸", Modifier.clearAndSetSemantics { }) },
        modifier = Modifier.semantics { stateDescription = "Submenu" })
}

/**
 * The tag submenu, shown in place of the menu it came from (Compose menus have no native submenu).
 * Check: every member has the tag; dash: some do. Tapping a checked tag removes it from all members;
 * any other tap adds it to the members lacking it. Each tap is one atomic request.
 */
@Composable
internal fun TagMenu(members: List<FerryMessage>, key: String, surface: PreviewSurface, state: FerryUiState, model: FerryViewModel,
                     back: () -> Unit, close: () -> Unit) {
    val tags = state.tags
    DropdownMenu(true, close) {
        DropdownMenuItem({ Text("Tags", style = MaterialTheme.typography.titleSmall) }, back, leadingIcon = { Text("‹", Modifier.clearAndSetSemantics { }) },
            modifier = Modifier.semantics { contentDescription = "Back to actions" })
        HorizontalDivider()
        val allowed = tags.catalog?.availableIn(state.timelineId).orEmpty()
        val idle = tags.canSet && state.bulkRecall == null && members.none { it.id in tags.pending || it.id in state.recalling }
        if (allowed.isEmpty()) DropdownMenuItem({ Text("No tags for this timeline") }, {}, enabled = false)
        for (tag in allowed) {
            val have = members.count { tag.id in tags.ids(it) }
            val all = have > 0 && have == members.size
            DropdownMenuItem({ Text(tag.name, maxLines = 1, overflow = TextOverflow.Ellipsis) }, { model.toggleTag(members, tag.id, surface, key) },
                leadingIcon = { TagDot(tag.color) },
                trailingIcon = { Text(if (all) "✓" else if (have > 0) "–" else "", Modifier.clearAndSetSemantics { }) },
                enabled = idle,
                modifier = Modifier.semantics { stateDescription = if (all) "Applied" else if (have > 0) "Applied to some" else "Not applied" })
        }
        if (members.any { it.id in tags.pending }) Text("Updating tags…", Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            style = MaterialTheme.typography.bodySmall)
        HorizontalDivider()
        DropdownMenuItem({ Text("Manage tags…") }, { close(); model.openTags() }, leadingIcon = { ActionMenuIcon(tagIconPaths) })
    }
}

/** The filtered view's title and the filter button's label. */
internal fun filterTitle(query: SearchQuery, state: FerryUiState): String {
    val names = query.tags.map { id -> state.tags.catalog?.get(id)?.name ?: "Deleted tag" }
    return listOfNotNull(if (query.kinds.isEmpty()) "All" else query.kinds.joinToString(" or ") { it.label },
        names.takeIf { it.isNotEmpty() }?.let { (if (it.size > 1) "Tags: " else "Tag: ") + it.joinToString(" or ") }).joinToString(" · ")
}

/** The Search dialog's `Tag` picker: Any tag, or one tag available in this timeline. Combines with text and type. */
@Composable
internal fun TagPicker(query: SearchQuery, state: FerryUiState, choose: (String?) -> Unit) {
    val catalog = state.tags.catalog ?: return
    Box {
        var expanded by remember { mutableStateOf(false) }
        OutlinedButton({ expanded = true }, Modifier.widthIn(max = 240.dp)) {
            Text("Tag: " + (query.tag?.let { catalog[it]?.name ?: "Deleted tag" } ?: "Any tag"), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        DropdownMenu(expanded, { expanded = false }) {
            DropdownMenuItem({ Text("Any tag") }, { expanded = false; choose(null) }, trailingIcon = { if (query.tag == null) Text("✓") })
            for (tag in catalog.availableIn(state.timelineId)) DropdownMenuItem({ Text(tag.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                { expanded = false; choose(tag.id) }, leadingIcon = { TagDot(tag.color) }, trailingIcon = { if (query.tag == tag.id) Text("✓") })
        }
    }
}

private fun messages(count: Long) = if (count == 1L) "1 message" else "$count messages"

/** The Tags screen of the open timeline: the shared tags and its own, with Add, Edit, Delete and `Copy tags…`. */
@Composable
internal fun TagsScreen(state: FerryUiState, model: FerryViewModel) {
    Dialog(onDismissRequest = { if (state.tagsPanel?.busy != true) model.closeTags() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
            securePolicy = if (state.lockConfigured) SecureFlagPolicy.SecureOn else SecureFlagPolicy.SecureOff)) {
        Surface(Modifier.fillMaxSize().safeDrawingPadding(), color = MaterialTheme.colorScheme.background) { TagsContent(state, model) }
    }
}

@Composable
private fun TagsContent(state: FerryUiState, model: FerryViewModel) {
    val panel = state.tagsPanel ?: return
    BackHandler { if (!panel.busy) model.closeTags() }
    LifecycleResumeEffect(Unit) { model.refreshTags(); onPauseOrDispose { } }
    val timeline = state.timeline
    val tags = state.tags
    val catalog = tags.catalog
    val confirm = panel.confirm
    val copy = panel.copying
    when {
        confirm != null -> TagConfirmDialog(confirm, panel, model)
        copy != null && catalog != null -> TagCopyDialog(copy, catalog, panel, state, model)
        else -> panel.editor?.let { TagEditorDialog(it, panel, timeline, model) }
    }
    val shared = catalog?.shared.orEmpty()
    val own = catalog?.localTo(timeline.id).orEmpty()
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 18.dp), contentPadding = PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Tags", Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
                    Text("In “${timeline.name}”", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                TextButton(model::closeTags, enabled = !panel.busy) { Text("Back to chat") }
            }
        }
        item { Text("Up to 64 tags; names use at most 32 characters.", style = MaterialTheme.typography.bodySmall) }
        item {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Button({ model.openTagEditor(null) }, enabled = catalog != null && !panel.busy) { Text("Add tag") }
                OutlinedButton(model::openTagCopy, enabled = own.isNotEmpty() && !panel.busy) { Text("Copy tags…") }
                if (tags.error != null) TextButton(model::refreshTags, enabled = !tags.loading) { Text("Retry") }
            }
            if (catalog != null && own.isEmpty()) Text("This timeline has no tags of its own.", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        item {
            Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                panel.notice?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                panel.error?.let { ErrorText(it) }
                tags.error?.let { ErrorText(it) }
                when {
                    tags.supported == false -> Text("Tags are not available on this server. Check for a Ferry server update.")
                    catalog == null && tags.loading -> Text("Loading tags…")
                    catalog != null && shared.isEmpty() && own.isEmpty() -> Text("No tags yet. Add one to label messages and file groups.")
                }
            }
        }
        if (shared.isNotEmpty()) {
            item { TagSection("Shared with all timelines") }
            items(shared, key = { it.id }) { tag -> TagRow(tag, panel, model) }
        }
        if (own.isNotEmpty()) {
            item { TagSection("Only in “${timeline.name}”") }
            items(own, key = { it.id }) { tag -> TagRow(tag, panel, model) }
        }
    }
}

@Composable
private fun TagSection(title: String) {
    Text(title, Modifier.padding(top = 8.dp).semantics { heading() }, style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary, maxLines = 2, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun TagRow(tag: TagInfo, panel: TagsPanel, model: FerryViewModel) {
    ManagementRow {
        TagDot(tag.color, 14.dp)
        Column(Modifier.weight(1f)) {
            Text(tag.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(messages(tag.count), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        TextButton({ model.openTagEditor(tag) }, enabled = !panel.busy, modifier = Modifier.semantics { contentDescription = "Edit ${tag.name}" }) { Text("Edit") }
        TextButton({ model.requestDeleteTag(tag) }, enabled = !panel.busy, modifier = Modifier.semantics { contentDescription = "Delete ${tag.name}" }) {
            Text("Delete", color = if (panel.busy) Color.Unspecified else MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun TagEditorDialog(editor: TagEditor, panel: TagsPanel, timeline: TimelineInfo, model: FerryViewModel) {
    val draft = editor.draft
    val enabled = !panel.busy
    AlertDialog(onDismissRequest = model::closeTagEditor, title = { Text(if (editor.target == null) "Add tag" else "Edit tag") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(draft.name, { model.updateTagDraft(draft.copy(name = it)) }, enabled = enabled, singleLine = true,
                label = { Text("Name") }, modifier = Modifier.fillMaxWidth())
            Text("Up to 64 tags; names use at most 32 characters.", style = MaterialTheme.typography.bodySmall)
            Text("Color", style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (color in TagColor.entries) Swatch(color, draft.color == color, enabled) { model.updateTagDraft(draft.copy(color = color)) }
            }
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(draft.shared, enabled = enabled, role = Role.Checkbox) {
                model.updateTagDraft(draft.copy(shared = it))
            }, verticalAlignment = Alignment.CenterVertically) {
                Checkbox(draft.shared, onCheckedChange = null, enabled = enabled)
                Text("Share with all timelines", Modifier.padding(start = 8.dp))
            }
            if (!draft.shared) Text("Only in “${timeline.name}”", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (panel.busy) Text("Saving…", style = MaterialTheme.typography.bodySmall)
            editor.error?.let { ErrorText(it) }
        } },
        confirmButton = { TextButton(model::saveTag, enabled = enabled && draft.name.isNotBlank()) { Text("Save") } },
        dismissButton = { TextButton(model::closeTagEditor, enabled = enabled) { Text("Cancel") } })
}

@Composable
private fun Swatch(color: TagColor, selected: Boolean, enabled: Boolean, choose: () -> Unit) {
    Column(Modifier.width(52.dp).selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = choose).padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        val ring = if (selected) Modifier.border(2.dp, MaterialTheme.colorScheme.onSurface, CircleShape) else Modifier
        Box(Modifier.size(32.dp).then(ring).padding(4.dp), contentAlignment = Alignment.Center) { TagDot(color, 24.dp) }
        Text(color.label, style = MaterialTheme.typography.labelSmall)
    }
}

/** The exact wording of each destructive step, from the usage counts read just before it. */
internal fun tagConfirmText(confirm: TagConfirm): Pair<String, String> = when (confirm) {
    is TagConfirm.KeepHere -> {
        val start = "“${confirm.tag.name}” will belong only to “${confirm.timeline.name}”."
        (if (confirm.count == 0L) "$start No messages in other timelines use it."
        else "$start It will be removed from ${messages(confirm.count)} in other timelines. The messages stay.") to "Keep only here"
    }
    is TagConfirm.Delete -> ("Delete tag “${confirm.tag.name}”? It will be removed from ${messages(confirm.count)}" +
        (if (confirm.tag.shared) ", in all timelines" else "") + ". The messages stay.") to "Delete tag"
}

@Composable
private fun TagConfirmDialog(confirm: TagConfirm, panel: TagsPanel, model: FerryViewModel) {
    val (text, action) = tagConfirmText(confirm)
    AlertDialog(onDismissRequest = model::cancelTagConfirm,
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(text)
            if (panel.busy) Text(if (confirm is TagConfirm.Delete) "Deleting…" else "Saving…", style = MaterialTheme.typography.bodySmall)
        } },
        confirmButton = { TextButton(model::confirmTagChange, enabled = !panel.busy) {
            Text(action, color = if (panel.busy) Color.Unspecified else MaterialTheme.colorScheme.error)
        } },
        dismissButton = { TextButton(model::cancelTagConfirm, enabled = !panel.busy) { Text("Cancel") } })
}

/** `Copy tags…`: a target among the other catalog timelines and a checklist of this timeline's own tags. */
@Composable
private fun TagCopyDialog(copy: TagCopy, catalog: TagCatalog, panel: TagsPanel, state: FerryUiState, model: FerryViewModel) {
    val enabled = !panel.busy
    val own = catalog.localTo(copy.from)
    val targets = state.timelines.filter { it.id != copy.from }
    val chosen = targets.find { it.id == copy.target }
    AlertDialog(onDismissRequest = model::closeTagCopy, title = { Text("Copy tags") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Copy this timeline’s own tags to another timeline. Messages keep their tags; only the tag names and colors are copied.")
            Box {
                var expanded by remember { mutableStateOf(false) }
                OutlinedButton({ expanded = true }, enabled = enabled && targets.isNotEmpty(), modifier = Modifier.fillMaxWidth()) {
                    Text("To: " + (chosen?.name ?: "Choose a timeline"), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                DropdownMenu(expanded, { expanded = false }) {
                    for (timeline in targets) DropdownMenuItem({ Text(timeline.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        { expanded = false; model.updateTagCopy(timeline.id, copy.selected) },
                        trailingIcon = { if (timeline.id == copy.target) Text("✓") })
                }
            }
            if (targets.isEmpty()) Text("There are no other timelines.", style = MaterialTheme.typography.bodySmall)
            for (tag in own) {
                val checked = tag.id in copy.selected
                Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).toggleable(checked, enabled = enabled, role = Role.Checkbox) {
                    model.updateTagCopy(copy.target, if (checked) copy.selected - tag.id else copy.selected + tag.id)
                }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked, onCheckedChange = null, enabled = enabled)
                    TagDot(tag.color)
                    Text(tag.name, Modifier.padding(start = 8.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            Text("Shared tags are already available in every timeline.", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (panel.busy) Text("Copying…", style = MaterialTheme.typography.bodySmall)
            copy.error?.let { ErrorText(it) }
        } },
        confirmButton = { TextButton(model::copyTags, enabled = enabled && chosen != null && own.any { it.id in copy.selected }) { Text("Copy") } },
        dismissButton = { TextButton(model::closeTagCopy, enabled = enabled) { Text("Cancel") } })
}
