package com.max1874.ferry

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class AndroidNotificationStore(context: Context) : NotificationStore() {
    private val preferences = context.getSharedPreferences("ferry.notifications", Context.MODE_PRIVATE)
    override fun load(key: String): String? = preferences.getString(key, null)
    override fun store(key: String, value: String?, durable: Boolean) {
        val edit = preferences.edit().apply { if (value == null) remove(key) else putString(key, value) }
        if (durable) check(edit.commit()) { "Could not save notification settings." } else edit.apply()
    }
}

internal class AndroidNotificationHost(private val context: Context) : NotificationHost {
    override val store: NotificationStore = AndroidNotificationStore(context)
    init { FerryNotices.channels(context) }
    override fun allowed() = FerryNotices.allowed(context)
    override fun requestable() = Build.VERSION.SDK_INT >= 33 &&
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    override fun post(origin: String, token: String, alerts: List<FerryAlert>) = alerts.forEach { FerryNotices.post(context, origin, token, it) }
    override fun dismiss(timeline: String?) = FerryNotices.dismiss(context, timeline)
    override fun privacyChanged() = FerryNotices.privacyChanged(context)
    override fun startAgentWait(wait: AgentWait) = AgentWaitService.start(context, wait)
    override fun stopAgentWait() = AgentWaitService.stop()
    override fun scheduleChecks(enabled: Boolean) = NotificationJob.schedule(context, enabled)
}

/** Channels, posting and the tap target. Posts carry titles, counts and (only with previews) a short preview. */
internal object FerryNotices {
    const val AGENT_CHANNEL = "agent_replies"
    const val MESSAGES_CHANNEL = "new_messages"
    const val CHECKS_CHANNEL = "background_checks"
    const val SHARES_CHANNEL = "shares"
    const val SENDING_CHANNEL = "sending_shares"
    const val ACTION_OPEN = "com.max1874.ferry.action.OPEN_TIMELINE"
    const val EXTRA_ORIGIN = "com.max1874.ferry.extra.ORIGIN"
    const val EXTRA_TIMELINE = "com.max1874.ferry.extra.TIMELINE"
    private val notices = Any()
    private const val MESSAGE_ID = 1
    private const val AGENT_ID = 2
    const val WAITING_ID = 3
    const val SENDING_ID = 4
    private const val SHARE_ID = 5

    fun channels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannels(listOf(
            NotificationChannel(AGENT_CHANNEL, "Agent replies", NotificationManager.IMPORTANCE_DEFAULT),
            NotificationChannel(MESSAGES_CHANNEL, "New messages", NotificationManager.IMPORTANCE_DEFAULT),
            NotificationChannel(CHECKS_CHANNEL, "Background checks", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
            NotificationChannel(SHARES_CHANNEL, "Shares that need attention", NotificationManager.IMPORTANCE_DEFAULT),
            NotificationChannel(SENDING_CHANNEL, "Sending shares", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
        ))
    }

    fun allowed(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        return context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true
    }

    /** Opens MainActivity, which switches through the normal timeline rules. One PendingIntent per timeline. */
    fun open(context: Context, origin: String, timeline: String): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).setAction(ACTION_OPEN)
            .putExtra(EXTRA_ORIGIN, origin).putExtra(EXTRA_TIMELINE, timeline)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(context, timeline.hashCode(), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    /** The (origin, timeline) a tapped notification names, or null for any other intent. */
    fun target(intent: Intent?): Pair<String, String>? {
        if (intent?.action != ACTION_OPEN) return null
        val origin = intent.getStringExtra(EXTRA_ORIGIN) ?: return null
        val timeline = intent.getStringExtra(EXTRA_TIMELINE)?.takeIf { it == ServerEndpoint.DEFAULT_TIMELINE || Regex("^[0-9a-f]{32}$").matches(it) }
            ?: return null
        return origin to timeline
    }

    fun environment(context: Context): NotificationEnvironment {
        val settings = AndroidSettingsStore(context)
        val credentials = AndroidCredentialStore(context)
        val store = AndroidNotificationStore(context)
        return NotificationEnvironment(origin = { settings.origin }, credential = { credentials.token(it) },
            allowed = { allowed(context) }, prefs = { store.prefs },
            hidePreview = { try { settings.read() != null } catch (_: Exception) { true } })
    }

    /** Uses the same gate as cleanup: no preview can be posted after cleanup under an older lock policy. */
    fun post(context: Context, origin: String, token: String, prepared: FerryAlert) = synchronized(notices) {
        val alert = environment(context).delivery(origin, token)?.prepare(prepared) ?: return@synchronized
        val manager = context.getSystemService(NotificationManager::class.java) ?: return@synchronized
        val channel = if (alert.agent) AGENT_CHANNEL else MESSAGES_CHANNEL
        fun builder(title: String) = Notification.Builder(context, channel).setSmallIcon(R.drawable.ferry_notification)
            .setContentTitle(title).setCategory(Notification.CATEGORY_MESSAGE).setAutoCancel(true)
            .setContentIntent(open(context, origin, alert.timeline)).apply { if (alert.count > 1) setNumber(alert.count) }
        val notification = builder(alert.title).setVisibility(Notification.VISIBILITY_PRIVATE)
            .apply { alert.text?.let { setContentText(it) } }
            .setPublicVersion(builder(alert.publicTitle).build()) // The device lock screen never shows a preview.
            .build()
        try {
            manager.notify(alert.timeline, if (alert.agent) AGENT_ID else MESSAGE_ID, notification)
        } catch (error: SecurityException) {
            Log.w(TAG, "Notification not posted: ${error.javaClass.simpleName}") // Permission revoked since the check.
        }
    }

    fun privacyChanged(context: Context) = synchronized(notices) {
        val hidden = try { AndroidSettingsStore(context).read() != null } catch (_: Exception) { true }
        if (hidden) dismiss(context, null)
    }

    fun dismiss(context: Context, timeline: String?) = synchronized(notices) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return@synchronized
        if (timeline != null) { manager.cancel(timeline, MESSAGE_ID); manager.cancel(timeline, AGENT_ID); return@synchronized }
        manager.activeNotifications.filter { it.tag != null && (it.id == MESSAGE_ID || it.id == AGENT_ID) }.forEach { manager.cancel(it.tag, it.id) }
    }

    fun waiting(context: Context, wait: AgentWait?): Notification =
        Notification.Builder(context, CHECKS_CHANNEL).setSmallIcon(R.drawable.ferry_notification)
            .setContentTitle("Waiting for the Agent reply…").setOngoing(true).setCategory(Notification.CATEGORY_PROGRESS)
            .apply { if (wait != null) setContentIntent(open(context, wait.origin, wait.timeline)) }
            .build()

    fun sending(context: Context): Notification =
        Notification.Builder(context, SENDING_CHANNEL).setSmallIcon(R.drawable.ferry_notification)
            .setContentTitle("Sending your share…").setOngoing(true).setCategory(Notification.CATEGORY_PROGRESS).build()

    /** Names nothing that was shared. The app shows the outcome when it opens, with or without this. */
    fun shareSettled(context: Context) {
        if (!allowed(context)) return
        val open = PendingIntent.getActivity(context, SHARE_ID, Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        context.getSystemService(NotificationManager::class.java)?.notify(SHARE_ID, Notification.Builder(context, SHARES_CHANNEL)
            .setSmallIcon(R.drawable.ferry_notification).setContentTitle("Check your share")
            .setContentText("Open FerryDrop to see what happened to it.").setAutoCancel(true).setContentIntent(open).build())
    }

    const val TAG = "FerryNotices"
}

/**
 * Follows one submitted Agent turn after the app left the foreground: reads the managed timeline's forward feed
 * and the turn's receipt every few seconds with the stored credential, posts the reply (or "The Agent turn ended")
 * and stops itself. It never sends anything.
 *
 * Type `dataSync`: it fetches data from the user's own server for a bounded time. `shortService` (Android 14+)
 * ends after about 3 minutes, and `remoteMessaging` is for relaying messages between devices. Android 15 limits
 * dataSync services to 6 hours per 24 hours and calls [onTimeout] when that budget runs out; this one stops after
 * 30 minutes at most. Android 12+ allows the start only while leaving a visible activity (it starts in onStop).
 */
class AgentWaitService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var follow: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        current = this
        FerryNotices.channels(this) // Idempotent; the process may not have opened the app yet.
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val wait = intent?.let { agentWait(it) }
        try {
            // Answer startForegroundService() first, even when this start is already stale.
            ServiceCompat.startForeground(this, FerryNotices.WAITING_ID, FerryNotices.waiting(this, wait),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
        } catch (error: RuntimeException) { // Refused from the background, or Android 15's dataSync budget is used up.
            Log.w(FerryNotices.TAG, "Agent wait not started: ${error.javaClass.simpleName}")
            stopSelf()
            return START_NOT_STICKY
        }
        if (wait == null || wait.ticket != ticket) { finish(); return START_NOT_STICKY }
        follow?.cancel()
        val store = AndroidNotificationStore(this)
        val client = FerryClient(AndroidContentStore(contentResolver))
        val environment = environment(wait, store)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                followAgentTurn(client, store, wait, environment)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(FerryNotices.TAG, "Agent wait ended: ${error.javaClass.simpleName}")
            }
            if (follow === coroutineContext[Job]) finish()
        }
        follow = job
        job.start()
        return START_NOT_STICKY // A killed process has nothing left to follow.
    }

    private fun environment(wait: AgentWait, store: NotificationStore): WaitEnvironment {
        val settings = AndroidSettingsStore(this)
        val credentials = AndroidCredentialStore(this)
        return WaitEnvironment(
            clock = SystemClock::elapsedRealtime,
            sleep = { delay(it) },
            session = {
                if (settings.origin != wait.origin) null
                else try { credentials.token(wait.origin) } catch (_: Exception) { null }
            },
            foreground = { FerryProcess.visible || wait.ticket != ticket },
            allowed = { FerryNotices.allowed(this) },
            prefs = { store.prefs },
            hidePreview = { try { settings.read() != null } catch (_: Exception) { true } },
            post = { token, alerts -> alerts.forEach { FerryNotices.post(this, wait.origin, token, it) } },
        )
    }

    /** Android 15: the dataSync time budget ran out. Stop within the allowed few seconds. */
    override fun onTimeout(startId: Int, fgsType: Int) = finish()

    private fun finish() {
        follow?.cancel(); follow = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        if (current === this) current = null
        super.onDestroy()
    }

    companion object {
        // Main thread only. A stop bumps the ticket so a start still in flight ends as soon as it runs.
        private var current: AgentWaitService? = null
        private var ticket = 0L

        fun start(context: Context, wait: AgentWait) {
            val next = wait.copy(ticket = ++ticket)
            try {
                context.startForegroundService(intent(context, next))
            } catch (error: RuntimeException) { // Android 12+ refuses a start that is no longer exempt.
                Log.w(FerryNotices.TAG, "Agent wait not started: ${error.javaClass.simpleName}")
            }
        }

        fun stop() {
            ticket++
            current?.finish()
        }

        private fun intent(context: Context, wait: AgentWait) = Intent(context, AgentWaitService::class.java)
            .putExtra("origin", wait.origin).putExtra("timeline", wait.timeline).putExtra("name", wait.name)
            .putExtra("receipt", wait.receipt).putExtra("after", wait.after).putExtra("ticket", wait.ticket)

        private fun agentWait(intent: Intent): AgentWait? {
            val hex = Regex("^[0-9a-f]{32}$")
            val origin = intent.getStringExtra("origin")?.takeIf { runCatching { ServerEndpoint.parse(it).origin == it }.getOrDefault(false) }
            val timeline = intent.getStringExtra("timeline")?.takeIf(hex::matches)
            val receipt = intent.getStringExtra("receipt")?.takeIf(hex::matches)
            val name = intent.getStringExtra("name")?.takeIf { it.isNotBlank() }
            if (origin == null || timeline == null || receipt == null || name == null) return null
            return AgentWait(origin, timeline, name, receipt, intent.getLongExtra("after", -1L), intent.getLongExtra("ticket", -1L))
        }
    }
}
