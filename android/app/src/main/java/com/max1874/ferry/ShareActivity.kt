package com.max1874.ferry

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.provider.DocumentsContract
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory

internal fun ProviderInfo.allowsPublicRead(uri: Uri): Boolean =
    exported && readPermission.isNullOrEmpty() && (Build.VERSION.SDK_INT < 29 || !forceUriPermissions) &&
        pathPermissions.orEmpty().none { it.readPermission != null && it.match(uri.path.orEmpty()) }

/** A sender can grant access separately, without a flag on the delivered intent. The launch
 * caller can be a chooser. Android still enforces access when we open the actual stream. */
internal fun Context.canReadSharedUri(uri: Uri, callerCanRead: () -> Boolean): Boolean {
    val authority = uri.authority?.substringAfterLast('@') ?: return false
    if (uri.scheme != "content" || authority.isBlank() || authority.equals("$packageName.camera", ignoreCase = true)) return false
    val provider = packageManager.resolveContentProvider(authority, 0)
    if (provider?.applicationInfo?.uid == Process.myUid()) return false
    // A folder selected earlier for exports is not a grant from this share.
    if (DocumentsContract.isTreeUri(uri) && contentResolver.persistedUriPermissions.any {
            it.isReadPermission && it.uri.authority == authority && DocumentsContract.isTreeUri(it.uri) &&
                DocumentsContract.getTreeDocumentId(it.uri) == DocumentsContract.getTreeDocumentId(uri)
        }) return callerCanRead()
    val grant = checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
    return grant == PackageManager.PERMISSION_GRANTED || provider?.allowsPublicRead(uri) == true || callerCanRead()
}

/** One sharesheet invocation. A configuration change keeps its model, process recreation cannot replay it. */
class ShareActivity : ComponentActivity() {
    private val settings by lazy { AndroidSettingsStore(applicationContext) }
    private val model by viewModels<ShareViewModel> {
        viewModelFactory {
            initializer {
                val store = AndroidContentStore(applicationContext.contentResolver)
                ShareViewModel(settings, AndroidCredentialStore(applicationContext), FerryClient(store), store, cacheDir)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(FLAG_SECURE)
        enableEdgeToEdge()
        if (!model.started && (savedInstanceState != null ||
            intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0)) {
            finish()
            return
        }
        if (!model.started) {
            model.start(incomingShare(intent) { uri ->
                canReadSharedUri(uri) {
                    val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
                    Build.VERSION.SDK_INT >= 35 && initialCaller.checkContentUriPermission(uri, read) == PackageManager.PERMISSION_GRANTED
                }
            })
            setIntent(Intent())
        }
        if (!model.protectScreen) window.clearFlags(FLAG_SECURE)
        val theme = settings.display.theme
        setContent {
            val dark = when (theme) {
                ThemeChoice.System -> isSystemInDarkTheme()
                ThemeChoice.Dark -> true
                ThemeChoice.Light -> false
            }
            SideEffect {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            val state by model.state.collectAsStateWithLifecycle()
            val cancel = {
                model.cancel()
                if (state !is ShareState.Sending) finish()
            }
            BackHandler { cancel() }
            LaunchedEffect(state) {
                val result = state as? ShareState.Result ?: return@LaunchedEffect
                if (result.closes) {
                    Toast.makeText(applicationContext, result.message, Toast.LENGTH_SHORT).show()
                    finish()
                }
            }
            CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                FerryTheme(darkTheme = dark) {
                    ShareScreen(state, model::choose, model::send, model::unlock, cancel)
                }
            }
        }
    }

    override fun onStop() {
        if (!isChangingConfigurations) {
            model.cancel()
            finish()
        }
        super.onStop()
    }
}

@Composable
internal fun ShareScreen(state: ShareState, choose: (String) -> Unit, send: () -> Unit,
                         unlock: (String) -> Unit, cancel: () -> Unit) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.safeDrawingPadding().imePadding(), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.widthIn(max = 560.dp).fillMaxWidth().weight(1f)
                .verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text("Share to FerryDrop", style = MaterialTheme.typography.headlineSmall)
                when (state) {
                    is ShareState.Locked -> {
                        var password by remember { mutableStateOf("") }
                        Text("Unlock FerryDrop to choose a timeline.")
                        LocalSecret("Local password", password, !state.checking) { password = it }
                        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        Button({ unlock(password); password = "" }, enabled = !state.checking && password.isNotEmpty()) {
                            Text(if (state.checking) "Checking…" else "Unlock")
                        }
                    }
                    ShareState.Preparing -> {
                        Text("Preparing to share…")
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    is ShareState.Review -> {
                        SectionCard {
                            Text(state.origin, style = MaterialTheme.typography.labelLarge)
                            state.files.forEach { Text(it) }
                            state.text?.let { Text(it, Modifier.heightIn(max = 180.dp).verticalScroll(rememberScrollState())) }
                            state.expiresIn?.let { Text("Expires after ${Durations.label(it)}", style = MaterialTheme.typography.bodySmall) }
                        }
                        Text("Choose a timeline", style = MaterialTheme.typography.titleMedium)
                        Column(Modifier.selectableGroup()) {
                            for (timeline in state.timelines) {
                                RadioOption(timeline.name, state.target == timeline, enabled = true) { choose(timeline.id) }
                            }
                        }
                    }
                    is ShareState.Sending -> {
                        Text("Sending to ${state.target.name}…")
                        state.progress?.let { Text(it.label) }
                        val percent = state.progress?.percent
                        if (percent != null) LinearProgressIndicator({ percent / 100f }, Modifier.fillMaxWidth())
                        else LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    is ShareState.Result -> Text(state.message, color = if (state.sent)
                        MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error)
                }
            }
            Row(Modifier.widthIn(max = 560.dp).fillMaxWidth().padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.End)) {
                TextButton(cancel) { Text(if (state is ShareState.Result) "Close" else "Cancel") }
                if (state is ShareState.Review) Button(send, enabled = state.target != null) { Text("Send") }
            }
        }
    }
}
