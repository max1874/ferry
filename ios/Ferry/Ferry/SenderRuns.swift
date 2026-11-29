import Observation
import SwiftUI
import UIKit

/// Chat timeline only, as on Web: consecutive blocks from one sender form a run, and the run's first block
/// shows the sender's photo and name outside the bubble. Search, Favorites and filter results never use it.
enum SenderRuns {
    /// The Agent by its name, a joined device by its ID, an older row by its name and kind.
    static func key(_ message: MessagePayload) -> String {
        if message.agent { return "agent\n" + message.senderName }
        if let device = message.senderID { return "device\n" + device }
        return "name\n" + message.senderName + "\n" + (message.senderKind ?? "")
    }

    /// The IDs of the blocks that start a run. Recomputed from the list, so appends, pages, recalls and regrouping agree.
    static func starts(_ blocks: [TimelineBlock]) -> Set<String> {
        var result = Set<String>(), previous: String?
        for block in blocks {
            guard let first = block.members.first else { continue }
            let key = key(first)
            if key != previous { result.insert(block.id) }
            previous = key
        }
        return result
    }

    static func name(_ message: MessagePayload) -> String { message.senderName.isEmpty ? "Unknown device" : message.senderName }

    /// A shared display name as the wire carries it: trimmed, nil when absent or blank.
    nonisolated static func sharedName(_ value: String?) -> String? {
        guard let trimmed = value?.trimmingCharacters(in: .whitespacesAndNewlines), !trimmed.isEmpty else { return nil }
        return trimmed
    }

    /// The reconcile decision for this installation's profile name: nil when the server already matches, else
    /// `.some(name)` to set it or `.some(nil)` to remove it.
    nonisolated static func nameUpdate(local alias: String, remote: String?) -> String?? {
        let local = sharedName(alias)
        return local == sharedName(remote) ? nil : .some(local)
    }

    /// The fallback circle's letter.
    static func initial(_ name: String) -> String {
        name.trimmingCharacters(in: .whitespacesAndNewlines).first.map { String($0).uppercased() } ?? "?"
    }

    /// `device:revision`, the cache key of one photo version.
    static func photoKey(device: String, revision: String) -> String { device + ":" + revision }
}

/// Sender photos of the open chat, cached by revision. The model owns the requests; a reset (lock, new session,
/// another timeline) cancels them and drops every image.
@MainActor @Observable final class SenderPhotos {
    private(set) var images: [String: UIImage] = [:]
    private(set) var failed = Set<String>()
    /// Device ID -> newest revision read ("" = none). Every read carries the sender's current revision.
    private(set) var latest: [String: String] = [:]
    /// Device ID -> newest shared display name read ("" = none), like `latest`.
    private(set) var names: [String: String] = [:]
    @ObservationIgnored private var tasks: [String: (ticket: UUID, task: Task<Void, Never>)] = [:]

    func note(_ message: MessagePayload) {
        guard !message.agent, let device = message.senderID else { return }
        let revision = message.senderPhoto ?? ""
        if latest[device] != revision { latest[device] = revision }
        let name = message.senderDisplayName ?? ""
        if names[device] != name { names[device] = name }
    }

    func setOwn(device: String, revision: String) {
        if latest[device] != revision { latest[device] = revision }
    }

    func setOwn(device: String, name: String?) {
        let name = name ?? ""
        if names[device] != name { names[device] = name }
    }

    /// The name a run start shows: the sender's shared name when it has one, else the device name.
    func name(for message: MessagePayload) -> String {
        guard !message.agent, let device = message.senderID else { return SenderRuns.name(message) }
        let shared = names[device] ?? message.senderDisplayName ?? ""
        return shared.isEmpty ? SenderRuns.name(message) : shared
    }

    /// The revision a run start shows for this sender; nil without a shared photo.
    func revision(for message: MessagePayload) -> String? {
        guard !message.agent, let device = message.senderID else { return nil }
        let revision = latest[device] ?? message.senderPhoto ?? ""
        return revision.isEmpty ? nil : revision
    }

    func needsLoad(_ key: String) -> Bool { images[key] == nil && !failed.contains(key) && tasks[key] == nil }

    func begin(_ key: String, ticket: UUID, task: Task<Void, Never>) { tasks[key] = (ticket, task) }

    /// Only the request that is still current for `key` may settle it. `failed`: revoked, removed or unreachable,
    /// so the fallback stays; an interrupted request settles nothing and may be asked again.
    func finish(_ key: String, ticket: UUID, image: UIImage?, failed refused: Bool) {
        guard tasks[key]?.ticket == ticket else { return }
        tasks[key] = nil
        if let image { images[key] = image } else if refused { failed.insert(key) }
    }

    /// Release photos no run start shows any more.
    func retain(_ keys: Set<String>) {
        for (key, entry) in tasks where !keys.contains(key) { entry.task.cancel(); tasks[key] = nil }
        for key in images.keys where !keys.contains(key) { images[key] = nil }
        failed = failed.intersection(keys)
    }

    func reset() {
        tasks.values.forEach { $0.task.cancel() }
        tasks = [:]; images = [:]; failed = []; latest = [:]; names = [:]
    }
}

/// The run start's photo (or fallback) and name. Hidden from assistive technology: the metadata line names the sender.
struct SenderMark: View {
    let model: AppModel
    let message: MessagePayload
    let active: Bool

    static let avatar: CGFloat = 28
    /// The column the photo occupies beside every bubble of a sender row.
    static let gutter: CGFloat = avatar + 8

    private var mine: Bool { message.isCurrentDevice }
    private var revision: String? { model.senderPhotos.revision(for: message) }
    private var key: String? {
        guard let revision, let device = message.senderID else { return nil }
        return SenderRuns.photoKey(device: device, revision: revision)
    }

    var body: some View {
        let name = model.senderPhotos.name(for: message)
        HStack(spacing: 8) {
            if mine { Spacer(minLength: 0); label(name); avatar(name) } else { avatar(name); label(name); Spacer(minLength: 0) }
        }
        .accessibilityHidden(true)
        .task(id: active ? key : nil) {
            guard active, let key, let device = message.senderID, let revision else { return }
            model.requestSenderPhoto(device: device, revision: revision, key: key)
        }
    }

    private func label(_ name: String) -> some View {
        Text(verbatim: name).font(.caption.weight(.semibold)).foregroundStyle(.secondary).lineLimit(1)
    }

    private func avatar(_ name: String) -> some View {
        let image = key.flatMap { model.senderPhotos.images[$0] }
        return Circle().fill(.quaternary).frame(width: Self.avatar, height: Self.avatar)
            .overlay {
                if let image { Image(uiImage: image).resizable().scaledToFill() }
                else if message.agent {
                    RobotGlyph().stroke(style: StrokeStyle(lineWidth: 1.5, lineCap: .round, lineJoin: .round))
                        .frame(width: 16, height: 16).foregroundStyle(.secondary)
                }
                else { Text(verbatim: SenderRuns.initial(name)).font(.system(size: 13, weight: .semibold)).foregroundStyle(.secondary) }
            }
            .clipShape(Circle())
    }
}

/// The Agent's photo, as on the Web: an outline robot head (rounded square, two eyes, antenna) for a stroke in the
/// current foreground style. Drawn here rather than named, so it never depends on a symbol's availability.
nonisolated struct RobotGlyph: Shape {
    func path(in rect: CGRect) -> Path {
        let side = min(rect.width, rect.height)
        let origin = CGPoint(x: rect.midX - side / 2, y: rect.midY - side / 2)
        func point(_ x: CGFloat, _ y: CGFloat) -> CGPoint { CGPoint(x: origin.x + x * side, y: origin.y + y * side) }
        func circle(_ x: CGFloat, _ y: CGFloat, _ radius: CGFloat) -> CGRect {
            CGRect(x: origin.x + (x - radius) * side, y: origin.y + (y - radius) * side, width: 2 * radius * side, height: 2 * radius * side)
        }
        var path = Path()
        // Head.
        path.addRoundedRect(in: CGRect(x: origin.x + 0.12 * side, y: origin.y + 0.32 * side, width: 0.76 * side, height: 0.6 * side),
                            cornerSize: CGSize(width: 0.16 * side, height: 0.16 * side))
        // Antenna: a stalk and its tip.
        path.move(to: point(0.5, 0.32)); path.addLine(to: point(0.5, 0.15))
        path.addEllipse(in: circle(0.5, 0.09, 0.06))
        // Eyes.
        path.addEllipse(in: circle(0.36, 0.58, 0.05))
        path.addEllipse(in: circle(0.64, 0.58, 0.05))
        return path
    }
}
