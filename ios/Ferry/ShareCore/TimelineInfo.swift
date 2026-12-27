import Foundation

/// A catalog row. Default is recognized by ID; protected timelines cannot be renamed or removed.
nonisolated struct TimelineInfo: Decodable, Equatable, Identifiable, Hashable, Sendable {
    let id: String
    let name: String
    var protected = false
    /// Server-wide auto-cleanup age in seconds; nil when off.
    var retentionSeconds: Int?

    static let defaultTimeline = TimelineInfo(id: ServerEndpoint.defaultTimeline, name: "Default")
    var isDefault: Bool { id == ServerEndpoint.defaultTimeline }

    init(id: String, name: String, protected: Bool = false, retentionSeconds: Int? = nil) {
        self.id = id; self.name = name; self.protected = protected; self.retentionSeconds = retentionSeconds
    }

    private enum CodingKeys: String, CodingKey { case id, name, protected, retentionSeconds = "retention_seconds" }
    init(from decoder: Decoder) throws {
        let keys = try decoder.container(keyedBy: CodingKeys.self)
        id = try keys.decode(String.self, forKey: .id)
        name = try keys.decode(String.self, forKey: .name)
        // Present only as `true`, and never on Default.
        let marker = try keys.decodeIfPresent(Bool.self, forKey: .protected)
        // Present only when set, and then in range.
        let retention = try keys.decodeIfPresent(Int.self, forKey: .retentionSeconds)
        guard ServerEndpoint.validTimelineID(id), !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              marker != false, !(id == ServerEndpoint.defaultTimeline && marker != nil), MessageExpiry.valid(retention) else {
            throw DecodingError.dataCorruptedError(forKey: .id, in: keys, debugDescription: "Invalid timeline")
        }
        protected = marker == true
        retentionSeconds = retention
    }
}

nonisolated enum TimelineJSON {
    static let maxGroupFiles = 200

    static func hex(_ value: String) -> Bool { value.wholeMatch(of: /[0-9a-f]{32}/) != nil }

    static func catalog(_ data: Data) throws -> [TimelineInfo] {
        struct Catalog: Decodable { let timelines: [TimelineInfo] }
        guard let list = try? JSONDecoder().decode(Catalog.self, from: data).timelines,
              list.first?.isDefault == true, Set(list.map(\.id)).count == list.count, list.count <= 64 else {
            throw FerryClientError.invalidResponse
        }
        return list
    }
}
