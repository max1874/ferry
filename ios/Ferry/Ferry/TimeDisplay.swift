import Foundation

/// Presentation only. Instants, expiry calculations and archive bytes never pass through this policy.
nonisolated enum TimeDisplay {
    static let utc = TimeZone(secondsFromGMT: 0)!
    static let customKey = "ferry.display.customTimeZone"
    static let deviceKey = "ferry.display.deviceTimeZone"
    static let explanation = "Times are saved in UTC. These options only change how times are shown."

    /// Keep IANA identifiers, not the current UTC offset, so historical and future DST rules still apply.
    static let identifiers = ["UTC"] + Set(TimeZone.knownTimeZoneIdentifiers.filter {
        validIdentifier($0) && $0 != "UTC"
    }).sorted()

    static var initialDeviceIdentifier: String {
        let id = TimeZone.current.identifier
        return zone(id) == nil ? "UTC" : id
    }

    /// Keep named IANA choices independent of the OS catalog, which can change across updates.
    static func validIdentifier(_ value: String) -> Bool {
        if value == "UTC" { return true }
        guard value.utf8.count <= 255, value.contains("/"),
              value.unicodeScalars.allSatisfy({
                  (65...90).contains($0.value) || (97...122).contains($0.value) ||
                  (48...57).contains($0.value) || "_+-./".unicodeScalars.contains($0)
              }) else { return false }
        return value.split(separator: "/", omittingEmptySubsequences: false)
            .allSatisfy { !$0.isEmpty && $0 != "." && $0 != ".." }
    }

    static func zone(_ identifier: String) -> TimeZone? {
        guard validIdentifier(identifier) else { return nil }
        return identifier == "UTC" ? utc : TimeZone(identifier: identifier)
    }

    static func effective(custom: Bool, device: String, system: TimeZone = .current) -> TimeZone {
        custom ? zone(device) ?? system : system
    }

    static func label(_ identifier: String) -> String { identifier.replacingOccurrences(of: "_", with: " ") }

    static func text(_ instant: Date, in zone: TimeZone, locale: Locale,
                     date: Date.FormatStyle.DateStyle = .abbreviated,
                     time: Date.FormatStyle.TimeStyle = .shortened) -> String {
        instant.formatted(Date.FormatStyle(date: date, time: time, locale: locale, timeZone: zone))
    }

    static func text(_ raw: String, in zone: TimeZone, locale: Locale,
                     date: Date.FormatStyle.DateStyle = .abbreviated,
                     time: Date.FormatStyle.TimeStyle = .shortened) -> String {
        guard let instant = DeviceJSON.instant(raw) else { return raw }
        return text(instant, in: zone, locale: locale, date: date, time: time)
    }
}
