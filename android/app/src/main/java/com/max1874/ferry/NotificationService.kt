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
    override fun scheduleChecks(enabled: Boolean) = NotificationJob.schedule(context, enabled)
}

/** Channels, posting and the tap target. Posts carry titles, counts and (only with previews) a short preview. */
internal object FerryNotices {
    const val AGENT_CHANNEL = "agent_replies"
    const val MESSAGES_CHANNEL = "new_messages"
    const val CHECKS_CHANNEL = "background_checks"
    const val ACTION_OPEN = "com.max1874.ferry.action.OPEN_TIMELINE"
    const val EXTRA_ORIGIN = "com.max1874.ferry.extra.ORIGIN"
    const val EXTRA_TIMELINE = "com.max1874.ferry.extra.TIMELINE"
    private val notices = Any()
    private const val MESSAGE_ID = 1
    private const val AGENT_ID = 2
    const val WAITING_ID = 3

    fun channels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannels(listOf(
            NotificationChannel(AGENT_CHANNEL, "Agent replies", NotificationManager.IMPORTANCE_DEFAULT),
            NotificationChannel(MESSAGES_CHANNEL, "New messages", NotificationManager.IMPORTANCE_DEFAULT),
            NotificationChannel(CHECKS_CHANNEL, "Background checks", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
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

    const val TAG = "FerryNotices"
}
