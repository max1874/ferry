import XCTest
import SwiftUI
@testable import Ferry

@MainActor final class TimeDisplayTests: XCTestCase {
    private let locale = Locale(identifier: "en_US_POSIX")

    func testIANAChoicesUseDSTNamesAndRejectAbbreviationsOrPaths() {
        for id in ["UTC", "America/New_York", "America/Sao_Paulo", "Asia/Tokyo", "Europe/London"] {
            XCTAssertTrue(TimeDisplay.identifiers.contains(id), id)
            XCTAssertNotNil(TimeDisplay.zone(id))
        }
        XCTAssertTrue(TimeDisplay.identifiers.allSatisfy { $0 == "UTC" || $0.contains("/") })
        XCTAssertEqual(Set(TimeDisplay.identifiers).count, TimeDisplay.identifiers.count)
        for invalid in ["", "EST", "PST", "GMT+3", "Local", "../UTC", "/etc/localtime", "America//New_York", "Asia/Tokyo\n"] {
            XCTAssertFalse(TimeDisplay.validIdentifier(invalid), invalid)
            XCTAssertNil(TimeDisplay.zone(invalid), invalid)
        }
        XCTAssertEqual(TimeDisplay.zone("Asia/Kathmandu")?.secondsFromGMT(for: Date(timeIntervalSince1970: 1_800_000_000)), 20_700)
    }

    func testNewAndUpgradedInstallationsFollowTheSystemWithoutChangingPreferences() throws {
        let suite = "TimeDisplayTests." + UUID().uuidString, defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }
        let enabled = AppStorage(wrappedValue: false, TimeDisplay.customKey, store: defaults)
        let selected = AppStorage(wrappedValue: "", TimeDisplay.deviceKey, store: defaults)
        XCTAssertFalse(enabled.wrappedValue)
        XCTAssertEqual(selected.wrappedValue, "")
        XCTAssertEqual(TimeDisplay.effective(custom: false, device: selected.wrappedValue), TimeZone.current)
        for identifier in ["America/Sao_Paulo", "Asia/Tokyo", "Asia/Kathmandu"] {
            let system = try XCTUnwrap(TimeDisplay.zone(identifier))
            for saved in ["", "UTC", "Future/City"] {
                XCTAssertEqual(TimeDisplay.effective(custom: false, device: saved, system: system), system)
            }
        }
        XCTAssertFalse(enabled.wrappedValue, "Merely displaying a time never enables an override.")
        XCTAssertEqual(selected.wrappedValue, "")
    }

    func testDeviceOverridePersistsAndTurningItOffImmediatelyFollowsTheSystem() throws {
        let suite = "TimeDisplayTests." + UUID().uuidString, defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }
        let enabled = AppStorage(wrappedValue: false, TimeDisplay.customKey, store: defaults)
        let selected = AppStorage(wrappedValue: "", TimeDisplay.deviceKey, store: defaults)
        let tokyo = try XCTUnwrap(TimeDisplay.zone("Asia/Tokyo"))
        XCTAssertFalse(enabled.wrappedValue)
        XCTAssertEqual(TimeDisplay.effective(custom: enabled.wrappedValue, device: selected.wrappedValue, system: tokyo), tokyo)

        selected.wrappedValue = "America/Sao_Paulo"
        enabled.wrappedValue = true
        let reopenedEnabled = AppStorage(wrappedValue: false, TimeDisplay.customKey, store: defaults)
        let reopenedZone = AppStorage(wrappedValue: "", TimeDisplay.deviceKey, store: defaults)
        XCTAssertTrue(reopenedEnabled.wrappedValue)
        XCTAssertEqual(reopenedZone.wrappedValue, "America/Sao_Paulo")
        XCTAssertEqual(TimeDisplay.effective(custom: reopenedEnabled.wrappedValue, device: reopenedZone.wrappedValue, system: tokyo).identifier, "America/Sao_Paulo")
        enabled.wrappedValue = false
        XCTAssertEqual(TimeDisplay.effective(custom: enabled.wrappedValue, device: selected.wrappedValue, system: tokyo), tokyo)
        XCTAssertEqual(selected.wrappedValue, "America/Sao_Paulo", "Disabling the override keeps the previous device choice.")
    }

    func testSystemChangesAffectAutomaticDisplayWhileTheOverrideKeepsItsIANAChoice() throws {
        let raw = "2026-12-12T00:15:00Z"
        let saoPaulo = try XCTUnwrap(TimeDisplay.zone("America/Sao_Paulo"))
        let tokyo = try XCTUnwrap(TimeDisplay.zone("Asia/Tokyo"))
        let automaticBefore = TimeDisplay.effective(custom: false, device: "UTC", system: saoPaulo)
        let automaticAfter = TimeDisplay.effective(custom: false, device: "UTC", system: tokyo)
        XCTAssertTrue(TimeDisplay.text(raw, in: automaticBefore, locale: locale).contains("Dec 11"))
        XCTAssertTrue(TimeDisplay.text(raw, in: automaticAfter, locale: locale).contains("Dec 12"))
        for system in [saoPaulo, tokyo] {
            let fixed = TimeDisplay.effective(custom: true, device: "America/New_York", system: system)
            XCTAssertEqual(fixed.identifier, "America/New_York")
            XCTAssertTrue(TimeDisplay.text(raw, in: fixed, locale: locale).contains("Dec 11"))
        }
    }

    func testMidnightAndDeviceDatesUseTheChosenZoneWithoutChangingTheInstant() throws {
        let raw = "2026-12-12T00:15:00.125Z"
        let instant = try XCTUnwrap(DeviceJSON.instant(raw))
        let saoPaulo = try XCTUnwrap(TimeDisplay.zone("America/Sao_Paulo"))
        let tokyo = try XCTUnwrap(TimeDisplay.zone("Asia/Tokyo"))
        XCTAssertTrue(TimeDisplay.text(raw, in: saoPaulo, locale: locale).contains("Dec 11"))
        XCTAssertTrue(TimeDisplay.text(raw, in: tokyo, locale: locale).contains("Dec 12"))
        XCTAssertTrue(TimeDisplay.text(instant, in: saoPaulo, locale: locale, date: .omitted).contains("9:15"))
        let device = ConnectedDevice(id: String(repeating: "a", count: 32), name: "Phone", kind: "iphone", createdAt: raw)
        XCTAssertTrue(device.joined(in: saoPaulo, locale: locale).contains("Dec 11"))
        XCTAssertTrue(device.joined(in: tokyo, locale: locale).contains("Dec 12"))
        XCTAssertEqual(DeviceJSON.instant(raw), instant)
        XCTAssertEqual(device.createdAt, raw, "Display preferences never rewrite wire/export timestamps.")
        XCTAssertEqual(instant.timeIntervalSince1970.truncatingRemainder(dividingBy: 1), 0.125, accuracy: 0.000_01)
    }

    func testDSTGapAndOverlapAreResolvedPerInstantNotByTheCurrentOffset() throws {
        let zone = try XCTUnwrap(TimeDisplay.zone("America/New_York"))
        let beforeGap = try XCTUnwrap(DeviceJSON.instant("2026-03-08T06:59:00Z"))
        let afterGap = try XCTUnwrap(DeviceJSON.instant("2026-03-08T07:00:00Z"))
        XCTAssertTrue(TimeDisplay.text(beforeGap, in: zone, locale: locale, date: .omitted).contains("1:59"))
        XCTAssertTrue(TimeDisplay.text(afterGap, in: zone, locale: locale, date: .omitted).contains("3:00"))
        XCTAssertEqual(afterGap.timeIntervalSince(beforeGap), 60)
        XCTAssertEqual(MessageExpiry.remaining(until: afterGap, now: beforeGap), "1m", "Changing the display zone cannot change expiry.")

        let first = try XCTUnwrap(DeviceJSON.instant("2026-11-01T05:30:00Z"))
        let second = try XCTUnwrap(DeviceJSON.instant("2026-11-01T06:30:00Z"))
        XCTAssertEqual(TimeDisplay.text(first, in: zone, locale: locale, date: .omitted),
                       TimeDisplay.text(second, in: zone, locale: locale, date: .omitted))
        XCTAssertEqual(zone.secondsFromGMT(for: first), -14_400)
        XCTAssertEqual(zone.secondsFromGMT(for: second), -18_000)
        XCTAssertEqual(second.timeIntervalSince(first), 3_600)
    }

    func testUnsupportedSavedChoiceIsRetainedWhileDisplayFallsBackToTheSystem() throws {
        let suite = "TimeDisplayTests." + UUID().uuidString, defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }
        defaults.set(true, forKey: TimeDisplay.customKey)
        defaults.set("Future/City", forKey: TimeDisplay.deviceKey)
        let enabled = AppStorage(wrappedValue: false, TimeDisplay.customKey, store: defaults)
        let selected = AppStorage(wrappedValue: "", TimeDisplay.deviceKey, store: defaults)
        for identifier in ["America/Sao_Paulo", "Asia/Tokyo"] {
            let system = try XCTUnwrap(TimeDisplay.zone(identifier))
            XCTAssertEqual(TimeDisplay.effective(custom: enabled.wrappedValue, device: selected.wrappedValue, system: system), system)
            XCTAssertEqual(selected.wrappedValue, "Future/City")
            XCTAssertTrue(enabled.wrappedValue)
        }
        for invalid in ["", "EST", "../UTC"] {
            let system = try XCTUnwrap(TimeDisplay.zone("Asia/Tokyo"))
            XCTAssertEqual(TimeDisplay.effective(custom: true, device: invalid, system: system), system)
        }
    }

    func testFollowingTheSystemPreservesFixedOffsetZonesToo() throws {
        let system = try XCTUnwrap(TimeZone(secondsFromGMT: 20_700))
        XCTAssertEqual(TimeDisplay.effective(custom: false, device: "UTC", system: system), system)
        XCTAssertEqual(TimeDisplay.effective(custom: true, device: "Future/City", system: system), system)
        XCTAssertEqual(TimeDisplay.effective(custom: true, device: "UTC", system: system), TimeDisplay.utc)
    }

    func testSupportedAliasesRetainTheirRulesAndMalformedInstantsStayUnchanged() throws {
        let alias = try XCTUnwrap(TimeDisplay.zone("US/Eastern"))
        let canonical = try XCTUnwrap(TimeDisplay.zone("America/New_York"))
        for raw in ["2026-01-01T12:00:00Z", "2026-07-01T12:00:00Z"] {
            let date = try XCTUnwrap(DeviceJSON.instant(raw))
            XCTAssertEqual(alias.secondsFromGMT(for: date), canonical.secondsFromGMT(for: date))
            XCTAssertEqual(TimeDisplay.text(raw, in: alias, locale: locale), TimeDisplay.text(raw, in: canonical, locale: locale))
        }
        XCTAssertEqual(TimeDisplay.text("not a timestamp", in: alias, locale: locale), "not a timestamp")
    }
}
