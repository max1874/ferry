package com.max1874.ferry

import org.json.JSONObject

/**
 * The duration list shared by message expiry and timeline auto-cleanup. Wire values are whole
 * seconds, 60 … 31536000 (1 minute – 365 days); 0 means "Don't expire" / "Off".
 */
internal object Durations {
    const val MIN_SECONDS = 60L
    const val MAX_SECONDS = 31_536_000L
    const val RANGE_PROBLEM = "Choose between 1 minute and 365 days."
    private const val MINUTE = 60L
    private const val HOUR = 3_600L
    private const val DAY = 86_400L
    private const val WEEK = 604_800L

    /** The presets between Off / Don't expire and Custom…, in menu order. */
    val presets: List<Long> = listOf(5 * MINUTE, HOUR, DAY, WEEK)

    fun valid(seconds: Long) = seconds in MIN_SECONDS..MAX_SECONDS
    fun isPreset(seconds: Long) = seconds in presets

    enum class CustomUnit(val label: String, val seconds: Long) { Minutes("Minutes", MINUTE), Hours("Hours", HOUR), Days("Days", DAY) }

    /**
     * `5m`, `1h`, `3d`, `2w`: weeks only for whole weeks, days from 1 day, hours from 1 hour, minutes below.
     * A value the chosen unit cannot show exactly (36 hours) uses the next smaller exact unit (`36h`),
     * so a setting is never shown as a different duration.
     */
    fun compact(seconds: Long): String {
        require(seconds > 0)
        return when {
            seconds >= DAY && seconds % WEEK == 0L -> "${seconds / WEEK}w"
            seconds >= DAY && seconds % DAY == 0L -> "${seconds / DAY}d"
            seconds >= HOUR && seconds % HOUR == 0L -> "${seconds / HOUR}h"
            else -> "${seconds / MINUTE}m"
        }
    }

    /** The long form used in menus and sentences: `5 minutes`, `1 hour`, `3 days`, `2 weeks`. */
    fun label(seconds: Long): String {
        require(seconds > 0)
        fun count(n: Long, unit: String) = if (n == 1L) "1 $unit" else "$n ${unit}s"
        return when {
            seconds % WEEK == 0L -> count(seconds / WEEK, "week")
            seconds % DAY == 0L -> count(seconds / DAY, "day")
            seconds % HOUR == 0L -> count(seconds / HOUR, "hour")
            else -> count(seconds / MINUTE, "minute")
        }
    }

    /** Time left on an expiring message, rounded down: `<1m`, `4m`, `23h`, `6d`. Past due stays `<1m` until the recall arrives. */
    fun remaining(millis: Long): String = when {
        millis < MINUTE * 1000 -> "<1m"
        millis < HOUR * 1000 -> "${millis / (MINUTE * 1000)}m"
        millis < DAY * 1000 -> "${millis / (HOUR * 1000)}h"
        else -> "${millis / (DAY * 1000)}d"
    }

    /** A whole, unsigned number of [unit], or null when it is not one or falls outside 1 minute – 365 days. */
    fun custom(amount: String, unit: CustomUnit): Long? {
        val text = amount.trim()
        if (text.isEmpty() || text.length > 9 || text.any { it !in '0'..'9' }) return null
        return (text.toLong() * unit.seconds).takeIf(::valid)
    }

    /** The largest unit that shows [seconds] exactly, to prefill Custom…. */
    fun customParts(seconds: Long): Pair<String, CustomUnit> = when {
        seconds > 0 && seconds % DAY == 0L -> (seconds / DAY).toString() to CustomUnit.Days
        seconds > 0 && seconds % HOUR == 0L -> (seconds / HOUR).toString() to CustomUnit.Hours
        seconds > 0 -> (seconds / MINUTE).toString() to CustomUnit.Minutes
        else -> "" to CustomUnit.Minutes
    }

    /** Menu wording for a message expiry value. */
    fun expiryLabel(seconds: Long) = if (seconds == 0L) "Don't expire" else label(seconds)
}

internal const val CLEANUP_CHANGED = "Auto-cleanup was changed on another device. Review the current setting."

/** The composer's expiry for the next send, in seconds; 0 sends without expiry, as always while Settings turns
 * Expiring messages off on this device, the server predates them or the AI timeline is open ([showsExpiry]). */
internal val FerryUiState.expiryChoice: Long get() = if (showsExpiry) expiryOverride ?: display.defaultExpiry else 0

/** Current auto-cleanup of a timeline (0 = off) and, for a preview, how many live messages are already older. */
data class TimelineRetention(val seconds: Long, val affected: Long? = null)

/** A turn-on or shortening waiting for consent, with the reviewed count. */
data class RetentionReview(val seconds: Long, val affected: Long)

/**
 * The Auto-cleanup dialog for one timeline. [expected] is the value read when it opened (0 = off), null until
 * read; every PUT is bound to it. [confirm] is the destructive step. [busy] covers the one request in flight.
 */
data class AutoCleanupPanel(
    val timelineId: String,
    val name: String,
    val expected: Long? = null,
    val confirm: RetentionReview? = null,
    val busy: Boolean = true,
    val saving: Boolean = false,
    val error: String? = null,
)

/** The destructive step's wording, with the reviewed count. */
internal fun cleanupWarning(name: String, review: RetentionReview): String {
    val older = when (review.affected) {
        0L -> "No messages are older yet."
        1L -> "1 message is already older and will be deleted within a few seconds."
        else -> "${review.affected} messages are already older and will be deleted within a few seconds."
    }
    return "Messages in “$name” older than ${Durations.label(review.seconds)} will be deleted from all devices, " +
        "including favorites and tagged messages. $older"
}

/** A file group shows the soonest expiry among its members once, in its header. */
internal fun earliestExpiry(members: List<FerryMessage>): String? =
    members.mapNotNull { it.expiresAt }.minByOrNull { java.time.Instant.parse(it) }

internal object RetentionJson {
    private fun seconds(value: Any?, zeroAllowed: Boolean): Long {
        val n = when (value) { is Int -> value.toLong(); is Long -> value; else -> -1L }
        if (!(Durations.valid(n) || (zeroAllowed && n == 0L))) throw FerryProtocolException("Invalid auto-cleanup value")
        return n
    }

    /** `retention_seconds` on a catalog entry or detail: present only when on. */
    fun optional(value: JSONObject): Long? = if (value.has("retention_seconds")) seconds(value.get("retention_seconds"), zeroAllowed = false) else null

    fun decode(bytes: ByteArray, preview: Boolean): TimelineRetention = try {
        val root = JSONObject(bytes.toString(Charsets.UTF_8))
        val current = seconds(root.get("retention_seconds"), zeroAllowed = true)
        val affected = if (!preview) null else when (val n = root.get("affected")) { is Int -> n.toLong(); is Long -> n; else -> -1L }
        if (affected != null && affected < 0) throw FerryProtocolException("Invalid auto-cleanup preview")
        TimelineRetention(current, affected)
    } catch (error: FerryProtocolException) { throw error } catch (error: Exception) {
        throw FerryProtocolException("Invalid auto-cleanup response", error)
    }

    /** Exactly the two fields the server accepts. */
    fun body(seconds: Long, expected: Long): ByteArray {
        require((seconds == 0L || Durations.valid(seconds)) && (expected == 0L || Durations.valid(expected)))
        return JSONObject().put("seconds", seconds).put("expected_seconds", expected).toString().toByteArray()
    }
}
