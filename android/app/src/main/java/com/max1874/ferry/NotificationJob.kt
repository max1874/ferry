package com.max1874.ferry

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Agent replies and new messages while Ferry is in the background: a platform periodic job that reads each
 * watched timeline's forward feed from its stored cursor and posts what is new. Without push this is the only
 * reader once the app is closed, e.g. for an Agent turn started on another device. Android runs periodic jobs at
 * most every 15 minutes and defers them further in Doze and app standby. It needs a network and is not persisted
 * (no RECEIVE_BOOT_COMPLETED): the app schedules it again on every start. It cancels itself when both options
 * are off, notifications are blocked or the credential is gone.
 */
class NotificationJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onStartJob(params: JobParameters): Boolean {
        if (FerryProcess.watching) return false // The open app reads every 15 seconds.
        scope.launch {
            val keep = try {
                runCheck(applicationContext)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(FerryNotices.TAG, "Background check failed: ${error.javaClass.simpleName}")
                true
            }
            jobFinished(params, false)
            if (!keep) schedule(applicationContext, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        scope.coroutineContext.cancelChildren()
        return false // Periodic: the next period runs anyway.
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun runCheck(context: Context): Boolean {
        FerryNotices.channels(context) // Idempotent; this process may not have opened the app yet.
        val settings = AndroidSettingsStore(context)
        val credentials = AndroidCredentialStore(context)
        val origin = settings.origin
        val hidePreview = withContext(Dispatchers.IO) { try { settings.read() != null } catch (_: Exception) { true } }
        return backgroundCheck(FerryClient(AndroidContentStore(context.contentResolver)), AndroidNotificationStore(context), origin,
            credential = { credentials.token(it) }, allowed = FerryNotices.allowed(context), hidePreview = hidePreview) { alerts ->
            if (origin != null) alerts.forEach { FerryNotices.post(context, origin, it) }
        }
    }

    companion object {
        private const val JOB_ID = 0x46524e4d // "FRNM"
        private const val PERIOD_MS = 15 * 60_000L // JobInfo.getMinPeriodMillis()
        // Run in the last 5 minutes of each period (the platform minimum flex), not anywhere in it: two runs are
        // then 10 to 20 minutes apart instead of up to 30.
        private const val FLEX_MS = 5 * 60_000L

        /** Keep an existing schedule: replacing it would restart its period on every app start. */
        fun schedule(context: Context, enabled: Boolean) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            if (!enabled) { scheduler.cancel(JOB_ID); return }
            if (scheduler.getPendingJob(JOB_ID) != null) return
            val job = JobInfo.Builder(JOB_ID, ComponentName(context, NotificationJob::class.java))
                .setPeriodic(PERIOD_MS, FLEX_MS)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(false)
                .build()
            if (scheduler.schedule(job) != JobScheduler.RESULT_SUCCESS) Log.w(FerryNotices.TAG, "Background check not scheduled.")
        }
    }
}
