package com.max1874.ferry

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics

@Composable
internal fun ContentTypeMenu(selected: SearchKind, choose: (SearchKind) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton({ expanded = true }, Modifier.semantics { contentDescription = "Filter by content type" }) {
            Text("Type: ${selected.label}")
        }
        DropdownMenu(expanded, { expanded = false }) {
            SearchKind.entries.forEach { kind -> DropdownMenuItem({ Text(kind.label) }, { expanded = false; choose(kind) }) }
        }
    }
}
