import Foundation

/// The server-wide maximum file size as every app shows and edits it; Web and Android follow the same rules.
/// Units are binary and labelled like the app's other sizes: 1 KB = 1024 B.
nonisolated enum FileLimitFormat {
    nonisolated enum Unit: String, CaseIterable, Identifiable, Sendable {
        case bytes = "B", kilobytes = "KB", megabytes = "MB", gigabytes = "GB"
        var id: String { rawValue }
        var factor: Int64 {
            switch self {
            case .bytes: 1
            case .kilobytes: 1 << 10
            case .megabytes: 1 << 20
            case .gigabytes: 1 << 30
            }
        }
    }

    static let rangeMessage = "Enter a size from 1 B to \(formatLimit(FerryFileLimit.maxBytes))."

    /// A value the setting accepts: 1 B to the generated bound.
    static func valid(_ bytes: Int64) -> Bool { (1...FerryFileLimit.maxBytes).contains(bytes) }

    /// The largest unit holding at least 1, rounded half away from zero to two decimals, trailing zeros
    /// dropped, always with a "." decimal point: 1500 is "1.46 KB", 536870912 is "512 MB".
    static func formatLimit(_ bytes: Int64) -> String {
        let unit = Unit.allCases.last(where: { bytes >= $0.factor }) ?? .bytes
        let value = (Double(bytes) / Double(unit.factor) * 100).rounded() / 100
        var text = String(format: "%.2f", locale: Locale(identifier: "en_US_POSIX"), value)
        while text.hasSuffix("0") { text.removeLast() }
        if text.hasSuffix(".") { text.removeLast() }
        return text + " " + unit.rawValue
    }

    /// The field's number and unit: the largest unit that divides `bytes` exactly, else bytes.
    /// 536870912 is "512" MB, 1610612736 is "1536" MB, 1500 is "1500" B.
    static func editable(_ bytes: Int64) -> (text: String, unit: Unit) {
        let unit = Unit.allCases.last(where: { bytes % $0.factor == 0 }) ?? .bytes
        return (String(bytes / unit.factor), unit)
    }

    /// The field's bytes: ASCII digits with an optional decimal part, times the unit, rounded. nil outside
    /// 1 B to the bound, and for anything else ("", "-1", "1e3", "1,5").
    static func parse(_ text: String, unit: Unit) -> Int64? {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.wholeMatch(of: /[0-9]+(\.[0-9]+)?/) != nil, let value = Double(trimmed) else { return nil }
        let bytes = (value * Double(unit.factor)).rounded()
        guard bytes.isFinite, bytes >= 1, bytes <= Double(FerryFileLimit.maxBytes) else { return nil }
        return Int64(bytes)
    }

    /// The logarithmic slider over 1 B to the bound: `fraction` 0 is 1 B and 1 is the bound. Each position
    /// lands on a whole number of the largest unit not above it.
    static func bytes(at fraction: Double) -> Int64 {
        let raw = pow(Double(FerryFileLimit.maxBytes), min(1, max(0, fraction)))
        let unit = Unit.allCases.last(where: { Double($0.factor) <= raw }) ?? .bytes
        let bytes = Int64((raw / Double(unit.factor)).rounded()) * unit.factor
        return min(FerryFileLimit.maxBytes, max(1, bytes))
    }

    /// The slider position of `bytes`, the inverse of `bytes(at:)` for the values it lands on.
    static func fraction(for bytes: Int64) -> Double {
        log(Double(min(FerryFileLimit.maxBytes, max(1, bytes)))) / log(Double(FerryFileLimit.maxBytes))
    }
}
