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
import android.view.View
import android.widget.ProgressBar
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.viewModels
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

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

private fun Context.toast(end: ShareResult) =
    Toast.makeText(applicationContext, end.message, if (end.sending) Toast.LENGTH_SHORT else Toast.LENGTH_LONG).show()

/**
 * One sharesheet invocation, over the source app and without a screen of its own. A configuration change keeps its
 * model, process recreation cannot replay it.
 */
class ShareActivity : ComponentActivity() {
    private val model by viewModels<ShareViewModel> {
        viewModelFactory {
            initializer {
                ShareViewModel(AndroidSettingsStore(applicationContext), AndroidCredentialStore(applicationContext),
                    AndroidContentStore(applicationContext.contentResolver), cacheDir,
                    ShareOutbox(ShareOutbox.directory(noBackupFilesDir)), { ShareSendService.start(applicationContext) }, applicationContext::toast)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!model.started && (savedInstanceState != null ||
            intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0)) {
            // Android ended the process, before or just after the share was on its way.
            if (savedInstanceState != null) toast(ShareResult(false, "The share was interrupted. Check in FerryDrop whether it was sent."))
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
        // Copying a large or cloud file takes a while. It goes on behind another app; Back cancels it.
        onBackPressedDispatcher.addCallback(this) { model.cancel(); finish() }
        val progress = ProgressBar(this).apply { visibility = View.INVISIBLE; contentDescription = "Preparing to share" }
        setContentView(progress)
        lifecycleScope.launch { delay(300); progress.visibility = View.VISIBLE }
        lifecycleScope.launch {
            model.result.filterNotNull().first()
            finish()
        }
    }

    /** Behind another app, Android may end a process that has no service, and allows none to start. */
    override fun onPause() {
        super.onPause()
        if (!isFinishing && model.started && model.result.value == null) ShareSendService.start(applicationContext)
    }
}
