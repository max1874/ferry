package com.max1874.ferry

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Sends shares after the share screen closed. It starts from a visible activity, which Android 12+ requires, and
 * stops when nothing waits or is still being copied. If Android ends it, the rest stays in the outbox and the app
 * starts it again when opened.
 */
class ShareSendService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var work: Job? = null
    private var latest = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latest = startId
        FerryNotices.channels(this) // Idempotent; the process may not have opened the app yet.
        try {
            ServiceCompat.startForeground(this, FerryNotices.SENDING_ID, FerryNotices.sending(this),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
        } catch (error: RuntimeException) { // Refused from the background, or Android 15's dataSync budget is used up.
            Log.w(FerryNotices.TAG, "Shares not sent yet: ${error.javaClass.simpleName}")
            if (work == null) {
                FerryNotices.shareSettled(this)
                stopSelf(startId)
            }
            return START_NOT_STICKY
        }
        running = true
        if (work == null) work = scope.launch {
            val outbox = ShareOutbox(ShareOutbox.directory(noBackupFilesDir))
            try {
                do {
                    val seen = latest
                    val copying = ShareOutbox.copying.value
                    deliver(outbox)
                    if (copying > 0) ShareOutbox.copying.first { it != copying }
                } while (copying > 0 || seen != latest) // A share arrived after the outbox was found empty.
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) { // The outbox or the credential could not be read. The app tries again when opened.
                Log.w(FerryNotices.TAG, "Shares not sent yet: ${error.javaClass.simpleName}")
            } finally {
                finish()
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun deliver(outbox: ShareOutbox) = withContext(Dispatchers.IO) {
        val settings = AndroidSettingsStore(this@ShareSendService)
        val credentials = AndroidCredentialStore(this@ShareSendService)
        outbox.deliver(FerryClient(AndroidContentStore(contentResolver)), { item ->
            settings.origin.takeIf { it == item.origin }?.let(credentials::token)
                ?.takeIf { shareOwner(item.origin, it) == item.owner && ShareDestination.of(item.owner, settings.shareDestination) != null }
        }, System::currentTimeMillis, { delay(it) }) {
            if (!FerryProcess.visible) FerryNotices.shareSettled(this@ShareSendService) // A visible app says it itself.
        }
    }

    /** Android 15: the dataSync time budget ran out. Stop within the allowed few seconds. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        FerryNotices.shareSettled(this) // Opening the app starts it again.
        work?.cancel()
        finish()
    }

    private fun finish() {
        work = null
        running = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf(latest) // A start still on its way keeps the service.
    }

    override fun onDestroy() {
        running = false
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        @Volatile private var running = false

        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, ShareSendService::class.java))
            } catch (error: RuntimeException) { // Android 12+ refuses a start that is no longer exempt.
                if (running) return // It waited for this copy and looks again.
                FerryNotices.shareSettled(context)
                Log.w(FerryNotices.TAG, "Shares not sent yet: ${error.javaClass.simpleName}")
            }
        }
    }
}
