import SwiftUI
import UIKit

/// Presentation preferences stay on this installation; saved profile choices are also shared on its server.
struct LocalPreferences: DynamicProperty {
    @AppStorage(LocalPreferences.aliasKey) var alias = ""
    @AppStorage(LocalPreferences.photoKey) var photo = Data()
    nonisolated static let aliasKey = "ferry.profile.alias"
    nonisolated static let photoKey = "ferry.profile.photo"
    @AppStorage("ferry.display.theme") var theme: Theme = .system
    @AppStorage(TimeDisplay.customKey) var customTimeZone = false
    @AppStorage(TimeDisplay.deviceKey) var deviceTimeZone = TimeDisplay.initialDeviceIdentifier
    @AppStorage("ferry.display.text") var textSize: TextSize = .standard
    @AppStorage("ferry.display.compact") var compact = false
    @AppStorage("ferry.display.serverStorage") var showStorageIndicator = true
    @AppStorage("ferry.display.serverStorageStyle") var storageStyle: StorageIndicatorStyle = .ring
    @AppStorage("ferry.display.groupFiles") var groupFiles = true
    @AppStorage("ferry.display.tags") var tags = true
    @AppStorage("ferry.display.favorites") var favorites = true
    @AppStorage("ferry.display.autoYouTubeThumbnails") var autoYouTubeThumbnails = false
    @AppStorage("ferry.display.playBar") var playBar = true
    @AppStorage("ferry.display.inlineMedia") var inlineMedia = true
    @AppStorage("ferry.display.compactMedia") var compactMedia = true
    @AppStorage("ferry.display.autoImages") var autoImages = true
    @AppStorage(LocalPreferences.expiringMessagesKey) var expiringMessages = true
    @AppStorage(LocalPreferences.autoCleanupKey) var autoCleanup = true
    nonisolated static let expiringMessagesKey = "ferry.display.expiringMessages"
    nonisolated static let autoCleanupKey = "ferry.display.autoCleanup"
    nonisolated static let expiryDefaultKey = "ferry.display.expiryDefault"
    nonisolated static func enabled(_ key: String, in defaults: UserDefaults) -> Bool { defaults.object(forKey: key) as? Bool ?? true }
    @AppStorage("ferry.paste.offer") var offerTextFile = true
    @AppStorage("ferry.paste.ask") var askBeforeQueue = true
    var timelineSpacing: CGFloat { compact ? 10 : 22 }

    enum Theme: String { case system, light, dark
        var scheme: ColorScheme? { switch self { case .system: nil; case .light: .light; case .dark: .dark } }
    }
    enum TextSize: String { case small, standard, large
        var font: Font { switch self { case .small: .subheadline; case .standard: .body; case .large: .title3 } }
    }
    nonisolated static func boundedName(_ value: String) -> String {
        var bytes = value.utf8.prefix(64)
        while !bytes.isEmpty, String(bytes: bytes, encoding: .utf8) == nil { bytes = bytes.dropLast() }
        return String(decoding: bytes, as: UTF8.self)
    }
}

struct LocalProfileAvatar: View {
    let photo: Data
    let size: CGFloat
    var body: some View {
        let image = photo.isEmpty ? nil : ImageSample.decode(photo, maxPixel: 128)
        Circle().fill(.quaternary).frame(width: size, height: size)
            .overlay {
                if let image { Image(uiImage: image).resizable().scaledToFill() }
                else { Image(systemName: "person.fill").font(.system(size: size * 0.55)).foregroundStyle(.secondary) }
            }
            .clipShape(Circle()).accessibilityLabel("Profile photo")
    }
}
