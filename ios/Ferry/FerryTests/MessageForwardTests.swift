import XCTest
@testable import Ferry

@MainActor final class MessageForwardTests: XCTestCase {
    func testForwardingCreatesACopyWithoutSwitchingOrClearingDraftsAndFiles() async throws {
        let service = try ForwardFeatureService()
        let (model, defaults, suite) = try await connected(service)
        defer { model.setActive(false); defaults.removePersistentDomain(forName: suite) }
        model.draft = "keep my unsent text"
        model.queueTextFile("keep my unsent file")
        let queued = model.files.map(\.id), source = try XCTUnwrap(model.messages.first)
        let outcome = try await model.forwardText(source, to: service.catalog[1], requestID: ForwardFeatureFixture.request, expectedBinding: nil)
        guard case .shared = outcome else { return XCTFail("Expected a confirmed new copy") }
        XCTAssertEqual(service.forwarded, [(ForwardFeatureFixture.work + ":" + (source.text ?? ""))])
        XCTAssertEqual(model.timeline.id, "default")
        XCTAssertEqual(model.draft, "keep my unsent text")
        XCTAssertEqual(model.files.map(\.id), queued)
        XCTAssertEqual(model.messages.map(\.id), [source.id])
    }

    func testForwardingToAgentUsesLiteralPromptAndAnUncertainOutcomeCanOnlyBeRead() async throws {
        let service = try ForwardFeatureService(text: "/status")
        let (model, defaults, suite) = try await connected(service)
        defer { model.setActive(false); defaults.removePersistentDomain(forName: suite) }
        service.failAfterDispatch = true
        let source = try XCTUnwrap(model.messages.first)
        let outcome = try await model.forwardText(source, to: service.catalog[2], requestID: ForwardFeatureFixture.request,
                                                  expectedBinding: ForwardFeatureFixture.binding)
        guard case .uncertain(_, let request) = outcome else { return XCTFail("A timed-out POST is not a rejection") }
        XCTAssertEqual(request, ForwardFeatureFixture.request)
        let submitted = try XCTUnwrap(service.interactions.first)
        XCTAssertEqual(submitted["kind"] as? String, "prompt", "Forwarding never runs a slash command")
        XCTAssertEqual(submitted["text"] as? String, "/status")
        XCTAssertEqual(submitted["revision"] as? String, ForwardFeatureFixture.binding)
        _ = try await model.forwardingReceipt(ForwardFeatureFixture.request, timeline: ForwardFeatureFixture.agent)
        XCTAssertEqual(service.interactions.count, 1, "Reading a receipt never resends")
        XCTAssertEqual(service.receiptReads, 1)
    }

    func testForwardingRejectsChangedSourceAndRemovedDestinationsBeforeSending() async throws {
        let service = try ForwardFeatureService()
        let (model, defaults, suite) = try await connected(service)
        defer { model.setActive(false); defaults.removePersistentDomain(forName: suite) }
        let source = try XCTUnwrap(model.messages.first), target = service.catalog[1]
        service.current = try ForwardFeatureFixture.message(text: "changed", edit: 1)
        do {
            _ = try await model.forwardText(source, to: target, requestID: ForwardFeatureFixture.request, expectedBinding: nil)
            XCTFail("A changed source must be reviewed")
        } catch {}
        XCTAssertTrue(service.forwarded.isEmpty)
        service.current = source
        service.catalog.removeAll { $0.id == target.id }
        do {
            _ = try await model.forwardText(source, to: target, requestID: ForwardFeatureFixture.request, expectedBinding: nil)
            XCTFail("A removed destination must not fall back to Default")
        } catch {}
        XCTAssertTrue(service.forwarded.isEmpty)
    }

    func testForwardingRejectsOfflineOrChangedAgentBindingBeforeDispatch() async throws {
        let service = try ForwardFeatureService()
        let (model, defaults, suite) = try await connected(service)
        defer { model.setActive(false); defaults.removePersistentDomain(forName: suite) }
        let source = try XCTUnwrap(model.messages.first), agent = service.catalog[2]
        service.online = false
        do {
            _ = try await model.forwardText(source, to: agent, requestID: ForwardFeatureFixture.request, expectedBinding: ForwardFeatureFixture.binding)
            XCTFail("Offline Agent cannot receive a turn")
        } catch {}
        service.online = true
        do {
            _ = try await model.forwardText(source, to: agent, requestID: ForwardFeatureFixture.request, expectedBinding: "stale-binding")
            XCTFail("A changed binding must be reviewed")
        } catch {}
        XCTAssertTrue(service.interactions.isEmpty)
    }

    private func connected(_ service: ForwardFeatureService) async throws -> (AppModel, UserDefaults, String) {
        let suite = "MessageForwardTests." + UUID().uuidString
        let defaults = UserDefaults(suiteName: suite)!
        defaults.removePersistentDomain(forName: suite)
        let model = AppModel(client: service, credentials: ForwardFeatureCredentials(), defaults: defaults)
        model.serverAddress = "http://127.0.0.1:8080"
        await model.connect()
        try await model.refreshForwardingDestinations()
        XCTAssertEqual(model.phase, .connected)
        return (model, defaults, suite)
    }
}

private enum ForwardFeatureFixture {
    static let messageID = String(repeating: "a", count: 32)
    static let work = String(repeating: "b", count: 32)
    static let agent = String(repeating: "c", count: 32)
    static let binding = String(repeating: "d", count: 32)
    static let request = String(repeating: "e", count: 32)
    static let link = "https://github.com/max1874/ferry"

    static func message(id: String = ForwardFeatureFixture.messageID, text: String = ForwardFeatureFixture.link, edit: Int64 = 0,
                        agent: Bool = false) throws -> MessagePayload {
        var object: [String: Any] = ["id": id, "sequence": 1, "kind": "text", "text": text,
                                     "sender_name": "Other phone", "created_at": "2026-12-05T10:00:00Z",
                                     "edit_sequence": edit]
        if agent { object["agent"] = true }
        return try JSONDecoder().decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: object))
    }
}

@MainActor private final class ForwardFeatureService: FerryServicing {
    let device = Device(id: "ios-test", name: "Test phone", createdAt: "2026-12-05T10:00:00Z")
    var current: MessagePayload
    var catalog: [TimelineInfo] = [.defaultTimeline, TimelineInfo(id: ForwardFeatureFixture.work, name: "Work"),
                                  TimelineInfo(id: ForwardFeatureFixture.agent, name: "Agent", protected: true)]
    var forwarded: [String] = []
    var interactions: [[String: Any]] = []
    var receiptReads = 0
    var failAfterDispatch = false
    var online = true

    init(text: String = ForwardFeatureFixture.link) throws { current = try ForwardFeatureFixture.message(text: text) }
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
    func forwardText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload {
        forwarded.append(endpoint.timeline + ":" + text)
        if failAfterDispatch { throw URLError(.timedOut) }
        return try ForwardFeatureFixture.message(id: String(repeating: "f", count: 32), text: text)
    }
    func localAI(endpoint: ServerEndpoint, token: String, enabled: Bool?, revision: String?) async throws -> LocalAIStatus {
        let object: [String: Any] = ["enabled": true, "timeline_id": ForwardFeatureFixture.agent, "timeline_name": "Agent",
                                     "revision": ForwardFeatureFixture.binding, "can_operate": true, "online": online,
                                     "commands": [["command": "status", "description": "Status"]]]
        return try JSONDecoder().decode(LocalAIStatus.self, from: JSONSerialization.data(withJSONObject: object))
    }
    func submitInteraction(endpoint: ServerEndpoint, token: String, timeline: String, body: Data, id: String) async throws -> AIReceipt {
        interactions.append(try XCTUnwrap(JSONSerialization.jsonObject(with: body) as? [String: Any]))
        if failAfterDispatch { throw URLError(.timedOut) }
        return AIReceipt(id: id, state: "queued")
    }
    func interactionReceipt(endpoint: ServerEndpoint, token: String, timeline: String, id: String) async throws -> AIReceipt {
        receiptReads += 1
        return AIReceipt(id: id, state: "queued")
    }
}

@MainActor private final class ForwardFeatureCredentials: CredentialStoring {
    private var value: String?
    func token(for origin: String) throws -> String? { value }
    func save(token: String, for origin: String) throws { value = token }
    func removeToken(for origin: String) throws { value = nil }
    func removeAll() throws { value = nil }
}
