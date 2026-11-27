import Foundation
import ImageIO
import SwiftUI
import UIKit
import UniformTypeIdentifiers

// Only the header reads the profile. In particular these keys never feed the
// join payload, message attribution, or the shared access settings request.
struct LocalPreferences: DynamicProperty {
    @AppStorage("ferry.profile.alias") var alias = ""
    @AppStorage("ferry.profile.photo") var photo = Data()
    @AppStorage("ferry.display.theme") var theme: Theme = .system
    @AppStorage("ferry.display.text") var textSize: TextSize = .standard
    @AppStorage("ferry.display.compact") var compact = false
    @AppStorage("ferry.display.autoImages") var autoImages = true
    @AppStorage("ferry.display.linkCards") var linkCards = true
    @AppStorage("ferry.display.groupFiles") var groupFiles = true
    @AppStorage("ferry.paste.offer") var offerTextFile = true
    @AppStorage("ferry.paste.ask") var askBeforeQueue = true
    @AppStorage("ferry.actions.copy") var copy = true
    @AppStorage("ferry.actions.edit") var edit = true
    @AppStorage("ferry.actions.favorite") var favorite = true
    @AppStorage("ferry.actions.recall") var recall = true

    enum Theme: String { case system, light, dark
        var scheme: ColorScheme? { switch self { case .system: nil; case .light: .light; case .dark: .dark } }
    }
    enum TextSize: String { case small, standard, large
        var font: Font { switch self { case .small: .subheadline; case .standard: .body; case .large: .title3 } }
    }
}

extension FileInfo {
    static let previewLimit = 8 << 20
    var canPreview: Bool { mediaType.hasPrefix("image/") && size > 0 && size <= Self.previewLimit }
}

enum ImageSample {
    static func decode(_ data: Data, maxPixel: Int, profile: Bool = false) -> UIImage? {
        guard let source = CGImageSourceCreateWithData(data as CFData, [kCGImageSourceShouldCache: false] as CFDictionary) else { return nil }
        guard let props = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let width = props[kCGImagePropertyPixelWidth] as? Int, let height = props[kCGImagePropertyPixelHeight] as? Int,
              width > 0, height > 0, width <= 64_000_000 / height else { return nil }
        if profile {
            guard let type = CGImageSourceGetType(source) as String?, [UTType.png.identifier, UTType.jpeg.identifier].contains(type),
                  width <= 4096, height <= 4096 else { return nil }
        }
        let options: [CFString: Any] = [kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true, kCGImageSourceThumbnailMaxPixelSize: maxPixel]
        guard let thumbnail = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else { return nil }
        return UIImage(cgImage: thumbnail)
    }

    static func profilePhoto(_ url: URL) throws -> Data {
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        let maxBytes = 2 << 20
        guard try handle.seekToEnd() <= maxBytes else { throw FerryClient.ClientError.rejected("Choose a photo up to 2 MiB.") }
        try handle.seek(toOffset: 0)
        guard let data = try handle.read(upToCount: maxBytes + 1), data.count <= maxBytes,
              let photo = decode(data, maxPixel: 128, profile: true)?.jpegData(compressionQuality: 0.85), photo.count <= 64 << 10 else {
            throw FerryClient.ClientError.rejected("Choose a PNG or JPEG up to 4096 pixels on each side.")
        }
        return photo // store a small re-encode, never the original or its metadata
    }
}
