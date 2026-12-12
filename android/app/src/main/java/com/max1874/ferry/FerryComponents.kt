package com.max1874.ferry

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

// Shared app compositions over native Material3 controls. Role-specific layouts remain with callers.
// Canonical component rules: docs/design-system.md at the repository root.
private val optionMinHeight = 48.dp
private val optionLabelSpacing = 12.dp

/** Native secondary actions share a quiet edge; keyboard focus keeps an explicit accent outline. */
@Composable
internal fun FerryOutlinedButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit) {
    val interactions = remember { MutableInteractionSource() }
    val focused by interactions.collectIsFocusedAsState()
    val colors = LocalFerryColors.current
    OutlinedButton(onClick, modifier, enabled = enabled, interactionSource = interactions,
        border = BorderStroke(1.dp, if (enabled && focused) colors.accent else colors.divider), content = content)
}

/** Selection is a full-row fill plus a check, never a colored leading rail. */
@Composable
internal fun FerryChoiceMenuItem(text: @Composable () -> Unit, selected: Boolean, onClick: () -> Unit,
    modifier: Modifier = Modifier, enabled: Boolean = true, leadingIcon: @Composable (() -> Unit)? = null) {
    DropdownMenuItem(text = text, onClick = onClick, enabled = enabled, leadingIcon = leadingIcon,
        trailingIcon = { if (selected) Text("✓", Modifier.clearAndSetSemantics { }) },
        modifier = modifier.background(if (selected) LocalFerryColors.current.selected else Color.Transparent)
            .semantics { this.selected = selected })
}

@Composable
internal fun CheckOption(label: String, selected: Boolean, enabled: Boolean = true, set: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = optionMinHeight).toggleable(selected, enabled = enabled, role = Role.Checkbox, onValueChange = set),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(optionLabelSpacing)) {
        Checkbox(selected, onCheckedChange = null, enabled = enabled)
        Text(label)
    }
}

@Composable
internal fun RadioOption(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = optionMinHeight).selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onClick = null, enabled = enabled)
        Text(label, Modifier.padding(start = optionLabelSpacing))
    }
}

@Composable
internal fun <T> SettingsChoice(label: String, selected: T, choices: List<T>, enabled: Boolean = true,
    labelFor: (T) -> String = { it.toString() }, choose: (T) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Box {
            FerryOutlinedButton(onClick = { menu = true }, enabled = enabled) { Text(labelFor(selected)) }
            DropdownMenu(menu && enabled, { menu = false }) {
                choices.forEach { value ->
                    FerryChoiceMenuItem({ Text(labelFor(value)) }, selected = value == selected,
                        onClick = { menu = false; choose(value) })
                }
            }
        }
    }
}

/** A form section's card keeps its common insets while compact example cards keep their own scale. */
@Composable
internal fun SectionCard(content: @Composable ColumnScope.() -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

/** Device and tag management rows share alignment; their labels, actions and semantics stay local. */
@Composable
internal fun ManagementRow(content: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp), content = content)
}

/** Custom editors share the elevated modal surface; each caller keeps its width, insets and lifecycle. */
@Composable
internal fun FerryDialogSurface(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Surface(modifier, shape = MaterialTheme.shapes.large, color = LocalFerryColors.current.elevated,
        contentColor = MaterialTheme.colorScheme.onSurface, content = content)
}
