import Foundation

/// Durations shared by message expiry and timeline auto-cleanup. The wire carries whole seconds,
/// 60 … 31 536 000 (1 minute – 365 days); every list offers the same presets in the same order.
nonisolated enum MessageExpiry {
    static let range = 60...31_536_000
    /// `5 minutes` · `1 hour` · `1 day` · `1 week`, between the off choice and `Custom…`.
    static let presets = [300, 3_600, 86_400, 604_800]
    static let off = "Don't expire"
    static let rangeMessage = "Choose between 1 minute and 365 days."

    nonisolated enum Unit: String, CaseIterable, Identifiable, Sendable {
        case minutes, hours, days
        var id: Self { self }
        var seconds: Int {
            switch self {
            case .minutes: 60
            case .hours: 3_600
            case .days: 86_400
            }
        }
        var title: String {
            switch self {
            case .minutes: "Minutes"
            case .hours: "Hours"
            case .days: "Days"
            }
        }
    }

    /// nil is the off choice.
    static func valid(_ seconds: Int?) -> Bool { seconds.map { range.contains($0) } ?? true }
    static func isCustom(_ seconds: Int?) -> Bool { seconds.map { !presets.contains($0) } ?? false }

    /// The stored local default: 0, or anything out of range, is `Don't expire`.
    static func stored(_ raw: Int) -> Int? { range.contains(raw) ? raw : nil }

    /// `5 minutes`, `1 hour`, `3 days`, `2 weeks`: the largest unit that divides the value exactly.
    static func label(_ seconds: Int?, off: String = MessageExpiry.off) -> String {
        guard let seconds else { return off }
        func count(_ n: Int, _ unit: String) -> String { n == 1 ? "1 \(unit)" : "\(n) \(unit)s" }
        if seconds % 604_800 == 0 { return count(seconds / 604_800, "week") }
        if seconds % 86_400 == 0 { return count(seconds / 86_400, "day") }
        if seconds % 3_600 == 0 { return count(seconds / 3_600, "hour") }
        return count(seconds / 60, "minute")
    }

    /// A setting, compactly: `5m`, `1h`, `3d`, `2w`. Weeks only for whole weeks, days from 1 day, hours from
    /// 1 hour, minutes below. A value the larger unit cannot show exactly (36 hours) uses the next smaller
    /// exact unit (`36h`), so a setting is never shown as a different duration.
    static func compact(_ seconds: Int) -> String {
        if seconds >= 86_400 && seconds % 604_800 == 0 { return "\(seconds / 604_800)w" }
        if seconds >= 86_400 && seconds % 86_400 == 0 { return "\(seconds / 86_400)d" }
        if seconds >= 3_600 && seconds % 3_600 == 0 { return "\(seconds / 3_600)h" }
        return "\(seconds / 60)m"
    }

    /// Time left until `expiresAt`, rounded down: `<1m`, `4m`, `23h`, `6d`. A due message keeps `<1m`
    /// until the server's recall removes it.
    static func remaining(until expiresAt: Date, now: Date) -> String {
        let left = expiresAt.timeIntervalSince(now)
        if left < 60 { return "<1m" }
        if left < 3_600 { return "\(Int(left / 60))m" }
        if left < 86_400 { return "\(Int(left / 3_600))h" }
        return "\(Int(min(left, 1e12) / 86_400))d"
    }

    /// Custom…: a whole, unsigned number of minutes, hours or days; nil outside 1 minute … 365 days.
    static func custom(_ amount: String, _ unit: Unit) -> Int? {
        let text = amount.trimmingCharacters(in: .whitespaces)
        guard !text.isEmpty, text.count <= 9, text.allSatisfy({ $0.isASCII && $0.isNumber }), let n = Int(text) else { return nil }
        let seconds = n * unit.seconds
        return range.contains(seconds) ? seconds : nil
    }

    /// The Custom… prefill: the largest of days, hours or minutes that shows the value exactly; empty minutes when off.
    static func split(_ seconds: Int?) -> (amount: String, unit: Unit) {
        guard let seconds, seconds > 0 else { return ("", .minutes) }
        if seconds % 86_400 == 0 { return (String(seconds / 86_400), .days) }
        if seconds % 3_600 == 0 { return (String(seconds / 3_600), .hours) }
        return (String(seconds / 60), .minutes)
    }

    /// A text send with an optional whole-second expiry.
    static func textBody(_ text: String, expiresIn: Int?, replyTo: String? = nil, replyGroup: Bool = false) throws -> Data {
        var body: [String: Any] = ["text": text]
        guard !replyGroup || replyTo != nil else { throw TransferIssue("Choose a message to reply to.") }
        if let replyTo {
            guard TimelineJSON.hex(replyTo) else { throw TransferIssue("The original message is unavailable.") }
            body["reply_to"] = replyTo
        }
        if replyGroup { body["reply_to_group"] = true }
        if let expiresIn { body["expires_in"] = try checked(expiresIn) }
        return try JSONSerialization.data(withJSONObject: body)
    }

    static func header(_ seconds: Int) throws -> String { String(try checked(seconds)) }

    private static func checked(_ seconds: Int) throws -> Int {
        guard range.contains(seconds) else { throw TransferIssue(rangeMessage) }
        return seconds
    }

    /// `expires_at` (RFC 3339). Display only: a malformed value shows no timer and never fails the row.
    static func instant(_ raw: String?) -> Date? {
        guard let raw else { return nil }
        return try? Date(raw.replacing(/\.\d+/, with: ""), strategy: .iso8601)
    }

    /// A server that predates expiring messages stores the message without one. Said once; never resent.
    static let ignored = "This Ferry server did not apply the expiry, so the last message was sent without one. "
        + "Update the server to send expiring messages."
}
