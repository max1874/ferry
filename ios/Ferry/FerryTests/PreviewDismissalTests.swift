import XCTest
@testable import Ferry

@MainActor final class PreviewDismissalTests: XCTestCase {
    func testDismissedPreviewsSurviveDecodingAndNeverRemoveTheClickableSourceText() throws {
        let urls = ["https://github.com/max1874/ferry", "https://youtu.be/abcdefghijk", "https://www.swift.org/documentation"]
        let text = urls.joined(separator: "\n")
        let old = try PreviewFeatureFixture.message(text: text)
        XCTAssertTrue(old.dismissedPreviews.isEmpty)
        let hidden = try PreviewFeatureFixture.message(text: text, dismissed: urls)
        XCTAssertEqual(hidden.dismissedPreviews, urls)
        let linked = LinkedMessageText(text, dismissed: Set(hidden.dismissedPreviews))
        XCTAssertTrue(linked.cards.isEmpty)
        XCTAssertEqual(String(linked.body.characters), text)
        XCTAssertEqual(linked.body.runs.compactMap(\.link).count, 3, "Removing cards does not remove the links")
        XCTAssertThrowsError(try PreviewFeatureFixture.message(text: text, dismissed: [urls[0], urls[0]]))
        XCTAssertFalse(DismissedPreviews.valid([String(repeating: "x", count: 4097)]))
        XCTAssertEqual(DismissedPreviews.adding([urls[0], urls[1]], to: [urls[0]]), [urls[0], urls[1]])
        let roundTrip = try JSONDecoder().decode(MessagePayload.self, from: JSONEncoder().encode(hidden))
        XCTAssertEqual(roundTrip.dismissedPreviews, urls)
    }

    func testPreviewCacheIncludesRemovalStateAndKeepsRemainingProviders() {
        let text = "https://github.com/max1874/ferry https://www.swift.org/documentation"
        let memory = LinkPreviewMemory()
        let normal = memory.linked(text, previews: true, videos: true)
        XCTAssertEqual(normal.cards.count, 2)
        let hidden = memory.linked(text, previews: true, videos: true, dismissed: ["https://github.com/max1874/ferry"])
        XCTAssertEqual(hidden.cards.map(\.token), ["https://www.swift.org/documentation"])
        XCTAssertEqual(memory.linked(text, previews: true, videos: true).cards.count, 2)
        XCTAssertEqual(memory.linkedCount, 2)
    }

    func testEquivalentProviderLinksCannotBringBackARemovedCard() throws {
        let first = "https://youtu.be/abcdefghijk?t=20"
        let second = "https://www.youtube.com/watch?v=abcdefghijk&t=20"
        let original = LinkedMessageText(first + " " + second)
        XCTAssertEqual(original.cards.count, 1)
        XCTAssertTrue(LinkedMessageText(first + " " + second, dismissed: [first]).cards.isEmpty)
    }

    func testPreviewOnlyAndLaterTextEditsKeepTheCurrentExpectedVersion() async throws {
        let service = try PreviewFeatureService()
        let (model, defaults, suite) = try await connected(service)
        defer { model.setActive(false); defaults.removePersistentDomain(forName: suite) }
        let original = try XCTUnwrap(model.messages.first)
        try await model.editText(original, text: original.text!, dismissedPreviews: [PreviewFeatureFixture.link])
        let hidden = try XCTUnwrap(model.messages.first)
        XCTAssertEqual(hidden.text, original.text)
        XCTAssertEqual(hidden.dismissedPreviews, [PreviewFeatureFixture.link])
        XCTAssertEqual(hidden.editSequence, 1)
        let restored = original.text!
        try await model.editText(hidden, text: restored + "\nRestored")
        XCTAssertEqual(service.expectedVersions, [0, 1], "Restoration compares the current message, never the old revision")
        XCTAssertEqual(model.messages.first?.dismissedPreviews, [PreviewFeatureFixture.link], "A later text edit cannot resurrect a preview")
        XCTAssertEqual(model.messages.count, 1)
    }

    private func connected(_ service: PreviewFeatureService) async throws -> (AppModel, UserDefaults, String) {
        let suite = "MessagePreviewFeaturesTests." + UUID().uuidString
        let defaults = UserDefaults(suiteName: suite)!
        defaults.removePersistentDomain(forName: suite)
        let model = AppModel(client: service, credentials: PreviewFeatureCredentials(), defaults: defaults)
        model.serverAddress = "http://127.0.0.1:8080"
        await model.connect()
        XCTAssertEqual(model.phase, .connected)
        return (model, defaults, suite)
    }
}

private enum PreviewFeatureFixture {
    static let messageID = String(repeating: "a", count: 32)
    static let work = String(repeating: "b", count: 32)
    static let link = "https://github.com/max1874/ferry"

    static func message(id: String = PreviewFeatureFixture.messageID, text: String = PreviewFeatureFixture.link, edit: Int64 = 0,
                        dismissed: [String] = [], agent: Bool = false) throws -> MessagePayload {
        var object: [String: Any] = ["id": id, "sequence": 1, "kind": "text", "text": text,
                                     "sender_name": "Other phone", "created_at": "2026-12-05T10:00:00Z",
                                     "edit_sequence": edit, "dismissed_previews": dismissed]
        if agent { object["agent"] = true }
        return try JSONDecoder().decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: object))
    }
}

@MainActor private final class PreviewFeatureService: FerryServicing {
    let device = Device(id: "ios-test", name: "Test phone", createdAt: "2026-12-05T10:00:00Z")
    var current: MessagePayload
    var expectedVersions: [Int64] = []
    init(text: String = PreviewFeatureFixture.link) throws { current = try PreviewFeatureFixture.message(text: text) }
    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim { AccessClaim(device: device, token: "test") }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func sessionInfo(endpoint: ServerEndpoint, token: String) async throws -> SessionPayload {
        var info = SessionPayload(device: device)
        info.supportsHistory = true
        info.supportsPreviewDismissal = true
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
    func editText(endpoint: ServerEndpoint, token: String, original: MessagePayload, text: String, dismissedPreviews: [String]) async throws -> MessagePayload {
        expectedVersions.append(original.editSequence)
        current = try PreviewFeatureFixture.message(text: text, edit: current.editSequence + 1,
                                                 dismissed: DismissedPreviews.adding(dismissedPreviews, to: current.dismissedPreviews))
        return current
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { throw FerryClient.ClientError.invalidResponse }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload { throw FerryClient.ClientError.invalidResponse }
}

@MainActor private final class PreviewFeatureCredentials: CredentialStoring {
    private var value: String?
    func token(for origin: String) throws -> String? { value }
    func save(token: String, for origin: String) throws { value = token }
    func removeToken(for origin: String) throws { value = nil }
    func removeAll() throws { value = nil }
}
