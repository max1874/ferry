package com.max1874.ferry

import android.os.Build
import android.os.Bundle
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider

class MainActivity : ComponentActivity() {
    private val model: FerryViewModel by viewModels {
        val content = AndroidContentStore(contentResolver)
        val applicationContext = applicationContext
        val deviceName = listOf(Build.MANUFACTURER, Build.MODEL)
            .map(String::trim).filter(String::isNotEmpty).distinct().joinToString(" ")
            .ifBlank { "Android" }
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                val client = FerryClient(content)
                return FerryViewModel(
                    service = client,
                    exportDestination = AndroidExportDestination(applicationContext, client),
                    credentials = AndroidCredentialStore(applicationContext),
                    settings = AndroidSettingsStore(applicationContext),
                    contentStore = content,
                    defaultDeviceName = deviceName,
                ) as T
            }
        }
    }

    private lateinit var host: TimelineDropHost
    private lateinit var screen: ComposeView
    private var dropTargetVisible by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        secureWindow(protectsScreen(null))
        val pickers = FerryPickers(this, model)
        host = TimelineDropHost(this, model) { dropTargetVisible = it }
        setContentView(host)
        screen = ComposeView(this).apply {
            setContent {
                val state by model.state.collectAsStateWithLifecycle()
                SideEffect { secureWindow(protectsScreen(state)) }
                // Private drafts, profile inputs and dialog state never enter the Activity's saved-state bundle.
                CompositionLocalProvider(LocalSaveableStateRegistry provides null) { FerryApp(model, dropTargetVisible, pickers, state) }
            }
        }
    }

    private fun secureWindow(secure: Boolean) {
        if (secure) window.addFlags(FLAG_SECURE) else window.clearFlags(FLAG_SECURE)
    }

    override fun onResume() {
        super.onResume()
        model.setActive(true)
        model.start()
        if (host.childCount == 0) host.addView(screen)
    }

    override fun onPause() {
        if (protectsScreen(model.state.value)) {
            secureWindow(true)
            // Dispose synchronously, including dialog windows, before the system can keep an old private frame.
            // Only hiding: a pause is also rotation or the notification shade, and must not cut a send short.
            // Leaving the app (onStop) is what locks it.
            host.removeAllViews()
            screen.disposeComposition()
        }
        super.onPause()
    }

    override fun onStop() {
        model.cancelPendingDrop()
        if (!isChangingConfigurations) model.setActive(false)
        super.onStop()
    }
}
