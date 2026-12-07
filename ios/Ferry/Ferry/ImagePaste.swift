import Foundation
import UIKit
import UniformTypeIdentifiers

/// Reads only after the explicit Paste command. File representations avoid loading or re-encoding a large photo.
nonisolated enum ImagePasteIntake {
    @MainActor static func type(of provider: NSItemProvider) -> UTType? {
        provider.registeredTypeIdentifiers.compactMap { UTType($0) }.first {
            $0.conforms(to: .image) && $0.preferredMIMEType != nil && $0.preferredFilenameExtension != nil
        }
    }

    @MainActor static func provider(from pasteboard: UIPasteboard) -> NSItemProvider? {
        guard pasteboard.hasImages else { return nil }
        return pasteboard.itemProviders.first { type(of: $0) != nil }
    }

    /// A data-only fallback already has encoded bytes. Move them to private disk storage rather than rejecting
    /// a large photo or re-encoding it. Removing the queue entry releases its owner and the private copy.
    @concurrent static func snapshot(_ image: PastedImage, limit: Int64) async throws -> SelectedFile {
        let name = "image.\(image.filenameExtension)"
        guard Int64(image.data.count) <= limit else { throw TransferIO.overLimit(name, limit: limit) }
        try Task.checkCancellation()
        let owner = try TransferFile(name: name), output = try owner.create()
        defer { try? output.close() }
        var offset = 0
        while offset < image.data.count {
            try Task.checkCancellation()
            let end = min(image.data.count, offset + (256 << 10))
            try output.write(contentsOf: image.data[offset..<end])
            offset = end
        }
        try output.close()
        try Task.checkCancellation()
        return SelectedFile(snapshot: owner, size: Int64(image.data.count), mediaType: image.mediaType)
    }
}
