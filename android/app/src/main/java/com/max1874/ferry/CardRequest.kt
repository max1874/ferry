package com.max1874.ferry

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal sealed interface CardState<out T> {
    data object Idle : CardState<Nothing>
    data object Loading : CardState<Nothing>
    data object Failed : CardState<Nothing>
    data class Ready<T>(val value: T) : CardState<T>
}

/** Main-thread owner. Auto-start only from Idle; only a user action may leave Failed. */
internal class CardRequest<T>(private val scope: CoroutineScope, failed: Boolean = false, private val fetch: suspend () -> T) {
    private val mutable = MutableStateFlow<CardState<T>>(if (failed) CardState.Failed else CardState.Idle)
    val state = mutable.asStateFlow()
    private var job: Job? = null
    private var active = false

    fun activate(automatic: Boolean) {
        active = true
        if (automatic && mutable.value == CardState.Idle) load()
    }

    fun load() {
        if (!active || (mutable.value != CardState.Idle && mutable.value != CardState.Failed)) return
        mutable.value = CardState.Loading
        job = scope.launch {
            try {
                val value = fetch()
                ensureActive()
                mutable.value = CardState.Ready(value)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                ensureActive()
                mutable.value = CardState.Failed
            }
        }
    }

    fun release() {
        active = false
        job?.cancel()
        job = null
        if (mutable.value != CardState.Failed) mutable.value = CardState.Idle
    }
}

/** Caller keys this composition to the exact card. Save only failure across lazy-row recycling. */
@Composable
internal fun <T> rememberCardRequest(visible: Boolean, automatic: Boolean, fetch: suspend () -> T): CardRequest<T> {
    val scope = rememberCoroutineScope()
    val currentFetch by rememberUpdatedState(fetch)
    fun newRequest(failed: Boolean) = CardRequest(scope, failed) { currentFetch() }
    val request = rememberSaveable(saver = Saver(save = { if (it.state.value == CardState.Failed) true else null }, restore = ::newRequest)) {
        newRequest(false)
    }
    if (visible) LifecycleResumeEffect(request, automatic) {
        request.activate(automatic)
        onPauseOrDispose { request.release() }
    }
    return request
}
