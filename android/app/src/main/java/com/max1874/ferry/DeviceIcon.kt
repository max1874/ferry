package com.max1874.ferry
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.util.concurrent.ConcurrentHashMap

private val devicePaths = mapOf(
    DeviceKind.IPHONE to listOf("M6 5a2 2 0 0 1 2-2h8a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2V5", "M11 4h2", "M12 17v.01"),
    DeviceKind.IPAD to listOf("M5 4a1 1 0 0 1 1-1h12a1 1 0 0 1 1 1v16a1 1 0 0 1-1 1H6a1 1 0 0 1-1-1V4", "M11 17a1 1 0 1 0 2 0 1 1 0 0 0-2 0"),
    DeviceKind.MAC to listOf("M3 5a1 1 0 0 1 1-1h16a1 1 0 0 1 1 1v10a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1V5", "M7 20h10", "M9 16v4", "M15 16v4"),
    DeviceKind.ANDROID to listOf("M4 10v6", "M20 10v6", "M7 9h10v8a1 1 0 0 1-1 1H8a1 1 0 0 1-1-1V9a5 5 0 0 1 10 0", "M8 3l1 2", "M16 3l-1 2", "M9 18v3", "M15 18v3"),
    DeviceKind.WINDOWS to listOf("M17.8 20l-12-1.5A2 2 0 0 1 4 16.6V7.4a2 2 0 0 1 1.8-1.9l12-1.5A2 2 0 0 1 20 5.9V18a2 2 0 0 1-2.2 1.9V20", "M12 5v14", "M4 12h16"),
    DeviceKind.BROWSER to listOf("M4 8h16", "M4 6a2 2 0 0 1 2-2h12a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V6", "M8 4v4"),
)

internal val selectIconPaths = listOf("M8 4H5a1 1 0 0 0-1 1v14a1 1 0 0 0 1 1h14a1 1 0 0 0 1-1v-8", "M8 11l4 4 9-10")
// Tabler-style outline paths shared with the Web sidebar where it has one.
internal val exportIconPaths = listOf("M12 3v12m-5-5 5 5 5-5", "M4 16v4h16v-4")
internal val settingsIconPaths = listOf("M4 7h7m4 0h5", "M4 17h2m4 0h10", "M15 7a2 2 0 1 1-4 0a2 2 0 1 1 4 0", "M10 17a2 2 0 1 1-4 0a2 2 0 1 1 4 0")
internal val serverIconPaths = listOf("M4 5h16v6H4z", "M4 13h16v6H4z", "M8 8h.01", "M8 16h.01")
internal val trashIconPaths = listOf("M4 7h16", "M10 11v6", "M14 11v6", "M5 7l1 12a2 2 0 0 0 2 2h8a2 2 0 0 0 2-2l1-12", "M9 7V4a1 1 0 0 1 1-1h4a1 1 0 0 1 1 1v3")
internal val timelineIconPaths = listOf("M4 5h16v12H8l-4 3z")
internal val agentIconPaths = listOf("M12 3l1.8 4.7L18.5 9.5l-4.7 1.8L12 16l-1.8-4.7L5.5 9.5l4.7-1.8z", "M18 15l.8 2.2L21 18l-2.2.8L18 21l-.8-2.2L15 18l2.2-.8z")
internal val manageIconPaths = listOf("M3 5h15", "M3 10h9", "M3 15h5", "M12 15l7-7 3 3-7 7-4 1z", "M17 10l3 3")
internal val musicIconPaths = listOf("M9 18V6l11-3v12", "M9 18a3 3 0 1 1-6 0 3 3 0 0 1 6 0", "M20 15a3 3 0 1 1-6 0 3 3 0 0 1 6 0")
internal val videoIconPaths = listOf("M3 5h18v14H3z", "M10 8l6 4-6 4z")
val fileIconPaths = listOf("M14 3v4a1 1 0 0 0 1 1h4", "M17 21H7a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h7l5 5v11a2 2 0 0 1-2 2z")
// The Web sidebar's Devices icon and its attachment menu's Photos and Files icons, as path data.
internal val devicesIconPaths = listOf("M8 3h8a3 3 0 0 1 3 3v12a3 3 0 0 1-3 3H8a3 3 0 0 1-3-3V6a3 3 0 0 1 3-3z", "M9 7h6", "M10 17h4")
internal val photosIconPaths = listOf("M6 4h12a3 3 0 0 1 3 3v10a3 3 0 0 1-3 3H6a3 3 0 0 1-3-3V7a3 3 0 0 1 3-3z",
    "M11 10a2 2 0 1 1-4 0a2 2 0 1 1 4 0", "M5.5 18l4.2-4.2 3.1 3.1 2.5-2.5 3.2 3.6")
internal val filesIconPaths = listOf("M3 7.5A2.5 2.5 0 0 1 5.5 5H10l2 2h6.5A2.5 2.5 0 0 1 21 9.5v7A2.5 2.5 0 0 1 18.5 19h-13A2.5 2.5 0 0 1 3 16.5z")

@Composable
fun DeviceIcon(kind: DeviceKind, color: Color, modifier: Modifier = Modifier, size: Dp = 20.dp) =
    StrokeIcon(devicePaths.getValue(kind), color, modifier, size)

@Composable
fun StrokeIcon(pathData: List<String>, color: Color, modifier: Modifier = Modifier, size: Dp = 20.dp) {
    val paths = remember(pathData) { strokePaths(pathData) }
    Canvas(modifier.size(size)) {
        val factor = this.size.minDimension / 24f
        scale(factor, pivot = androidx.compose.ui.geometry.Offset.Zero) {
            paths.forEach { path: Path ->
                drawPath(
                    path = path,
                    color = color,
                    style = iconStroke,
                )
            }
        }
    }
}

private val iconStroke = Stroke(width = 1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round)

// Icons come from a small fixed set of read-only path lists. Parse each list once per process instead of in
// every icon instance (one per chat row). Drawing never mutates a Path, so instances can share them.
private const val MAX_PARSED_ICONS = 64
private val parsedIcons = ConcurrentHashMap<List<String>, List<Path>>()

internal fun strokePaths(pathData: List<String>): List<Path> = parsedIcons[pathData]
    ?: pathData.map { PathParser().parsePathString(it).toPath() }.let { parsed ->
        if (parsedIcons.size < MAX_PARSED_ICONS) parsedIcons.putIfAbsent(pathData, parsed) ?: parsed else parsed
    }
