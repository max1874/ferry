import BackgroundTasks
import Foundation
import SwiftUI
import UIKit
import UserNotifications

// Local notifications for this installation only: no push service and no cloud. AppModel's Notifications
// section owns the checks; these are the preferences, rules, stored cursors and system adapters it uses.

/// The preferences as the model reads them. The Settings section writes the same keys.
nonisolated struct NotifySettings: Equatable, Sendable {
    nonisolated enum Key {
        static let agentReplies = "ferry.notify.agentReplies"
        static let newMessages = "ferry.notify.newMessages"
        static let allTimelines = "ferry.notify.allTimelines"
        static let selected = "ferry.notify.selectedTimelines"
        static let filesOnly = "ferry.notify.filesOnly"
        static let preview = "ferry.notify.preview"
        static let muted = "ferry.notify.mutedTimelines"
    }

    var agentReplies = true
    var newMessages = false
    var allTimelines = true
    var selected: Set<String> = []
    var muted: Set<String> = []
    var filesOnly = false
    var showPreview = false

    init() {}

    init(defaults: UserDefaults) {
        agentReplies = defaults.object(forKey: Key.agentReplies) as? Bool ?? true
        newMessages = defaults.object(forKey: Key.newMessages) as? Bool ?? false
        allTimelines = defaults.object(forKey: Key.allTimelines) as? Bool ?? true
        selected = Self.ids(defaults.string(forKey: Key.selected) ?? "")
        muted = NotifyMuteStore.ids(defaults.string(forKey: Key.muted) ?? "",
                                    origin: defaults.string(forKey: NotifyMuteStore.serverKey) ?? "")
        filesOnly = defaults.object(forKey: Key.filesOnly) as? Bool ?? false
        showPreview = defaults.object(forKey: Key.preview) as? Bool ?? false
    }

    /// The stored checklist: timeline IDs joined by commas. Anything else is ignored.
    static func ids(_ list: String) -> Set<String> {
        Set(list.split(separator: ",").map(String.init).filter { ServerEndpoint.validTimelineID($0) })
    }

    var anyEnabled: Bool { agentReplies || newMessages }

    /// Whether a check reads this timeline at all.
    func tracks(_ timeline: TimelineInfo) -> Bool {
        !muted.contains(timeline.id) &&
            ((agentReplies && timeline.protected) || (newMessages && (allTimelines || selected.contains(timeline.id))))
    }
}

/// Mutes belong to one server on this installation. In particular, Default on another server is independent.
nonisolated enum NotifyMuteStore {
    static let serverKey = "ferry.server.origin"

    static func ids(_ raw: String, origin: String) -> Set<String> {
        guard !origin.isEmpty, let data = raw.data(using: .utf8),
              let stored = try? JSONDecoder().decode([String: [String]].self, from: data) else { return [] }
        return Set((stored[origin] ?? []).filter(ServerEndpoint.validTimelineID))
    }

    static func storing(_ ids: Set<String>, origin: String, in raw: String) -> String {
        guard !origin.isEmpty else { return raw }
        var stored = raw.data(using: .utf8).flatMap { try? JSONDecoder().decode([String: [String]].self, from: $0) } ?? [:]
        let valid = ids.filter(ServerEndpoint.validTimelineID).sorted()
        stored[origin] = valid.isEmpty ? nil : valid
        guard let data = try? JSONEncoder().encode(stored) else { return raw }
        return String(decoding: data, as: UTF8.self)
    }
}

/// Settings → Notifications, in the same style as `LocalPreferences`.
struct NotifyPreferences: DynamicProperty {
    @AppStorage(NotifySettings.Key.agentReplies) var agentReplies = true
    @AppStorage(NotifySettings.Key.newMessages) var newMessages = false
    @AppStorage(NotifySettings.Key.allTimelines) var allTimelines = true
    @AppStorage(NotifySettings.Key.selected) var selectedList = ""
    @AppStorage(NotifySettings.Key.filesOnly) var filesOnly = false
    @AppStorage(NotifySettings.Key.preview) var showPreview = false
    @AppStorage(NotifySettings.Key.muted) private var mutedList = ""
    @AppStorage(NotifyMuteStore.serverKey) private var origin = ""

    var mutedIDs: Set<String> {
        get { NotifyMuteStore.ids(mutedList, origin: origin) }
        nonmutating set { mutedList = NotifyMuteStore.storing(newValue, origin: origin, in: mutedList) }
    }

    func timelineMuted(_ timeline: TimelineInfo) -> Bool {
        mutedIDs.contains(timeline.id) ||
            !((agentReplies && timeline.protected) || (newMessages && (allTimelines || selectedIDs.contains(timeline.id))))
    }

    var selectedIDs: Set<String> {
        get { NotifySettings.ids(selectedList) }
        nonmutating set { selectedList = newValue.sorted().joined(separator: ",") }
    }
}

nonisolated enum NotifyKind: String, CaseIterable, Sendable { case agentReply = "agent", newMessage = "message" }

nonisolated struct NotifyText: Equatable, Sendable {
    let title: String
    let body: String
}

nonisolated enum NotifyRules {
    static let previewLength = 100
    static let pageSize = 4

    /// Which notification, if any, a new forward-feed row deserves. Edits, recalls and tag changes never reach
    /// here: only rows past the stored cursor do. The Agent's replies follow `Agent replies` alone.
    static func kind(of message: MessagePayload, in timeline: TimelineInfo, settings: NotifySettings, viewing: Bool) -> NotifyKind? {
        guard !message.isCurrentDevice, !viewing, !settings.muted.contains(timeline.id) else { return nil }
        if message.agent && timeline.protected { return settings.agentReplies ? .agentReply : nil }
        guard settings.newMessages, settings.allTimelines || settings.selected.contains(timeline.id) else { return nil }
        if settings.filesOnly && message.kind != .file { return nil }
        return .newMessage
    }

    /// Without a preview (the default, and always under the local lock) only the timeline is named.
    static func text(for kind: NotifyKind, message: MessagePayload, timeline: TimelineInfo,
                     settings: NotifySettings, lockEnabled: Bool) -> NotifyText {
        guard settings.showPreview, !lockEnabled else {
            return NotifyText(title: kind == .agentReply ? "The Agent replied" : "New message in \(timeline.name)", body: "")
        }
        let detail = message.file?.name ?? snippet(message.text ?? "")
        let sender = message.senderName
        return NotifyText(title: timeline.name, body: detail.isEmpty ? sender : "\(sender): \(detail)")
    }

    /// Whether iOS should be asked for opportunistic background checks: while either option is on (Agent replies is,
    /// by default) and notifications are not refused. Without push they are the only reader once Ferry has left the
    /// foreground, e.g. for an Agent turn started on another device.
    static func wantsBackgroundChecks(_ settings: NotifySettings, access: NotifyAccess) -> Bool {
        settings.anyEnabled && access != .denied
    }

    static func snippet(_ text: String) -> String {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.count > previewLength ? String(trimmed.prefix(previewLength)) + "…" : trimmed
    }
}

/// One local notification. A newer one for the same timeline and kind replaces the one shown.
nonisolated struct NotifyNotice: Equatable, Sendable {
    static let originKey = "ferry.origin"
    static let timelineKey = "ferry.timeline"

    let id: String
    let title: String
    let body: String
    let origin: String
    let timeline: String

    init(kind: NotifyKind, text: NotifyText, origin: String, timeline: String) {
        id = "ferry.\(kind.rawValue).\(timeline)"
        title = text.title; body = text.body
        self.origin = origin; self.timeline = timeline
    }
}

nonisolated struct NotifyCursor: Codable, Equatable, Sendable {
    var message: Int64
    var retraction: Int64
}

/// Forward-feed cursors of one joined device on one server: sequences only, never message content.
nonisolated struct NotifyCursors: Codable, Equatable, Sendable {
    static let key = "ferry.notify.cursors"

    let owner: String
    var timelines: [String: NotifyCursor] = [:]

    static func owner(origin: String, device: String) -> String { origin + " " + device }

    /// Another server or device starts again from fresh seeds.
    static func load(_ defaults: UserDefaults, owner: String) -> NotifyCursors {
        guard let data = defaults.data(forKey: key), let stored = try? JSONDecoder().decode(NotifyCursors.self, from: data),
              stored.owner == owner else { return NotifyCursors(owner: owner) }
        return stored
    }

    func save(_ defaults: UserDefaults) {
        guard let data = try? JSONEncoder().encode(self) else { return }
        defaults.set(data, forKey: Self.key)
    }

    static func clear(_ defaults: UserDefaults) { defaults.removeObject(forKey: key) }

    /// Cursors only move forward.
    mutating func advance(_ id: String, to next: NotifyCursor) {
        let old = timelines[id]
        timelines[id] = NotifyCursor(message: max(old?.message ?? next.message, next.message),
                                     retraction: max(old?.retraction ?? next.retraction, next.retraction))
    }

    mutating func keep(_ ids: Set<String>) { timelines = timelines.filter { ids.contains($0.key) } }
}

nonisolated enum NotifyAccess: Equatable, Sendable {
    case unknown, notDetermined, allowed, denied

    init(_ status: UNAuthorizationStatus) {
        switch status {
        case .authorized, .provisional, .ephemeral: self = .allowed
        case .notDetermined: self = .notDetermined
        case .denied: self = .denied
        @unknown default: self = .denied
        }
    }
}

nonisolated enum NotifyPassResult: Equatable, Sendable { case checked, skipped, signedOut }

/// The credential a check uses: the session in memory, or the Keychain entry on a background launch.
struct NotifySession: Sendable {
    let endpoint: ServerEndpoint
    let token: String
    let owner: String
    /// Read from the Keychain because no session was in memory.
    let cold: Bool

    init(endpoint: ServerEndpoint, token: String, device: String, cold: Bool) {
        self.endpoint = endpoint; self.token = token; self.cold = cold
        owner = NotifyCursors.owner(origin: endpoint.origin, device: device)
    }
}

/// A submitted Agent turn the background wait follows by its receipt.
nonisolated struct NotifyTurn: Equatable, Sendable {
    let owner: String
    let timeline: String
    let receipt: String
}

/// A tapped notification waiting until the chat can switch timelines.
nonisolated struct NotifyRoute: Equatable, Sendable {
    let origin: String
    let timeline: String
}

nonisolated struct NotifyRouteState: Equatable, Sendable {
    let catalog: [String]
    let loading: Bool
}

/// The system notification center; tests replace it. The delivery closure reads the current session, preferences
/// and local lock after all asynchronous work, immediately before submitting to UserNotifications.
@MainActor protocol LocalNotifying {
    func authorization() async -> NotifyAccess
    func requestAuthorization() async throws -> Bool
    func post(_ delivery: @escaping @MainActor () -> NotifyNotice?) async throws
    func clear()
}

@MainActor final class SystemNotifications: LocalNotifying {
    private var generation = UUID()

    func authorization() async -> NotifyAccess { await SystemNotificationCenter.authorization() }
    func requestAuthorization() async throws -> Bool { try await SystemNotificationCenter.request() }

    func post(_ delivery: @escaping @MainActor () -> NotifyNotice?) async throws {
        guard await authorization() == .allowed, !Task.isCancelled, let notice = delivery() else { return }
        let current = generation
        let center = UNUserNotificationCenter.current()
        let content = UNMutableNotificationContent()
        content.title = notice.title
        content.body = notice.body
        content.sound = .default
        content.threadIdentifier = notice.timeline
        content.userInfo = [NotifyNotice.originKey: notice.origin, NotifyNotice.timelineKey: notice.timeline]
        let request = UNNotificationRequest(identifier: notice.id, content: content, trigger: nil)
        // No actor hop or suspension between the live delivery check and submitting this request.
        try await withCheckedThrowingContinuation { (completion: CheckedContinuation<Void, Error>) in
            center.add(request) { error in
                if let error { completion.resume(throwing: error) } else { completion.resume() }
            }
        }
        // A lock/session/preference change may occur while iOS accepts it. clear() withdraws already accepted
        // notices; this second check also withdraws a request whose acceptance completed after that cleanup.
        if current != generation || Task.isCancelled || delivery() != notice {
            center.removePendingNotificationRequests(withIdentifiers: [notice.id])
            center.removeDeliveredNotifications(withIdentifiers: [notice.id])
        }
    }

    func clear() {
        generation = UUID()
        let center = UNUserNotificationCenter.current()
        center.removeAllPendingNotificationRequests()
        center.removeAllDeliveredNotifications()
    }
}

/// Authorization objects stay inside these functions; only Sendable values cross.
nonisolated enum SystemNotificationCenter {
    @concurrent static func authorization() async -> NotifyAccess {
        let settings = await UNUserNotificationCenter.current().notificationSettings()
        return NotifyAccess(settings.authorizationStatus)
    }

    @concurrent static func request() async throws -> Bool {
        try await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound])
    }
}

/// The opportunistic BGAppRefreshTask. SwiftUI registers the handler (`FerryApp`); iOS decides when it runs.
enum FerryBackgroundRefresh {
    static let identifier = "com.max1874.ferrydrop.refresh"

    static func submit() throws {
        guard UIApplication.shared.backgroundRefreshStatus == .available else {
            throw TransferIssue("Background App Refresh is off for FerryDrop. Ferry can check only while it is open.")
        }
        let request = BGAppRefreshTaskRequest(identifier: identifier)
        request.earliestBeginDate = Date(timeIntervalSinceNow: 15 * 60)
        try BGTaskScheduler.shared.submit(request)
    }

    static func cancel() { BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: identifier) }
}

/// Settings → Timeline & sending → Notifications. Every option belongs to this installation.
struct NotificationSettingsSection: View {
    let model: AppModel
    var prefs = NotifyPreferences()
    @Environment(\.openURL) private var openURL
    @Environment(\.scenePhase) private var scenePhase

    private var catalog: [TimelineInfo] { model.timelines.isEmpty ? [model.timeline] : model.timelines }

    var body: some View {
        Section {
            Toggle(isOn: option(prefs.$agentReplies)) {
                Text("Agent replies")
                Text("Notify when the Agent replies and you aren’t viewing its timeline.")
            }
            .task { await model.refreshNotificationAccess() }
            .onChange(of: scenePhase) { _, phase in
                // Returning from the system Settings app may have changed the permission.
                if phase == .active { Task { await model.refreshNotificationAccess() } }
            }
            Toggle(isOn: option(prefs.$newMessages)) {
                Text("New messages")
                Text("Notify for messages from your other devices.")
            }
            if prefs.newMessages {
                Picker("Timelines", selection: option(prefs.$allTimelines, asks: false)) {
                    Text("All timelines").tag(true)
                    Text("Selected timelines").tag(false)
                }
                if !prefs.allTimelines {
                    ForEach(catalog) { timeline in
                        Toggle(isOn: chosen(timeline.id)) {
                            Text(verbatim: timeline.name)
                            if timeline.protected { Text("Managed") }
                        }
                    }
                }
                Picker("Notify for", selection: option(prefs.$filesOnly, asks: false)) {
                    Text("Messages and files").tag(false)
                    Text("Files only").tag(true)
                }
            }
            if catalog.contains(where: { prefs.mutedIDs.contains($0.id) }) {
                Text("Muted timelines do not notify, including Agent replies. Unmute them from their More options menu.")
                    .font(.footnote).foregroundStyle(.secondary)
            }
            Toggle("Show message preview", isOn: option(prefs.$showPreview, asks: false))
            if prefs.showPreview && model.localLock.enabled {
                Text("Previews stay hidden while the local lock is on.").font(.footnote).foregroundStyle(.secondary)
            }
            if model.notificationAccess == .denied {
                Text("Notifications are blocked. Allow them in iOS settings.").font(.footnote).foregroundStyle(.red)
                Button("Open Settings") {
                    if let url = URL(string: UIApplication.openNotificationSettingsURLString) { openURL(url) }
                }
            }
            if let issue = model.notificationIssue { Text(issue).font(.footnote).foregroundStyle(.red) }
            if model.plainFeed {
                Text("This Ferry server cannot be checked for notifications. Update your Ferry server to use them.")
                    .font(.footnote).foregroundStyle(.secondary)
            }
        } header: {
            SettingsSectionHeader(title: "Notifications", scope: "This device")
        } footer: {
            Text("iOS decides when Ferry can check in the background; notifications may be late.")
        }
    }

    /// Turning Agent replies or New messages on is the explicit action that may ask for permission.
    private func option(_ value: Binding<Bool>, asks: Bool = true) -> Binding<Bool> {
        Binding(get: { value.wrappedValue }, set: { on in
            value.wrappedValue = on
            model.notificationPreferencesChanged(turnedOn: asks && on)
        })
    }

    private func chosen(_ id: String) -> Binding<Bool> {
        Binding(get: { prefs.selectedIDs.contains(id) && !prefs.mutedIDs.contains(id) }, set: { on in
            var ids = prefs.selectedIDs
            if on {
                ids.insert(id)
                var muted = prefs.mutedIDs; muted.remove(id); prefs.mutedIDs = muted
            } else { ids.remove(id) }
            prefs.selectedIDs = ids
            model.notificationPreferencesChanged(turnedOn: false)
        })
    }
}
