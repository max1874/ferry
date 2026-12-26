import ImageIO
import Observation
import SwiftUI
import UIKit
import UniformTypeIdentifiers

/// Copies one image, or the images of one group, from their Copy control: one pasteboard item per image,
/// as Photos does. Every image is read before the single write, so a failure leaves the pasteboard alone.
@MainActor @Observable final class ImageCopy {
    /// Shown by the row or group the copy was started from, also after it scrolled away and back.
    struct Note: Equatable { let key: String; let text: String; var failed = false }

    /// The images are held in memory together until they are written.
    static let maxImages = 20, maxBytes: Int64 = 128 << 20

    private(set) var note: Note?
    private var job: Task<Void, Never>?

    /// The images Copy would take from `members`, or none when there are more than one paste should carry.
    static func images(in members: [MessagePayload]) -> [MessagePayload] {
        let images = members.filter { $0.file?.canPreview == true }
        return images.count <= maxImages && images.reduce(0, { $0 + ($1.file?.size ?? 0) }) <= maxBytes ? images : []
    }

    static func scope(_ count: Int) -> String { count == 1 ? "image" : "\(count) images" }

    func start(_ images: [MessagePayload], key: String, model: AppModel, pasteboard: UIPasteboard = .general) {
        guard !images.isEmpty else { return }
        job?.cancel()
        let scope = Self.scope(images.count)
        note = Note(key: key, text: "Copying \(scope)…")
        let before = pasteboard.changeCount
        job = Task {
            do {
                var items: [[String: Any]] = []
                for message in images { items.append(try await model.pasteboardItem(for: message)) }
                guard !Task.isCancelled else { return }
                guard !images.contains(where: { model.isRecalled($0.id) }) else { throw TransferIssue("Deleted.") }
                // Text copied while these images loaded, here or in another app, is the newer copy.
                if pasteboard.changeCount == before {
                    pasteboard.setItems(items)
                    note = Note(key: key, text: "Copied")
                } else {
                    note = Note(key: key, text: "Something else was copied meanwhile. Copy again.", failed: true)
                }
            } catch {
                guard !Task.isCancelled else { return }
                guard model.isActive else {
                    // Stays until the next copy, so it is still there on return.
                    note = Note(key: key, text: "Copying stopped when you left Ferry. Copy again.", failed: true); return
                }
                note = Note(key: key, text: "Could not copy the \(scope). Try again, or save instead.", failed: true)
            }
            try? await Task.sleep(for: .seconds(note?.failed == true ? 6 : 1.6))
            if !Task.isCancelled { note = nil }
        }
    }

    func reset() { job?.cancel(); job = nil; note = nil }
}

struct ImageCopyNote: View {
    let note: ImageCopy.Note?

    var body: some View {
        if let note {
            Text(note.text).font(.caption).foregroundStyle(note.failed ? FerryTheme.errorText : .primary)
                .accessibilityIdentifier("image-copy-note")
        }
    }
}

nonisolated enum PasteboardImage {
    /// PNG, JPEG and GIF keep their bytes. HEIC, WebP and the rest paste in few apps, so they become JPEG,
    /// or PNG when they have transparency.
    @concurrent static func item(_ data: Data) async throws -> (type: String, data: Data) {
        guard let source = CGImageSourceCreateWithData(data as CFData, [kCGImageSourceShouldCache: false] as CFDictionary),
              let type = CGImageSourceGetType(source) as String?,
              let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any] else {
            throw TransferIssue("Not an image.")
        }
        if [UTType.png, .jpeg, .gif].contains(where: { $0.identifier == type }) { return (type, data) }
        guard let width = properties[kCGImagePropertyPixelWidth] as? Int, let height = properties[kCGImagePropertyPixelHeight] as? Int,
              width > 0, height > 0, width <= 64_000_000 / height else { throw TransferIssue("The image is too large to convert.") }
        let target: UTType = properties[kCGImagePropertyHasAlpha] as? Bool == true ? .png : .jpeg
        let converted = NSMutableData()
        guard let output = CGImageDestinationCreateWithData(converted, target.identifier as CFString, 1, nil) else {
            throw TransferIssue("The image could not be converted.")
        }
        CGImageDestinationAddImageFromSource(output, source, 0, [kCGImageDestinationLossyCompressionQuality: 0.9] as CFDictionary)
        guard CGImageDestinationFinalize(output) else { throw TransferIssue("The image could not be converted.") }
        return (target.identifier, converted as Data)
    }
}
