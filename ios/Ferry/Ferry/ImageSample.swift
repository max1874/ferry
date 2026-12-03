import Foundation
import ImageIO
import UIKit
import UniformTypeIdentifiers

extension FileInfo {
    static let previewLimit = 8 << 20
    var canPreview: Bool { mediaType.hasPrefix("image/") && size > 0 && size <= Self.previewLimit }
}

nonisolated enum ImageSample {
    static func decode(_ data: Data, maxPixel: Int, rasterTypes: Set<String>? = nil) -> UIImage? {
        thumbnail(data, maxPixel: maxPixel, rasterTypes: rasterTypes).map { UIImage(cgImage: $0) }
    }

    /// The same bounded decode away from the main actor, so a large attachment or video thumbnail never
    /// stalls scrolling. Callers recheck their session, ticket and cancellation after the await.
    @concurrent static func decodeInBackground(_ data: Data, maxPixel: Int) async -> CGImage? {
        thumbnail(data, maxPixel: maxPixel, rasterTypes: nil)
    }

    private static func thumbnail(_ data: Data, maxPixel: Int, rasterTypes: Set<String>?) -> CGImage? {
        guard let source = CGImageSourceCreateWithData(data as CFData, [kCGImageSourceShouldCache: false] as CFDictionary) else { return nil }
        guard let props = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let width = props[kCGImagePropertyPixelWidth] as? Int, let height = props[kCGImagePropertyPixelHeight] as? Int,
              width > 0, height > 0, width <= 64_000_000 / height else { return nil }
        if let rasterTypes {
            guard let type = CGImageSourceGetType(source) as String?, rasterTypes.contains(type),
                  width <= 4096, height <= 4096 else { return nil }
        }
        let options: [CFString: Any] = [kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true, kCGImageSourceThumbnailMaxPixelSize: maxPixel]
        return CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary)
    }

    /// The stored profile photo's side in pixels.
    static let profileSide = 128

    /// The profile photo editor's working copy of a PNG or JPEG up to 2 MiB and 4096 pixels per side: upright
    /// (ImageIO applies the EXIF orientation) and downsampled to at most 1024 pixels, never the original or its metadata.
    static func profilePhotoSource(_ url: URL) throws -> CGImage {
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        let maxBytes = 2 << 20
        guard try handle.seekToEnd() <= maxBytes else { throw FerryClient.ClientError.rejected("Choose a photo up to 2 MiB.") }
        try handle.seek(toOffset: 0)
        guard let data = try handle.read(upToCount: maxBytes + 1), data.count <= maxBytes,
              let image = thumbnail(data, maxPixel: 1024, rasterTypes: [UTType.png.identifier, UTType.jpeg.identifier]) else {
            throw FerryClient.ClientError.rejected("Choose a PNG or JPEG up to 4096 pixels on each side.")
        }
        return image
    }

    @MainActor static func profilePhoto(_ image: CGImage) throws -> Data {
        let side = CGFloat(profileSide), format = UIGraphicsImageRendererFormat()
        format.scale = 1
        let source = UIImage(cgImage: image)
        let factor = side / min(source.size.width, source.size.height)
        let width = source.size.width * factor, height = source.size.height * factor
        let data = UIGraphicsImageRenderer(size: CGSize(width: side, height: side), format: format).jpegData(withCompressionQuality: 0.85) { _ in
            source.draw(in: CGRect(x: (side - width) / 2, y: (side - height) / 2, width: width, height: height))
        }
        guard data.count <= 64 << 10 else { throw TransferIssue("Choose a smaller profile photo.") }
        return data
    }
}
