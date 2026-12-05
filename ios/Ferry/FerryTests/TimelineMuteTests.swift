import XCTest
@testable import Ferry

@MainActor final class TimelineMuteTests: XCTestCase {
    func testMutesAreScopedToOneOriginAndSuppressAgentRepliesToo() throws {
        let origin = "http://127.0.0.1:8080", another = "http://127.0.0.1:9090"
        let stored = NotifyMuteStore.storing(["default", MuteFeatureFixture.agent], origin: origin, in: "")
        XCTAssertEqual(NotifyMuteStore.ids(stored, origin: origin), ["default", MuteFeatureFixture.agent])
        XCTAssertTrue(NotifyMuteStore.ids(stored, origin: another).isEmpty)
        let both = NotifyMuteStore.storing([MuteFeatureFixture.work], origin: another, in: stored)
        XCTAssertEqual(NotifyMuteStore.ids(both, origin: origin), ["default", MuteFeatureFixture.agent])
        XCTAssertEqual(NotifyMuteStore.ids(both, origin: another), [MuteFeatureFixture.work])
        var settings = NotifySettings()
        settings.newMessages = true
        settings.muted = ["default", MuteFeatureFixture.agent]
        let agent = TimelineInfo(id: MuteFeatureFixture.agent, name: "Agent", protected: true)
        XCTAssertFalse(settings.tracks(agent))
        XCTAssertFalse(settings.tracks(.defaultTimeline))
        let reply = try MuteFeatureFixture.message(text: "done", agent: true)
        XCTAssertNil(NotifyRules.kind(of: reply, in: agent, settings: settings, viewing: false))
        XCTAssertNil(NotifyRules.kind(of: try MuteFeatureFixture.message(), in: .defaultTimeline, settings: settings, viewing: false))
        settings.muted = []
        XCTAssertEqual(NotifyRules.kind(of: reply, in: agent, settings: settings, viewing: false), .agentReply)
    }

    func testHeaderUnmuteAddsTheTimelineToSelectedNotifications() async throws {
        let service = try MuteFeatureService()
        let (model, defaults, suite) = try await connected(service)
        defer { model.setActive(false); defaults.removePersistentDomain(forName: suite) }
        defaults.set(true, forKey: NotifySettings.Key.newMessages)
        defaults.set(false, forKey: NotifySettings.Key.allTimelines)
        defaults.set(false, forKey: NotifySettings.Key.agentReplies)
        XCTAssertFalse(NotifySettings(defaults: defaults).tracks(.defaultTimeline))
        model.toggleTimelineMute()
        XCTAssertTrue(NotifySettings(defaults: defaults).selected.contains("default"))
        XCTAssertTrue(NotifySettings(defaults: defaults).tracks(.defaultTimeline))
        model.toggleTimelineMute()
        XCTAssertTrue(NotifySettings(defaults: defaults).muted.contains("default"))
        XCTAssertFalse(NotifySettings(defaults: defaults).tracks(.defaultTimeline))
        model.toggleTimelineMute()
        XCTAssertFalse(NotifySettings(defaults: defaults).muted.contains("default"))
        XCTAssertTrue(NotifySettings(defaults: defaults).tracks(.defaultTimeline))
    }

    private func connected(_ service: MuteFeatureService) async throws -> (AppModel, UserDefaults, String) {
        let suite = "TimelineMuteTests." + UUID().uuidString
        let defaults = UserDefaults(suiteName: suite)!
        defaults.removePersistentDomain(forName: suite)
        let model = AppModel(client: service, credentials: MuteFeatureCredentials(), defaults: defaults)
        model.serverAddress = "http://127.0.0.1:8080"
        await model.connect()
        XCTAssertEqual(model.phase, .connected)
        return (model, defaults, suite)
    }
}

private enum MuteFeatureFixture {
    static let messageID = String(repeating: "a", count: 32)
    static let work = String(repeating: "b", count: 32)
    static let agent = String(repeating: "c", count: 32)
    static let link = "https://github.com/max1874/ferry"

    static func message(id: String = MuteFeatureFixture.messageID, text: String = MuteFeatureFixture.link, edit: Int64 = 0,
                        agent: Bool = false) throws -> MessagePayload {
        var object: [String: Any] = ["id": id, "sequence": 1, "kind": "text", "text": text,
                                     "sender_name": "Other phone", "created_at": "2026-12-05T10:00:00Z",
                                     "edit_sequence": edit]
        if agent { object["agent"] = true }
        return try JSONDecoder().decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: object))
    }
}

@MainActor private final class MuteFeatureService: FerryServicing {
    let device = Device(id: "ios-test", name: "Test phone", createdAt: "2026-12-05T10:00:00Z")
    var current: MessagePayload
    var catalog: [TimelineInfo] = [.defaultTimeline, TimelineInfo(id: MuteFeatureFixture.work, name: "Work"),
                                  TimelineInfo(id: MuteFeatureFixture.agent, name: "Agent", protected: true)]

    init(text: String = MuteFeatureFixture.link) throws { current = try MuteFeatureFixture.message(text: text) }
    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim { AccessClaim(device: device, token: "test") }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func sessionInfo(endpoint: ServerEndpoint, token: String) async throws -> SessionPayload {
        var info = SessionPayload(device: device)
        info.supportsHistory = true
        return info
    }
    func timelines(endpoint: ServerEndpoint, token: String) async throws -> [TimelineInfo] { catalog }
    func history(endpoint: ServerEndpoint, token: String, favorites: Bool, before: Int64) async throws -> HistorySnapshot {
        let row = try JSONSerialization.jsonObject(with: JSONEncoder().encode(current))
        let object: [String: Any] = ["messages": [row], "favorite_changes": [Any](), "has_more": false, "next_before": 0,
                                     "next_cursor": 1, "next_retraction_cursor": 0, "next_edit_cursor": current.editSequence, "next_favorite_cursor": 0]
        return try JSONDecoder().decode(HistorySnapshot.self, from: JSONSerialization.data(withJSONObject: object))
    }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64) async throws -> MessagesPage {
        MessagesPage(messages: [], nextCursor: max(after, 1), supportsEdits: true)
    }
    func message(endpoint: ServerEndpoint, token: String, sequence: Int64, liveOnly: Bool) async throws -> MessagePayload? { current }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { throw FerryClient.ClientError.invalidResponse }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload { throw FerryClient.ClientError.invalidResponse }

}

@MainActor private final class MuteFeatureCredentials: CredentialStoring {
    private var value: String?
    func token(for origin: String) throws -> String? { value }
    func save(token: String, for origin: String) throws { value = token }
    func removeToken(for origin: String) throws { value = nil }
    func removeAll() throws { value = nil }
}
