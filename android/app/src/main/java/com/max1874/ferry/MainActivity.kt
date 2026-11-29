package com.max1874.ferry

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
                    downloads = AndroidDownloadHost(applicationContext),
                ).apply { attachNotifications(AndroidNotificationHost(applicationContext)) } as T
            }
        }
    }

    private lateinit var host: TimelineDropHost
    private lateinit var pickers: Pickers
    private lateinit var camera: SystemCamera
    private var dropVisible by mutableStateOf(false)
    private var paused = false
    // Registered before STARTED, as the Activity Result API requires. Only an explicit action launches it.
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        model.notificationPermissionResult()
    }
    private val notificationPrompt: () -> Unit = {
        if (Build.VERSION.SDK_INT >= 33) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Protect the task snapshot as well as private dialog windows (which inherit this flag).
        window.addFlags(FLAG_SECURE) // Fail private until the first surface is known.
        pickers = Pickers(this, model)
        camera = SystemCamera(this, model, savedInstanceState?.getString("camera-ticket"))
        host = TimelineDropHost(this, model) { dropVisible = it }
        host.importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        setContentView(host)
        model.notificationPrompt = notificationPrompt
        if (savedInstanceState == null) openNotification(intent) // A recreated activity already handled its intent.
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
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        model.setWindowFocused(isTopResumedActivity) // Android 10+: false while another window (split screen, prompt) has focus.
    }

    override fun onResume() {
        super.onResume()
        if (paused && model.state.value.lockConfigured) model.setActive(false)
        paused = false
        if (Build.VERSION.SDK_INT < 29) model.setWindowFocused(true)
        model.setActive(true)
        model.start()
        if (host.childCount == 0) host.addView(ComposeView(this).apply {
            setContent {
                val state by model.state.collectAsStateWithLifecycle()
                val secure = state.lockConfigured || state.access != null || state.phase == ConnectionPhase.SETUP || state.phase == ConnectionPhase.CONNECTING
                SideEffect {
                    if (secure != (window.attributes.flags and FLAG_SECURE != 0)) {
                        if (secure) window.addFlags(FLAG_SECURE) else window.clearFlags(FLAG_SECURE)
                    }
                }
                // Retain private state in the VM across rotation, never in the task's saved instance bundle.
                CompositionLocalProvider(LocalSaveableStateRegistry provides null) { FerryApp(model, dropVisible, pickers, state, camera::launch) }
            }
        })
    }

    override fun onPause() {
        paused = true
        model.setWindowFocused(false)
        // A permission prompt can pause us before capture starts. Never retain a live mic.
        model.state.value.voice?.takeIf { it.recording }?.let { model.interruptVoice(it.ticket) }
        if (model.state.value.lockConfigured || model.state.value.access != null) {
            // Remove synchronously, including dialog windows. A lifecycle-collected flow alone
            // could draw its last private frame before collection restarts on the next opening.
            val view = host.getChildAt(0) as? ComposeView
            host.removeAllViews(); view?.disposeComposition()
            // A camera return is an external opening, including if the activity rotates while covered.
            model.setActive(false, keepOpening = model.state.value.cameraTicket == null)
        } else if (model.state.value.cameraTicket != null) model.setActive(false)
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        camera.ticket?.let { outState.putString("camera-ticket", it) }
    }

    override fun onDestroy() {
        camera.close() // Only the registration belongs to the activity, not the shot.
        if (model.notificationPrompt === notificationPrompt) model.notificationPrompt = null
        super.onDestroy()
    }

    override fun onStop() {
        model.discardVoice() // Invalidate pending permission even on rotation.
        model.cancelPendingDrop() // The grant belongs to this activity, even across rotation.
        if (!isChangingConfigurations) { model.enteredBackground(); model.setActive(false) }
        super.onStop()
    }
}
