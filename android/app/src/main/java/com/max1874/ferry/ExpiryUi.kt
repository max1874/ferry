package com.max1874.ferry

import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

internal val timerIconPaths = listOf("M20 13a8 8 0 1 1-16 0a8 8 0 1 1 16 0", "M12 9v4l2 2", "M10 3h4")

// ---- Remaining time on messages ----------------------------------------------------------------

/** One wall clock for every expiry badge on screen. Badges read it; rows never start their own timers. */
internal val LocalNow = staticCompositionLocalOf<State<Long>> { mutableLongStateOf(System.currentTimeMillis()) }

private const val CLOCK_TICK_MS = 15_000L

/** Ticks only while the app is started, and reads the clock again as soon as it returns. */
@Composable
internal fun rememberExpiryClock(): State<Long> {
    val now = remember { mutableLongStateOf(System.currentTimeMillis()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                now.longValue = System.currentTimeMillis()
                delay(CLOCK_TICK_MS)
            }
        }
    }
    return now
}

private val expiryFormat = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)

/** Timer icon and remaining time in a message metadata line. Only this badge recomposes when the clock ticks. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ExpiryBadge(expiresAt: String?) {
    val due = remember(expiresAt) { expiresAt?.let { runCatching { Instant.parse(it) }.getOrNull() } } ?: return
    val label = remember(due) { "Expires at " + expiryFormat.format(due.atZone(ZoneId.systemDefault())) }
    val now by LocalNow.current
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val tip = rememberTooltipState()
    var bounds by remember { mutableStateOf(IntSize.Zero) }
    Box(Modifier.padding(horizontal = 4.dp)) {
        Row(Modifier.hoverable(source).onSizeChanged { bounds = it }.clearAndSetSemantics { contentDescription = label },
            verticalAlignment = Alignment.CenterVertically) {
            StrokeIcon(timerIconPaths, color, size = 12.dp)
            Text(Durations.remaining(due.toEpochMilli() - now), Modifier.padding(start = 2.dp),
                style = MaterialTheme.typography.labelSmall, color = color)
        }
        // As OriginIcon: compose the tooltip only while a pointer hovers, over an anchor with the badge's bounds.
        if (hovered || tip.isVisible) {
            LaunchedEffect(hovered) { if (hovered) tip.show() else tip.dismiss() }
            val size = with(LocalDensity.current) { Modifier.size(bounds.width.toDp(), bounds.height.toDp()) }
            TooltipBox(positionProvider = TooltipDefaults.rememberTooltipPositionProvider(), tooltip = { PlainTooltip { Text(label) } },
                state = tip, enableUserInput = false, focusable = false) { Spacer(size) }
        }
    }
}

// ---- Composer --------------------------------------------------------------------------------

/** The composer's timer, right after "+". Accent color and the compact duration while the next send expires. */
@Composable
internal fun ExpiryButton(state: FerryUiState, model: FerryViewModel) {
    var menu by remember { mutableStateOf(false) }
    var custom by remember { mutableStateOf(false) }
    var changeDefault by remember { mutableStateOf(false) }
    val choice = state.expiryChoice
    val enabled = !state.isSending
    val tint = when {
        !enabled -> LocalContentColor.current.copy(alpha = 0.38f)
        choice > 0 -> MaterialTheme.colorScheme.primary
        else -> LocalContentColor.current
    }
    Box {
        Row(Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp).clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button) { menu = true }
            .semantics { contentDescription = "Message expiry"; if (choice > 0) stateDescription = Durations.label(choice) }
            .padding(horizontal = if (choice > 0) 8.dp else 0.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
            StrokeIcon(timerIconPaths, tint, size = 22.dp)
            if (choice > 0) Text(Durations.compact(choice), Modifier.padding(start = 2.dp).clearAndSetSemantics {}, color = tint,
                style = MaterialTheme.typography.labelLarge)
        }
        DropdownMenu(menu && enabled, { menu = false }) {
            Text("Message expiry", Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() },
                style = MaterialTheme.typography.titleSmall)
            CheckedItem("Don't expire", choice == 0L) { menu = false; model.chooseExpiry(0) }
            for (seconds in Durations.presets) CheckedItem(Durations.label(seconds), choice == seconds) { menu = false; model.chooseExpiry(seconds) }
            CheckedItem("Custom…", choice > 0 && !Durations.isPreset(choice)) { menu = false; custom = true }
            HorizontalDivider()
            DropdownMenuItem({ Text("Change default…") }, { menu = false; changeDefault = true })
            Text("Applies to your next send. Default: ${Durations.expiryLabel(state.display.defaultExpiry)}.",
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp).widthIn(max = 260.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (custom) {
        val draft = remember { DurationChoice(choice, startCustom = true) }
        AlertDialog(onDismissRequest = { custom = false }, title = { Text("Custom expiry") },
            text = { CustomDurationFields(draft, enabled = true) },
            confirmButton = { TextButton({ draft.value?.let { custom = false; model.chooseExpiry(it) } }, enabled = draft.value != null) { Text("Set") } },
            dismissButton = { TextButton({ custom = false }) { Text("Cancel") } })
    }
    if (changeDefault) {
        val draft = remember { DurationChoice(state.display.defaultExpiry) }
        AlertDialog(onDismissRequest = { changeDefault = false }, title = { Text("Default message expiry") },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) { DurationOptions("Don't expire", draft, enabled = true) } },
            confirmButton = { TextButton({ draft.value?.let { changeDefault = false; model.setDefaultExpiry(it) } }, enabled = draft.value != null) {
                Text("Save") } },
            dismissButton = { TextButton({ changeDefault = false }) { Text("Cancel") } })
    }
}

@Composable
private fun CheckedItem(label: String, checked: Boolean, onClick: () -> Unit) =
    DropdownMenuItem({ Text(label) }, onClick, trailingIcon = { if (checked) Text("✓") }, modifier = Modifier.semantics { selected = checked })

// ---- Duration choices (expiry default and auto-cleanup) ----------------------------------------

/** A dialog's pending pick: one preset (0 = Don't expire / Off) or a custom whole number of a unit. */
@Stable
private class DurationChoice(initial: Long, startCustom: Boolean = initial > 0 && !Durations.isPreset(initial)) {
    var custom by mutableStateOf(startCustom)
    var preset by mutableLongStateOf(if (startCustom) 0L else initial)
    private val parts = Durations.customParts(initial)
    var amount by mutableStateOf(parts.first)
    var unit by mutableStateOf(parts.second)
    /** Null while the custom fields don't name a duration in range. */
    val value: Long? get() = if (custom) Durations.custom(amount, unit) else preset
}

@Composable
private fun DurationOptions(offLabel: String, choice: DurationChoice, enabled: Boolean) {
    Column(Modifier.selectableGroup()) {
        RadioOption(offLabel, !choice.custom && choice.preset == 0L, enabled) { choice.custom = false; choice.preset = 0L }
        for (seconds in Durations.presets) {
            RadioOption(Durations.label(seconds), !choice.custom && choice.preset == seconds, enabled) { choice.custom = false; choice.preset = seconds }
        }
        RadioOption("Custom…", choice.custom, enabled) { choice.custom = true }
        if (choice.custom) CustomDurationFields(choice, enabled)
    }
}

@Composable
private fun RadioOption(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onClick = null, enabled = enabled)
        Text(label, Modifier.padding(start = 12.dp))
    }
}

@Composable
private fun CustomDurationFields(choice: DurationChoice, enabled: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(choice.amount, { choice.amount = it.filter { c -> c in '0'..'9' }.take(9) }, enabled = enabled, singleLine = true,
            label = { Text("Number") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
        Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (unit in Durations.CustomUnit.entries) {
                FilterChip(choice.unit == unit, { choice.unit = unit }, { Text(unit.label) }, enabled = enabled,
                    modifier = Modifier.semantics { selected = choice.unit == unit })
            }
        }
        if (choice.value == null && choice.amount.isNotEmpty()) ErrorText(Durations.RANGE_PROBLEM)
    }
}

// ---- Timeline auto-cleanup ---------------------------------------------------------------------

/** ⋮ item after Select messages: `Auto-cleanup`, or `Auto-cleanup: 1d` while on. */
@Composable
internal fun AutoCleanupMenuItem(state: FerryUiState, onClick: () -> Unit) {
    val on = state.timeline.retentionSeconds
    DropdownMenuItem({ Text(if (on == null) "Auto-cleanup" else "Auto-cleanup: ${Durations.compact(on)}") }, onClick,
        leadingIcon = { StrokeIcon(timerIconPaths, LocalContentColor.current, size = 18.dp) },
        enabled = state.phase == ConnectionPhase.CONNECTED && state.timelines.isNotEmpty() && state.autoCleanup == null)
}

/** Header subtitle: `<timeline> · Auto-cleanup 1d` while on, unless Settings hides auto-cleanup ([cleanup] false).
 * The name truncates first. */
@Composable
internal fun TimelineSubtitle(timeline: TimelineInfo, cleanup: Boolean = true) {
    val style = MaterialTheme.typography.labelMedium
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Row {
        Text(timeline.name, Modifier.weight(1f, fill = false), style = style, maxLines = 1, overflow = TextOverflow.Ellipsis, color = color)
        timeline.retentionSeconds?.takeIf { cleanup }?.let { Text(" · Auto-cleanup ${Durations.compact(it)}", style = style, maxLines = 1, color = color) }
    }
}

@Composable
internal fun AutoCleanupDialog(panel: AutoCleanupPanel, model: FerryViewModel) {
    val expected = panel.expected
    val review = panel.confirm
    // A fresh read (on open, or after another device changed it) starts from the current value.
    val choice = remember(panel.timelineId, expected) { DurationChoice(expected ?: 0L) }
    AlertDialog(onDismissRequest = model::closeAutoCleanup, title = { Text("Auto-cleanup") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (review != null) Text(cleanupWarning(panel.name, review))
            else {
                Text("Automatically delete messages in “${panel.name}” after they reach this age. Applies to all devices.")
                if (expected != null) DurationOptions("Off", choice, enabled = !panel.busy)
                else if (panel.busy) Text("Checking auto-cleanup…")
            }
            if (panel.busy && expected != null) Text(if (panel.saving) "Saving…" else "Checking messages…", style = MaterialTheme.typography.bodySmall)
            panel.error?.let { ErrorText(it) }
        }
    }, confirmButton = {
        if (review != null) TextButton(model::confirmAutoCleanup, enabled = !panel.busy) {
            Text(if (expected == 0L) "Turn on auto-cleanup" else "Change auto-cleanup", color = MaterialTheme.colorScheme.error)
        } else TextButton({ choice.value?.let(model::saveAutoCleanup) }, enabled = !panel.busy && expected != null && choice.value != null) {
            Text("Save")
        }
    }, dismissButton = {
        TextButton(if (review != null) model::reviewAutoCleanupChoices else model::closeAutoCleanup, enabled = !panel.saving) { Text("Cancel") }
    })
}
