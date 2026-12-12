package com.max1874.ferry

import java.time.ZoneId
import java.util.TimeZone
import org.junit.Assert.*
import org.junit.Test

class TimeDisplayTest {
    @Test fun clockUsesZoneRulesAcrossBothDstTransitions() {
        val zone = ZoneId.of("America/New_York")
        assertEquals("01:59", formatTime("2026-03-08T06:59:00Z", zone))
        assertEquals("03:00", formatTime("2026-03-08T07:00:00Z", zone))
        assertEquals("01:59", formatTime("2026-11-01T05:59:00Z", zone))
        assertEquals("01:00", formatTime("2026-11-01T06:00:00Z", zone))
    }

    @Test fun datesRollOverInTheDisplayZoneIncludingQuarterHourOffsets() {
        val utc = ZoneId.of("UTC")
        val newYork = ZoneId.of("America/New_York")
        assertEquals(formatDisplayDate("2025-12-31T12:00:00Z", utc),
            formatDisplayDate("2026-01-01T00:30:00Z", newYork))
        assertEquals("23:30", formatTime("2026-01-01T04:30:00Z", newYork))
        assertEquals("00:15", formatTime("2026-01-01T18:30:00Z", ZoneId.of("Asia/Kathmandu")))
        assertEquals(formatDisplayDate("2026-01-02T12:00:00Z", utc),
            formatDisplayDate("2026-01-01T18:30:00Z", ZoneId.of("Asia/Kathmandu")))
        assertEquals("", formatDisplayDateTime("not a date", utc))
    }

    @Test fun utcFallbackDoesNotDependOnTheAndroidOperatingSystemZone() {
        val previous = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Auckland"))
            assertEquals("10:05", formatTime("2026-11-28T10:05:00Z"))
            assertEquals("UTC", FerryTimeZones.effective("UTC", DisplayOptions()).id)
            assertEquals(java.time.ZoneOffset.UTC, FerryTimeZones.effective("Future/Unknown", DisplayOptions()))
        } finally { TimeZone.setDefault(previous) }
    }

    @Test fun overrideSurvivesEncodingAndTurningItOffUsesTheLatestServerDefault() {
        val local = DisplayOptions(customTimeZone = true, deviceTimeZone = "Asia/Kathmandu")
        val restored = DisplayOptions.decode(local.encode())
        assertEquals(local, restored)
        assertEquals("Asia/Kathmandu", FerryTimeZones.effective("America/Sao_Paulo", restored).id)
        assertEquals("Europe/Paris", FerryTimeZones.effective("Europe/Paris", restored.copy(customTimeZone = false)).id)
        assertEquals("Asia/Kathmandu", restored.copy(customTimeZone = false).deviceTimeZone)
        assertFalse(DisplayOptions.decode("{}").customTimeZone)
        val invalid = DisplayOptions.decode("""{"customTimeZone":true,"deviceTimeZone":"+04:00"}""")
        assertFalse(invalid.customTimeZone)
    }

    @Test fun aNewerIanaPreferenceIsPreservedWithAnExplicitUtcFallback() {
        val restored = DisplayOptions.decode("""{"customTimeZone":true,"deviceTimeZone":"Future/New_City"}""")
        assertTrue(restored.customTimeZone)
        assertEquals("Future/New_City", restored.deviceTimeZone)
        assertEquals(restored, DisplayOptions.decode(restored.encode()))
        assertEquals(java.time.ZoneOffset.UTC, FerryTimeZones.effective("Asia/Tokyo", restored))
        assertEquals("Asia/Tokyo", FerryTimeZones.effective("Asia/Tokyo", restored.copy(customTimeZone = false)).id)
    }

    @Test fun catalogueIncludesInternationalZonesAndSearchAcceptsWordsAndAccents() {
        assertTrue(FerryTimeZones.supported("UTC"))
        assertTrue(FerryTimeZones.supported("Asia/Kathmandu"))
        assertTrue(FerryTimeZones.supported("America/Sao_Paulo"))
        assertFalse(FerryTimeZones.supported("+03:00"))
        assertFalse(FerryTimeZones.supported("Local"))
        assertFalse(FerryTimeZones.available.any { it.startsWith("SystemV/") })
        assertEquals(listOf("America/Sao_Paulo"), FerryTimeZones.matching(FerryTimeZones.available, "São Paulo"))
        assertTrue("Asia/Kathmandu" in FerryTimeZones.matching(FerryTimeZones.available, "Asia Kathmandu"))
    }

    @Test fun remoteIdsRejectMalformedValuesButCanRepresentANewerIanaCatalogue() {
        for (id in listOf("Local", "GMT+03:00", "UTC+03:00", "", "../UTC", "Europe//Paris", "Europe/../Paris", "/UTC", "Europe/París"))
            assertFalse(id, TimeZoneSetting.validId(id))
        for (id in listOf("UTC", "Etc/UTC", "America/Sao_Paulo", "Future/New_City"))
            assertTrue(id, TimeZoneSetting.validId(id))
        assertNull(TimeZoneSetting.decode("{}".toByteArray(), optional = true))
        for (raw in listOf("{}", """{"time_zone":null}""", """{"time_zone":12}""", """{"time_zone":"Local"}"""))
            assertTrue(runCatching { TimeZoneSetting.decode(raw.toByteArray()) }.exceptionOrNull() is FerryProtocolException)
    }
}
