package com.max1874.ferry

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ImageReadLaneTest {
    @Test fun selectedOriginalsRunNextWithFifoWithinPrioritiesAndNoOverlap() = runTest {
        val lane = ImageReadLane()
        val gate = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        var active = 0
        var maximumActive = 0
        fun record(name: String) {
            active++
            maximumActive = maxOf(maximumActive, active)
            order += name
        }
        launch { lane.read { record("active"); gate.await(); active-- } }
        runCurrent()
        launch { lane.read { record("preview-1"); yield(); active-- } }
        launch { lane.read(priority = true) { record("selected-1"); yield(); active-- } }
        launch { lane.read { record("preview-2"); yield(); active-- } }
        launch { lane.read(priority = true) { record("selected-2"); yield(); active-- } }
        runCurrent()
        assertEquals(listOf("active"), order)
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf("active", "selected-1", "selected-2", "preview-1", "preview-2"), order)
        assertEquals(1, maximumActive)
        assertEquals(0, active)
    }

    @Test fun cancellationBeforeGrantRemovesTheWaiterWithoutReleasingTheOwner() = runTest {
        val lane = ImageReadLane()
        val gate = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        launch { lane.read { order += "active"; gate.await() } }
        runCurrent()
        val cancelled = launch { lane.read(priority = true) { order += "cancelled" } }
        launch { lane.read { order += "survivor" } }
        runCurrent()
        cancelled.cancel()
        runCurrent()
        assertEquals(listOf("active"), order)
        gate.complete(Unit)
        runCurrent()
        lane.read { order += "reused" }
        assertEquals(listOf("active", "survivor", "reused"), order)
    }

    @Test fun cancellationAfterGrantBeforeDispatchTransfersThePermitExactlyOnce() = runTest {
        val lane = ImageReadLane()
        val gate = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        val first = launch { lane.read { order += "active"; gate.await() } }
        runCurrent()
        val cancelled = launch { lane.read(priority = true) { order += "cancelled" } }
        launch { lane.read { order += "survivor" } }
        runCurrent()

        gate.complete(Unit) // Schedules the active owner, which will grant the selected waiter.
        launch {
            // The scheduler puts this cancellation after that grant, before the waiter's dispatch.
            assertTrue(first.isCompleted)
            assertFalse(cancelled.isCompleted)
            cancelled.cancel()
        }
        runCurrent()
        lane.read { order += "reused" }
        assertEquals(listOf("active", "survivor", "reused"), order)
    }

    @Test fun failureReleasesTheLaneForQueuedAndLaterReaders() = runTest {
        val lane = ImageReadLane()
        val gate = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        launch {
            try {
                lane.read { gate.await(); throw IllegalStateException("fixture read failure") }
            } catch (_: IllegalStateException) { order += "failed" }
        }
        runCurrent()
        launch { lane.read(priority = true) { order += "selected" } }
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        lane.read { order += "reused" }
        assertEquals(listOf("failed", "selected", "reused"), order)
    }
}
