import Foundation
import ImageIO
import SwiftUI
import UIKit
import UniformTypeIdentifiers

// The profile is display state. These keys never feed the join payload, message attribution or the
// shared access settings request; the name and photo are also shared, as this device's sender name and photo.
struct LocalPreferences: DynamicProperty {
    /// The local name, also this device's shared display name when the server supports it (AppModel reads it to share).
    @AppStorage(LocalPreferences.aliasKey) var alias = ""
    nonisolated static let aliasKey = "ferry.profile.alias"
    /// The local photo, also this device's shared photo when the server supports it (AppModel reads it to share).
    @AppStorage(LocalPreferences.photoKey) var photo = Data()
    nonisolated static let photoKey = "ferry.profile.photo"
    @AppStorage("ferry.display.theme") var theme: Theme = .system
    @AppStorage("ferry.display.text") var textSize: TextSize = .standard
    @AppStorage("ferry.display.compact") var compact = false
    @AppStorage("ferry.display.serverStorage") var showStorageIndicator = true
    @AppStorage("ferry.display.serverStorageStyle") var storageStyle: StorageIndicatorStyle = .ring
    @AppStorage("ferry.display.autoImages") var autoImages = true
    @AppStorage("ferry.display.linkCards") var linkCards = true
    @AppStorage("ferry.display.autoYouTubeThumbnails") var autoYouTubeThumbnails = true
    @AppStorage("ferry.display.groupFiles") var groupFiles = true
    @AppStorage("ferry.display.playBar") var playBar = true
    @AppStorage("ferry.paste.offer") var offerTextFile = true
    @AppStorage("ferry.paste.ask") var askBeforeQueue = true
    /// The composer's message expiry default in seconds; 0 is "Don't expire". AppModel owns and writes it.
    nonisolated static let expiryDefaultKey = "ferry.display.expiryDefault"

    var timelineSpacing: CGFloat { compact ? 10 : 22 }

    enum Theme: String { case system, light, dark
        var scheme: ColorScheme? { switch self { case .system: nil; case .light: .light; case .dark: .dark } }
    }
    enum TextSize: String { case small, standard, large
        var font: Font { switch self { case .small: .subheadline; case .standard: .body; case .large: .title3 } }
    }
}

struct LocalProfileAvatar: View {
    let photo: Data
    let size: CGFloat

    var body: some View {
        let image = photo.isEmpty ? nil : UIImage(data: photo)
        Circle().fill(.quaternary).frame(width: size, height: size)
            .overlay {
                if let image { Image(uiImage: image).resizable().scaledToFill() }
                else { Image(systemName: "person.fill").font(.system(size: size * 0.55)).foregroundStyle(.secondary) }
            }
            .clipShape(Circle())
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(image == nil ? "No profile photo" : "Local profile photo")
    }
}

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

    static func profilePhoto(_ url: URL) throws -> Data {
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        let maxBytes = 2 << 20
        guard try handle.seekToEnd() <= maxBytes else { throw FerryClient.ClientError.rejected("Choose a photo up to 2 MiB.") }
        try handle.seek(toOffset: 0)
        guard let data = try handle.read(upToCount: maxBytes + 1), data.count <= maxBytes,
              let photo = decode(data, maxPixel: 128, rasterTypes: [UTType.png.identifier, UTType.jpeg.identifier])?.jpegData(compressionQuality: 0.85), photo.count <= 64 << 10 else {
            throw FerryClient.ClientError.rejected("Choose a PNG or JPEG up to 4096 pixels on each side.")
        }
        return photo // store a small re-encode, never the original or its metadata
    }
}
