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
        let outcome = try await model.forwardMessage(source, to: service.catalog[1], requestID: ForwardFeatureFixture.request, expectedBinding: nil)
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
        let outcome = try await model.forwardMessage(source, to: service.catalog[2], requestID: ForwardFeatureFixture.request,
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
            _ = try await model.forwardMessage(source, to: target, requestID: ForwardFeatureFixture.request, expectedBinding: nil)
            XCTFail("A changed source must be reviewed")
        } catch {}
        XCTAssertTrue(service.forwarded.isEmpty)
        service.current = source
        service.catalog.removeAll { $0.id == target.id }
        do {
            _ = try await model.forwardMessage(source, to: target, requestID: ForwardFeatureFixture.request, expectedBinding: nil)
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
            _ = try await model.forwardMessage(source, to: agent, requestID: ForwardFeatureFixture.request, expectedBinding: ForwardFeatureFixture.binding)
            XCTFail("Offline Agent cannot receive a turn")
        } catch {}
        service.online = true
        do {
            _ = try await model.forwardMessage(source, to: agent, requestID: ForwardFeatureFixture.request, expectedBinding: "stale-binding")
            XCTFail("A changed binding must be reviewed")
        } catch {}
        XCTAssertTrue(service.interactions.isEmpty)
    }

    func testCopyContractUsesReferencesAndChecksIndependentFileReceipts() throws {
        let text = try ForwardFeatureFixture.message(edit: 7)
        let textBody = try XCTUnwrap(JSONSerialization.jsonObject(with: MessageForwardCopy.body(sourceTimeline: "default", original: text)) as? [String: Any])
        XCTAssertEqual(textBody["source_edit_sequence"] as? Int, 7)
        let source = try ForwardFeatureFixture.file(edit: 9)
        let body = try XCTUnwrap(JSONSerialization.jsonObject(with: MessageForwardCopy.body(sourceTimeline: "default", original: source)) as? [String: Any])
        XCTAssertEqual(Set(body.keys), ["source_timeline_id", "source_message_id", "source_edit_sequence"])
        XCTAssertEqual(body["source_timeline_id"] as? String, "default")
        XCTAssertEqual(body["source_message_id"] as? String, source.id)
        XCTAssertEqual(body["source_edit_sequence"] as? Int, 0, "File menu versions never become text edit preconditions")
        XCTAssertThrowsError(try MessageForwardCopy.body(sourceTimeline: "../files", original: source))
        let copyID = String(repeating: "f", count: 32)
        XCTAssertTrue(MessageForwardCopy.matchesReceipt(try ForwardFeatureFixture.file(id: copyID), original: source))
        XCTAssertFalse(MessageForwardCopy.matchesReceipt(source, original: source), "A copy needs its own stored identity")
        XCTAssertFalse(MessageForwardCopy.matchesReceipt(try ForwardFeatureFixture.file(id: copyID, size: 1), original: source))
        XCTAssertFalse(MessageForwardCopy.matchesReceipt(try ForwardFeatureFixture.file(id: copyID, path: source.file?.downloadURL), original: source),
                       "A receipt cannot keep the original download URL")
    }

    func testFileForwardUsesServerCopyAndKeepsDraftAndSourceTimeline() async throws {
        let service = try ForwardFeatureService(file: true, supportsCopy: true)
        let (model, defaults, suite) = try await connected(service)
        defer { model.setActive(false); defaults.removePersistentDomain(forName: suite) }
        let source = try XCTUnwrap(model.messages.first)
        model.draft = "keep this draft"
        XCTAssertTrue(model.canForward(source))
        let outcome = try await model.forwardMessage(source, to: service.catalog[1], requestID: ForwardFeatureFixture.request, expectedBinding: nil)
        guard case .shared = outcome else { return XCTFail("Expected an acknowledged independent file") }
        XCTAssertEqual(service.copied, ["default:" + source.id + ":" + ForwardFeatureFixture.work])
        XCTAssertTrue(service.forwarded.isEmpty, "File forwarding never uses a text or upload fallback")
        XCTAssertEqual(model.draft, "keep this draft")
        XCTAssertEqual(model.timeline.id, "default")
        XCTAssertEqual(model.messages.map(\.id), [source.id])
    }

    func testFileForwardRequiresCapabilityAndNeverCreatesAnAgentUpload() async throws {
        for supported in [false, true] {
            let service = try ForwardFeatureService(file: true, supportsCopy: supported)
            let (model, defaults, suite) = try await connected(service)
            let source = try XCTUnwrap(model.messages.first)
            XCTAssertEqual(model.canForward(source), supported)
            do {
                let target = service.catalog[supported ? 2 : 1]
                _ = try await model.forwardMessage(source, to: target, requestID: ForwardFeatureFixture.request,
                                                    expectedBinding: ForwardFeatureFixture.binding)
                XCTFail("Unsupported file copy must be refused before dispatch")
            } catch {}
            XCTAssertTrue(service.copied.isEmpty)
            XCTAssertTrue(service.forwarded.isEmpty)
            XCTAssertTrue(service.interactions.isEmpty)
            model.setActive(false); defaults.removePersistentDomain(forName: suite)
        }
    }

    func testChangedFileAndMalformedCopyReceiptCannotBeReportedAsSuccess() async throws {
        let service = try ForwardFeatureService(file: true, supportsCopy: true)
        let (model, defaults, suite) = try await connected(service)
        defer { model.setActive(false); defaults.removePersistentDomain(forName: suite) }
        let source = try XCTUnwrap(model.messages.first)
        service.current = try ForwardFeatureFixture.file(size: 1)
        do {
            _ = try await model.forwardMessage(source, to: service.catalog[1], requestID: ForwardFeatureFixture.request, expectedBinding: nil)
            XCTFail("Changed file metadata must be reviewed before dispatch")
        } catch {}
        XCTAssertTrue(service.copied.isEmpty)
        service.current = source
        service.invalidCopyReceipt = true
        let result = try await model.forwardMessage(source, to: service.catalog[1], requestID: ForwardFeatureFixture.request, expectedBinding: nil)
        guard case .uncertain(_, nil) = result else { return XCTFail("A malformed ACK may follow a committed file copy") }
        XCTAssertEqual(service.copied.count, 1)
    }

    func testMixedForwardKeepsOrderAndStopsAfterAnUncertainFile() async throws {
        let service = try ForwardFeatureService(supportsCopy: true)
        let (model, defaults, suite) = try await connected(service)
        defer { model.setActive(false); defaults.removePersistentDomain(forName: suite) }
        let text = service.current
        let file = try ForwardFeatureFixture.file(id: String(repeating: "1", count: 32), sequence: 2)
        let last = try ForwardFeatureFixture.message(id: String(repeating: "2", count: 32), sequence: 3, text: "later")
        let batch = MessageSelectionBatch([last, file, text])
        await batch.run(isCurrent: { true }) { members in
            let row = members[0]
            service.current = row
            service.failAfterDispatch = row.kind == .file
            do {
                let result = try await model.forwardMessage(row, to: service.catalog[1], requestID: ForwardFeatureFixture.request, expectedBinding: nil)
                switch result {
                case .shared: return [row.id: .confirmed]
                case .uncertain(let reason, _): return [row.id: .unknown(reason)]
                case .agent: return [row.id: .failed("Unexpected Agent receipt")]
                }
            } catch { return [row.id: .failed(error.localizedDescription)] }
        }
        XCTAssertEqual(service.copied, [text, file].map { "default:" + $0.id + ":" + ForwardFeatureFixture.work })
        XCTAssertEqual(batch.confirmed, 1)
        XCTAssertEqual(batch.unknown, 1)
        XCTAssertEqual(batch.remaining.map(\.id), [last.id])
        XCTAssertTrue(service.forwarded.isEmpty)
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

    static func message(id: String = ForwardFeatureFixture.messageID, sequence: Int64 = 1, text: String = ForwardFeatureFixture.link, edit: Int64 = 0,
                        agent: Bool = false) throws -> MessagePayload {
        var object: [String: Any] = ["id": id, "sequence": sequence, "kind": "text", "text": text,
                                     "sender_name": "Other phone", "created_at": "2026-12-05T10:00:00Z",
                                     "edit_sequence": edit]
        if agent { object["agent"] = true }
        return try JSONDecoder().decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: object))
    }
    static func file(id: String = ForwardFeatureFixture.messageID, sequence: Int64 = 1, size: Int64 = 5,
                     edit: Int64 = 0, path: String? = nil) throws -> MessagePayload {
        let object: [String: Any] = ["id": id, "sequence": sequence, "kind": "file", "sender_name": "Other phone",
                                     "created_at": "2026-12-05T10:00:00Z", "edit_sequence": edit,
                                     "file": ["name": "photo.png", "media_type": "image/png", "size": size,
                                              "download_url": path ?? "/api/v1/files/" + id] as [String: Any]]
        return try JSONDecoder().decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: object))
    }
}

@MainActor private final class ForwardFeatureService: FerryServicing {
    let device = Device(id: "ios-test", name: "Test phone", createdAt: "2026-12-05T10:00:00Z")
    var current: MessagePayload
    var catalog: [TimelineInfo] = [.defaultTimeline, TimelineInfo(id: ForwardFeatureFixture.work, name: "Work"),
                                  TimelineInfo(id: ForwardFeatureFixture.agent, name: "Agent", protected: true)]
    var forwarded: [String] = []
    var copied: [String] = []
    var supportsCopy: Bool
    var invalidCopyReceipt = false
    var interactions: [[String: Any]] = []
    var receiptReads = 0
    var failAfterDispatch = false
    var online = true

    init(text: String = ForwardFeatureFixture.link, file: Bool = false, supportsCopy: Bool = false) throws {
        if file { current = try ForwardFeatureFixture.file() }
        else { current = try ForwardFeatureFixture.message(text: text) }
        self.supportsCopy = supportsCopy
    }
    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim { AccessClaim(device: device, token: "test") }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func sessionInfo(endpoint: ServerEndpoint, token: String) async throws -> SessionPayload {
        var info = SessionPayload(device: device)
        info.supportsHistory = true
        info.supportsMessageForward = supportsCopy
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
    func forwardMessage(endpoint: ServerEndpoint, token: String, sourceTimeline: String, original: MessagePayload) async throws -> MessagePayload {
        copied.append(sourceTimeline + ":" + original.id + ":" + endpoint.timeline)
        if failAfterDispatch { throw URLError(.timedOut) }
        if invalidCopyReceipt { return original }
        let id = String(repeating: "f", count: 32)
        if original.kind == .file { return try ForwardFeatureFixture.file(id: id) }
        return try ForwardFeatureFixture.message(id: id, text: original.text ?? "")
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
