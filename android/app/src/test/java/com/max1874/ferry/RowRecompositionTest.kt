package com.max1874.ferry

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Test

private class NoNodes : AbstractApplier<Unit>(Unit) {
    override fun insertTopDown(index: Int, instance: Unit) {}
    override fun insertBottomUp(index: Int, instance: Unit) {}
    override fun remove(index: Int, count: Int) {}
    override fun move(from: Int, to: Int, count: Int) {}
    override fun onClear() {}
}

// Stands in for MessageRow/BatchBubble: a skippable composable that reads the state it is given
// (the compiler leaves a parameter the body never reads out of the skip check). Logs the previews it sees.
@Composable
private fun Probe(name: String, state: FerryUiState, log: MutableList<String>) {
    log += "$name:${state.images.size}"
}

/** Runs the real Compose runtime (no UI nodes) to show which rows recompose for each state change. */
class RowRecompositionTest {
    private fun file(n: Int, batch: String? = null) = "%032x".format(n).let { id ->
        FerryMessage.File(id, n.toLong(), "Phone", DeviceKind.ANDROID, "2026-11-28T10:05:00Z",
            FerryFile("p$n.jpg", "image/jpeg", 1_000, "/api/v1/files/$id"), batchId = batch)
    }

    @Test fun aPreviewRecomposesOnlyTheRowThatShowsIt() = runTest {
        val clock = BroadcastFrameClock()
        val log = mutableListOf<String>()
        val single = file(1); val other = file(2); val group = listOf(file(3, "g"), file(4, "g"))
        var state by mutableStateOf(FerryUiState(deviceName = "Pixel", messages = listOf(single, other) + group))
        val test = this
        withContext(clock) {
            val recomposer = Recomposer(coroutineContext)
            val loop = launch { recomposer.runRecomposeAndApplyChanges() }
            test.runCurrent() // the loop registers its snapshot observer before any change
            val composition = Composition(NoNodes(), recomposer)
            composition.setContent {
                Probe("unnarrowed", state, log) // what every row received before
                Probe("single", rememberRowState(state, listOf(single)), log)
                Probe("other", rememberRowState(state, listOf(other)), log)
                val bubble = rememberRowState(state, group)
                Probe("group", bubble, log)
                for (member in group) Probe(member.id.takeLast(1), rememberRowState(bubble, listOf(member)), log)
            }
            fun change(next: (FerryUiState) -> FerryUiState): List<String> {
                log.clear()
                state = next(state)
                Snapshot.sendApplyNotifications()
                test.runCurrent(); clock.sendFrame(0L); test.runCurrent()
                return log.toList()
            }
            assertEquals(listOf("unnarrowed:0", "single:0", "other:0", "group:0", "3:0", "4:0"), log)
            assertEquals(listOf("unnarrowed:1", "other:1"), change { it.copy(images = it.images + (other.id to null)) })
            assertEquals(listOf("unnarrowed:2", "group:1", "4:1"), change { it.copy(images = it.images + (group[1].id to null)) })
            assertEquals(listOf("unnarrowed:3", "single:1"), change { it.copy(images = it.images + (single.id to null)) })
            // Anything else still reaches every row, as before.
            val all = listOf("unnarrowed:3", "single:1", "other:1", "group:1", "3:0", "4:1")
            assertEquals(all, change { it.copy(recalling = setOf(other.id)) })
            assertEquals(all, change { it.copy(draft = "typing") })
            composition.dispose()
            recomposer.cancel()
            loop.cancel()
        }
    }
}
