import Foundation
import SwiftUI

nonisolated enum DevicePresence: Equatable, Sendable {
    case unrecorded
    case seen(ago: TimeInterval)
}

/// A joined identity and, in the Devices list, its last contact. Only the ID is ever placed in a URL, so it is
/// strictly validated.
nonisolated struct ConnectedDevice: Decodable, Equatable, Identifiable, Sendable {
    let id: String
    let name: String
    /// Display only. A kind this app does not know keeps the row, with a generic symbol.
    let kind: String
    let createdAt: String
    /// The server's `last_seen_at`, if any.
    let lastSeenAt: String?
    /// The device's shared display name (its user's profile name); nil without one.
    let displayName: String?
    var presence: DevicePresence?

    private enum CodingKeys: String, CodingKey { case id, name, kind, createdAt = "created_at", lastSeenAt = "last_seen_at",
                                                displayName = "display_name" }

    init(from decoder: Decoder) throws {
        let keys = try decoder.container(keyedBy: CodingKeys.self)
        id = try keys.decode(String.self, forKey: .id)
        name = try keys.decode(String.self, forKey: .name)
        kind = try keys.decodeIfPresent(String.self, forKey: .kind) ?? "device"
        createdAt = try keys.decode(String.self, forKey: .createdAt)
        lastSeenAt = try keys.decodeIfPresent(String.self, forKey: .lastSeenAt)
        // Display only: a malformed name is absent, never a broken list.
        displayName = ProfileIdentity.displayName(try? keys.decodeIfPresent(String.self, forKey: .displayName))
        presence = nil
        guard ProfileIdentity.validID(id) else {
            throw DecodingError.dataCorruptedError(forKey: .id, in: keys, debugDescription: "Invalid device ID")
        }
    }

    /// "Name · device name" when the device shares a name, as on the Web; else the device name.
    var title: String { displayName.map { "\($0) · \(name)" } ?? name }

    /// The same symbols as a message's sender kind.
    var symbol: String {
        switch kind {
        case "iphone": "iphone"
        case "ipad": "ipad"
        case "android": "candybarphone"
        case "mac": "laptopcomputer"
        case "windows": "pc"
        case "browser": "globe"
        default: "questionmark.square"
        }
    }

    /// The join date in the reader's calendar, or the server's text when it cannot be read.
    var joined: String {
        guard let date = try? Date(createdAt.replacing(/\.\d+/, with: ""), strategy: .iso8601) else { return createdAt }
        return date.formatted(date: .abbreviated, time: .omitted)
    }
}

nonisolated enum DeviceJSON {
    static func list(_ data: Data) throws -> [ConnectedDevice] {
        struct List: Decodable {
            let devices: [ConnectedDevice]
            let serverTime: String?
            private enum CodingKeys: String, CodingKey { case devices, serverTime = "server_time" }
        }
        guard let list = try? JSONDecoder().decode(List.self, from: data),
              Set(list.devices.map(\.id)).count == list.devices.count else { throw TransferIssue("Invalid device list.") }
        guard let reported = list.serverTime else { return list.devices }
        guard let now = instant(reported) else { throw TransferIssue("Invalid device list.") }
        return try list.devices.map { row in
            var device = row
            if let text = row.lastSeenAt {
                guard let seen = instant(text) else { throw TransferIssue("Invalid device list.") }
                device.presence = .seen(ago: max(0, now.timeIntervalSince(seen)))
            } else { device.presence = .unrecorded }
            return device
        }
    }

    /// The server's RFC 3339 times, which carry up to nine fractional digits.
    static func instant(_ text: String) -> Date? {
        var fraction = 0.0
        if let match = text.firstMatch(of: /\.(\d+)/) { fraction = Double("0." + String(match.1)) ?? 0 }
        guard let date = try? Date(text.replacing(/\.\d+/, with: ""), strategy: .iso8601) else { return nil }
        return date.addingTimeInterval(fraction)
    }

    static func lastSeenText(_ interval: TimeInterval) -> String {
        let seconds = interval.isFinite ? Int(max(0, interval)) : 0
        if seconds < 5 { return "just now" }
        let days = seconds / 86_400
        let count: Int, unit: String
        if days >= 365 { (count, unit) = (days / 365, "year") }
        else if days >= 30 { (count, unit) = (min(11, days / 30), "month") }
        else if days >= 1 { (count, unit) = (days, "day") }
        else if seconds >= 3_600 { (count, unit) = (seconds / 3_600, "hour") }
        else if seconds >= 60 { (count, unit) = (seconds / 60, "minute") }
        else { (count, unit) = (seconds, "second") }
        return "\(count) \(unit)\(count == 1 ? "" : "s") ago"
    }

    static func presenceText(_ presence: DevicePresence?, elapsed: TimeInterval) -> String? {
        switch presence {
        case nil: return nil
        case .unrecorded?: return "Not seen since the server update"
        case .seen(let ago)?: return "Last seen \(lastSeenText(ago + max(0, elapsed)))"
        }
    }
}

/// The joined-device list needed to show server-reported last contact. Revocation remains a separate feature.
struct DevicesView: View {
    let model: AppModel
    @Environment(\.scenePhase) private var scenePhase
    @State private var rows: [ConnectedDevice]?
    @State private var errorText: String?
    @State private var loading = false
    @State private var listedAt = Date()
    private var session: UUID? { scenePhase == .active && !model.localLock.locked ? model.sessionID : nil }

    var body: some View {
        List {
            if let rows {
                ForEach(rows) { row in
                    HStack(alignment: .top, spacing: 12) {
                        Image(systemName: row.symbol).frame(width: 24)
                        VStack(alignment: .leading, spacing: 4) {
                            Text(row.title).font(.headline)
                            if row.id == model.currentDevice?.id { Text("This device").font(.caption).foregroundStyle(.tint) }
                            Text("Joined \(row.joined)").font(.caption).foregroundStyle(.secondary)
                            if row.id != model.currentDevice?.id {
                                SwiftUI.TimelineView(.periodic(from: .now, by: 1)) { context in
                                    if let presence = DeviceJSON.presenceText(row.presence, elapsed: context.date.timeIntervalSince(listedAt)) {
                                        Text(presence).font(.caption).foregroundStyle(.secondary)
                                    }
                                }
                            }
                        }
                    }.padding(.vertical, 4)
                }
            } else if loading { ProgressView("Reading devices…") }
            if let errorText { Text(errorText).foregroundStyle(.red) }
            Section {
                Button("Refresh") { Task { if let session { await refresh(session) } } }.disabled(loading || session == nil)
            } footer: { Text("Last seen is the last contact recorded by the server. It does not guarantee that a device is online.") }
        }
        .navigationTitle("Devices")
        .task(id: session) {
            guard let session else { return }
            while !Task.isCancelled {
                await refresh(session)
                do { try await Task.sleep(for: .seconds(10)) } catch { return }
            }
        }
        .refreshable { if let session { await refresh(session) } }
        .onChange(of: model.sessionID) { rows = nil; errorText = nil }
    }

    private func refresh(_ requestedSession: UUID) async {
        guard !loading else { return }
        loading = true
        defer { loading = false }
        do {
            let next = try await model.connectedDevices()
            guard requestedSession == model.sessionID, !Task.isCancelled else { return }
            rows = next; listedAt = Date(); errorText = nil
        } catch {
            guard requestedSession == model.sessionID, !Task.isCancelled else { return }
            errorText = "Could not refresh devices: \(error.localizedDescription)"
        }
    }
}
