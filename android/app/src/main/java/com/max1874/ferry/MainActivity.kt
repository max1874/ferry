package com.max1874.ferry

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.activity.viewModels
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        var dropTargetVisible by mutableStateOf(false)
        val host = TimelineDropHost(this, model) { dropTargetVisible = it }
        host.addView(ComposeView(this).apply { setContent { FerryApp(model, dropTargetVisible) } })
        setContentView(host)
        model.start()
    }

    override fun onStart() {
        super.onStart()
        model.setActive(true)
    }

    override fun onStop() {
        model.cancelPendingDrop() // The grant belongs to this activity, even across rotation.
        if (!isChangingConfigurations) model.setActive(false)
        super.onStop()
    }
}
