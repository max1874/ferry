import UIKit
import XCTest
@testable import Ferry

private enum Parity {
    static let work = String(repeating: "b", count: 32)
    static let agent = String(repeating: "c", count: 32)
    static let batch = String(repeating: "d", count: 32)
    static func id(_ n: Int) -> String { String(format: "%032x", n) }
    static let secret = "ferry_int_" + String(repeating: "A", count: 39) + "WXYZ"

    static func text(_ n: Int, _ body: String) -> [String: Any] {
        ["id": id(n), "sequence": n, "kind": "text", "text": body, "sender_name": "Fixture", "created_at": "2026-08-30T00:00:00Z"]
    }
    static func file(_ n: Int, batch: String? = Parity.batch) -> [String: Any] {
        var row: [String: Any] = ["id": id(n), "sequence": n, "kind": "file", "sender_name": "Fixture", "created_at": "2026-08-30T00:00:00Z",
                                  "file": ["name": "photo-\(n).jpg", "media_type": "image/jpeg", "size": 10, "download_url": "/api/v1/files/\(id(n))"]]
        if let batch { row["batch_id"] = batch }
        return row
    }
    static func snapshot(_ rows: [[String: Any]]) throws -> HistorySnapshot {
        let high = rows.compactMap { $0["sequence"] as? Int }.max() ?? 0
        let object: [String: Any] = ["messages": Array(rows.reversed()), "has_more": false, "next_before": 0,
            "favorite_changes": [Any](), "next_cursor": high, "next_retraction_cursor": 0, "next_edit_cursor": 0, "next_favorite_cursor": 0]
        let data = try JSONSerialization.data(withJSONObject: object)
        return try JSONDecoder().decode(HistorySnapshot.self, from: data)
    }
    static func ok(_ request: URLRequest, _ status: Int = 200, _ body: String) -> (HTTPURLResponse, Data) {
        (HTTPURLResponse(url: request.url!, statusCode: status, httpVersion: nil, headerFields: nil)!, Data(body.utf8))
    }
    static func body(_ request: URLRequest) throws -> Any {
        if let data = request.httpBody { return try JSONSerialization.jsonObject(with: data) }
        let stream = try XCTUnwrap(request.httpBodyStream); stream.open(); defer { stream.close() }
        return try JSONSerialization.jsonObject(with: stream)
    }
}

extension FerryTests {
    // MARK: Scoped URLs

    func testDefaultContentStaysUnprefixedAndNamedTimelinesUseScopedPaths() throws {
        let server = try ServerEndpoint("http://127.0.0.1:8080")
        XCTAssertEqual(server.timeline, "default")
        XCTAssertEqual(server.content(path: "/api/v1/messages", queryItems: [.init(name: "after", value: "3")]).absoluteString,
                       "http://127.0.0.1:8080/api/v1/messages?after=3")
        XCTAssertEqual(try server.scoped("default"), server)
        let work = try server.scoped(Parity.work)
        XCTAssertEqual(work.content(path: "/api/v1/messages/text").absoluteString,
                       "http://127.0.0.1:8080/api/v1/timelines/\(Parity.work)/messages/text")
        XCTAssertEqual(work.content(path: "/api/v1/files/\(Parity.id(1))/link").absoluteString,
                       "http://127.0.0.1:8080/api/v1/timelines/\(Parity.work)/files/\(Parity.id(1))/link")
        XCTAssertEqual(work.content(path: "/api/v1/export/group-zip-link").path, "/api/v1/timelines/\(Parity.work)/export/group-zip-link")
        // Server-wide routes ignore the scope.
        for path in ["/api/v1/session", "/api/v1/settings/access", "/api/v1/server/storage", "/api/v1/settings/integrations",
                     "/api/v1/timelines", "/api/v1/timelines/\(Parity.work)/clear", "/api/v1/downloads/x"] {
            XCTAssertEqual(work.url(path: path).path, path)
        }
        XCTAssertThrowsError(try server.scoped("Work"))
        XCTAssertThrowsError(try server.scoped("../default"))
        XCTAssertEqual(work.origin, server.origin)
    }

    func testClientScopesContentButNotSessionStorageOrCatalog() async throws {
        let client = FerryClient(session: URLSession(configuration: configuration()))
        let work = try ServerEndpoint("http://127.0.0.1:8080").scoped(Parity.work)
        URLStub.handler = { request in
            let path = request.url?.path ?? ""
            switch path {
            case "/api/v1/timelines/\(Parity.work)/messages":
                return Parity.ok(request, 200, #"{"messages":[],"next_cursor":0,"retracted_ids":[],"next_retraction_cursor":0,"edited_messages":[],"next_edit_cursor":0,"favorite_changes":[],"next_favorite_cursor":0}"#)
            case "/api/v1/server/storage": return Parity.ok(request, 200, #"{"available_bytes":5,"total_bytes":10}"#)
            case "/api/v1/timelines":
                return Parity.ok(request, 200, #"{"timelines":[{"id":"default","name":"Default"},{"id":"\#(Parity.work)","name":"Work"}]}"#)
            default: XCTFail("Unexpected request: \(path)"); throw URLError(.badURL)
            }
        }
        defer { URLStub.handler = nil }
        _ = try await client.messages(endpoint: work, token: "device", after: 0)
        _ = try await client.serverStorage(endpoint: work, token: "device")
        let catalog = try await client.timelines(endpoint: work, token: "device")
        XCTAssertEqual(catalog.map(\.name), ["Default", "Work"])
    }

    func testCatalogRequiresDefaultFirstAndProtectedOnlyAsTrue() throws {
        func catalog(_ json: String) throws -> [TimelineInfo] { try TimelineJSON.catalog(Data(json.utf8)) }
        let listed = try catalog(#"{"timelines":[{"id":"default","name":"Default"},{"id":"\#(Parity.agent)","name":"Agent","protected":true}]}"#)
        XCTAssertEqual(listed.last?.protected, true)
        XCTAssertFalse(listed[0].protected)
        XCTAssertThrowsError(try catalog(#"{"timelines":[{"id":"\#(Parity.work)","name":"Work"}]}"#))
        XCTAssertThrowsError(try catalog(#"{"timelines":[{"id":"default","name":"Default","protected":true}]}"#))
        XCTAssertThrowsError(try catalog(#"{"timelines":[{"id":"default","name":"Default"},{"id":"\#(Parity.work)","name":"W","protected":false}]}"#))
        XCTAssertThrowsError(try catalog(#"{"timelines":[{"id":"default","name":"Default"},{"id":"default","name":"Again"}]}"#))
        XCTAssertThrowsError(try catalog(#"{"timelines":[{"id":"default","name":"Default"},{"id":"Work","name":"Work"}]}"#))
    }

    // MARK: Timeline switching

    func testSwitchNeedsDiscardForUnsentWorkAndRefusesWhileBusy() async throws {
        let service = TimelineService(), model = makeModel(client: service)
        await model.connect()
        defer { model.setActive(false) }
        model.loadTimelines()
        await waitUntil { model.timelines.count == 3 }
        let work = try XCTUnwrap(model.timelines.first { $0.id == Parity.work })

        model.draft = "unsent"
        let before = model.sessionID
        model.requestTimeline(work)
        XCTAssertEqual(model.pendingTimeline, work)
        XCTAssertEqual(model.timeline.id, "default", "Nothing moves until the discard is confirmed")
        model.cancelTimelineSwitch()
        XCTAssertNil(model.pendingTimeline)
        XCTAssertEqual(model.draft, "unsent")

        model.requestTimeline(work)
        model.confirmTimelineSwitch(preparing: true)
        XCTAssertEqual(model.timelineError, AppModel.switchBusy)
        XCTAssertEqual(model.timeline.id, "default")
        XCTAssertEqual(model.draft, "unsent")

        model.requestTimeline(work)
        model.confirmTimelineSwitch()
        XCTAssertEqual(model.timeline.id, Parity.work)
        XCTAssertEqual(model.draft, "", "Unsent text is discarded, never sent to another timeline")
        XCTAssertNotEqual(model.sessionID, before)
        await waitUntil { model.timelineBefore != nil }
        XCTAssertEqual(service.historyTimelines.last, Parity.work)
        XCTAssertEqual(model.messages.map(\.text), ["work row"])
    }

    func testLateResponseFromPreviousTimelineIsDropped() async throws {
        let service = TimelineService(), model = makeModel(client: service)
        service.holdDefault = true
        let connecting = Task { await model.connect() }
        await waitUntil { service.heldDefault }
        defer { model.setActive(false) }
        model.loadTimelines()
        await waitUntil { model.timelines.count == 3 }
        model.requestTimeline(try XCTUnwrap(model.timelines.first { $0.id == Parity.work }))
        XCTAssertEqual(model.timeline.id, Parity.work)
        await waitUntil { model.timelineBefore != nil }
        service.releaseDefault()
        await connecting.value
        XCTAssertEqual(model.messages.map(\.text), ["work row"], "A reply for Default must not enter Work")
        XCTAssertEqual(service.historyTimelines, ["default", Parity.work])
    }

    func testManagedTimelineIsReadOnly() async throws {
        let service = TimelineService(), model = makeModel(client: service)
        await model.connect()
        defer { model.setActive(false) }
        model.loadTimelines()
        await waitUntil { model.timelines.count == 3 }
        model.requestTimeline(try XCTUnwrap(model.timelines.first { $0.protected }))
        await waitUntil { model.timelineBefore != nil }
        XCTAssertTrue(model.timeline.protected)
        model.draft = "prompt"
        XCTAssertFalse(model.canSend)
        XCTAssertFalse(model.canQueue(1))
    }

    // MARK: Clear history

    func testClearHistoryNeedsExactPhraseAndReviewedRevisionAndNeverRetries() async throws {
        XCTAssertThrowsError(try TimelineJSON.clearBody(revision: "stale"))
        let body = try JSONSerialization.jsonObject(with: TimelineJSON.clearBody(revision: String(repeating: "e", count: 32))) as? [String: String]
        XCTAssertEqual(body, ["confirmation": "Delete all", "revision": String(repeating: "e", count: 32)])

        let service = TimelineService(), model = makeModel(client: service)
        await model.connect()
        defer { model.setActive(false) }
        model.openClearHistory()
        await waitUntil { model.clear?.detail != nil }
        XCTAssertEqual(model.clear?.detail?.messageCount, 1)
        model.confirmClearHistory("delete all")
        model.confirmClearHistory("Delete all ")
        XCTAssertTrue(service.clears.isEmpty, "Only the exact, untranslated phrase confirms")
        service.clearStatus = 409
        model.confirmClearHistory("Delete all")
        await waitUntil { model.clear?.clearing == false }
        XCTAssertEqual(service.clears.map { $0.revision }, [String(repeating: "e", count: 32)])
        XCTAssertNil(model.clear?.detail, "A changed timeline needs a fresh review")
        XCTAssertEqual(model.clear?.error, "The timeline changed. Close and review it again before clearing.")
        model.confirmClearHistory("Delete all")
        XCTAssertEqual(service.clears.count, 1, "Never retried automatically")
        model.closeClearHistory()
        XCTAssertNil(model.clear)
    }

    func testClearHistoryWireUsesServerWideRoute() async throws {
        let client = FerryClient(session: URLSession(configuration: configuration()))
        let work = try ServerEndpoint("http://127.0.0.1:8080").scoped(Parity.work)
        let revision = String(repeating: "f", count: 32)
        URLStub.handler = { request in
            switch (request.httpMethod ?? "", request.url?.path ?? "") {
            case ("GET", "/api/v1/timelines/\(Parity.work)"):
                return Parity.ok(request, 200, #"{"id":"\#(Parity.work)","name":"Work","revision":"\#(revision)","message_count":7}"#)
            case ("POST", "/api/v1/timelines/\(Parity.work)/clear"):
                XCTAssertEqual(try Parity.body(request) as? [String: String], ["confirmation": "Delete all", "revision": revision])
                return Parity.ok(request, 200, #"{"id":"\#(Parity.work)","cleared":7}"#)
            default: XCTFail("Unexpected request"); throw URLError(.badURL)
            }
        }
        defer { URLStub.handler = nil }
        let detail = try await client.timelineDetail(endpoint: work, token: "device", id: Parity.work)
        XCTAssertEqual(detail.messageCount, 7)
        let cleared = try await client.clearTimeline(endpoint: work, token: "device", id: Parity.work, revision: detail.revision)
        XCTAssertEqual(cleared, 7)
    }

    // MARK: Group actions

    func testGroupDeleteFreezesShownMembersAndReportsPartialFailure() async throws {
        let service = TimelineService(), model = makeModel(client: service)
        service.defaultRows = [Parity.file(1), Parity.file(2), Parity.file(3)]
        service.failingRecall = Parity.id(2)
        await model.connect()
        defer { model.setActive(false) }
        XCTAssertEqual(model.messages.count, 3)
        // A hidden sibling with the same batch ID is never part of the action.
        let hidden = try JSONDecoder().decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: Parity.file(9)))
        let groups = model.groups
        groups.start(.delete, members: model.messages + [hidden], surface: .timeline, shown: { model.messages }, model: model)
        let confirming = try XCTUnwrap(groups.action)
        XCTAssertEqual(confirming.phase, .confirming)
        XCTAssertEqual(confirming.targets.map(\.id), [Parity.id(1), Parity.id(2), Parity.id(3)])
        XCTAssertEqual(confirming.scope, "3 files")
        groups.confirm(model: model)
        await waitUntil { groups.action?.phase == .done }
        let done = try XCTUnwrap(groups.action)
        XCTAssertEqual(service.recalls, [Parity.id(1), Parity.id(2), Parity.id(3)], "Sequential, one request per file")
        XCTAssertEqual(done.message, "Recalled 2 of 3 files. 1 not confirmed.")
        XCTAssertEqual(done.failures[Parity.id(2)], "Recall refused")
        XCTAssertEqual(model.messages.map(\.id), [Parity.id(2)])
    }

    func testGroupSummaryNeverReportsPartialAsComplete() {
        let targets = (1...3).map { GroupTarget(id: Parity.id($0), name: "f\($0)", sequence: Int64($0)) }
        var action = GroupAction(mode: .unfavorite, surface: .favorites, targets: targets, phase: .done)
        action.confirmed = 1; action.skipped = 1; action.failures = [Parity.id(3): "Offline"]
        XCTAssertEqual(action.summary, "Updated 1 of 3 files. 1 no longer in this view. 1 not confirmed.")
        let single = GroupAction(mode: .delete, surface: .timeline, targets: [targets[0]], phase: .done, confirmed: 1)
        XCTAssertEqual(single.summary, "Recalled 1 of 1 file.")
    }

    func testGroupConfirmationRevalidatesTheFrozenFiles() async throws {
        let service = TimelineService(), model = makeModel(client: service)
        service.defaultRows = [Parity.file(1), Parity.file(2)]
        await model.connect()
        defer { model.setActive(false) }
        var shown = model.messages
        model.groups.start(.delete, members: shown, surface: .search, shown: { shown }, model: model)
        XCTAssertEqual(model.groups.action?.targets.count, 2)
        shown.removeLast() // The originating view no longer lists one of the confirmed files.
        model.groups.confirm(model: model)
        XCTAssertEqual(model.groups.action?.phase, .done)
        XCTAssertEqual(model.groups.action?.message, "The group changed. Review the remaining files before trying again.")
        XCTAssertTrue(service.recalls.isEmpty)
    }

    func testGroupZipBodyAndTicketPathAreStrict() throws {
        let body = try JSONSerialization.jsonObject(with: TimelineJSON.groupBody(ids: [Parity.id(1), Parity.id(2)], batch: Parity.batch)) as? [String: Any]
        XCTAssertEqual(body?["batch_id"] as? String, Parity.batch)
        XCTAssertEqual(body?["message_ids"] as? [String], [Parity.id(1), Parity.id(2)])
        XCTAssertThrowsError(try TimelineJSON.groupBody(ids: (1...201).map(Parity.id), batch: Parity.batch))
        XCTAssertThrowsError(try TimelineJSON.groupBody(ids: [Parity.id(1), Parity.id(1)], batch: Parity.batch))
        let ticket = String(repeating: "Z", count: 43)
        XCTAssertEqual(try TimelineJSON.zipPath(Data(#"{"url":"/api/v1/export/downloads/\#(ticket)","expires_at":"2026-01-01T00:00:00Z"}"#.utf8)),
                       "/api/v1/export/downloads/" + ticket)
        for url in ["https://evil.example/api/v1/export/downloads/\(ticket)", "/api/v1/downloads/\(ticket)",
                    "/api/v1/export/downloads/\(ticket)?x=1", "/api/v1/export/downloads/short"] {
            XCTAssertThrowsError(try TimelineJSON.zipPath(Data(#"{"url":"\#(url)","expires_at":"2026-01-01T00:00:00Z"}"#.utf8)))
        }
        let files = [FileInfo(name: "a.jpg", mediaType: "image/jpeg", size: 100, downloadURL: "/api/v1/files/x")]
        XCTAssertEqual(TimelineJSON.groupLimit(files), 4096 + 100 + 512 + 15 + 99)
    }

    // MARK: Gallery

    func testGalleryWrapsBothWaysAndReadsASmallWindow() {
        XCTAssertEqual(GalleryIndex.step(count: 3, index: 2, delta: 1), 0)
        XCTAssertEqual(GalleryIndex.step(count: 3, index: 0, delta: -1), 2)
        XCTAssertEqual(GalleryIndex.step(count: 3, index: 1, delta: 1), 2)
        XCTAssertEqual(GalleryIndex.step(count: 1, index: 0, delta: 1), 0, "A single image has no next or previous")
        XCTAssertEqual(GalleryIndex.window(count: 5, index: 0, automatic: true), [0, 1, 4])
        XCTAssertEqual(GalleryIndex.window(count: 5, index: 0, automatic: false), [0], "Tap-to-preview reads only the selection")
        XCTAssertEqual(GalleryIndex.window(count: 2, index: 1, automatic: true), [1, 0])
        XCTAssertEqual(GalleryIndex.window(count: 1, index: 0, automatic: true), [0])
        XCTAssertEqual(GalleryIndex.window(count: 0, index: 0, automatic: true), [])
    }

    func testGalleryListsOnlyPreviewableImagesThatHaveNotFailed() throws {
        let decode = { (row: [String: Any]) in try JSONDecoder().decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: row)) }
        var big = Parity.file(3); big["file"] = ["name": "big.jpg", "media_type": "image/jpeg", "size": (8 << 20) + 1, "download_url": "/api/v1/files/\(Parity.id(3))"]
        let rows = try [decode(Parity.file(1)), decode(Parity.file(2)), decode(big), decode(Parity.text(4, "hi"))]
        let failed: [String: UIImage?] = [Parity.id(2): nil]
        XCTAssertEqual(GalleryIndex.eligible(rows, images: failed).map(\.id), [Parity.id(1)])
    }

    // MARK: Integrations

    func testTokenListRejectsSecretsAndValidatesRows() throws {
        let row = #"{"id":"\#(Parity.id(1))","name":"Reader","scope":"read","last4":"WXYZ"}"#
        let tokens = try IntegrationJSON.list(Data(#"{"tokens":[\#(row),{"id":"\#(Parity.id(2))","name":"Bot","scope":"ai_bridge","last4":"abcd","timeline_id":"\#(Parity.agent)"}]}"#.utf8))
        XCTAssertEqual(tokens.map(\.scope.label), ["Read only", "AI token"])
        XCTAssertEqual(TokenScope.readWrite.label, "Read and write")
        XCTAssertThrowsError(try IntegrationJSON.list(Data(#"{"tokens":[{"id":"\#(Parity.id(1))","name":"Reader","scope":"read","last4":"WXYZ","token":"\#(Parity.secret)"}]}"#.utf8)))
        XCTAssertThrowsError(try IntegrationJSON.list(Data(#"{"tokens":[\#(row),\#(row)]}"#.utf8)), "Duplicate IDs")
        XCTAssertThrowsError(try IntegrationJSON.list(Data(#"{"tokens":[{"id":"\#(Parity.id(1))","name":"R","scope":"read","last4":"WX"}]}"#.utf8)))
        XCTAssertThrowsError(try IntegrationJSON.list(Data(#"{"tokens":[{"id":"\#(Parity.id(1))","name":"R","scope":"ai_bridge","last4":"WXYZ"}]}"#.utf8)),
                             "An AI token is bound to a timeline")
        let named = try IntegrationJSON.list(Data(#"{"tokens":[{"id":"\#(Parity.id(1))","name":"x \#(Parity.secret)","scope":"read","last4":"WXYZ"}]}"#.utf8))
        XCTAssertEqual(named.first?.name, "x [redacted]")
    }

    func testIssuedSecretIsValidatedAndNeverPrinted() throws {
        let issued = try IntegrationJSON.issued(Data(#"{"id":"\#(Parity.id(1))","name":"Reader","scope":"read","last4":"WXYZ","token":"\#(Parity.secret)"}"#.utf8))
        XCTAssertEqual(issued.secret, Parity.secret)
        for text in [String(describing: issued), String(reflecting: issued), "\(issued)"] {
            XCTAssertFalse(text.contains("ferry_int_"), text)
        }
        var dumped = ""
        dump(issued, to: &dumped)
        XCTAssertFalse(dumped.contains("ferry_int_"))
        XCTAssertThrowsError(try IntegrationJSON.issued(Data(#"{"id":"\#(Parity.id(1))","name":"Reader","scope":"read","last4":"ABCD","token":"\#(Parity.secret)"}"#.utf8)),
                             "last4 must end the secret")
        XCTAssertThrowsError(try IntegrationJSON.issued(Data(#"{"id":"\#(Parity.id(1))","name":"Reader","scope":"read","last4":"WXYZ","token":"secret-WXYZ"}"#.utf8)))
        XCTAssertFalse(IntegrationJSON.validSecret(Parity.secret + "A", last4: "XYZA"))
        XCTAssertThrowsError(try IntegrationJSON.createBody(name: "x \(Parity.secret)", scope: .read, timeline: nil))
        XCTAssertThrowsError(try IntegrationJSON.createBody(name: "Bot", scope: .ai, timeline: nil))
    }

    func testLocalAIStatusDecoding() throws {
        let on = try IntegrationJSON.ai(Data(#"{"enabled":true,"timeline_id":"\#(Parity.agent)","timeline_name":"Agent","revision":"\#(Parity.work)","can_operate":true,"online":false,"commands":[{"command":"help","description":"Help"}]}"#.utf8))
        XCTAssertTrue(on.enabled); XCTAssertFalse(on.online); XCTAssertEqual(on.timelineName, "Agent")
        let off = try IntegrationJSON.ai(Data(#"{"enabled":false,"timeline_id":"","timeline_name":"","revision":"\#(Parity.work)","can_operate":false,"online":false,"commands":[]}"#.utf8))
        XCTAssertFalse(off.enabled)
        XCTAssertThrowsError(try IntegrationJSON.ai(Data(#"{"enabled":true,"timeline_id":"","timeline_name":"","revision":"\#(Parity.work)","can_operate":true,"online":false,"commands":[]}"#.utf8)),
                             "Enabled needs a bound timeline")
        XCTAssertThrowsError(try IntegrationJSON.ai(Data(#"{"enabled":false,"timeline_id":"","timeline_name":"","revision":"","can_operate":false,"online":false,"commands":[]}"#.utf8)))
        XCTAssertThrowsError(try IntegrationJSON.ai(Data(#"{"enabled":false,"timeline_id":"","timeline_name":"","revision":"\#(Parity.work)","can_operate":false,"online":false}"#.utf8)))
        XCTAssertThrowsError(try IntegrationJSON.ai(Data(#"{"enabled":1,"timeline_id":"","timeline_name":"","revision":"\#(Parity.work)","can_operate":false,"online":false,"commands":[]}"#.utf8)))
    }

    func testRevokeExpects204AndMapsConflicts() async throws {
        let client = FerryClient(session: URLSession(configuration: configuration()))
        let server = try ServerEndpoint("http://127.0.0.1:8080")
        URLStub.handler = { request in
            switch (request.httpMethod ?? "", request.url?.path ?? "") {
            case ("DELETE", "/api/v1/settings/integrations/\(Parity.id(1))"): return Parity.ok(request, 204, "")
            case ("POST", "/api/v1/settings/integrations"):
                XCTAssertNil(request.value(forHTTPHeaderField: "Cookie"))
                return Parity.ok(request, 409, #"{"error":{"code":"integration_limit","message":"limit"}}"#)
            default: XCTFail("Unexpected request"); throw URLError(.badURL)
            }
        }
        defer { URLStub.handler = nil }
        try await client.revokeIntegration(endpoint: server, token: "device", id: Parity.id(1))
        do {
            _ = try await client.createIntegration(endpoint: server, token: "device", name: "Reader", scope: .read, timeline: nil)
            XCTFail("Expected a conflict")
        } catch { XCTAssertEqual((error as? FerryAPIError)?.code, "integration_limit") }
    }
}

@MainActor
private final class TimelineService: ScriptedServiceAPI {
    private let device = Device(id: "ios", name: "Test iPhone", createdAt: "2026-08-30T00:00:00Z")
    var defaultRows: [[String: Any]] = [Parity.text(1, "default row")]
    var holdDefault = false
    private(set) var heldDefault = false
    private var held: CheckedContinuation<Void, Never>?
    private(set) var historyTimelines: [String] = []
    private(set) var recalls: [String] = []
    var failingRecall: String?
    var clearStatus = 200
    private(set) var clears: [(id: String, revision: String)] = []

    func releaseDefault() { held?.resume(); held = nil }

    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim { AccessClaim(device: device, token: "token") }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64) async throws -> MessagesPage {
        MessagesPage(messages: [], nextCursor: after)
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { fatalError() }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload { fatalError() }

    func history(endpoint: ServerEndpoint, token: String, source: HistorySource, before: Int64) async throws -> HistorySnapshot {
        historyTimelines.append(endpoint.timeline)
        if endpoint.timeline == "default" {
            if holdDefault { heldDefault = true; await withCheckedContinuation { held = $0 } }
            return try Parity.snapshot(defaultRows)
        }
        return try Parity.snapshot([Parity.text(5, endpoint.timeline == Parity.work ? "work row" : "agent row")])
    }

    func timelines(endpoint: ServerEndpoint, token: String) async throws -> [TimelineInfo] {
        [.defaultTimeline, TimelineInfo(id: Parity.work, name: "Work"), TimelineInfo(id: Parity.agent, name: "Agent", protected: true)]
    }

    func timelineDetail(endpoint: ServerEndpoint, token: String, id: String) async throws -> TimelineDetail {
        TimelineDetail(info: id == "default" ? .defaultTimeline : TimelineInfo(id: id, name: "Work"),
                       revision: String(repeating: "e", count: 32), messageCount: 1)
    }

    func clearTimeline(endpoint: ServerEndpoint, token: String, id: String, revision: String) async throws -> Int64 {
        clears.append((id, revision))
        guard clearStatus == 200 else { throw FerryAPIError(status: clearStatus, code: "timeline_changed", message: "Changed") }
        return 1
    }

    func retract(endpoint: ServerEndpoint, token: String, id: String) async throws {
        recalls.append(id)
        if id == failingRecall { throw FerryClient.ClientError.rejected("Recall refused") }
    }
}
