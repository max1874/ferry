package com.max1874.ferry
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
internal fun MessageBubble(mine: Boolean, modifier: Modifier = Modifier, padding: PaddingValues = PaddingValues(horizontal = 14.dp, vertical = 9.dp),
                           widthFraction: Float = .9f, fill: Boolean = false, content: @Composable () -> Unit) {
    val bounded = Modifier.layout { measurable, constraints ->
        val max = if (constraints.hasBoundedWidth) (constraints.maxWidth * widthFraction).toInt() else constraints.maxWidth
        val placeable = measurable.measure(constraints.copy(minWidth = if (fill) max else 0, maxWidth = max))
        layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    }
    Surface(modifier.then(bounded), shape = bubbleShape(mine), color = bubbleColor(mine),
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f))) {
        Box(Modifier.padding(padding)) { content() }
    }
}

internal fun bubbleShape(mine: Boolean) = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp,
    bottomEnd = if (mine) 6.dp else 20.dp, bottomStart = if (mine) 20.dp else 6.dp)

@Composable
internal fun bubbleColor(mine: Boolean): Color =
    if (mine) LocalFerryColors.current.outgoing else LocalFerryColors.current.panel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OriginIcon(message: FerryMessage) {
    val label = "${message.senderName} · ${message.senderKind.wire}"
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val tip = rememberTooltipState()
    val size = 16.dp
    // Hover shows the origin; touch holds belong to the message, not the tooltip.
    Box {
        DeviceIcon(message.senderKind, MaterialTheme.colorScheme.onSurfaceVariant,
            Modifier.hoverable(source).semantics { contentDescription = label }, size = size)
        // Each Material TooltipBox registers accessibility listeners (and, on Android 13+, queries the
        // enabled services over binder) when it enters composition. Touch never hovers, so compose it only
        // while hovered or still on screen, over an anchor with the icon's bounds. The icon itself stays put.
        if (hovered || tip.isVisible) {
            LaunchedEffect(hovered) { if (hovered) tip.show() else tip.dismiss() }
            TooltipBox(positionProvider = TooltipDefaults.rememberTooltipPositionProvider(), tooltip = { PlainTooltip { Text(label) } },
                state = tip, enableUserInput = false, focusable = false) { Spacer(Modifier.size(size)) }
        }
    }
}
