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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Sends shares after the share screen closed. It starts from a visible activity, which Android 12+ requires, and
 * stops when nothing waits. If Android ends it, the rest stays in the outbox and the app starts it again when opened.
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
        if (work == null) work = scope.launch {
            val outbox = ShareOutbox(ShareOutbox.directory(noBackupFilesDir))
            try {
                do {
                    val seen = latest
                    deliver(outbox)
                } while (seen != latest) // A share arrived after the outbox was found empty.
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
        val client = FerryClient(AndroidContentStore(contentResolver))
        fun token(origin: String) = settings.origin.takeIf { it == origin }?.let(credentials::token)
        outbox.deliver(client, { item -> token(item.origin)?.takeIf { shareOwner(item.origin, it) == item.owner } },
            System::currentTimeMillis, { delay(it) }) {
            if (!FerryProcess.visible) FerryNotices.shareSettled(this@ShareSendService) // A visible app says it itself.
        }
        // The next share offers the timelines there are now.
        try {
            settings.origin?.let { origin -> token(origin)?.let { credential ->
                val server = ServerEndpoint.parse(origin)
                settings.shareDestinations = ShareDestinations.of(shareOwner(origin, credential), client.timelines(server, credential),
                    client.sessionInfo(server, credential).maxFileBytes).encode()
            } }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
        }
        Unit
    }

    /** Android 15: the dataSync time budget ran out. Stop within the allowed few seconds. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        FerryNotices.shareSettled(this) // Opening the app starts it again.
        work?.cancel()
        finish()
    }

    private fun finish() {
        work = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf(latest) // A start still on its way keeps the service.
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, ShareSendService::class.java))
            } catch (error: RuntimeException) { // Android 12+ refuses a start that is no longer exempt.
                Log.w(FerryNotices.TAG, "Shares not sent yet: ${error.javaClass.simpleName}")
            }
        }
    }
}
