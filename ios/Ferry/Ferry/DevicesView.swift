import Foundation
import CoreImage
import CoreImage.CIFilterBuiltins
import SwiftUI
import UIKit

/// A device's last contact, as the server measured it when it built the list.
nonisolated enum DevicePresence: Equatable, Sendable {
    /// Not seen since the server started recording contacts.
    case unrecorded
    /// This many seconds before the server's `server_time`, so this device's clock doesn't matter.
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
    /// Nil when the server doesn't report presence (an older server). Set by `DeviceJSON.list`.
    var presence: DevicePresence?

    private enum CodingKeys: String, CodingKey { case id, name, kind, createdAt = "created_at", lastSeenAt = "last_seen_at",
                                                displayName = "display_name" }

    init(id: String, name: String, kind: String, createdAt: String, lastSeenAt: String? = nil, presence: DevicePresence? = nil,
         displayName: String? = nil) {
        self.id = id; self.name = name; self.kind = kind; self.createdAt = createdAt
        self.lastSeenAt = lastSeenAt; self.presence = presence; self.displayName = ProfileIdentity.displayName(displayName)
    }

    init(from decoder: Decoder) throws {
        let keys = try decoder.container(keyedBy: CodingKeys.self)
        id = try keys.decode(String.self, forKey: .id)
        name = try keys.decode(String.self, forKey: .name)
        kind = try keys.decode(String.self, forKey: .kind)
        createdAt = try keys.decode(String.self, forKey: .createdAt)
        lastSeenAt = try keys.decodeIfPresent(String.self, forKey: .lastSeenAt)
        // Display only: a malformed name is absent, never a broken list.
        displayName = ProfileIdentity.displayName(try? keys.decodeIfPresent(String.self, forKey: .displayName))
        presence = nil
        guard TimelineJSON.hex(id) else {
            throw DecodingError.dataCorruptedError(forKey: .id, in: keys, debugDescription: "Invalid device ID")
        }
    }

    /// The stable device name stays first; the optional profile name follows it.
    var title: String { displayName.map { "\(name) · \($0)" } ?? name }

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

    var kindLabel: String {
        switch kind {
        case "iphone": "iPhone"
        case "ipad": "iPad"
        case "android": "Android"
        case "mac": "Mac"
        case "windows": "Windows"
        case "browser": "Browser"
        default: "Device"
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
        // An older server sends neither server_time nor last_seen_at: no presence at all.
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

    /// Seconds, minutes, hours, days, months (30 days) or years (365 days); under five seconds is "just now",
    /// since an open device polls every couple of seconds. The same wording as the Web and Android apps.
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

    /// Nil when the server doesn't report presence; `elapsed` is the time since the list arrived.
    static func presenceText(_ presence: DevicePresence?, elapsed: TimeInterval) -> String? {
        switch presence {
        case nil: return nil
        case .unrecorded?: return "Not seen since the server update"
        case .seen(let ago)?: return "Last seen \(lastSeenText(ago + max(0, elapsed)))"
        }
    }

    /// Only another device: revoking this one would end the session, and the server refuses it.
    static func revocable(_ device: ConnectedDevice, current: String?) -> Bool {
        guard let current else { return false }
        return device.id != current
    }

    /// The Web page's rule: an address only this device can reach cannot join another device.
    static func isLocalOnly(_ origin: String) -> Bool {
        guard let raw = URLComponents(string: origin)?.host else { return false }
        let host = raw.trimmingCharacters(in: CharacterSet(charactersIn: "[]")).lowercased()
        return host == "localhost" || host.hasSuffix(".localhost") || host.hasPrefix("127.") || host == "0.0.0.0"
            || host == "::1" || host == "::" || host.hasPrefix("::ffff:7f") || host.hasPrefix("::ffff:127.")
    }
}

/// The open Devices screen. `rows` is nil until the first list arrives; `confirm` is a revoke awaiting consent.
nonisolated struct DevicesPanel: Equatable, Sendable {
    let address: String
    var rows: [ConnectedDevice]?
    /// When `rows` arrived; last-seen ages grow from it.
    var listedAt: Date?
    /// The last periodic read failed; `rows` may be out of date.
    var refreshError: String?
    var loading = false
    var revoking: String?
    var confirm: ConnectedDevice?
    var error: String?
    var busy: Bool { loading || revoking != nil }
}

/// A QR code of the server origin, generated on this device. It never holds a token or a password.
nonisolated enum ConnectQR {
    static func image(for origin: String) -> UIImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(origin.utf8)
        filter.correctionLevel = "M"
        guard let output = filter.outputImage else { return nil }
        let scaled = output.transformed(by: CGAffineTransform(scaleX: 8, y: 8))
        guard let image = CIContext().createCGImage(scaled, from: scaled.extent) else { return nil }
        return UIImage(cgImage: image)
    }
}

/// The Web Devices page: the address other devices open, and the joined devices with Revoke for the others.
struct DevicesView: View {
    let model: AppModel
    @Environment(\.scenePhase) private var scenePhase
    @State private var copyNote: String?
    @State private var qr: UIImage?

    private var revoking: Bool { model.devices?.revoking != nil }
    // Buttons change the model's state themselves; this binding never cancels what it did not see.
    private var confirming: Binding<Bool> { Binding(get: { model.devices?.confirm != nil }, set: { _ in }) }

    var body: some View {
        NavigationStack {
            Form {
                if let panel = model.devices {
                    connect(panel.address)
                    connected(panel)
                }
            }
            .navigationTitle("Devices")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Close") { model.closeDevices() }.disabled(revoking) }
            }
        }
        .interactiveDismissDisabled(revoking)
        .alert(Text(verbatim: "Revoke “\(model.devices?.confirm?.name ?? "")”?"), isPresented: confirming, presenting: model.devices?.confirm) { _ in
            Button("Revoke device", role: .destructive) { model.confirmRevoke() }
            Button("Cancel", role: .cancel) { model.cancelRevoke() }
        } message: { _ in
            Text("It will be disconnected from this server and must join again to use Ferry. API tokens it issued will stop working.")
        }
        .onChange(of: model.devices?.address, initial: true) { _, address in
            copyNote = nil
            qr = address.flatMap { DeviceJSON.isLocalOnly($0) ? nil : ConnectQR.image(for: $0) }
        }
        // Every return to the screen reads the list again, and while it is shown, every ten seconds, so a device
        // in use doesn't look idle. AppModel skips the read in the background or behind the lock.
        .onChange(of: scenePhase) { _, phase in if phase == .active { model.refreshDevices() } }
        .task {
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(10))
                if !Task.isCancelled { model.refreshDevices(quiet: true) }
            }
        }
    }

    @ViewBuilder private func connect(_ address: String) -> some View {
        Section {
            Text("Open this address in a browser on your phone or another computer. That device must be on the same private network; no app is needed.")
            Text(verbatim: address).font(.body.monospaced()).textSelection(.enabled)
                .accessibilityLabel("Ferry server address").accessibilityValue(Text(verbatim: address))
            HStack {
                // The only place this screen writes the pasteboard, and only on this tap.
                Button("Copy", systemImage: "doc.on.doc") {
                    UIPasteboard.general.string = address
                    copyNote = "Address copied."
                }
                Spacer()
                ShareLink(item: address) { Label("Share", systemImage: "square.and.arrow.up") }
            }.buttonStyle(.borderless)
            if let copyNote { Text(copyNote).font(.footnote).foregroundStyle(.secondary) }
            if DeviceJSON.isLocalOnly(address) {
                Text("This app uses an address only this device can reach. Connect to Ferry through the server's LAN IP, such as http://192.168.1.20:42817, then connect other devices from there.")
                    .font(.footnote)
            } else if let qr {
                Image(uiImage: qr).interpolation(.none).resizable().scaledToFit()
                    .frame(maxWidth: 220).padding(12).background(Color.white, in: .rect(cornerRadius: 12))
                    .frame(maxWidth: .infinity)
                    .accessibilityLabel(Text(verbatim: "QR code for \(address)"))
            } else {
                Text("The QR code could not be created. Type or copy the address on the other device instead.").font(.footnote)
            }
        } header: { Text("Connect another device") }
    }

    @ViewBuilder private func connected(_ panel: DevicesPanel) -> some View {
        Section {
            if panel.rows == nil && panel.loading { ProgressView("Loading devices…") }
            ForEach(panel.rows ?? []) { device in row(device, panel: panel) }
            if let error = panel.error ?? panel.refreshError { Text(error).foregroundStyle(.red).accessibilityAddTraits(.updatesFrequently) }
            Button("Refresh list") { model.refreshDevices() }.disabled(panel.busy)
        } header: { Text("Connected devices") }
    }

    private func row(_ device: ConnectedDevice, panel: DevicesPanel) -> some View {
        let mine = device.id == model.currentDevice?.id
        return HStack(spacing: 12) {
            Image(systemName: device.symbol).frame(width: 28).foregroundStyle(.secondary)
                .accessibilityLabel(Text(verbatim: device.kindLabel))
            VStack(alignment: .leading, spacing: 2) {
                Text("\(Text(verbatim: device.name).bold())\(Text(verbatim: device.displayName.map { " · \($0)" } ?? ""))").lineLimit(2)
                // Ticks every second between lists.
                SwiftUI.TimelineView(.periodic(from: .now, by: 1)) { context in
                    let presence = DeviceJSON.presenceText(device.presence, elapsed: context.date.timeIntervalSince(panel.listedAt ?? context.date))
                    Text(verbatim: mine ? "This device" : "Connected \(device.joined)" + (presence.map { " · \($0)" } ?? ""))
                        .font(.footnote).foregroundStyle(.secondary)
                }
            }
            Spacer(minLength: 8)
            if DeviceJSON.revocable(device, current: model.currentDevice?.id) {
                Button(panel.revoking == device.id ? "Revoking…" : "Revoke", role: .destructive) { model.requestRevoke(device) }
                    .buttonStyle(.borderless).disabled(panel.busy)
                    .accessibilityLabel(Text(verbatim: "Revoke \(device.name)"))
            }
        }
        .accessibilityElement(children: .contain)
    }
}
