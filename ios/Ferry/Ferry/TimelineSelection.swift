import Foundation

/// A navigation hint, scoped to the authenticated device on this exact server.
/// It stores no credentials, draft, profile name or message content.
enum TimelineSelection {
    static func key(origin: String, device: String) -> String {
        "ferry.lastTimeline.v1." + Data((origin + "\n" + device).utf8).base64EncodedString()
    }

    static func read(_ defaults: UserDefaults, origin: String, device: String) -> String? {
        guard let value = defaults.string(forKey: key(origin: origin, device: device)),
              ServerEndpoint.validTimelineID(value) else { return nil }
        return value
    }

    static func save(_ timeline: String, in defaults: UserDefaults, origin: String, device: String) {
        guard ServerEndpoint.validTimelineID(timeline) else { return }
        defaults.set(timeline, forKey: key(origin: origin, device: device))
    }
}
