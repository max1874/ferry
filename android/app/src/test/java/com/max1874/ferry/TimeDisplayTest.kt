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

    @Test fun upgradingWithoutAnOverrideKeepsTheOperatingSystemZone() {
        val previous = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Auckland"))
            val restored = DisplayOptions.decode("""{"theme":"Dark"}""")
            assertFalse(restored.customTimeZone)
            assertEquals("Pacific/Auckland", FerryTimeZones.effective(restored).id)
            assertEquals("23:05", formatTime("2026-11-28T10:05:00Z"))
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Kathmandu"))
            assertEquals("Asia/Kathmandu", FerryTimeZones.effective(restored).id)
            assertEquals("15:50", formatTime("2026-11-28T10:05:00Z"))
        } finally { TimeZone.setDefault(previous) }
    }

    @Test fun followingAndroidUsesEvenAnOsZoneOutsideThePickerCatalogue() {
        val system = ZoneId.of("GMT+05:30")
        assertFalse(system.id in FerryTimeZones.available)
        assertEquals(system, FerryTimeZones.effective(DisplayOptions(), system))
        assertEquals("05:30", formatTime("2026-01-01T00:00:00Z", FerryTimeZones.effective(DisplayOptions(), system)))
    }

    @Test fun overrideSurvivesEncodingAndTurningItOffUsesTheCurrentOsZone() {
        val local = DisplayOptions(customTimeZone = true, deviceTimeZone = "Asia/Kathmandu")
        val restored = DisplayOptions.decode(local.encode())
        assertEquals(local, restored)
        assertEquals("Asia/Kathmandu", FerryTimeZones.effective(restored, ZoneId.of("America/Sao_Paulo")).id)
        assertEquals("Europe/Paris", FerryTimeZones.effective(restored.copy(customTimeZone = false), ZoneId.of("Europe/Paris")).id)
        assertEquals("Asia/Kathmandu", restored.copy(customTimeZone = false).deviceTimeZone)
        assertFalse(DisplayOptions.decode("{}").customTimeZone)
        assertFalse(DisplayOptions.decode("""{"customTimeZone":true,"deviceTimeZone":"+04:00"}""").customTimeZone)
    }

    @Test fun anUnchosenOverrideIsNotCapturedByUnrelatedPreferenceSaves() {
        val restored = DisplayOptions.decode(DisplayOptions(theme = ThemeChoice.Dark).encode())
        assertFalse(restored.customTimeZone)
        assertEquals("", restored.deviceTimeZone)
    }

    @Test fun aNewerIanaPreferenceIsPreservedWithAnExplicitSystemFallback() {
        val restored = DisplayOptions.decode("""{"customTimeZone":true,"deviceTimeZone":"Future/New_City"}""")
        assertTrue(restored.customTimeZone)
        assertEquals("Future/New_City", restored.deviceTimeZone)
        assertEquals(restored, DisplayOptions.decode(restored.encode()))
        val system = ZoneId.of("Pacific/Auckland")
        assertEquals(system, FerryTimeZones.effective(restored, system))
        assertEquals(system, FerryTimeZones.effective(restored.copy(customTimeZone = false), system))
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
        assertEquals(ZoneId.of("US/Eastern"), FerryTimeZones.zone("US/Eastern"))
    }

    @Test fun aSavedSupportedAliasStaysSelectableOutsideTheCatalogueAndSearchResults() {
        val catalogue = listOf("UTC", "Asia/Tokyo")
        val saved = DisplayOptions.decode("""{"customTimeZone":true,"deviceTimeZone":"US/Eastern"}""")
        assertEquals(ZoneId.of("US/Eastern"), FerryTimeZones.effective(saved))
        assertEquals(listOf("US/Eastern", "UTC", "Asia/Tokyo"),
            FerryTimeZones.choices(saved.deviceTimeZone, "", catalogue))
        assertEquals(listOf("US/Eastern", "Asia/Tokyo"),
            FerryTimeZones.choices(saved.deviceTimeZone, "Tokyo", catalogue))
        assertEquals(listOf("Asia/Tokyo"), FerryTimeZones.choices("Asia/Tokyo", "Tokyo", catalogue))
        assertEquals(listOf("Asia/Tokyo"), FerryTimeZones.choices("Future/New_City", "Tokyo", catalogue))
    }

    @Test fun savedIdsRejectMalformedValuesButCanRepresentANewerIanaCatalogue() {
        for (id in listOf("Local", "GMT+03:00", "UTC+03:00", "", "../UTC", "Europe//Paris", "Europe/../Paris", "/UTC", "Europe/París"))
            assertFalse(id, FerryTimeZones.validId(id))
        for (id in listOf("UTC", "Etc/UTC", "America/Sao_Paulo", "Future/New_City"))
            assertTrue(id, FerryTimeZones.validId(id))
    }
}
