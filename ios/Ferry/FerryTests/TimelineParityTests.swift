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
    /// A confirmed binding for the managed timeline, as GET /api/v1/settings/local-ai reports it.
    static func status(online: Bool = true, media: Bool = true, revision: String = Parity.work, timeline: String = Parity.agent,
                       commands: [String] = ["status", "queue", "next"]) throws -> LocalAIStatus {
        var object: [String: Any] = ["enabled": true, "timeline_id": timeline, "timeline_name": "Agent", "revision": revision,
                                     "can_operate": true, "online": online,
                                     "commands": commands.map { ["command": $0, "description": "Run \($0)"] }]
        if media { object["media_version"] = 1 }
        return try IntegrationJSON.ai(JSONSerialization.data(withJSONObject: object))
    }
    static func reply(_ n: Int, choices: [(String, String)]) -> [String: Any] {
        var row = text(n, "Continue?")
        row["agent"] = true
        row["reply_markup"] = ["inline_keyboard": [choices.map { ["text": $0.0, "callback_data": $0.1] }]]
        return row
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

    func testManagedTimelineSendsNothingWithoutAReadyBindingForIt() async throws {
        let service = TimelineService(), model = makeModel(client: service)
        await model.connect()
        defer { model.setActive(false) }
        model.loadTimelines()
        await waitUntil { model.timelines.count == 3 }
        model.requestTimeline(try XCTUnwrap(model.timelines.first { $0.protected }))
        await waitUntil { model.timelineBefore != nil && model.agent.statusError != nil }
        XCTAssertTrue(model.timeline.protected)
        XCTAssertEqual(model.agentStatusLine, "Status not confirmed. Refresh to check.")
        XCTAssertEqual(model.agentHint, "Message the AI connector")
        model.draft = "prompt"
        XCTAssertFalse(model.canSend)
        XCTAssertFalse(model.canQueue(1))
        XCTAssertEqual(model.sendError, AppModel.noFileTurns)

        service.aiStatus = try Parity.status(online: false)
        model.refreshAgent()
        await waitUntil { model.agentStatus != nil }
        XCTAssertEqual(model.agentStatusLine, "Connector offline · Start your connector to send.")
        XCTAssertFalse(model.canSend)
        await model.send()
        XCTAssertTrue(service.interactions.isEmpty, "An offline listing does not authorize admission")

        service.aiStatus = try Parity.status(timeline: Parity.work)
        model.refreshAgent()
        await waitUntil { model.agent.statusError != nil }
        XCTAssertNil(model.agentStatus, "Never another timeline's binding")
        XCTAssertEqual(model.agentStatusLine, "This timeline is no longer connected to an AI connector.")
        XCTAssertFalse(model.canSend)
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

    // MARK: Agent turns

    /// Connects, opens the managed timeline and waits for its ready binding.
    private func openManagedTimeline(_ service: TimelineService) async throws -> AppModel {
        let model = makeModel(client: service)
        await model.connect()
        model.loadTimelines()
        await waitUntil { model.timelines.count == 3 }
        model.requestTimeline(try XCTUnwrap(model.timelines.first { $0.protected }))
        await waitUntil { model.agentReady }
        XCTAssertTrue(model.agentReady)
        return model
    }

    func testLocalAIStatusCarriesItsCommandCatalogueAndMediaVersion() throws {
        func status(_ extra: String) throws -> LocalAIStatus {
            try IntegrationJSON.ai(Data(#"{"enabled":true,"timeline_id":"\#(Parity.agent)","timeline_name":"Agent","revision":"\#(Parity.work)","can_operate":true,"online":true\#(extra)}"#.utf8))
        }
        let listed = try status(#","media_version":1,"commands":[{"command":"status","description":"Show"},{"command":"/queue","description":"Q"}]"#)
        XCTAssertEqual(listed.commands, [AICommand(command: "/status", description: "Show"), AICommand(command: "/queue", description: "Q")])
        XCTAssertEqual(listed.mediaVersion, 1)
        XCTAssertNil(try status(#","commands":[]"#).mediaVersion, "Online alone does not allow file turns")
        XCTAssertThrowsError(try status(#","commands":[{"command":"status","description":""},{"command":"/status","description":""}]"#), "Duplicate")
        XCTAssertThrowsError(try status(#","commands":[{"command":"Status","description":""}]"#))
        XCTAssertThrowsError(try status(#","commands":[{"command":"status"}]"#), "A description is required")
        XCTAssertThrowsError(try status(#","media_version":2,"commands":[]"#))
        XCTAssertThrowsError(try status(#","media_version":"1","commands":[]"#))
    }

    func testCommandDetectionUsesOnlyTheAdvertisedPublicWireForms() throws {
        let full = try Parity.status(commands: ["status", "sessions", "name", "model", "thinking", "queue", "next", "pick", "view"])
        XCTAssertEqual(AgentCommands.catalogue(full).map(\.command), ["/status", "/sessions", "/name", "/model", "/thinking", "/queue", "/next"],
                       "Ticket verbs belong only to registered reply buttons")
        for text in ["/status", "/sessions", "/sessions active", "/sessions page 2", "/sessions 12", "/sessions abcdefgh-1234",
                     "/name My session", "/model gpt-4.1:mini/x", "/thinking high", "/queue", "/queue clear"] {
            XCTAssertTrue(AgentCommands.isCommand(full, text), text)
        }
        for text in ["status", "/Status", "/status now", "/status\n", "/sessions 0", "/sessions page 1000", "/name  double", "/name trailing ",
                     "/name " + String(repeating: "é", count: 41), "/model -bad", "/thinking extreme", "/queue clear now",
                     "/pick " + Parity.id(1), "/view " + Parity.id(1), "/unknown"] {
            XCTAssertFalse(AgentCommands.isCommand(full, text), text)
        }
        let legacy = try Parity.status(commands: ["status", "queue"])
        XCTAssertTrue(AgentCommands.isCommand(legacy, "/queue"))
        XCTAssertFalse(AgentCommands.isCommand(legacy, "/queue clear"), "Only the expanded catalogue (with /next) has it")
        XCTAssertFalse(AgentCommands.isCommand(nil, "/status"))
        XCTAssertEqual(AgentCommands.matches(full, draft: "/s").map(\.command), ["/status", "/sessions"])
        XCTAssertEqual(AgentCommands.matches(full, draft: "").count, 7)
        XCTAssertTrue(AgentCommands.matches(full, draft: "/status now").isEmpty, "Completion never replaces a sentence")
        XCTAssertTrue(AgentCommands.matches(full, draft: "/st\nx").isEmpty)
    }

    func testAgentRepliesCarryAValidatedOneShotMenuAndAgentFilesCarryMenuEdits() throws {
        func decode(_ row: [String: Any]) throws -> MessagePayload {
            try JSONDecoder().decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: row))
        }
        func choices(_ ids: [Int]) -> [[String: Any]] { ids.map { ["text": "Choice \($0)", "callback_data": Parity.id($0)] } }
        func rows(_ count: Int, of width: Int, from base: Int) -> [[[String: Any]]] {
            (0..<count).map { row in choices((1...width).map { base + row * width + $0 }) }
        }
        func keyboard(_ rows: Any) -> [String: Any] { ["inline_keyboard": rows] }
        let reply = Parity.reply(3, choices: [("Yes", Parity.id(201)), ("No", Parity.id(202))])
        let parsed = try decode(reply)
        XCTAssertTrue(parsed.agent)
        XCTAssertEqual(parsed.replyMarkup, [[ReplyChoice(text: "Yes", callbackData: Parity.id(201)), ReplyChoice(text: "No", callbackData: Parity.id(202))]])
        var full = reply
        full["reply_markup"] = keyboard(rows(4, of: 4, from: 100))
        XCTAssertEqual(try decode(full).replyMarkup?.joined().count, 16)
        // A malformed menu is plain output, never partial buttons.
        let duplicate: [[[String: Any]]] = [[["text": "Yes", "callback_data": Parity.id(201)], ["text": "No", "callback_data": Parity.id(201)]]]
        let blank: [[[String: Any]]] = [[["text": " ", "callback_data": Parity.id(201)]]]
        let opaque: [[[String: Any]]] = [[["text": "Yes", "callback_data": "not-an-opaque-id"]]]
        let missing: [[[String: Any]]] = [[["text": "Yes"]]]
        let malformed: [Any] = [
            keyboard(duplicate), keyboard([Any]()), keyboard(rows(9, of: 1, from: 300)), keyboard(rows(1, of: 5, from: 320)),
            keyboard(rows(5, of: 4, from: 400)), keyboard(blank), keyboard(opaque), keyboard(missing), keyboard("nope"), "nope",
        ]
        for value in malformed {
            var row = reply
            row["reply_markup"] = value
            let plain = try decode(row)
            XCTAssertTrue(plain.agent)
            XCTAssertNil(plain.replyMarkup, "\(value)")
        }
        var orphan = Parity.text(3, "Pick")
        orphan["reply_markup"] = reply["reply_markup"]
        XCTAssertThrowsError(try decode(orphan), "A menu needs the server's agent marker")
        var marker = Parity.text(3, "Pick")
        marker["agent"] = false
        XCTAssertThrowsError(try decode(marker))
        XCTAssertFalse(try decode(Parity.text(3, "Plain")).agent)

        func page(_ edit: [String: Any]) throws -> MessagesPage {
            let object: [String: Any] = ["messages": [Any](), "next_cursor": 4, "edited_messages": [edit], "next_edit_cursor": 9]
            return try JSONDecoder().decode(MessagesPage.self, from: JSONSerialization.data(withJSONObject: object))
        }
        var agentFile = Parity.file(4, batch: nil)
        agentFile["agent"] = true; agentFile["edit_sequence"] = 9; agentFile["reply_markup"] = reply["reply_markup"]
        let edited = try page(agentFile)
        XCTAssertEqual(edited.edits.first?.editSequence, 9)
        XCTAssertEqual(edited.edits.first?.replyMarkup?.first?.count, 2)
        var plainFile = Parity.file(4, batch: nil)
        plainFile["edit_sequence"] = 9
        XCTAssertThrowsError(try page(plainFile), "Only an agent file result can change in the edit stream")
    }

    func testInteractionBodiesKeepTheirExactShapes() throws {
        let id = Parity.id(7), revision = Parity.work, choice = Parity.id(201)
        func object(_ data: Data) throws -> NSDictionary { try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? NSDictionary) }
        XCTAssertEqual(try object(IntegrationJSON.interactionBody(id: id, revision: revision, kind: .prompt, text: "/nope please", callback: nil)),
                       ["id": id, "revision": revision, "kind": "prompt", "text": "/nope please"] as NSDictionary)
        XCTAssertEqual(try object(IntegrationJSON.interactionBody(id: id, revision: revision, kind: .command, text: "/queue clear", callback: nil)),
                       ["id": id, "revision": revision, "kind": "command", "text": "/queue clear"] as NSDictionary)
        XCTAssertEqual(try object(IntegrationJSON.interactionBody(id: id, revision: revision, kind: .action, text: nil, callback: choice)),
                       ["id": id, "revision": revision, "kind": "action", "callback_data": choice] as NSDictionary)
        XCTAssertEqual(try object(IntegrationJSON.interactionBody(id: id, revision: revision, kind: .prompt, text: "", callback: nil,
                                                                  files: [Parity.id(12), Parity.id(11)])),
                       ["id": id, "revision": revision, "kind": "prompt", "text": "", "file_ids": [Parity.id(12), Parity.id(11)]] as NSDictionary)
        XCTAssertThrowsError(try IntegrationJSON.interactionBody(id: "short", revision: revision, kind: .prompt, text: "x", callback: nil))
        XCTAssertThrowsError(try IntegrationJSON.interactionBody(id: id, revision: revision, kind: .action, text: "Yes", callback: choice))
        XCTAssertThrowsError(try IntegrationJSON.interactionBody(id: id, revision: revision, kind: .prompt, text: nil, callback: choice))
        XCTAssertThrowsError(try IntegrationJSON.interactionBody(id: id, revision: revision, kind: .action, text: nil, callback: "not-hex"))
        XCTAssertThrowsError(try IntegrationJSON.interactionBody(id: id, revision: revision, kind: .command, text: "/status", callback: nil,
                                                                 files: [Parity.id(1)]))
        XCTAssertThrowsError(try IntegrationJSON.interactionBody(id: id, revision: revision, kind: .prompt, text: "", callback: nil,
                                                                 files: [Parity.id(1), Parity.id(1)]))
    }

    func testReceiptMustNameItsSubmissionInAKnownState() throws {
        let id = Parity.id(7)
        func receipt(_ json: String) throws -> AIReceipt { try IntegrationJSON.receipt(Data(json.utf8), expected: id) }
        for state in ["queued", "claimed", "completed", "failed", "cancelled", "unknown"] {
            XCTAssertEqual(try receipt(#"{"id":"\#(id)","state":"\#(state)"}"#), AIReceipt(id: id, state: state))
        }
        XCTAssertThrowsError(try receipt(#"{"id":"\#(Parity.id(8))","state":"queued"}"#), "Another submission's receipt")
        XCTAssertThrowsError(try receipt(#"{"id":"\#(id)","state":"done"}"#))
        XCTAssertThrowsError(try receipt(#"{"id":"\#(id)"}"#))
        XCTAssertThrowsError(try receipt("<html>"))
        XCTAssertEqual(AgentReceiptView(id: id, number: 1, state: "claimed").label, "Working")
        var paused = AgentReceiptView(id: id, number: 2, state: "queued")
        paused.remaining = 0
        XCTAssertEqual(paused.label, "Queued · auto-check paused")
        var lost = AgentReceiptView(id: id, number: 3, state: "completed")
        lost.unavailable = true
        XCTAssertEqual(lost.label, "Receipt unavailable · last reported: Completed", "A failed read never changes the outcome")
        XCTAssertTrue(lost.problem)
        XCTAssertEqual(AgentReceiptView(id: id, number: 4, state: "unknown").label, "Outcome unknown · do not resend")
        XCTAssertEqual(AgentReceiptView(id: id, number: 5, state: "cancelled").label, "Cancelled")
    }

    func testInteractionWireUsesTheManagedTimelineAndAcceptsOnlyItsOwnReceipt() async throws {
        let client = FerryClient(session: URLSession(configuration: configuration()))
        let server = try ServerEndpoint("http://127.0.0.1:8080")
        let id = Parity.id(7), path = "/api/v1/timelines/\(Parity.agent)/interactions"
        let body = try IntegrationJSON.interactionBody(id: id, revision: Parity.work, kind: .command, text: "/status", callback: nil)
        defer { URLStub.handler = nil }
        URLStub.handler = { request in
            XCTAssertEqual(request.httpMethod, "POST")
            XCTAssertEqual(request.url?.path, path)
            XCTAssertEqual(try Parity.body(request) as? [String: String], ["id": id, "revision": Parity.work, "kind": "command", "text": "/status"])
            return Parity.ok(request, 201, #"{"id":"\#(id)","state":"queued"}"#)
        }
        let admitted = try await client.submitInteraction(endpoint: server, token: "device", timeline: Parity.agent, body: body, id: id)
        XCTAssertEqual(admitted, AIReceipt(id: id, state: "queued"))
        URLStub.handler = { request in Parity.ok(request, 200, #"{"id":"\#(id)","state":"claimed"}"#) }
        let existing = try await client.submitInteraction(endpoint: server, token: "device", timeline: Parity.agent, body: body, id: id)
        XCTAssertEqual(existing.state, "claimed", "An identical submission returns its existing receipt")
        URLStub.handler = { request in
            XCTAssertEqual(request.httpMethod, "GET")
            XCTAssertEqual(request.url?.path, path + "/" + id)
            return Parity.ok(request, 200, #"{"id":"\#(id)","state":"completed"}"#)
        }
        let read = try await client.interactionReceipt(endpoint: server, token: "device", timeline: Parity.agent, id: id)
        XCTAssertEqual(read.state, "completed")
        URLStub.handler = { request in Parity.ok(request, 409, #"{"error":{"code":"ai_offline","message":"connector offline"}}"#) }
        do {
            _ = try await client.submitInteraction(endpoint: server, token: "device", timeline: Parity.agent, body: body, id: id)
            XCTFail("Expected a refusal")
        } catch { XCTAssertEqual(error as? FerryAPIError, FerryAPIError(status: 409, code: "ai_offline", message: "connector offline")) }
        URLStub.handler = { request in Parity.ok(request, 201, #"{"id":"\#(Parity.id(8))","state":"queued"}"#) }
        do {
            _ = try await client.submitInteraction(endpoint: server, token: "device", timeline: Parity.agent, body: body, id: id)
            XCTFail("Another submission's receipt is not an outcome")
        } catch { XCTAssertNil(error as? FerryAPIError) }
    }

    func testScopedUploadKeepsTheStatusOfARefusal() async throws {
        let client = FerryClient(session: URLSession(configuration: configuration()))
        let agent = try ServerEndpoint("http://127.0.0.1:8080").scoped(Parity.agent)
        defer { URLStub.handler = nil }
        URLStub.handler = { request in
            XCTAssertEqual(request.url?.path, "/api/v1/timelines/\(Parity.agent)/messages/file")
            return Parity.ok(request, 503, #"{"error":{"code":"unavailable","message":"Try later"}}"#)
        }
        let file = SelectedFile(pasted: Data("x".utf8), name: "x.txt", mediaType: "text/plain")
        do {
            _ = try await client.sendFile(endpoint: agent, token: "device", file: file)
            XCTFail("Expected a refusal")
        } catch {
            // A 5xx is not a definite rejection: the caller treats the upload outcome as unknown.
            XCTAssertEqual(error as? FerryAPIError, FerryAPIError(status: 503, code: "unavailable", message: "Try later"))
        }
    }

    func testAgentPromptsCommandsAndLiteralSlashTextAreDistinctTurns() async throws {
        let service = TimelineService()
        service.aiStatus = try Parity.status()
        let model = try await openManagedTimeline(service)
        defer { model.setActive(false) }
        XCTAssertNil(model.agentStatusLine)
        model.draft = "/st"
        XCTAssertEqual(AgentCommands.matches(model.agentStatus, draft: model.draft).map(\.command), ["/status"])
        model.chooseCommand(AICommand(command: "/status", description: "Run status"))
        XCTAssertEqual(model.draft, "/status", "Choosing a command only fills the draft")
        XCTAssertTrue(service.interactions.isEmpty)
        let drafts = ["Summarize the week", "/status", "/nope please", "/queue clear"]
        for text in drafts {
            model.draft = text
            XCTAssertEqual(model.agentLiteralSend, text == "/nope please", text)
            await model.send()
            XCTAssertEqual(model.draft, "", text)
        }
        XCTAssertEqual(service.interactions.map { $0["kind"] as? String ?? "" }, ["prompt", "command", "prompt", "command"])
        XCTAssertEqual(service.interactions.map { $0["text"] as? String ?? "" }, drafts)
        XCTAssertTrue(service.interactions.allSatisfy { $0["revision"] as? String == Parity.work && $0["callback_data"] == nil && $0["file_ids"] == nil })
        XCTAssertTrue(service.interactions.allSatisfy { ($0["id"] as? String).map(TimelineJSON.hex) == true })
        XCTAssertEqual(Set(service.interactions.compactMap { $0["id"] as? String }).count, 4, "A fresh random request ID per turn")
        XCTAssertEqual(model.agent.receipts.map(\.number), [4, 3, 2, 1])
        XCTAssertEqual(model.agent.selected, model.agent.receipts.first?.id)
        XCTAssertEqual(model.agent.receipts.first?.label, "Queued")
    }

    func testDefiniteRejectionKeepsTheDraftAndAnUnknownOutcomeIsReconciledNeverResent() async throws {
        let service = TimelineService()
        service.aiStatus = try Parity.status()
        service.interactionResult = { _ in throw FerryAPIError(status: 409, code: "ai_offline", message: "connector offline") }
        let model = try await openManagedTimeline(service)
        defer { model.setActive(false) }
        model.draft = "hello"
        await model.send()
        XCTAssertEqual(model.draft, "hello")
        XCTAssertEqual(model.agent.feedback, "Not submitted: connector offline")
        XCTAssertNil(model.agent.pending)
        XCTAssertTrue(model.canSend, "Only an explicit Send may try again")

        // A proxy error without a Ferry code, or a 408, is not proof that no turn ran.
        for refusal in [FerryAPIError(status: 502, code: "", message: "Ferry Server returned HTTP 502."),
                        FerryAPIError(status: 408, code: "request_timeout", message: "Timed out.")] {
            service.interactionResult = { _ in throw refusal }
            model.draft = "hello"
            await model.send()
            XCTAssertEqual(model.agent.pending?.unknown, true)
            XCTAssertEqual(model.agent.feedback, "Outcome unknown: \(refusal.message) Check the receipt before starting another turn.")
            XCTAssertFalse(model.canSend)
            model.abandonAgentTurn()
            XCTAssertNil(model.agent.pending)
            XCTAssertEqual(model.agent.feedback, "Previous outcome unknown. Nothing was resent.")
            XCTAssertEqual(model.draft, "", "A new draft leaves the unchanged old one behind")
        }

        service.interactionResult = { _ in throw URLError(.networkConnectionLost) }
        model.draft = "again"
        await model.send()
        let pending = try XCTUnwrap(model.agent.pending)
        XCTAssertTrue(pending.unknown)
        XCTAssertFalse(pending.busy)
        XCTAssertEqual(model.draft, "again")
        XCTAssertFalse(model.canSend)
        await model.send()
        XCTAssertEqual(service.interactions.count, 4, "No second POST while the first is unresolved")

        await model.checkAgentOutcome()?.value
        XCTAssertEqual(service.receiptReads, [pending.id], "Reconciled by the same request ID")
        XCTAssertEqual(service.interactions.count, 4, "Reconciling never resends")
        XCTAssertNil(model.agent.pending)
        XCTAssertEqual(model.agent.receipts.first?.id, pending.id)
        XCTAssertEqual(model.agent.receipts.first?.label, "Completed")
        XCTAssertEqual(model.draft, "", "The reconciled turn owned the unchanged draft")
    }

    func testInterruptedSubmissionBecomesUnknownAndALateReplyCannotSettleIt() async throws {
        let service = TimelineService()
        service.aiStatus = try Parity.status()
        service.holdInteraction = true
        let model = try await openManagedTimeline(service)
        defer { model.setActive(false) }
        model.draft = "long task"
        let sending = Task { await model.send() }
        await waitUntil { service.heldInteraction }
        XCTAssertEqual(model.agent.pending?.busy, true)
        XCTAssertTrue(model.timelineBusy, "A turn in flight holds the timeline")
        model.setActive(false)
        XCTAssertEqual(model.agent.pending?.unknown, true)
        XCTAssertEqual(model.agent.pending?.busy, false)
        XCTAssertEqual(model.agent.feedback, "Outcome unknown: interrupted. Check the receipt before starting another turn.")
        service.releaseInteraction()
        await sending.value
        XCTAssertEqual(model.agent.pending?.unknown, true, "A late reply after the interruption cannot settle the turn")
        XCTAssertTrue(model.agent.receipts.isEmpty)
        XCTAssertEqual(model.draft, "long task")

        model.setActive(true)
        await waitUntil { model.agentStatus != nil }
        XCTAssertFalse(model.canSend)
        let id = try XCTUnwrap(model.agent.pending?.id)
        await model.checkAgentOutcome()?.value
        XCTAssertEqual(service.receiptReads, [id])
        XCTAssertEqual(service.interactions.count, 1)
        XCTAssertNil(model.agent.pending)
        XCTAssertEqual(model.draft, "")
    }

    func testReplyChoiceIsOneShotAndOnlyABusyOrOfflineRefusalReleasesIt() async throws {
        let yes = Parity.id(201), no = Parity.id(202)
        let service = TimelineService()
        service.aiStatus = try Parity.status()
        service.agentRows = [Parity.reply(6, choices: [("Yes", yes), ("No", no)])]
        service.interactionResult = { _ in throw FerryAPIError(status: 409, code: "ai_session_busy", message: "busy") }
        let model = try await openManagedTimeline(service)
        defer { model.setActive(false) }
        let shown = try XCTUnwrap(model.messages.first)
        XCTAssertEqual(shown.replyMarkup?.first?.map(\.text), ["Yes", "No"])
        XCTAssertEqual(model.replyMenu(for: shown)?.enabled, true)
        let choice = ReplyChoice(text: "Yes", callbackData: yes)
        await model.chooseReply(shown, choice)?.value
        let action = try XCTUnwrap(service.interactions.first)
        XCTAssertEqual(action["kind"] as? String, "action")
        XCTAssertEqual(action["callback_data"] as? String, yes)
        XCTAssertNil(action["text"], "An action carries only its opaque choice")
        XCTAssertEqual(model.agent.feedback, "Not submitted: busy")
        XCTAssertFalse(model.agent.used.contains(shown.id), "A busy session did not consume the menu")

        model.draft = "typing"
        XCTAssertEqual(model.replyMenu(for: shown)?.enabled, false, "Only an empty composer can choose")
        XCTAssertNil(model.chooseReply(shown, choice))
        model.draft = ""

        service.interactionResult = { _ in "queued" }
        await model.chooseReply(shown, choice)?.value
        XCTAssertTrue(model.agent.used.contains(shown.id))
        XCTAssertNil(model.chooseReply(shown, ReplyChoice(text: "No", callbackData: no)), "One tap fences the whole menu")
        XCTAssertEqual(service.interactions.count, 2)
        XCTAssertEqual(model.replyMenu(for: shown)?.enabled, false)
    }

    func testReplyMenuIsHiddenUnderANewBindingRevisionUntilANewVersionArrives() async throws {
        let yes = Parity.id(201)
        let service = TimelineService()
        service.aiStatus = try Parity.status()
        service.agentRows = [Parity.reply(6, choices: [("Yes", yes)])]
        let model = try await openManagedTimeline(service)
        defer { model.setActive(false) }
        let shown = try XCTUnwrap(model.messages.first)
        XCTAssertNotNil(model.replyMenu(for: shown))
        service.aiStatus = try Parity.status(revision: Parity.id(300))
        model.refreshAgent()
        await waitUntil { model.agentStatus?.revision == Parity.id(300) }
        XCTAssertNil(model.replyMenu(for: shown), "A menu first shown under another binding revision is hidden")
        XCTAssertNil(model.chooseReply(shown, ReplyChoice(text: "Yes", callbackData: yes)))

        var edited = Parity.reply(6, choices: [("Again", Parity.id(204))])
        edited["edit_sequence"] = 7
        let page: [String: Any] = ["messages": [Any](), "next_cursor": 6, "retracted_ids": [Any](), "next_retraction_cursor": 0,
                                   "edited_messages": [edited], "next_edit_cursor": 7, "favorite_changes": [Any](), "next_favorite_cursor": 0]
        service.nextPage = try JSONDecoder().decode(MessagesPage.self, from: JSONSerialization.data(withJSONObject: page))
        await waitUntil(timeout: .seconds(4)) { model.messages.first?.editSequence == 7 }
        let current = try XCTUnwrap(model.messages.first)
        XCTAssertEqual(model.replyMenu(for: current)?.rows.first?.first?.text, "Again", "A new version is shown under the current binding")
        XCTAssertNil(model.replyMenu(for: shown), "The superseded version never offers its choices")
        XCTAssertTrue(service.interactions.isEmpty)
    }

    func testFileTurnSharesEveryOriginalThenSubmitsTheirIDsInOrder() async throws {
        let service = TimelineService()
        service.aiStatus = try Parity.status()
        service.failingUpload = 2
        let model = try await openManagedTimeline(service)
        defer { model.setActive(false) }
        model.queueTextFile("first")
        model.queueTextFile("second")
        XCTAssertEqual(model.files.count, 2)
        XCTAssertEqual(model.agentHint, "Optional caption")
        XCTAssertEqual(model.agentStatusLine,
                       "Send shares the selected files on Ferry and submits them together with the optional caption to the connector.")
        model.draft = "What is in these?"
        await model.send()
        XCTAssertEqual(model.agent.feedback, "1 of 2 uploads confirmed. No turn submitted. File too large")
        XCTAssertEqual(model.agent.media?.ids, [Parity.id(11)])
        XCTAssertEqual(model.files.count, 1, "Only acknowledged originals leave the queue")
        XCTAssertTrue(service.interactions.isEmpty, "Never an incomplete set or just its caption")
        XCTAssertTrue(model.canSend)

        await model.send()
        XCTAssertEqual(service.interactions.count, 1)
        let turn = try XCTUnwrap(service.interactions.first)
        XCTAssertEqual(turn["kind"] as? String, "prompt")
        XCTAssertEqual(turn["text"] as? String, "What is in these?")
        XCTAssertEqual(turn["file_ids"] as? [String], [Parity.id(11), Parity.id(12)], "Acknowledged IDs, in order")
        XCTAssertEqual(service.batches.count, 3)
        XCTAssertEqual(service.batches.compactMap { $0 }.count, 3)
        XCTAssertEqual(Set(service.batches.compactMap { $0 }).count, 1, "One batch ID for the whole set")
        XCTAssertNil(model.agent.media)
        XCTAssertTrue(model.files.isEmpty)
        XCTAssertEqual(model.draft, "")
        XCTAssertEqual(model.messages.suffix(2).map(\.id), [Parity.id(11), Parity.id(12)])
    }

    func testInconsistentUploadBlocksTheSetUntilDiscardedAndFilesNeedMediaV1() async throws {
        let service = TimelineService()
        service.aiStatus = try Parity.status()
        service.repeatUpload = true
        let model = try await openManagedTimeline(service)
        defer { model.setActive(false) }
        model.queueTextFile("first")
        model.queueTextFile("second")
        let second = try XCTUnwrap(model.files.last?.name)
        await model.send()
        XCTAssertEqual(model.agent.feedback, "1 of 2 uploads confirmed. No turn submitted. Inconsistent upload receipt. "
                       + "Upload outcome unknown for “\(second)”. Check the timeline; this set cannot be resent.")
        XCTAssertEqual(model.agent.media?.uploadUnknown, true)
        XCTAssertFalse(model.canSend)
        XCTAssertFalse(model.canQueue(1))
        XCTAssertTrue(service.interactions.isEmpty)
        model.abandonAgentTurn()
        XCTAssertEqual(model.agent.feedback, "File draft discarded. Nothing was resent.")
        XCTAssertNil(model.agent.media)
        XCTAssertTrue(model.files.isEmpty)

        service.aiStatus = try Parity.status(media: false)
        model.refreshAgent()
        await waitUntil { model.agentStatus != nil && model.agentStatus?.mediaVersion == nil }
        model.queueTextFile("third")
        XCTAssertTrue(model.files.isEmpty)
        XCTAssertEqual(model.sendError, AppModel.noFileTurns)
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
    // The managed timeline's binding, turns and scoped uploads.
    var aiStatus: LocalAIStatus?
    var agentRows: [[String: Any]] = [Parity.text(5, "agent row")]
    var nextPage: MessagesPage?
    private(set) var interactions: [[String: Any]] = []
    var interactionResult: ([String: Any]) throws -> String = { _ in "queued" }
    var holdInteraction = false
    private(set) var heldInteraction = false
    private var interactionHold: CheckedContinuation<Void, Never>?
    private(set) var receiptReads: [String] = []
    var receiptState = "completed"
    private(set) var batches: [String?] = []
    var failingUpload: Int?
    var repeatUpload = false
    private var uploadAttempts = 0
    private var uploaded = 10

    func releaseDefault() { held?.resume(); held = nil }
    func releaseInteraction() { interactionHold?.resume(); interactionHold = nil }

    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim { AccessClaim(device: device, token: "token") }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64) async throws -> MessagesPage {
        if endpoint.timeline == Parity.agent, let page = nextPage { nextPage = nil; return page }
        return MessagesPage(messages: [], nextCursor: after)
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { fatalError() }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload {
        XCTAssertEqual(endpoint.timeline, Parity.agent, "Only the managed timeline's scoped upload")
        batches.append(file.batchID)
        uploadAttempts += 1
        if uploadAttempts == failingUpload { throw FerryAPIError(status: 413, code: "file_too_large", message: "File too large") }
        if !repeatUpload || uploaded == 10 { uploaded += 1 }
        let row = Parity.file(uploaded, batch: file.batchID.map { _ in Parity.batch })
        return try JSONDecoder().decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: row))
    }

    func history(endpoint: ServerEndpoint, token: String, source: HistorySource, before: Int64) async throws -> HistorySnapshot {
        historyTimelines.append(endpoint.timeline)
        if endpoint.timeline == "default" {
            if holdDefault { heldDefault = true; await withCheckedContinuation { held = $0 } }
            return try Parity.snapshot(defaultRows)
        }
        return try Parity.snapshot(endpoint.timeline == Parity.work ? [Parity.text(5, "work row")] : agentRows)
    }

    func localAI(endpoint: ServerEndpoint, token: String, enabled: Bool?, revision: String?) async throws -> LocalAIStatus {
        guard let aiStatus else { throw FerryClient.ClientError.invalidResponse }
        return aiStatus
    }

    func submitInteraction(endpoint: ServerEndpoint, token: String, timeline: String, body: Data, id: String) async throws -> AIReceipt {
        XCTAssertEqual(timeline, Parity.agent)
        let json = try XCTUnwrap(JSONSerialization.jsonObject(with: body) as? [String: Any])
        XCTAssertEqual(json["id"] as? String, id)
        interactions.append(json)
        if holdInteraction { heldInteraction = true; await withCheckedContinuation { interactionHold = $0 } }
        let state = try interactionResult(json)
        return AIReceipt(id: id, state: state)
    }

    func interactionReceipt(endpoint: ServerEndpoint, token: String, timeline: String, id: String) async throws -> AIReceipt {
        XCTAssertEqual(timeline, Parity.agent)
        receiptReads.append(id)
        return AIReceipt(id: id, state: receiptState)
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
