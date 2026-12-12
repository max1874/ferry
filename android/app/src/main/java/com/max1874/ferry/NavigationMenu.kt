package com.max1874.ferry

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

internal val menuIconPaths = listOf("M4 6h16", "M4 12h16", "M4 18h16")
private val devicesIconPaths = listOf("M8 3h8a3 3 0 0 1 3 3v12a3 3 0 0 1-3 3H8a3 3 0 0 1-3-3V6a3 3 0 0 1 3-3z", "M9 7h6", "M10 17h4")
private val settingsIconPaths = listOf("M4 7h7m4 0h5", "M4 17h2m4 0h10", "M15 7a2 2 0 1 1-4 0a2 2 0 1 1 4 0", "M10 17a2 2 0 1 1-4 0a2 2 0 1 1 4 0")
private val serverIconPaths = listOf("M4 5h16v6H4z", "M4 13h16v6H4z", "M8 8h.01", "M8 16h.01")

/** The source navigation container with the destinations available in this feature series. */
@Composable
internal fun NavigationMenu(state: FerryUiState, model: FerryViewModel, open: Boolean, close: () -> Unit) {
    ModalDrawerSheet(Modifier.widthIn(max = 320.dp), drawerContainerColor = LocalFerryColors.current.navigation,
        drawerContentColor = MaterialTheme.colorScheme.onSurface) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 12.dp)) {
            Text(stringResource(R.string.app_name),
                Modifier.padding(horizontal = 24.dp, vertical = 12.dp).semantics { heading() },
                style = MaterialTheme.typography.titleLarge)
            ServerProfileHeader(state, model, visible = open) { close(); model.openSettings() }
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            TimelineNavigation(state, model, open, close)
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            if (state.display.tags && !state.legacyFeed && state.tags.supported != false) NavigationDrawerItem({ Text("Tags") }, selected = false,
                onClick = { close(); model.openTags() }, icon = { StrokeIcon(tagIconPaths, LocalContentColor.current, size = 18.dp) }, modifier = Modifier.padding(horizontal = 12.dp))
            if (!state.legacyFeed && state.timelinePage.before != null) NavigationDrawerItem({ Text("Export chat") }, selected = false,
                onClick = { close(); model.openExport() },
                icon = { StrokeIcon(listOf("M12 3v12m-5-5 5 5 5-5", "M4 16v4h16v-4"), LocalContentColor.current, size = 18.dp) },
                modifier = Modifier.padding(horizontal = 12.dp))
            NavigationDrawerItem({ Text("Devices") }, selected = false, onClick = { close(); model.openDevices() },
                icon = { StrokeIcon(devicesIconPaths, LocalContentColor.current, size = 18.dp) },
                modifier = Modifier.padding(horizontal = 12.dp))
            NavigationDrawerItem({ Text("Settings") }, selected = false, onClick = { close(); model.openSettings() },
                icon = { StrokeIcon(settingsIconPaths, LocalContentColor.current, size = 18.dp) },
                modifier = Modifier.padding(horizontal = 12.dp))
            NavigationDrawerItem({ Text("Change server") }, selected = false,
                onClick = { if (state.canChangeServer) { close(); model.beginServerChange() } },
                icon = { StrokeIcon(serverIconPaths, LocalContentColor.current, size = 18.dp) },
                // The drawer item has no enabled state; show and announce it unavailable while busy.
                modifier = Modifier.padding(horizontal = 12.dp).alpha(if (state.canChangeServer) 1f else 0.38f)
                    .semantics { if (!state.canChangeServer) disabled() })
        }
    }
}
