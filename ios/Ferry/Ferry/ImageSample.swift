import Foundation
import ImageIO
import UIKit
import UniformTypeIdentifiers

extension FileInfo {
    static let previewLimit = 8 << 20 // Legacy rows have no persisted image policy.
    var previewByteLimit: Int { presentation == .image ? Int(ImageLimitFormat.maximum) : Self.previewLimit }
    var canPreview: Bool { presentation != .file && mediaType.hasPrefix("image/") && size > 0 && size <= previewByteLimit }
    nonisolated var validPresentation: Bool {
        guard let presentation else { return true }
        return mediaType.hasPrefix("image/") && size >= 0 && (presentation == .file || size <= ImageLimitFormat.maximum)
    }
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

    static func thumbnail(_ data: Data, maxPixel: Int, rasterTypes: Set<String>? = nil) -> CGImage? {
        CGImageSourceCreateWithData(data as CFData, uncached).flatMap { thumbnail($0, maxPixel: maxPixel, rasterTypes: rasterTypes) }
    }

    /// Reads only what the small picture needs, never a whole original into memory.
    static func thumbnail(_ url: URL, maxPixel: Int) -> CGImage? {
        CGImageSourceCreateWithURL(url as CFURL, uncached).flatMap { thumbnail($0, maxPixel: maxPixel, rasterTypes: nil) }
    }

    private static var uncached: CFDictionary { [kCGImageSourceShouldCache: false] as CFDictionary }

    private static func thumbnail(_ source: CGImageSource, maxPixel: Int, rasterTypes: Set<String>?) -> CGImage? {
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

    /// Render the editor's square like the Web's canvas into the stored photo: a small re-encode (128 × 128 JPEG at
    /// 0.85, at most 64 KiB), as before the editor existed.
    @MainActor static func framedProfilePhoto(_ image: CGImage, frame: PhotoFrame) throws -> Data {
        let crop = PhotoCrop(width: image.width, height: image.height), framed = crop.clamped(frame)
        let side = CGFloat(profileSide), scale = Double(profileSide) / crop.side(framed)
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        let source = UIImage(cgImage: image)
        let photo = UIGraphicsImageRenderer(size: CGSize(width: side, height: side), format: format).jpegData(withCompressionQuality: 0.85) { context in
            let canvas = context.cgContext
            canvas.interpolationQuality = .high
            canvas.translateBy(x: side / 2, y: side / 2)
            canvas.rotate(by: CGFloat(framed.degrees * .pi / 180))
            canvas.scaleBy(x: scale, y: scale)
            canvas.translateBy(x: -framed.cx, y: -framed.cy)
            source.draw(at: .zero)
        }
        guard photo.count <= 64 << 10 else { throw FerryClient.ClientError.rejected("The framed photo is too large to store.") }
        return photo
    }
}
