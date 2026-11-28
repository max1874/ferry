import XCTest
@testable import Ferry

private enum Notify {
    static let work = String(repeating: "a", count: 32)
    static let agent = String(repeating: "b", count: 32)
    static let workInfo = TimelineInfo(id: work, name: "Work")
    static let agentInfo = TimelineInfo(id: agent, name: "Agent", protected: true)

    static func row(_ sequence: Int64, text: String? = "hello", file: String? = nil, own: Bool = false, agent: Bool = false,
                    sender: String = "Pixel") throws -> MessagePayload {
        var object: [String: Any] = ["id": String(format: "%032llx", sequence), "sequence": sequence, "sender_name": sender,
                                     "created_at": "2026-11-28T00:00:00Z", "is_current_device": own]
        if let file {
            object["kind"] = "file"
            object["file"] = ["name": file, "media_type": "image/jpeg", "size": 4, "download_url": "/api/v1/files/x"]
        } else {
            object["kind"] = "text"
            object["text"] = text ?? ""
        }
        if agent { object["agent"] = true }
        return try JSONDecoder().decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: object))
    }

    /// The head page a seed reads: one old row from another device and the timeline's high-water marks.
    static func snapshot(next: Int64, retraction: Int64) throws -> HistorySnapshot {
        var rows: [[String: Any]] = []
        if next > 0 {
            rows = [["id": String(format: "%032llx", next), "sequence": next, "kind": "text", "text": "old news",
                     "sender_name": "Pixel", "created_at": "2026-11-27T00:00:00Z"]]
        }
        let object: [String: Any] = ["messages": rows, "has_more": false, "next_before": 0, "favorite_changes": [Any](),
                                     "next_cursor": next, "next_retraction_cursor": retraction, "next_edit_cursor": 0, "next_favorite_cursor": 0]
        return try JSONDecoder().decode(HistorySnapshot.self, from: JSONSerialization.data(withJSONObject: object))
    }

    static func defaults() -> (UserDefaults, String) {
        let suite = "FerryTests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)!
        defaults.removePersistentDomain(forName: suite)
        return (defaults, suite)
    }
}

extension FerryTests {
    // MARK: Preferences

    func testNotificationPreferencesStartWithAgentRepliesOnly() {
        let (defaults, suite) = Notify.defaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let settings = NotifySettings(defaults: defaults)
        XCTAssertEqual(settings, NotifySettings())
        XCTAssertTrue(settings.agentReplies)
        XCTAssertFalse(settings.newMessages)
        XCTAssertTrue(settings.allTimelines)
        XCTAssertTrue(settings.selected.isEmpty)
        XCTAssertFalse(settings.filesOnly)
        XCTAssertFalse(settings.showPreview)

        defaults.set(false, forKey: NotifySettings.Key.agentReplies)
        defaults.set(true, forKey: NotifySettings.Key.newMessages)
        defaults.set(false, forKey: NotifySettings.Key.allTimelines)
        defaults.set("default,not-a-timeline,\(Notify.work)", forKey: NotifySettings.Key.selected)
        let stored = NotifySettings(defaults: defaults)
        XCTAssertFalse(stored.agentReplies)
        XCTAssertTrue(stored.newMessages)
        XCTAssertEqual(stored.selected, ["default", Notify.work], "Only timeline IDs survive in the checklist")
        XCTAssertTrue(stored.tracks(Notify.workInfo))
        XCTAssertFalse(stored.tracks(Notify.agentInfo), "Neither selected nor followed through Agent replies")
    }

    // MARK: Decision

    func testNotificationDecisionSkipsOwnViewedAndFilteredMessages() throws {
        let text = try Notify.row(8), file = try Notify.row(9, file: "photo.jpg"), own = try Notify.row(10, own: true)
        let reply = try Notify.row(11, text: "Done.", agent: true, sender: "Agent")
        let ownReply = try Notify.row(12, own: true, agent: true)
        func kind(_ row: MessagePayload, _ timeline: TimelineInfo, _ settings: NotifySettings, viewing: Bool = false) -> NotifyKind? {
            NotifyRules.kind(of: row, in: timeline, settings: settings, viewing: viewing)
        }
        var settings = NotifySettings()
        XCTAssertNil(kind(text, Notify.workInfo, settings), "New messages is off by default")
        XCTAssertEqual(kind(reply, Notify.agentInfo, settings), .agentReply)
        XCTAssertNil(kind(reply, Notify.agentInfo, settings, viewing: true), "Never for the timeline being viewed")
        XCTAssertNil(kind(ownReply, Notify.agentInfo, settings), "Never for this device's rows")

        settings.newMessages = true
        XCTAssertEqual(kind(text, Notify.workInfo, settings), .newMessage)
        XCTAssertEqual(kind(file, Notify.workInfo, settings), .newMessage)
        XCTAssertNil(kind(own, Notify.workInfo, settings))
        XCTAssertNil(kind(text, Notify.workInfo, settings, viewing: true))
        XCTAssertEqual(kind(text, Notify.agentInfo, settings), .newMessage, "Another device's prompt is an ordinary message")

        settings.filesOnly = true
        XCTAssertNil(kind(text, Notify.workInfo, settings))
        XCTAssertEqual(kind(file, Notify.workInfo, settings), .newMessage)
        XCTAssertEqual(kind(reply, Notify.agentInfo, settings), .agentReply, "Files only filters New messages, not Agent replies")

        settings.filesOnly = false
        settings.allTimelines = false
        XCTAssertNil(kind(text, Notify.workInfo, settings))
        XCTAssertFalse(settings.tracks(Notify.workInfo))
        settings.selected = [Notify.work]
        XCTAssertEqual(kind(text, Notify.workInfo, settings), .newMessage)
        XCTAssertTrue(settings.tracks(Notify.workInfo))

        settings.agentReplies = false
        settings.selected = [Notify.work, Notify.agent]
        XCTAssertNil(kind(reply, Notify.agentInfo, settings), "Agent replies off: a reply never counts as a new message")
        XCTAssertEqual(kind(text, Notify.agentInfo, settings), .newMessage)
        XCTAssertTrue(settings.tracks(Notify.agentInfo))
    }

    func testNotificationTextShowsPreviewOnlyWhenChosenAndNeverUnderTheLocalLock() throws {
        let long = String(repeating: "é", count: 150)
        let text = try Notify.row(8, text: "  \(long)\n"), file = try Notify.row(9, file: "photo.jpg")
        let reply = try Notify.row(10, text: "Done.", agent: true, sender: "Agent")
        var settings = NotifySettings()
        XCTAssertEqual(NotifyRules.text(for: .newMessage, message: text, timeline: Notify.workInfo, settings: settings, lockEnabled: false),
                       NotifyText(title: "New message in Work", body: ""))
        XCTAssertEqual(NotifyRules.text(for: .agentReply, message: reply, timeline: Notify.agentInfo, settings: settings, lockEnabled: false),
                       NotifyText(title: "The Agent replied", body: ""))

        settings.showPreview = true
        XCTAssertEqual(NotifyRules.text(for: .newMessage, message: text, timeline: Notify.workInfo, settings: settings, lockEnabled: false),
                       NotifyText(title: "Work", body: "Pixel: " + String(repeating: "é", count: 100) + "…"))
        XCTAssertEqual(NotifyRules.text(for: .newMessage, message: file, timeline: Notify.workInfo, settings: settings, lockEnabled: false),
                       NotifyText(title: "Work", body: "Pixel: photo.jpg"))
        XCTAssertEqual(NotifyRules.text(for: .agentReply, message: reply, timeline: Notify.agentInfo, settings: settings, lockEnabled: false),
                       NotifyText(title: "Agent", body: "Agent: Done."))
        XCTAssertEqual(NotifyRules.text(for: .newMessage, message: text, timeline: Notify.workInfo, settings: settings, lockEnabled: true),
                       NotifyText(title: "New message in Work", body: ""), "The local lock hides every preview")
        XCTAssertEqual(NotifyRules.text(for: .agentReply, message: reply, timeline: Notify.agentInfo, settings: settings, lockEnabled: true),
                       NotifyText(title: "The Agent replied", body: ""))
        XCTAssertEqual(NotifyNotice(kind: .agentReply, text: NotifyText(title: "t", body: ""), origin: "http://x", timeline: Notify.agent).id,
                       "ferry.agent.\(Notify.agent)")
    }

    // MARK: Cursors

    func testNotificationCursorsOnlyMoveForwardAndBelongToOneDevice() {
        let (defaults, suite) = Notify.defaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let owner = NotifyCursors.owner(origin: "http://127.0.0.1:8080", device: "ios")
        var cursors = NotifyCursors.load(defaults, owner: owner)
        cursors.advance(Notify.work, to: NotifyCursor(message: 9, retraction: 2))
        cursors.advance(Notify.work, to: NotifyCursor(message: 7, retraction: 3))
        cursors.advance(Notify.agent, to: NotifyCursor(message: 4, retraction: 0))
        cursors.save(defaults)
        XCTAssertEqual(NotifyCursors.load(defaults, owner: owner).timelines,
                       [Notify.work: NotifyCursor(message: 9, retraction: 3), Notify.agent: NotifyCursor(message: 4, retraction: 0)])
        XCTAssertTrue(NotifyCursors.load(defaults, owner: NotifyCursors.owner(origin: "http://127.0.0.1:8080", device: "other")).timelines.isEmpty,
                      "Another joined device starts from fresh seeds")
        cursors.keep([Notify.agent])
        XCTAssertEqual(Array(cursors.timelines.keys), [Notify.agent])
    }

    func testNotificationChecksSeedAtNewestThenNotifyOnlyLaterRowsFromOtherDevices() async throws {
        let (defaults, suite) = Notify.defaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        defaults.set(true, forKey: NotifySettings.Key.newMessages)
        let service = NotifyService()
        service.snapshots = ["default": (3, 1), Notify.work: (7, 2), Notify.agent: (4, 0)]
        let poster = RecordingNotifier()
        let model = AppModel(client: service, credentials: MemoryCredentials(), defaults: defaults)
        model.notifier = poster
        model.serverAddress = "http://127.0.0.1:8080"
        await model.connect()
        defer { model.setActive(false) }
        XCTAssertEqual(model.phase, .connected)
        XCTAssertEqual(service.histories, ["default"], "Only the chat's own snapshot so far")

        // First check: seeds from each head page, notifies for none of it, and skips the open, viewed Default.
        var result = await model.checkNotifications()
        XCTAssertEqual(result, .checked)
        XCTAssertEqual(service.histories, ["default", Notify.work, Notify.agent])
        XCTAssertEqual(service.reads, [])
        XCTAssertEqual(poster.posted, [])

        let laptop = try Notify.row(8, text: "from the laptop"), mine = try Notify.row(9, own: true)
        let prompt = try Notify.row(5, own: true), reply = try Notify.row(6, text: "Done.", agent: true, sender: "Agent")
        service.rows[Notify.work] = [laptop, mine]
        service.rows[Notify.agent] = [prompt, reply]
        result = await model.checkNotifications()
        XCTAssertEqual(result, .checked)
        XCTAssertEqual(service.reads, ["\(Notify.work)@7/2", "\(Notify.agent)@4/0"])
        XCTAssertEqual(poster.posted.map(\.id), ["ferry.message.\(Notify.work)", "ferry.agent.\(Notify.agent)"])
        XCTAssertEqual(poster.posted.map(\.title), ["New message in Work", "The Agent replied"])
        XCTAssertEqual(poster.posted.map(\.body), ["", ""], "Previews are off by default")
        XCTAssertEqual(poster.posted.first?.origin, "http://127.0.0.1:8080")
        XCTAssertEqual(poster.posted.first?.timeline, Notify.work)

        // Nothing new: the cursors moved past this device's row too, and nothing repeats.
        result = await model.checkNotifications()
        XCTAssertEqual(result, .checked)
        XCTAssertEqual(Array(service.reads.suffix(2)), ["\(Notify.work)@9/2", "\(Notify.agent)@6/0"])
        XCTAssertEqual(poster.posted.count, 2)

        // Inactive: the open timeline is no longer viewed, so it is followed (seeded first) like any other.
        model.setActive(false)
        result = await model.checkNotifications()
        XCTAssertEqual(result, .checked)
        XCTAssertEqual(service.histories.last, "default")
        XCTAssertEqual(poster.posted.count, 2)

        // The cursors are stored (sequences only) and survive a new model on the same installation.
        let again = AppModel(client: service, credentials: MemoryCredentials(), defaults: defaults)
        again.notifier = poster
        again.serverAddress = "http://127.0.0.1:8080"
        await again.connect()
        defer { again.setActive(false) }
        let reads = service.reads.count
        result = await again.checkNotifications()
        XCTAssertEqual(result, .checked)
        XCTAssertEqual(Array(service.reads.dropFirst(reads)), ["\(Notify.work)@9/2", "\(Notify.agent)@6/0"])
        XCTAssertEqual(poster.posted.count, 2)
    }

    func testNotificationChecksNeedPermissionAndAnEnabledOption() async throws {
        let (defaults, suite) = Notify.defaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let service = NotifyService()
        service.snapshots = ["default": (3, 0), Notify.agent: (4, 0)]
        let poster = RecordingNotifier()
        poster.state = .denied
        let model = AppModel(client: service, credentials: MemoryCredentials(), defaults: defaults)
        model.notifier = poster
        model.serverAddress = "http://127.0.0.1:8080"
        await model.connect()
        defer { model.setActive(false) }

        var result = await model.checkNotifications()
        XCTAssertEqual(result, .skipped)
        XCTAssertEqual(model.notificationAccess, .denied)
        XCTAssertEqual(service.catalogReads, 0, "No reads while notifications are blocked")

        poster.state = .allowed
        defaults.set(false, forKey: NotifySettings.Key.agentReplies)
        result = await model.checkNotifications()
        XCTAssertEqual(result, .skipped)
        XCTAssertEqual(service.catalogReads, 0, "No reads with every option off")

        defaults.set(true, forKey: NotifySettings.Key.agentReplies)
        result = await model.checkNotifications()
        XCTAssertEqual(result, .checked)
        XCTAssertEqual(service.histories, ["default", Notify.agent], "Agent replies alone follows only the managed timeline")
    }

    func testNotificationPermissionIsAskedOnlyAfterAnExplicitActionAndNeverAgainOnceRefused() async {
        let model = makeModel(client: NotifyService())
        let poster = RecordingNotifier()
        poster.state = .notDetermined
        model.notifier = poster
        XCTAssertEqual(model.notificationPermissionWanted, 0)
        model.notificationPreferencesChanged(turnedOn: false)
        XCTAssertEqual(model.notificationPermissionWanted, 0, "Turning an option off or choosing timelines never asks")
        model.notificationPreferencesChanged(turnedOn: true)
        XCTAssertEqual(model.notificationPermissionWanted, 1)
        XCTAssertEqual(poster.requests, 0, "The model only records the action; the app scene asks iOS")

        await model.requestNotificationAccess()
        XCTAssertEqual(poster.requests, 1)
        XCTAssertEqual(model.notificationAccess, .allowed)

        poster.state = .denied
        await model.requestNotificationAccess()
        XCTAssertEqual(poster.requests, 1, "A refusal is never asked again")
        XCTAssertEqual(model.notificationAccess, .denied)
    }
}

@MainActor
private final class RecordingNotifier: LocalNotifying {
    var state = NotifyAccess.allowed
    private(set) var posted: [NotifyNotice] = []
    private(set) var requests = 0

    func authorization() async -> NotifyAccess { state }
    func requestAuthorization() async throws -> Bool {
        requests += 1
        state = .allowed
        return true
    }
    func post(_ notice: NotifyNotice) async throws { posted.append(notice) }
}

/// Default (open in the chat), Work and the managed Agent timeline. Records only what notification checks read.
@MainActor
private final class NotifyService: ScriptedServiceAPI {
    private let device = Device(id: "ios", name: "Test iPhone", createdAt: "2026-11-28T00:00:00Z")
    var snapshots: [String: (Int64, Int64)] = [:]
    var rows: [String: [MessagePayload]] = [:]
    private(set) var histories: [String] = []
    private(set) var reads: [String] = []
    private(set) var catalogReads = 0

    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim {
        AccessClaim(device: device, token: "token")
    }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func timelines(endpoint: ServerEndpoint, token: String) async throws -> [TimelineInfo] {
        catalogReads += 1
        return [.defaultTimeline, Notify.workInfo, Notify.agentInfo]
    }
    func history(endpoint: ServerEndpoint, token: String, source: HistorySource, before: Int64) async throws -> HistorySnapshot {
        histories.append(endpoint.timeline)
        let marks = snapshots[endpoint.timeline] ?? (0, 0)
        return try Notify.snapshot(next: marks.0, retraction: marks.1)
    }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64) async throws -> MessagesPage {
        MessagesPage(messages: [], nextCursor: after, nextRetractionCursor: afterRetraction)
    }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64?,
                  afterFavorite: Int64?, limit: Int) async throws -> MessagesPage {
        // The chat's own poll asks for edits; a notification check never does.
        guard afterEdit == nil else { return MessagesPage(messages: [], nextCursor: after, nextRetractionCursor: afterRetraction) }
        reads.append("\(endpoint.timeline)@\(after)/\(afterRetraction)")
        let page = (rows[endpoint.timeline] ?? []).filter { $0.sequence > after }
        return MessagesPage(messages: page, nextCursor: page.last?.sequence ?? after, nextRetractionCursor: afterRetraction)
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { fatalError() }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload { fatalError() }
}
