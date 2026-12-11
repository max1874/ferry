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
        return "name\n" + message.senderName + "\n" + message.senderKind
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

/// The run start's shared photo opens independently; its label duplicates message metadata.
struct SenderMark: View {
    let model: AppModel
    let message: MessagePayload
    let active: Bool
    @State private var showingPhoto = false

    static let avatar: CGFloat = 28
    /// The column the photo occupies beside every bubble of a sender row.
    static let gutter: CGFloat = avatar + 8

    private var mine: Bool { message.isCurrentDevice }
    private var revision: String? { message.senderPhoto }
    private var key: String? {
        guard let revision, let device = message.senderID else { return nil }
        return SenderRuns.photoKey(device: device, revision: revision)
    }

    var body: some View {
        let name = message.agent ? SenderRuns.name(message) : ProfileIdentity.displayName(message.senderDisplayName) ?? SenderRuns.name(message)
        HStack(spacing: 8) {
            if mine { Spacer(minLength: 0); label(name); avatar(name) } else { avatar(name); label(name); Spacer(minLength: 0) }
        }
        .fullScreenCover(isPresented: $showingPhoto) {
            if let image = model.senderPhoto(for: message) {
                ProfilePhotoViewer(image: image, name: name) { showingPhoto = false }
            } else {
                Color.clear.onAppear { showingPhoto = false }
            }
        }
        .onChange(of: key) { _, _ in showingPhoto = false }
        .onChange(of: active) { _, value in if !value { showingPhoto = false } }
        .onChange(of: model.localLock.locked) { _, value in if value { showingPhoto = false } }
        .task(id: active ? key : nil) {
            guard active, let key, let device = message.senderID, let revision else { return }
            await model.loadSenderPhoto(for: message)
        }
    }

    private func label(_ name: String) -> some View {
        Text(verbatim: name).font(.caption.weight(.semibold)).foregroundStyle(.secondary).lineLimit(1).accessibilityHidden(true)
    }

    @ViewBuilder private func avatar(_ name: String) -> some View {
        if let image = model.senderPhoto(for: message) {
            Button { showingPhoto = true } label: { avatarImage(name, image: image) }
                .buttonStyle(.plain).accessibilityLabel(Text(verbatim: "View profile photo of " + name))
                .disabled(!active || model.localLock.locked)
        } else {
            avatarImage(name, image: nil).accessibilityHidden(true)
        }
    }

    private func avatarImage(_ name: String, image: UIImage?) -> some View {
        Circle().fill(.quaternary).frame(width: Self.avatar, height: Self.avatar)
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
