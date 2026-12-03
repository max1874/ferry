import Foundation

nonisolated struct ServerStorage: Decodable, Equatable, Sendable {
    let availableBytes: Int64
    let totalBytes: Int64

    private enum CodingKeys: String, CodingKey { case availableBytes = "available_bytes", totalBytes = "total_bytes" }

    init(from decoder: Decoder) throws {
        let keys = try decoder.container(keyedBy: CodingKeys.self)
        availableBytes = try keys.decode(Int64.self, forKey: .availableBytes)
        totalBytes = try keys.decode(Int64.self, forKey: .totalBytes)
        guard totalBytes > 0, (0...totalBytes).contains(availableBytes) else {
            throw DecodingError.dataCorruptedError(forKey: .availableBytes, in: keys, debugDescription: "Invalid volume capacity")
        }
    }

    var used: Double { Double(totalBytes - availableBytes) / Double(totalBytes) }
    var percentUsed: Int { Int((used * 100).rounded()) }
}

nonisolated enum StorageIndicatorStyle: String { case ring, line, segments }

nonisolated struct StorageRGB: Equatable, Sendable {
    let red, green, blue: Int
    init(_ red: Int, _ green: Int, _ blue: Int) { self.red = red; self.green = green; self.blue = blue }

    private static let stops: [(Double, Self)] = [
        (50, .init(33, 119, 222)), (60, .init(166, 104, 196)), (68, .init(220, 168, 54)),
        (74, .init(224, 174, 36)), (80, .init(223, 170, 17)), (95, .init(220, 64, 81))
    ]

    static func signal(percent: Double) -> Self {
        var (low, a) = stops[0]
        guard percent > low else { return a }
        for (high, b) in stops.dropFirst() {
            if percent <= high {
                let t = (percent - low) / (high - low)
                func mix(_ x: Int, _ y: Int) -> Int { Int((Double(x) + Double(y - x) * t).rounded()) }
                return Self(mix(a.red, b.red), mix(a.green, b.green), mix(a.blue, b.blue))
            }
            (low, a) = (high, b)
        }
        return a
    }
}
