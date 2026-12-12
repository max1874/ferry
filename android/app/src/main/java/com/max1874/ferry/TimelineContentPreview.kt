package com.max1874.ferry

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

// Drawn examples, not messages: this view needs no model, file or URL loader.
private enum class Scene(val description: String, val sky: Color, val ink: String) {
    Pier("Pier.jpg: a pier at sunrise", Color(0xFFF4BD9C), "M0 22H36V25H0Z M8 25H11V34H8Z M29 25H32V31H29Z"),
    Cove("Cove.jpg: a sheltered cove", Color(0xFFB6DDCC), "M0 24Q12 13 23 20T43 23Q25 29 0 28Z"),
    Sail("Sample video thumbnail: a sailboat", Color(0xFFBBD9ED), "M34 7V23H22Z M36 11L44 23H36Z M20 25H46L42 29H25Z")
}

@Composable
private fun SceneTile(scene: Scene, small: Boolean = false) {
    val shape = remember(scene) { PathParser().parsePathString(scene.ink).toPath() }
    Canvas(Modifier.size(if (small) 48.dp else 64.dp, if (small) 27.dp else 36.dp)
        .clip(MaterialTheme.shapes.extraSmall).semantics { contentDescription = scene.description }) {
        drawRect(scene.sky)
        scale(size.width / 64f, size.height / 36f, pivot = Offset.Zero) {
            drawCircle(Color(0xFFFFE9B6), 5f, Offset(if (scene == Scene.Cove) 16f else 49f, 11f))
            drawRect(Color(0xFF76B4B4), Offset(0f, 23f), Size(64f, 13f))
            drawPath(shape, Color(0xFF305663))
        }
    }
}

@Composable
private fun SampleBubble(modifier: Modifier = Modifier, mine: Boolean = false, content: @Composable () -> Unit) {
    Surface(modifier, shape = bubbleShape(mine), color = bubbleColor(mine), contentColor = MaterialTheme.colorScheme.onSurface) {
        Box(Modifier.padding(6.dp)) { content() }
    }
}

@Composable
private fun SamplePhoto(scene: Scene, automatic: Boolean, imageLimit: Long) {
    val size = (if (scene == Scene.Pier) 2L else 24L) * FerryImageLimit.MIB
    when {
        size > imageLimit -> Text("${scene.name}.jpg · ${FerryImageLimit.label(size)} · File", style = MaterialTheme.typography.bodySmall)
        automatic -> SceneTile(scene)
        else -> Text("${scene.name}.jpg · Preview on tap", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun TimelineContentPreview(display: DisplayOptions, imageLimit: Long = FerryFile.LEGACY_INLINE_IMAGE_BYTES) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text("Example · Two photos, one send", style = MaterialTheme.typography.labelLarge)
            if (display.groupFiles) SampleBubble(Modifier.semantics { contentDescription = "Grouped photos" }) {
                if (display.automaticImages && imageLimit >= 24 * FerryImageLimit.MIB) Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    SceneTile(Scene.Pier); SceneTile(Scene.Cove)
                } else Column {
                    SamplePhoto(Scene.Pier, display.automaticImages, imageLimit)
                    SamplePhoto(Scene.Cove, display.automaticImages, imageLimit)
                }
            } else {
                SampleBubble { SamplePhoto(Scene.Pier, display.automaticImages, imageLimit) }
                SampleBubble { SamplePhoto(Scene.Cove, display.automaticImages, imageLimit) }
            }
            Box(Modifier.align(Alignment.End)) {
                SampleBubble(mine = true) {
                    Column {
                        Text("https://youtu.be/HarborTour01", style = MaterialTheme.typography.bodySmall)
                        if (display.linkCards && display.automaticYouTubeThumbnails) Row(verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            SceneTile(Scene.Sail, small = true)
                            Text("Sailing through the harbor", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
    }
}
