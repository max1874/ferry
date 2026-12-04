import Foundation
import ImageIO
import UIKit
import UniformTypeIdentifiers

// Extract only the representation promised by the selected capture mode. A
// picker thumbnail/edited image is not a substitute for the original still.
nonisolated enum CameraMedia: Sendable {
    case photo(CGImage, CGImagePropertyOrientation)
    case movie(FileHandle, String)

    @MainActor init(_ info: [UIImagePickerController.InfoKey: Any], kind: CameraKind) throws {
        guard let identifier = info[.mediaType] as? String, UTType(identifier)?.conforms(to: kind.type) == true else {
            throw TransferIssue("The camera returned a different media type. Try taking it again.")
        }
        switch kind {
        case .photo:
            guard let original = info[.originalImage] as? UIImage, let image = original.cgImage else {
                throw TransferIssue("No full-size photo was returned. Take the photo again.")
            }
            self = .photo(image, Self.orientation(original.imageOrientation))
        case .video:
            guard let url = info[.mediaURL] as? URL, url.isFileURL,
                  let type = UTType(filenameExtension: url.pathExtension), type.conforms(to: .movie),
                  type.preferredMIMEType?.hasPrefix("video/") == true else {
                throw TransferIssue("No supported movie file was returned. Record the video again.")
            }
            self = .movie(try TransferIO.regularFile(url), url.pathExtension.lowercased())
        }
    }

    /// `limit` is the server's maximum file size, read on the main actor when the capture arrived.
    @concurrent func snapshot(id: UUID, limit: Int64) async throws -> SelectedFile {
        try Task.checkCancellation()
        let suffix = id.uuidString.prefix(8).lowercased()
        let file: TransferFile, size: Int64
        switch self {
        case .photo(let image, let orientation):
            guard image.width > 0, image.height > 0 else { throw TransferIssue("The camera photo is unreadable.") }
            // Bound encoder work before starting, without resizing the capture.
            guard image.width <= 64_000_000 / image.height else { throw TransferIssue("Camera photos must be 64 megapixels or smaller.") }
            file = try TransferFile(name: "photo-\(suffix).jpg")
            guard let writer = CGImageDestinationCreateWithURL(file.url as CFURL, UTType.jpeg.identifier as CFString, 1, nil) else {
                throw TransferIssue("Could not create the photo file. Check available storage and try again.")
            }
            let properties: [CFString: Any] = [kCGImagePropertyOrientation: orientation.rawValue, kCGImageDestinationLossyCompressionQuality: 0.95]
            CGImageDestinationAddImage(writer, image, properties as CFDictionary)
            guard CGImageDestinationFinalize(writer) else { throw TransferIssue("Could not finish writing the camera photo.") }
            size = Int64(try file.url.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0)
        case .movie(let input, let ext):
            defer { try? input.close() }
            let length = try input.seekToEnd(), name = "video-\(suffix).\(ext)"
            guard length <= UInt64(max(0, limit)) else { throw TransferIO.overLimit(name, limit: limit) }
            guard length > 0 else { throw TransferIssue("The camera video is empty. Record it again.") }
            try input.seek(toOffset: 0)
            file = try TransferFile(name: name)
            let output = try file.create(); defer { try? output.close() }
            size = try TransferIO.read(input, into: output, limit: limit, expected: Int64(length), hashing: false).bytes
            try output.close()
        }
        try Task.checkCancellation()
        guard size > 0 else { throw TransferIssue("The capture is empty. Try again.") }
        guard size <= limit else { throw TransferIO.overLimit(file.url.lastPathComponent, limit: limit) }
        return SelectedFile(snapshot: file, size: size)
    }

    private static func orientation(_ orientation: UIImage.Orientation) -> CGImagePropertyOrientation {
        switch orientation {
        case .up: .up
        case .upMirrored: .upMirrored
        case .down: .down
        case .downMirrored: .downMirrored
        case .left: .left
        case .leftMirrored: .leftMirrored
        case .right: .right
        case .rightMirrored: .rightMirrored
        @unknown default: .up
        }
    }
}
