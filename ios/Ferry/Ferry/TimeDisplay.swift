import Foundation
import Observation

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

    /// Go accepts UTC or IANA names containing "/". A newer server may know a name this OS does not.
    /// Keep that confirmed name for CAS and explain the display fallback instead of changing its value.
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

    static func effective(server: String?, custom: Bool, device: String) -> TimeZone {
        zone(custom ? device : server ?? "UTC") ?? utc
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

extension FerryServicing {
    func timeZone(endpoint: ServerEndpoint, token: String) async throws -> String {
        throw FerryAPIError(status: 404, code: "", message: ServerTimeZoneState.unavailableMessage)
    }
    func setTimeZone(endpoint: ServerEndpoint, token: String, identifier: String, expected: String) async throws -> String {
        throw FerryAPIError(status: 404, code: "", message: ServerTimeZoneState.unavailableMessage)
    }
}

extension FerryClient {
    func timeZone(endpoint: ServerEndpoint, token: String) async throws -> String {
        let request = SmallJSON.request(endpoint.route(path: "/api/v1/settings/time-zone"), method: "GET", token: token)
        let data = try await SmallJSON.exchange(request, session: session, expecting: 200)
        return try timeZoneReceipt(data)
    }

    func setTimeZone(endpoint: ServerEndpoint, token: String, identifier: String, expected: String) async throws -> String {
        guard TimeDisplay.zone(identifier) != nil, TimeDisplay.validIdentifier(expected) else {
            throw TransferIssue("Choose a time zone from the list.")
        }
        let body = try JSONEncoder().encode(["time_zone": identifier, "expected_time_zone": expected])
        let request = SmallJSON.request(endpoint.route(path: "/api/v1/settings/time-zone"), method: "PUT", token: token, body: body)
        let data = try await SmallJSON.exchange(request, session: session, expecting: 200)
        let value = try timeZoneReceipt(data)
        guard value == identifier else { throw ClientError.invalidResponse }
        return value
    }

    private func timeZoneReceipt(_ data: Data) throws -> String {
        struct Receipt: Decodable { let time_zone: String }
        let value = try JSONDecoder().decode(Receipt.self, from: data).time_zone
        guard TimeDisplay.validIdentifier(value) else { throw ClientError.invalidResponse }
        return value
    }
}

/// A single read lane for Session, polling and Settings. Views own their draft and reviewed CAS value;
/// this store owns only confirmed display state. Late reads cannot undo a save or cross a session.
@MainActor @Observable final class ServerTimeZoneState {
    enum Availability: Equatable { case unknown, supported, unavailable }
    static let unavailableMessage = "Update the Ferry server to set a default timezone. UTC is used when following the server default."
    private(set) var identifier: String?
    private(set) var availability = Availability.unknown
    private(set) var issue: String?
    private(set) var reading = false
    private(set) var writing = false
    @ObservationIgnored private var scope = UUID()
    @ObservationIgnored private var ticket = UUID()
    @ObservationIgnored private var readTask: Task<String, Error>?
    @ObservationIgnored private var writeTask: Task<String, Error>?
    @ObservationIgnored private var writeID: UUID?
    @ObservationIgnored private var nextRead: ContinuousClock.Instant?

    var displayIdentifier: String { identifier ?? "UTC" }

    var notice: String? {
        if availability == .unavailable { return Self.unavailableMessage }
        if let issue { return issue }
        if let identifier, TimeDisplay.zone(identifier) == nil {
            return "This device does not recognize \(identifier). UTC is used when following the server default. Update iOS or choose a device time zone."
        }
        if identifier == nil { return "The server default is not confirmed yet. UTC is used when following the server default." }
        return nil
    }

    private func invalidateReads() {
        ticket = UUID()
        readTask?.cancel(); readTask = nil; reading = false
    }

    /// Backgrounding or locking keeps the last confirmed display value, but retires every callback.
    func pause() {
        scope = UUID()
        invalidateReads()
        writeTask?.cancel(); writeTask = nil; writeID = nil; writing = false
        nextRead = nil
    }

    func reset() {
        pause()
        identifier = nil; availability = .unknown; issue = nil
    }

    /// A Session read is another participant in the same ordering, never newer than a pending write.
    func beginSessionRead() -> UUID? {
        guard !writing else { return nil }
        invalidateReads()
        return ticket
    }

    func acceptSession(_ value: String?, ticket expected: UUID?) {
        guard let expected, expected == ticket, !writing else { return }
        invalidateReads()
        if let value {
            if TimeDisplay.validIdentifier(value) { confirm(value) }
            else { noteFailure(FerryClient.ClientError.invalidResponse) }
        } else { unavailable() }
        // Also check the settings route after connection/resume, then use the existing 15 s cadence.
        nextRead = nil
    }

    /// The existing message poll calls this without awaiting it; optional settings never delay messages.
    @discardableResult
    func refreshIfDue(force: Bool = false, now: ContinuousClock.Instant = .now,
                      read: @escaping @MainActor () async throws -> String) -> Task<String, Error>? {
        guard readTask == nil, writeTask == nil, force || (nextRead.map({ now >= $0 }) ?? true) else { return nil }
        return startRead(read)
    }

    /// Opening/reviewing Settings shares this lane. A submitted PUT settles before a new GET begins.
    func read(_ work: @escaping @MainActor () async throws -> String) async throws -> String {
        try Task.checkCancellation()
        let owner = scope
        if let pending = writeTask {
            _ = await pending.result
            guard owner == scope else { throw CancellationError() }
            try Task.checkCancellation()
        }
        return try await startRead(work).value
    }

    private func startRead(_ work: @escaping @MainActor () async throws -> String) -> Task<String, Error> {
        invalidateReads()
        let current = ticket, owner = scope
        reading = true
        nextRead = ContinuousClock.now.advanced(by: .seconds(15))
        let task = Task {
            defer {
                if current == ticket, owner == scope {
                    readTask = nil; reading = false
                    nextRead = ContinuousClock.now.advanced(by: .seconds(15))
                }
            }
            do {
                let value = try await work()
                guard owner == scope, current == ticket, !Task.isCancelled else { throw CancellationError() }
                guard TimeDisplay.validIdentifier(value) else { throw FerryClient.ClientError.invalidResponse }
                confirm(value)
                return value
            } catch {
                guard owner == scope, current == ticket, !Task.isCancelled else { throw CancellationError() }
                if !AppModel.cancelled(error) { noteFailure(error) }
                throw error
            }
        }
        readTask = task
        return task
    }

    /// One explicit CAS write. Cancellation or an uncertain response never replays it.
    func save(_ identifier: String, expected: String,
              write: @escaping @MainActor () async throws -> String) async throws -> String {
        try Task.checkCancellation()
        guard writeTask == nil else { throw TransferIssue("Wait for the timezone change to finish.") }
        guard TimeDisplay.zone(identifier) != nil, TimeDisplay.validIdentifier(expected) else {
            throw TransferIssue("Choose a time zone from the list and review the server default.")
        }
        invalidateReads()
        let owner = scope, id = UUID()
        writeID = id; writing = true; issue = nil
        let task = Task {
            defer {
                if owner == scope, writeID == id {
                    writeTask = nil; writeID = nil; writing = false; nextRead = nil
                }
            }
            do {
                let value = try await write()
                guard owner == scope, writeID == id, !Task.isCancelled else { throw CancellationError() }
                guard value == identifier else { throw FerryClient.ClientError.invalidResponse }
                // Retire reads both before the request and after its acknowledgement.
                invalidateReads()
                confirm(value)
                return value
            } catch {
                guard owner == scope, writeID == id, !Task.isCancelled else { throw CancellationError() }
                if !AppModel.cancelled(error) { noteFailure(error) }
                throw error
            }
        }
        writeTask = task
        return try await task.value
    }

    private func confirm(_ value: String) {
        if identifier != value { identifier = value }
        availability = .supported; issue = nil
    }

    private func unavailable() {
        identifier = nil; availability = .unavailable; issue = nil
    }

    private func noteFailure(_ error: Error) {
        if let api = error as? FerryAPIError, api.status == 404 || api.status == 405 {
            unavailable()
        } else {
            issue = identifier == nil
                ? "Could not confirm the server default. UTC is used when following the server default."
                : "Could not refresh the server default. The last confirmed setting is kept for devices following it."
        }
    }
}
