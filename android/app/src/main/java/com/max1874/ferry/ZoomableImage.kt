package com.max1874.ferry

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlin.math.abs
import kotlin.math.roundToInt

/** Local presentation only. Pinch/pan is one gesture so its release cannot dismiss or swipe a page. */
@Composable
internal fun ZoomableImage(bitmap: Bitmap, name: String, modifier: Modifier = Modifier,
    step: (Int) -> Unit = {}, close: () -> Unit) {
    var frame by remember(bitmap) { mutableStateOf(ImageZoomFrame()) }
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    val geometry = remember(bitmap, viewport) { ImageZoomGeometry(bitmap.width, bitmap.height, viewport.width, viewport.height) }
    val currentStep by rememberUpdatedState(step)
    val currentClose by rememberUpdatedState(close)
    Box(modifier.clipToBounds().onSizeChanged {
        viewport = it
        frame = ImageZoomGeometry(bitmap.width, bitmap.height, it.width, it.height).clamped(frame)
    }) {
        val gestures = Modifier.fillMaxSize().pointerInput(bitmap, viewport) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                val beganAtFit = frame.zoom == 1f
                var pastSlop = false
                var pinched = false
                var cancelled = false
                var totalZoom = 1f
                var totalPan = Offset.Zero
                do {
                    val event = awaitPointerEvent()
                    if (event.changes.any { it.isConsumed }) { cancelled = true; break }
                    val zoom = event.calculateZoom()
                    val pan = event.calculatePan()
                    pinched = pinched || event.changes.count { it.pressed } > 1
                    totalZoom *= zoom
                    totalPan += pan
                    if (!pastSlop) {
                        val zoomMotion = abs(1 - totalZoom) * event.calculateCentroidSize(useCurrent = false)
                        pastSlop = zoomMotion > viewConfiguration.touchSlop || totalPan.getDistance() > viewConfiguration.touchSlop
                    }
                    if (pastSlop) {
                        val centroid = event.calculateCentroid(useCurrent = false)
                        if (centroid.x.isFinite() && centroid.y.isFinite()) {
                            frame = geometry.panned(geometry.zoomed(frame, frame.zoom * zoom,
                                centroid.x - size.width / 2f, centroid.y - size.height / 2f), pan.x, pan.y)
                        }
                        event.changes.forEach { it.consume() }
                    }
                } while (event.changes.any { it.pressed })
                if (!cancelled && !pinched && beganAtFit && frame.zoom == 1f) {
                    if (!pastSlop) currentClose()
                    else if (abs(totalPan.x) > 72.dp.toPx() && abs(totalPan.x) > abs(totalPan.y)) currentStep(if (totalPan.x < 0) 1 else -1)
                }
            }
        }
        Box(gestures.semantics {
            contentDescription = name
            stateDescription = "${(frame.zoom * 100).roundToInt()}%"
            customActions = listOf(
                CustomAccessibilityAction("Move image left") { frame = geometry.panned(frame, -48f, 0f); true },
                CustomAccessibilityAction("Move image right") { frame = geometry.panned(frame, 48f, 0f); true },
                CustomAccessibilityAction("Move image up") { frame = geometry.panned(frame, 0f, -48f); true },
                CustomAccessibilityAction("Move image down") { frame = geometry.panned(frame, 0f, 48f); true })
        }) {
            Image(bitmap.asImageBitmap(), null, Modifier.fillMaxSize().graphicsLayer {
                scaleX = frame.zoom; scaleY = frame.zoom; translationX = frame.x; translationY = frame.y
            }, contentScale = ContentScale.Fit)
        }
        Row(Modifier.align(Alignment.BottomCenter).padding(12.dp).background(Color.Black.copy(alpha = 0.65f), MaterialTheme.shapes.extraLarge),
            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton({ frame = geometry.zoomed(frame, frame.zoom / 1.5f) }, enabled = frame.zoom > 1f,
                modifier = Modifier.semantics { contentDescription = "Zoom out" }) { Text("−") }
            TextButton({ frame = ImageZoomFrame() }, Modifier.semantics { contentDescription = "Reset image zoom" }) {
                Text("${(frame.zoom * 100).roundToInt()}%")
            }
            TextButton({ frame = geometry.zoomed(frame, frame.zoom * 1.5f) }, enabled = frame.zoom < 8f,
                modifier = Modifier.semantics { contentDescription = "Zoom in" }) { Text("+") }
        }
    }
}

/** Inspect the existing shared raster separately from attachment navigation, Save and its cache. */
@Composable
internal fun ProfilePhotoViewer(photo: Bitmap, name: String, close: () -> Unit) {
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding()) {
            ZoomableImage(photo, "$name — profile photo", Modifier.fillMaxSize(), close = close)
            Row(Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.55f)).padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(name, Modifier.weight(1f), color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                TextButton(close) { Text("Close") }
            }
        }
    }
}
