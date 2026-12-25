package com.max1874.ferry

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlin.math.roundToInt

/** The middle two thirds of the stage are the saved square, as on the Web (128 of its 192 canvas pixels). */
private const val CROP_SHARE = 2f / 3f

/**
 * The Web's "Edit profile photo" dialog: drag (or pinch) the chosen photo, Zoom and Angle sliders, ↻ 90°, Reset.
 * The dimmed area outside the circle is cut off. Only Save replaces the photo; Cancel and Back keep the old one.
 */
@Composable
internal fun PhotoEditorDialog(draft: PhotoDraft, model: FerryViewModel, busy: Boolean) {
    val image = remember(draft.image) { draft.image.asImageBitmap() }
    val crop = remember(draft.image) { PhotoCrop(draft.image.width, draft.image.height) }
    var frame by remember(draft.image) { mutableStateOf(crop.centered()) }
    // Stage pixels showing the saved square's side, for drags and the TalkBack moves.
    var view by remember { mutableFloatStateOf(1f) }
    val zoom = (frame.zoom * 100).roundToInt(); val angle = frame.degrees.roundToInt()
    fun move(dx: Float, dy: Float): Boolean { if (busy) return false; frame = crop.panned(frame, dx.toDouble(), dy.toDouble(), view.toDouble()); return true }

    Dialog(onDismissRequest = model::discardPhotoDraft, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        FerryDialogSurface(Modifier.fillMaxWidth(0.94f).widthIn(max = 420.dp)) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Edit profile photo", Modifier.fillMaxWidth().semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                Text("Drag the photo or pinch to zoom.", Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodyMedium)
                val step = { view / 8 }
                Canvas(Modifier.widthIn(max = 320.dp).fillMaxWidth().aspectRatio(1f).clipToBounds()
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .onSizeChanged { view = minOf(it.width, it.height) * CROP_SHARE }
                    .pointerInput(crop, busy) {
                        detectTransformGestures { _, pan, zoomChange, _ ->
                            if (!busy) frame = crop.panned(crop.zoomed(frame, frame.zoom * zoomChange), pan.x.toDouble(), pan.y.toDouble(), view.toDouble())
                        }
                    }
                    .semantics {
                        contentDescription = "Photo position"
                        customActions = listOf(
                            CustomAccessibilityAction("Move photo left") { move(-step(), 0f) },
                            CustomAccessibilityAction("Move photo right") { move(step(), 0f) },
                            CustomAccessibilityAction("Move photo up") { move(0f, -step()) },
                            CustomAccessibilityAction("Move photo down") { move(0f, step()) },
                        )
                    }) {
                    val view = size.minDimension * CROP_SHARE
                    val scale = (view / crop.side(frame)).toFloat()
                    // The Web's canvas order: centre, turn, scale, then the source with its chosen centre at the origin.
                    withTransform({
                        translate(size.width / 2, size.height / 2)
                        rotate(frame.degrees.toFloat(), Offset.Zero)
                        scale(scale, scale, Offset.Zero)
                        translate(-frame.cx.toFloat(), -frame.cy.toFloat())
                    }) { drawImage(image) }
                    val circle = Path().apply { addOval(Rect(center, view / 2)) }
                    clipPath(circle, ClipOp.Difference) { drawRect(Color.Black.copy(alpha = 0.54f)) }
                    drawCircle(Color.White, view / 2, style = Stroke(1.dp.toPx()))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Zoom")
                    Slider(frame.zoom.toFloat(), { frame = crop.zoomed(frame, it.toDouble()) }, Modifier.weight(1f).padding(horizontal = 10.dp)
                        .semantics { contentDescription = "Zoom"; stateDescription = "$zoom%" },
                        enabled = !busy, valueRange = PhotoCrop.MIN_ZOOM.toFloat()..PhotoCrop.MAX_ZOOM.toFloat())
                    Text("$zoom%")
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Angle")
                    Slider(frame.degrees.toFloat(), { frame = crop.turned(frame, it.roundToInt().toDouble()) }, Modifier.weight(1f).padding(horizontal = 10.dp)
                        .semantics { contentDescription = "Angle"; stateDescription = "$angle degrees" },
                        enabled = !busy, valueRange = -180f..180f)
                    Text("$angle°")
                }
                draft.error?.let { Text(it, Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error) }
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FerryOutlinedButton({ frame = crop.rotatedClockwise(frame) }, Modifier.semantics { contentDescription = "Rotate clockwise by 90 degrees" }, enabled = !busy) { Text("↻ 90°") }
                    FerryOutlinedButton({ frame = crop.centered() }, enabled = !busy) { Text("Reset") }
                }
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    TextButton(model::discardPhotoDraft) { Text("Cancel") }
                    Button({ model.savePhotoDraft(frame) }, enabled = !busy) { Text(if (busy) "Saving…" else "Save") }
                }
            }
        }
    }
}
