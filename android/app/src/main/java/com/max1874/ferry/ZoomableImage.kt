package com.max1874.ferry

import android.graphics.Bitmap
import androidx.compose.animation.core.animateOffsetAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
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
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt

internal sealed interface ViewerSwipe {
    data class Step(val delta: Int) : ViewerSwipe
    data object Close : ViewerSwipe
}

/** What a one-finger drag over a fitted photo asks for when it ends; [x] and [y] are in dp. */
internal fun viewerSwipe(x: Float, y: Float): ViewerSwipe? = when {
    y > 96 && y > abs(x) -> ViewerSwipe.Close
    abs(x) > 72 && abs(x) > abs(y) -> ViewerSwipe.Step(if (x < 0) 1 else -1)
    else -> null
}

/** The photo follows the finger only where letting go leads somewhere. */
private fun viewerPull(pan: Offset, steps: Boolean) =
    if (abs(pan.x) > abs(pan.y)) Offset(if (steps) pan.x else 0f, 0f) else Offset(0f, pan.y.coerceAtLeast(0f))

/** The photo's own gestures while there is no photo to zoom: still loading, or not previewable. */
@Composable
internal fun Modifier.viewerGestures(step: (Int) -> Unit, close: () -> Unit): Modifier {
    val currentStep by rememberUpdatedState(step)
    val currentClose by rememberUpdatedState(close)
    return pointerInput(Unit) { detectTapGestures { currentClose() } }.pointerInput(Unit) {
        var total = Offset.Zero
        detectDragGestures(onDragStart = { total = Offset.Zero }, onDragEnd = {
            when (val swipe = viewerSwipe(total.x.toDp().value, total.y.toDp().value)) {
                is ViewerSwipe.Step -> currentStep(swipe.delta)
                ViewerSwipe.Close -> currentClose()
                null -> {}
            }
        }) { _, drag -> total += drag }
    }
}

/** Without visible Close and arrow buttons, TalkBack needs them as actions on the photo or its placeholder. */
internal fun SemanticsPropertyReceiver.viewerActions(step: ((Int) -> Unit)?, close: () -> Unit, more: List<CustomAccessibilityAction> = emptyList()) {
    onClick("Close") { close(); true }
    customActions = listOfNotNull(
        step?.let { CustomAccessibilityAction("Next image") { it(1); true } },
        step?.let { CustomAccessibilityAction("Previous image") { it(-1); true } }) + more
}

/** Local presentation only. Every touch is one gesture, so the end of a pinch or pan cannot close or swipe a page. */
@Composable
internal fun ZoomableImage(bitmap: Bitmap, name: String, modifier: Modifier = Modifier,
    step: ((Int) -> Unit)? = null, close: () -> Unit) {
    // Kept when the original replaces its thumbnail: both have the same shape.
    var frame by remember { mutableStateOf(ImageZoomFrame()) }
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    var pull by remember { mutableStateOf<Offset?>(null) }
    val pulled by animateOffsetAsState(pull ?: Offset.Zero, if (pull == null) spring() else snap(), label = "pull")
    val geometry by rememberUpdatedState(ImageZoomGeometry(bitmap.width, bitmap.height, viewport.width, viewport.height))
    val currentStep by rememberUpdatedState(step)
    val currentClose by rememberUpdatedState(close)
    Box(modifier.clipToBounds().onSizeChanged {
        viewport = it
        frame = ImageZoomGeometry(bitmap.width, bitmap.height, it.width, it.height).clamped(frame)
    }) {
        val gestures = Modifier.fillMaxSize().pointerInput(viewport) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val beganAtFit = frame.zoom == 1f
                var pastSlop = false
                var pinched = false
                var cancelled = false
                var totalZoom = 1f
                var totalPan = Offset.Zero
                try {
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
                            pull = if (beganAtFit && !pinched) viewerPull(totalPan, currentStep != null) else null
                            event.changes.forEach { it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                } finally { pull = null }
                if (cancelled || pinched) return@awaitEachGesture
                if (!pastSlop) {
                    val again = withTimeoutOrNull(viewConfiguration.doubleTapTimeoutMillis) { awaitFirstDown() }
                    if (again == null) currentClose()
                    else if ((again.position - down.position).getDistance() < 48.dp.toPx() &&
                        waitForUpOrCancellation()?.let { (it.position - again.position).getDistance() < viewConfiguration.touchSlop } == true) frame = if (frame.zoom > 1f) ImageZoomFrame() else
                        geometry.zoomed(frame, 2.5f, down.position.x - size.width / 2f, down.position.y - size.height / 2f)
                } else if (beganAtFit && frame.zoom == 1f) when (val swipe = viewerSwipe(totalPan.x.toDp().value, totalPan.y.toDp().value)) {
                    is ViewerSwipe.Step -> currentStep?.invoke(swipe.delta)
                    ViewerSwipe.Close -> currentClose()
                    null -> {}
                }
            }
        }
        Box(gestures.semantics {
            contentDescription = name
            stateDescription = "${(frame.zoom * 100).roundToInt()}%"
            viewerActions(currentStep, currentClose, listOf(
                CustomAccessibilityAction("Zoom in") { frame = geometry.zoomed(frame, frame.zoom * 1.5f); true },
                CustomAccessibilityAction("Zoom out") { frame = geometry.zoomed(frame, frame.zoom / 1.5f); true },
                CustomAccessibilityAction("Move image left") { frame = geometry.panned(frame, -48f, 0f); true },
                CustomAccessibilityAction("Move image right") { frame = geometry.panned(frame, 48f, 0f); true },
                CustomAccessibilityAction("Move image up") { frame = geometry.panned(frame, 0f, -48f); true },
                CustomAccessibilityAction("Move image down") { frame = geometry.panned(frame, 0f, 48f); true }))
        }) {
            Image(bitmap.asImageBitmap(), null, Modifier.fillMaxSize().graphicsLayer {
                scaleX = frame.zoom; scaleY = frame.zoom; translationX = frame.x + pulled.x; translationY = frame.y + pulled.y
            }, contentScale = ContentScale.Fit)
        }
    }
}

/** Inspect the existing shared raster separately from attachment navigation, Save and its cache. */
@Composable
internal fun ProfilePhotoViewer(photo: Bitmap, name: String, close: () -> Unit) {
    FerryViewerDialog(close) {
        Box(Modifier.fillMaxSize()) {
            ZoomableImage(photo, "$name — profile photo", Modifier.fillMaxSize(), close = close)
            Row(Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.55f))
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top)).padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(name, Modifier.weight(1f), color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                TextButton(close) { Text("Close") }
            }
        }
    }
}
