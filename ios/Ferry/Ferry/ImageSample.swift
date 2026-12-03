import Foundation
import ImageIO
import UIKit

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

}
