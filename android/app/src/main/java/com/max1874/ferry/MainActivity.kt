package com.max1874.ferry

import android.Manifest
import android.content.Intent
import androidx.activity.result.contract.ActivityResultContracts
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
                val client = FerryClient(content, imagePreviewDirectory = java.io.File(applicationContext.noBackupFilesDir, "image-previews"))
                val settings = AndroidSettingsStore(applicationContext)
                return FerryViewModel(
                    service = client,
                    exportDestination = AndroidExportDestination(applicationContext, client),
                    credentials = AndroidCredentialStore(applicationContext),
                    settings = settings,
                    contentStore = content,
                    defaultDeviceName = deviceName,
                    downloads = AndroidDownloadHost(applicationContext, settings),
                    draftStore = FileComposerDraftStore(applicationContext.noBackupFilesDir),
                    pasteCacheDir = applicationContext.cacheDir,
                    copiedImages = CopiedImages(applicationContext.cacheDir, applicationContext::clipboardTime, applicationContext::putImagesOnClipboard),
                    outbox = ShareOutbox(ShareOutbox.directory(applicationContext.noBackupFilesDir)),
                    sendShares = { ShareSendService.start(applicationContext) },
                ).apply { attachNotifications(AndroidNotificationHost(applicationContext)) } as T
            }
        }
    }

    private lateinit var host: TimelineDropHost
    private lateinit var screen: ComposeView
    private lateinit var camera: SystemCamera
    private var dropTargetVisible by mutableStateOf(false)

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        model.notificationPermissionResult()
    }
    private val notificationPrompt: () -> Unit = {
        if (Build.VERSION.SDK_INT >= 33) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        model.notificationPrompt = notificationPrompt
        if (savedInstanceState == null) openNotification(intent)
        secureWindow(protectsScreen(null))
        val pickers = FerryPickers(this, model)
        camera = SystemCamera(this, model, savedInstanceState?.getString("camera-ticket"))
        host = TimelineDropHost(this, model) { dropTargetVisible = it }
        setContentView(host)
        screen = ComposeView(this).apply {
            setContent {
                val state by model.state.collectAsStateWithLifecycle()
                SideEffect { secureWindow(protectsScreen(state)) }
                // Private drafts, profile inputs and dialog state never enter the Activity's saved-state bundle.
                CompositionLocalProvider(LocalSaveableStateRegistry provides null) { FerryApp(model, dropTargetVisible, pickers, state, camera::launch) }
            }
        }
    }

    private fun secureWindow(secure: Boolean) {
        if (secure) window.addFlags(FLAG_SECURE) else window.clearFlags(FLAG_SECURE)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openNotification(intent)
    }

    /** A tapped notification names a timeline; the model switches through the normal rules. Handled once. */
    private fun openNotification(intent: Intent?) {
        val (origin, timeline) = FerryNotices.target(intent) ?: return
        intent?.action = Intent.ACTION_MAIN
        model.openFromNotification(origin, timeline)
    }

    override fun onStart() {
        super.onStart()
        model.enteredForeground()
        model.refreshShares()
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        model.setWindowFocused(isTopResumedActivity) // Android 10+: false while another window (split screen, prompt) has focus.
    }

    override fun onResume() {
        super.onResume()
        if (Build.VERSION.SDK_INT < 29) model.setWindowFocused(true)
        model.setActive(true)
        model.start()
        if (host.childCount == 0) host.addView(screen)
    }

    override fun onPause() {
        model.setWindowFocused(false)
        model.state.value.voice?.takeIf { it.recording }?.let { model.interruptVoice(it.ticket) }
        if (model.state.value.cameraTicket != null) model.setActive(false)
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

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        camera.ticket?.let { outState.putString("camera-ticket", it) }
    }

    override fun onDestroy() {
        camera.close()
        if (model.notificationPrompt === notificationPrompt) model.notificationPrompt = null
        super.onDestroy()
    }

    override fun onStop() {
        model.discardVoice()
        model.cancelPendingDrop()
        if (!isChangingConfigurations) { model.enteredBackground(); model.setActive(false) }
        super.onStop()
    }
}
