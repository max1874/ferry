package com.max1874.ferry

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** One read/decode at a time; an explicit selection precedes queued previews, FIFO within each priority. */
internal class ImageReadLane {
    private class Waiter(val priority: Boolean) {
        val turn = CompletableDeferred<Unit>()
        var granted = false
    }
    private val lock = Any()
    private var occupied = false
    private val waiters = mutableListOf<Waiter>()

    suspend fun <T> read(priority: Boolean = false, operation: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        val waiter = Waiter(priority)
        synchronized(lock) {
            if (!occupied) {
                occupied = true
                waiter.granted = true
                waiter.turn.complete(Unit)
            } else {
                val before = if (priority) waiters.indexOfFirst { !it.priority } else -1
                if (before < 0) waiters.add(waiter) else waiters.add(before, waiter)
            }
        }
        try {
            waiter.turn.await()
            currentCoroutineContext().ensureActive()
            return operation()
        } finally {
            // Cancellation can race a grant. Only a granted waiter transfers ownership; a queued
            // one removes itself. Neither cleanup path suspends or needs an active coroutine.
            synchronized(lock) {
                if (!waiter.granted) waiters.remove(waiter)
                else if (waiters.isEmpty()) occupied = false
                else {
                    val next = waiters.removeAt(0)
                    next.granted = true
                    next.turn.complete(Unit)
                }
            }
        }
    }
}
