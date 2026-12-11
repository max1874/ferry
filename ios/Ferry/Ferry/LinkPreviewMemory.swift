import Foundation
import Observation
import UIKit

// Scroll/recreation is not a retry signal. Keep recent outcomes in memory only;
// a cancelled read, unlike a completed miss, may resume on a later appearance.
@MainActor @Observable final class PreviewParts<Value> {
    private var entries: [String: Value?] = [:]
    subscript(token: String) -> Value? { entries[token] ?? nil }

    func resolve(_ token: String, fetch: @MainActor () async throws -> Value) async {
        guard entries[token] == nil, !Task.isCancelled else { return }
        do {
            let value = try await fetch()
            try Task.checkCancellation()
            entries[token] = .some(value)
        } catch is CancellationError {
            return
        } catch {
            if !Task.isCancelled { entries[token] = .some(nil) }
        }
    }
}

@MainActor final class MessageLinkPreviews {
    let metadata = PreviewParts<LinkPreviewContent>()
    let thumbnails = PreviewParts<UIImage>()
}

@MainActor final class LinkPreviewMemory {
    private var recent: [(id: String, revision: Int64, row: MessageLinkPreviews)] = []
    // Rows rebuild on any unrelated model change (an image, a star, a poll, a keystroke). Linkifying is a
    // pure function of the text and the two display settings, so reuse it instead of re-running the URL
    // regexes and AttributedString building in every row body. Bounded, and dropped with the session.
    private nonisolated struct LinkedKey: Hashable, Sendable {
        let text: String; let previews: Bool; let videos: Bool; let dismissed: [String]
        var byteCount: Int { text.utf8.count + dismissed.reduce(0) { $0 + $1.utf8.count } }
    }
    private var linkedTexts: [LinkedKey: LinkedMessageText] = [:]
    private var linkedOrder: [LinkedKey] = []
    private var linkedBytes = 0
    static let linkedLimit = (count: 128, bytes: 1 << 20)

    func linked(_ text: String, previews: Bool, videos: Bool, dismissed: [String] = []) -> LinkedMessageText {
        let key = LinkedKey(text: text, previews: previews, videos: videos, dismissed: dismissed.sorted())
        if let hit = linkedTexts[key] { return hit }
        let value = LinkedMessageText(text, previews: previews, videos: videos, dismissed: Set(dismissed))
        linkedTexts[key] = value; linkedOrder.append(key); linkedBytes += key.byteCount
        while linkedOrder.count > 1, linkedOrder.count > Self.linkedLimit.count || linkedBytes > Self.linkedLimit.bytes {
            let oldest = linkedOrder.removeFirst()
            linkedTexts[oldest] = nil; linkedBytes -= oldest.byteCount
        }
        return value
    }

    var linkedCount: Int { linkedOrder.count }

    func row(for message: MessagePayload) -> MessageLinkPreviews {
        if let i = recent.firstIndex(where: { $0.id == message.id && $0.revision == message.editSequence }) {
            let hit = recent.remove(at: i); recent.append(hit)
            return hit.row
        }
        forget(message.id)
        let row = MessageLinkPreviews()
        recent.append((message.id, message.editSequence, row))
        if recent.count > 16 { recent.removeFirst() }
        return row
    }

    func forget(_ id: String) { recent.removeAll { $0.id == id } }
}

// One lane on the authenticated AppModel, shared by timeline, favorites and search.
// Actor isolation alone does not serialize a read across suspension. Transfer the
// occupied slot directly to the next waiter, even on failure or cancellation.
@MainActor final class PreviewReadLane {
    private var occupied = false
    private var waiters: [(id: UUID, priority: Bool, turn: CheckedContinuation<Void, Error>)] = []

    func read<T>(priority: Bool = false, _ operation: @MainActor () async throws -> T) async throws -> T {
        let id = UUID()
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (turn: CheckedContinuation<Void, Error>) in
                if Task.isCancelled { turn.resume(throwing: CancellationError()) }
                else if occupied {
                    // An explicit image selection goes next, without interrupting the active decoder.
                    // Preserve FIFO within each priority and keep link/cache readers unchanged.
                    if priority, let index = waiters.firstIndex(where: { !$0.priority }) {
                        waiters.insert((id, priority, turn), at: index)
                    } else { waiters.append((id, priority, turn)) }
                }
                else { occupied = true; turn.resume() }
            }
        } onCancel: {
            Task { @MainActor in
                if let i = self.waiters.firstIndex(where: { $0.id == id }) {
                    self.waiters.remove(at: i).turn.resume(throwing: CancellationError())
                }
            }
        }
        defer {
            if waiters.isEmpty { occupied = false }
            else { waiters.removeFirst().turn.resume() }
        }
        try Task.checkCancellation()
        return try await operation()
    }
}
