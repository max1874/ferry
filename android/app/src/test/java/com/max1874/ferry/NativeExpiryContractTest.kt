package com.max1874.ferry

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NativeExpiryContractTest {
    @Test fun compactLabelsUseTheLargestExactUnit() {
        val cases = mapOf(60L to "1m", 300L to "5m", 3_540L to "59m", 3_600L to "1h", 5_400L to "90m", 82_800L to "23h",
            86_400L to "1d", 129_600L to "36h", 259_200L to "3d", 604_800L to "1w", 864_000L to "10d", 1_209_600L to "2w",
            31_536_000L to "365d")
        cases.forEach { (seconds, label) -> assertEquals("$seconds", label, Durations.compact(seconds)) }
        val long = mapOf(60L to "1 minute", 300L to "5 minutes", 3_600L to "1 hour", 7_200L to "2 hours", 5_400L to "90 minutes",
            86_400L to "1 day", 259_200L to "3 days", 604_800L to "1 week", 1_209_600L to "2 weeks", 129_600L to "36 hours")
        long.forEach { (seconds, label) -> assertEquals("$seconds", label, Durations.label(seconds)) }
        assertEquals(listOf("5 minutes", "1 hour", "1 day", "1 week"), Durations.presets.map(Durations::label))
        assertEquals("Don't expire", Durations.expiryLabel(0)); assertEquals("1 hour", Durations.expiryLabel(3_600))
    }

    @Test fun remainingTimeRoundsDownAndNeverHidesAPastDueMessage() {
        val cases = mapOf(-5_000L to "<1m", 0L to "<1m", 59_999L to "<1m", 60_000L to "1m", 299_999L to "4m", 3_599_999L to "59m",
            3_600_000L to "1h", 86_399_999L to "23h", 86_400_000L to "1d", 30L * 86_400_000 to "30d")
        cases.forEach { (millis, label) -> assertEquals("$millis", label, Durations.remaining(millis)) }
    }

    @Test fun customAcceptsWholeNumbersFromOneMinuteToThreeHundredSixtyFiveDays() {
        val m = Durations.CustomUnit.Minutes; val h = Durations.CustomUnit.Hours; val d = Durations.CustomUnit.Days
        assertEquals(60L, Durations.custom("1", m)); assertEquals(300L, Durations.custom(" 5 ", m))
        assertEquals(31_536_000L, Durations.custom("525600", m)); assertNull(Durations.custom("525601", m))
        assertEquals(31_536_000L, Durations.custom("8760", h)); assertNull(Durations.custom("8761", h))
        assertEquals(31_536_000L, Durations.custom("365", d)); assertNull(Durations.custom("366", d))
        for (bad in listOf("", " ", "0", "-1", "+1", "1.5", "1e3", "１", "999999999", "9999999999")) assertNull(bad, Durations.custom(bad, d))
        assertTrue(Durations.valid(60) && Durations.valid(31_536_000) && !Durations.valid(59) && !Durations.valid(31_536_001) && !Durations.valid(0))
        assertEquals("3" to d, Durations.customParts(259_200)); assertEquals("2" to h, Durations.customParts(7_200))
        assertEquals("90" to m, Durations.customParts(5_400)); assertEquals("" to m, Durations.customParts(0))
        assertEquals("Choose between 1 minute and 365 days.", Durations.RANGE_PROBLEM)
    }

    @Test fun confirmationStatesTheExactScopeAndCount() {
        val start = "Messages in “Work” older than 1 day will be deleted from all devices, including favorites and tagged messages. "
        assertEquals(start + "No messages are older yet.", cleanupWarning("Work", RetentionReview(86_400, 0)))
        assertEquals(start + "1 message is already older and will be deleted within a few seconds.", cleanupWarning("Work", RetentionReview(86_400, 1)))
        assertEquals(start + "12 messages are already older and will be deleted within a few seconds.", cleanupWarning("Work", RetentionReview(86_400, 12)))
    }


    @Test fun expiryIsOptionalAndNeverSilentlyClamped() {
        val plain = JSONObject(String(FerryJson.textBody("hello")))
        assertFalse(plain.has("expires_in"))
        val expiring = JSONObject(String(FerryJson.textBody("hello", 300)))
        assertEquals(300L, expiring.getLong("expires_in"))
        assertThrows(IllegalArgumentException::class.java) { FerryJson.textBody("hello", 59) }
        assertEquals(300L, DisplayOptions.decode(DisplayOptions(defaultExpiry = 300).encode()).defaultExpiry)
        assertEquals(0L, DisplayOptions.decode("""{"defaultExpiry":"300"}""").defaultExpiry)
    }

    @Test fun retentionWritesCompareTheValueThatWasReviewed() {
        val body = JSONObject(String(RetentionJson.body(300, 3600)))
        assertEquals(setOf("seconds", "expected_seconds"), body.keys().asSequence().toSet())
        assertEquals(300L, body.getLong("seconds"))
        assertEquals(3600L, body.getLong("expected_seconds"))
        assertThrows(FerryProtocolException::class.java) { RetentionJson.decode("""{"retention_seconds":300,"affected":-1}""".toByteArray(), true) }
    }
}
