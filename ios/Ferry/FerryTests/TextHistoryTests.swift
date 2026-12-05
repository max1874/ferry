import XCTest
@testable import Ferry

@MainActor final class TextHistoryTests: XCTestCase {
    func testTextHistoryRequiresTheRequestedMessageAndStrictlyDescendingPaging() throws {
        let page = try HistoryFeatureFixture.history(current: 8, revisions: [(8, "current"), (4, "previous")], more: true, next: 4)
        try page.validate(message: HistoryFeatureFixture.messageID, before: nil)
        let earlier = try HistoryFeatureFixture.history(current: 8, revisions: [(2, "older"), (0, "original")])
        try earlier.validate(message: HistoryFeatureFixture.messageID, before: 4)
        XCTAssertThrowsError(try page.validate(message: HistoryFeatureFixture.work, before: nil))
        XCTAssertThrowsError(try page.validate(message: HistoryFeatureFixture.messageID, before: 8), "Paging is exclusive")
        XCTAssertThrowsError(try HistoryFeatureFixture.history(current: 8, revisions: [(4, "a"), (4, "b")])
            .validate(message: HistoryFeatureFixture.messageID, before: nil))
        XCTAssertThrowsError(try HistoryFeatureFixture.history(current: 8, revisions: [(4, "a")], more: true, next: 3)
            .validate(message: HistoryFeatureFixture.messageID, before: nil))
        XCTAssertThrowsError(try HistoryFeatureFixture.history(current: 1, revisions: [(2, "future")])
            .validate(message: HistoryFeatureFixture.messageID, before: nil))
        XCTAssertNil(earlier.revisions.last?.editedAt, "Old baseline dates may be unavailable")
    }

    func testRestorationUsesTheCurrentReviewedVersionWithoutRewritingTheOriginalSender() async throws {
        let service = try HistoryFeatureService()
        let (model, defaults, suite) = try await connected(service)
        defer { model.setActive(false); defaults.removePersistentDomain(forName: suite) }
        let original = try XCTUnwrap(model.messages.first)
        try await model.editText(original, text: "Changed text")
        let current = try XCTUnwrap(model.messages.first)
        let history = try await model.textHistory(for: current)
        let restored = try XCTUnwrap(history.revisions.last).text
        XCTAssertEqual(model.messages.first?.text, "Changed text", "Reading history does not publish an edit")
        try await model.editText(current, text: restored)
        XCTAssertEqual(service.expectedVersions, [0, 1])
        XCTAssertEqual(model.messages.first?.text, original.text)
        XCTAssertEqual(model.messages.first?.senderName, original.senderName)
    }

    private func connected(_ service: HistoryFeatureService) async throws -> (AppModel, UserDefaults, String) {
        let suite = "MessageHistoryFeaturesTests." + UUID().uuidString
        let defaults = UserDefaults(suiteName: suite)!
        defaults.removePersistentDomain(forName: suite)
        let model = AppModel(client: service, credentials: HistoryFeatureCredentials(), defaults: defaults)
        model.serverAddress = "http://127.0.0.1:8080"
        await model.connect()
        XCTAssertEqual(model.phase, .connected)
        return (model, defaults, suite)
    }
}

private enum HistoryFeatureFixture {
    static let messageID = String(repeating: "a", count: 32)
    static let work = String(repeating: "b", count: 32)
    static let link = "https://github.com/max1874/ferry"

    static func message(id: String = HistoryFeatureFixture.messageID, text: String = HistoryFeatureFixture.link, edit: Int64 = 0,
                        agent: Bool = false) throws -> MessagePayload {
        var object: [String: Any] = ["id": id, "sequence": 1, "kind": "text", "text": text,
                                     "sender_name": "Other phone", "created_at": "2026-12-05T10:00:00Z",
                                     "edit_sequence": edit]
        if agent { object["agent"] = true }
        return try JSONDecoder().decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: object))
    }

    static func history(current: Int64, revisions: [(Int64, String)], more: Bool = false, next: Int64 = 0) throws -> TextHistoryPage {
        let object: [String: Any] = ["message_id": messageID, "current_edit_sequence": current,
                                     "revisions": revisions.map { ["edit_sequence": $0.0, "text": $0.1, "edited_by": "Other phone"] as [String: Any] },
                                     "has_more": more, "next_before": next]
        return try JSONDecoder().decode(TextHistoryPage.self, from: JSONSerialization.data(withJSONObject: object))
    }
}


@MainActor private final class HistoryFeatureService: FerryServicing {
    let device = Device(id: "ios-test", name: "Test phone", createdAt: "2026-12-05T10:00:00Z")
    var current: MessagePayload
    var expectedVersions: [Int64] = []
    init(text: String = HistoryFeatureFixture.link) throws { current = try HistoryFeatureFixture.message(text: text) }
    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim { AccessClaim(device: device, token: "test") }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func sessionInfo(endpoint: ServerEndpoint, token: String) async throws -> SessionPayload {
        var info = SessionPayload(device: device)
        info.supportsHistory = true
        info.supportsTextHistory = true
        return info
    }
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
    func editText(endpoint: ServerEndpoint, token: String, original: MessagePayload, text: String) async throws -> MessagePayload {
        expectedVersions.append(original.editSequence)
        current = try HistoryFeatureFixture.message(text: text, edit: current.editSequence + 1)
        return current
    }
    func textHistory(endpoint: ServerEndpoint, token: String, message: String, before: Int64?) async throws -> TextHistoryPage {
        try HistoryFeatureFixture.history(current: current.editSequence,
                                       revisions: [(current.editSequence, current.text ?? ""), (0, HistoryFeatureFixture.link)])
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { throw FerryClient.ClientError.invalidResponse }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload { throw FerryClient.ClientError.invalidResponse }
}

@MainActor private final class HistoryFeatureCredentials: CredentialStoring {
    private var value: String?
    func token(for origin: String) throws -> String? { value }
    func save(token: String, for origin: String) throws { value = token }
    func removeToken(for origin: String) throws { value = nil }
    func removeAll() throws { value = nil }
}
