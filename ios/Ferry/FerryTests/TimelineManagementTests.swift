import XCTest
@testable import Ferry

private enum Mgmt {
    static let work = String(repeating: "b", count: 32)
    static let agent = String(repeating: "c", count: 32)
    static let trips = String(repeating: "d", count: 32)
    static let revision = String(repeating: "e", count: 32)
    static let me = String(repeating: "1", count: 32)
    static let peer = String(repeating: "2", count: 32)
    static let catalog = [TimelineInfo.defaultTimeline, TimelineInfo(id: work, name: "Work"), TimelineInfo(id: agent, name: "Agent", protected: true)]
    static let mine = ConnectedDevice(id: me, name: "Test iPhone", kind: "iphone", createdAt: "2026-08-30T00:00:00Z")
    static let desk = ConnectedDevice(id: peer, name: "Desk", kind: "windows", createdAt: "2026-08-31T00:00:00Z")
    static let changed = FerryAPIError(status: 409, code: "timeline_changed", message: "The timeline changed.")

    static func ok(_ request: URLRequest, _ status: Int, _ body: String) -> (HTTPURLResponse, Data) {
        (HTTPURLResponse(url: request.url!, statusCode: status, httpVersion: nil, headerFields: nil)!, Data(body.utf8))
    }
    static func body(_ request: URLRequest) throws -> Any {
        if let data = request.httpBody { return try JSONSerialization.jsonObject(with: data) }
        let stream = try XCTUnwrap(request.httpBodyStream); stream.open(); defer { stream.close() }
        return try JSONSerialization.jsonObject(with: stream)
    }
}

extension FerryTests {
    // MARK: Names, phrases and replies

    func testTimelineNamesFollowTheServerRulesAndRemovalNeedsItsExactPhrase() throws {
        XCTAssertEqual(TimelineJSON.nameProblem(""), "Enter a timeline name.")
        XCTAssertEqual(TimelineJSON.nameProblem("  \n "), "Enter a timeline name.")
        XCTAssertNil(TimelineJSON.nameProblem("  Trips  "))
        XCTAssertNil(TimelineJSON.nameProblem(String(repeating: "a", count: 64)))
        XCTAssertEqual(TimelineJSON.nameProblem(String(repeating: "a", count: 65)), "Use at most 64 bytes for the name.")
        XCTAssertNil(TimelineJSON.nameProblem(String(repeating: "\u{E9}", count: 32)), "64 UTF-8 bytes")
        XCTAssertEqual(TimelineJSON.nameProblem(String(repeating: "\u{E9}", count: 33)), "Use at most 64 bytes for the name.", "Bytes, not characters")
        XCTAssertNil(TimelineJSON.nameProblem("  " + String(repeating: "a", count: 64) + "  "), "Counted after trimming")
        XCTAssertEqual(TimelineJSON.nameProblem("Work\u{7}"), "Remove control characters from the name.")
        XCTAssertEqual(TimelineJSON.nameProblem("Wo\u{0}rk"), "Remove control characters from the name.")

        let add = try JSONSerialization.jsonObject(with: TimelineJSON.nameBody("  Trips ", expected: nil)) as? [String: String]
        XCTAssertEqual(add, ["name": "Trips"])
        let rename = try JSONSerialization.jsonObject(with: TimelineJSON.nameBody(" Office", expected: "Work ")) as? [String: String]
        XCTAssertEqual(rename, ["name": "Office", "expected_name": "Work "], "The observed name is sent exactly as seen")
        XCTAssertThrowsError(try TimelineJSON.nameBody(" ", expected: nil))
        XCTAssertThrowsError(try TimelineJSON.nameBody("Office", expected: ""))

        XCTAssertEqual(TimelineJSON.removePhrase, "Delete timeline")
        let remove = try JSONSerialization.jsonObject(with: TimelineJSON.removeBody(revision: Mgmt.revision)) as? [String: String]
        XCTAssertEqual(remove, ["confirmation": "Delete timeline", "revision": Mgmt.revision])
        XCTAssertThrowsError(try TimelineJSON.removeBody(revision: "stale"))
    }

    func testCreatedAndRenamedRepliesMustBeOrdinaryWithTheSentName() throws {
        func reply(_ json: String, _ name: String) throws -> TimelineInfo { try TimelineJSON.created(Data(json.utf8), name: name) }
        XCTAssertEqual(try reply(#"{"id":"\#(Mgmt.trips)","name":"Trips"}"#, "  Trips "), TimelineInfo(id: Mgmt.trips, name: "Trips"))
        XCTAssertThrowsError(try reply(#"{"id":"default","name":"Default"}"#, "Default"), "Never Default")
        XCTAssertThrowsError(try reply(#"{"id":"\#(Mgmt.agent)","name":"Agent","protected":true}"#, "Agent"), "Never the managed timeline")
        XCTAssertThrowsError(try reply(#"{"id":"\#(Mgmt.trips)","name":"Trips 2"}"#, "Trips"), "The name that was sent")
        XCTAssertThrowsError(try reply(#"{"id":"Trips","name":"Trips"}"#, "Trips"))
        XCTAssertThrowsError(try reply(#"{"id":"\#(Mgmt.trips)"}"#, "Trips"))
    }

    // MARK: Safeguards

    func testDefaultAndManagedTimelinesCannotBeRenamedOrRemoved() async throws {
        let service = ManagementService(), model = makeModel(client: service)
        await model.connect()
        defer { model.setActive(false) }
        model.openTimelineEditor(.add)
        XCTAssertNil(model.timelineEditor, "Nothing to manage before the server lists its timelines")
        model.loadTimelines()
        await waitUntil { model.timelines.count == 3 }

        XCTAssertFalse(model.canEditTimeline, "Default")
        for mode in [TimelineEdit.rename, .remove] {
            model.openTimelineEditor(mode)
            XCTAssertNil(model.timelineEditor)
        }
        model.requestTimeline(try XCTUnwrap(model.timelines.first { $0.protected }))
        XCTAssertTrue(model.timeline.protected)
        XCTAssertFalse(model.canEditTimeline, "The managed timeline")
        for mode in [TimelineEdit.rename, .remove] {
            model.openTimelineEditor(mode)
            XCTAssertNil(model.timelineEditor)
        }
        model.openTimelineEditor(.add)
        XCTAssertEqual(model.timelineEditor?.mode, .add, "Adding is always offered")
        model.closeTimelineEditor()
        model.requestTimeline(try XCTUnwrap(model.timelines.first { $0.id == Mgmt.work }))
        XCTAssertTrue(model.canEditTimeline)
        XCTAssertEqual(service.detailReads, 0)
        XCTAssertTrue(service.writes.isEmpty)
    }

    // MARK: Add

    func testAddValidatesTheReplyAndOpensThroughTheSwitchFlow() async throws {
        let service = ManagementService(), model = makeModel(client: service)
        await model.connect()
        defer { model.setActive(false) }
        model.loadTimelines()
        await waitUntil { model.timelines.count == 3 }

        model.openTimelineEditor(.add)
        model.saveTimelineName("   ")
        XCTAssertEqual(model.timelineEditor?.error, "Enter a timeline name.")
        XCTAssertTrue(service.writes.isEmpty, "An invalid name is never sent")

        service.createReply = TimelineInfo(id: Mgmt.work, name: "Trips") // An ID already listed.
        model.saveTimelineName("Trips")
        await waitUntil { model.timelineEditor?.busy == false }
        XCTAssertEqual(model.timelineEditor?.error, "Could not confirm the new timeline: Invalid timeline response.")
        XCTAssertEqual(model.timelines.count, 3)
        XCTAssertNil(model.takeAddedTimeline())

        service.createReply = nil
        model.draft = "unsent"
        model.saveTimelineName("  Trips  ")
        XCTAssertEqual(model.timelineEditor?.busy, true)
        XCTAssertTrue(model.timelineBusy, "A sent catalog write holds the timeline")
        await waitUntil { model.timelineEditor == nil }
        XCTAssertEqual(service.writes, ["create:Trips", "create:Trips"])
        let trips = TimelineInfo(id: Mgmt.trips, name: "Trips")
        XCTAssertEqual(model.timelines.last, trips)
        XCTAssertEqual(model.timeline.id, "default", "Nothing moves until the editor has gone")
        let added = try XCTUnwrap(model.takeAddedTimeline())
        XCTAssertNil(model.takeAddedTimeline(), "Handed to the chat once")
        model.requestTimeline(added)
        XCTAssertEqual(model.pendingTimeline, trips, "Unsent work is never discarded without asking")
        model.confirmTimelineSwitch()
        XCTAssertEqual(model.timeline, trips)
        XCTAssertEqual(model.draft, "")
    }

    // MARK: Rename

    func testRenameSendsTheLastObservedNameKeepsTheTimelineAndReloadsOnConflict() async throws {
        let service = ManagementService(), model = makeModel(client: service)
        await model.connect()
        defer { model.setActive(false) }
        model.loadTimelines()
        await waitUntil { model.timelines.count == 3 }
        model.requestTimeline(try XCTUnwrap(model.timelines.first { $0.id == Mgmt.work }))
        await waitUntil { model.timelineBefore != nil }
        model.draft = "keep me"
        let session = model.sessionID

        model.openTimelineEditor(.rename)
        XCTAssertEqual(model.timelineEditor?.target?.id, Mgmt.work)
        model.saveTimelineName(" Work ")
        XCTAssertTrue(service.writes.isEmpty, "An unchanged name is not a rename")

        // Another device renamed it meanwhile: the server refuses the stale expected name.
        service.catalog = service.catalog.map { $0.id == Mgmt.work ? TimelineInfo(id: Mgmt.work, name: "Work 2") : $0 }
        service.renameError = Mgmt.changed
        let reads = service.catalogReads
        model.saveTimelineName("Office")
        await waitUntil { model.timelineEditor?.busy == false }
        XCTAssertEqual(service.writes, ["rename:\(Mgmt.work):Work->Office"])
        XCTAssertEqual(model.timelineEditor?.error, "Could not confirm the rename: The timeline changed.")
        await waitUntil { model.timeline.name == "Work 2" }
        XCTAssertGreaterThan(service.catalogReads, reads, "A conflict reloads the catalog")
        XCTAssertEqual(model.timeline.id, Mgmt.work)

        service.renameError = nil
        model.saveTimelineName(" Office ")
        await waitUntil { model.timelineEditor == nil }
        XCTAssertEqual(service.writes.last, "rename:\(Mgmt.work):Work 2->Office", "The last observed name")
        XCTAssertEqual(model.timeline, TimelineInfo(id: Mgmt.work, name: "Office"))
        XCTAssertEqual(model.timelines.first { $0.id == Mgmt.work }?.name, "Office")
        XCTAssertEqual(model.sessionID, session, "Renaming never navigates")
        XCTAssertEqual(model.draft, "keep me")
        XCTAssertEqual(model.timelineNotice, "Renamed timeline to “Office”.")
        XCTAssertNil(model.takeAddedTimeline())
    }

    // MARK: Remove

    func testRemoveRefusesUnsentWorkNeedsTheExactPhraseAndNeverRetries() async throws {
        let service = ManagementService(), model = makeModel(client: service)
        await model.connect()
        defer { model.setActive(false) }
        model.loadTimelines()
        await waitUntil { model.timelines.count == 3 }
        model.requestTimeline(try XCTUnwrap(model.timelines.first { $0.id == Mgmt.work }))
        await waitUntil { model.timelineBefore != nil }

        model.draft = "unsent"
        model.openTimelineEditor(.remove)
        XCTAssertEqual(model.timelineEditor?.error, AppModel.removeUnsent)
        model.closeTimelineEditor()
        model.draft = ""
        model.openTimelineEditor(.remove, preparing: true)
        XCTAssertEqual(model.timelineEditor?.error, AppModel.removeBusy)
        model.closeTimelineEditor()
        XCTAssertEqual(service.detailReads, 0, "Refused before any review")

        model.openTimelineEditor(.remove)
        XCTAssertEqual(model.timelineEditor?.reviewing, true)
        await waitUntil { model.timelineEditor?.detail != nil }
        XCTAssertEqual(model.timelineEditor?.detail?.messageCount, 4)
        for phrase in ["Delete all", "delete timeline", "Delete timeline ", ""] { model.confirmRemoveTimeline(phrase) }
        XCTAssertTrue(service.writes.isEmpty, "Only the exact, untranslated phrase confirms")

        service.removeError = Mgmt.changed
        model.confirmRemoveTimeline("Delete timeline")
        XCTAssertEqual(model.timelineEditor?.busy, true)
        model.closeTimelineEditor()
        XCTAssertNotNil(model.timelineEditor, "A sent removal reports its outcome")
        await waitUntil { model.timelineEditor?.busy == false }
        XCTAssertEqual(service.writes, ["remove:\(Mgmt.work):\(Mgmt.revision)"])
        XCTAssertNil(model.timelineEditor?.detail, "A failure needs a fresh review")
        XCTAssertEqual(model.timelineEditor?.error,
                       "Not confirmed: The timeline changed. Close and review the latest timeline before trying again.")
        model.confirmRemoveTimeline("Delete timeline")
        XCTAssertEqual(service.writes.count, 1, "Never retried automatically")
        XCTAssertEqual(model.timeline.id, Mgmt.work)

        model.closeTimelineEditor()
        service.removeError = nil
        model.openTimelineEditor(.remove)
        await waitUntil { model.timelineEditor?.detail != nil }
        model.confirmRemoveTimeline("Delete timeline")
        await waitUntil { model.timelineEditor == nil }
        XCTAssertEqual(service.writes.last, "remove:\(Mgmt.work):\(Mgmt.revision)")
        XCTAssertEqual(model.timeline.id, "default", "Removal opens Default")
        XCTAssertFalse(model.timelines.contains { $0.id == Mgmt.work })
        XCTAssertEqual(model.timelineNotice, "Removed “Work”.")
    }

    func testLeavingTheAppDropsDestructiveReviewsButKeepsANameDraft() async throws {
        let service = ManagementService(), model = makeModel(client: service)
        await model.connect()
        defer { model.setActive(false) }
        model.loadTimelines()
        await waitUntil { model.timelines.count == 3 }
        model.requestTimeline(try XCTUnwrap(model.timelines.first { $0.id == Mgmt.work }))

        model.openTimelineEditor(.remove)
        await waitUntil { model.timelineEditor?.detail != nil }
        model.enterBackground()
        XCTAssertNil(model.timelineEditor, "A removal review never survives backgrounding")
        model.setActive(true)

        model.openTimelineEditor(.add)
        model.enterBackground()
        XCTAssertEqual(model.timelineEditor?.mode, .add, "A name draft can wait for the user's return")
        model.setActive(true)
        model.closeTimelineEditor()

        model.openDevices()
        await waitUntil { model.devices?.rows != nil }
        model.requestRevoke(Mgmt.desk)
        XCTAssertEqual(model.devices?.confirm, Mgmt.desk)
        model.setActive(false)
        XCTAssertNil(model.devices?.confirm, "Consent never survives leaving the foreground")
        XCTAssertTrue(service.revokes.isEmpty)
        XCTAssertTrue(service.writes.isEmpty)
    }

    // MARK: Devices

    func testDeviceListParsingAndRevokeRules() throws {
        let json = #"{"devices":[{"id":"\#(Mgmt.me)","name":"Test iPhone","kind":"iphone","created_at":"2026-08-30T10:00:00.123456Z"},"#
            + #"{"id":"\#(Mgmt.peer)","name":"Desk","kind":"windows","created_at":"2026-08-31T00:00:00Z"},"#
            + #"{"id":"\#(Mgmt.trips)","name":"Later","kind":"toaster","created_at":"soon"}]}"#
        let rows = try DeviceJSON.list(Data(json.utf8))
        XCTAssertEqual(rows.map(\.name), ["Test iPhone", "Desk", "Later"])
        XCTAssertEqual(rows.map(\.symbol), ["iphone", "pc", "questionmark.square"], "An unknown kind keeps its row")
        XCTAssertNotEqual(rows[0].joined, rows[0].createdAt, "A server timestamp is shown as a local date")
        XCTAssertEqual(rows[2].joined, "soon")
        XCTAssertFalse(DeviceJSON.revocable(rows[0], current: Mgmt.me), "Never the current device")
        XCTAssertTrue(DeviceJSON.revocable(rows[1], current: Mgmt.me))
        XCTAssertFalse(DeviceJSON.revocable(rows[1], current: nil), "Nothing is revocable without a known current device")

        XCTAssertEqual(try DeviceJSON.list(Data(#"{"devices":[]}"#.utf8)), [])
        let row = #"{"id":"\#(Mgmt.peer)","name":"Desk","kind":"mac","created_at":"2026-08-31T00:00:00Z"}"#
        XCTAssertThrowsError(try DeviceJSON.list(Data(#"{"devices":[\#(row),\#(row)]}"#.utf8)), "Duplicate IDs")
        XCTAssertThrowsError(try DeviceJSON.list(Data(#"{"devices":[{"id":"../timelines","name":"A","kind":"mac","created_at":"x"}]}"#.utf8)))
        XCTAssertThrowsError(try DeviceJSON.list(Data(#"{"devices":[{"id":"\#(Mgmt.peer)","name":"A","created_at":"x"}]}"#.utf8)))
        XCTAssertThrowsError(try DeviceJSON.list(Data(#"{"items":[]}"#.utf8)))
    }

    func testLastSeenUsesTheServersClockAndReadsInTheSameUnitsAsWebAndAndroid() throws {
        let rows = #"[{"id":"\#(Mgmt.me)","name":"Test iPhone","kind":"iphone","created_at":"2026-08-30T10:00:00Z","last_seen_at":"2026-11-28T18:57:30.5Z"},"#
            + #"{"id":"\#(Mgmt.peer)","name":"Desk","kind":"windows","created_at":"2026-08-31T00:00:00Z"},"#
            + #"{"id":"\#(Mgmt.trips)","name":"Phone","kind":"android","created_at":"2026-09-01T00:00:00Z","last_seen_at":"2026-11-28T19:00:09.123456789Z"}]"#
        let listed = try DeviceJSON.list(Data(#"{"devices":\#(rows),"server_time":"2026-11-28T19:00:00Z"}"#.utf8))
        guard case .seen(let ago)? = listed[0].presence else { return XCTFail("Missing last seen") }
        XCTAssertEqual(ago, 149.5, accuracy: 0.001)
        XCTAssertEqual(listed[1].presence, .unrecorded)
        XCTAssertEqual(listed[2].presence, .seen(ago: 0), "Never negative")
        // An older server reports neither, so the row shows the join date alone.
        XCTAssertEqual(try DeviceJSON.list(Data(#"{"devices":\#(rows)}"#.utf8)).map(\.presence), [nil, nil, nil])
        XCTAssertThrowsError(try DeviceJSON.list(Data(#"{"devices":\#(rows),"server_time":"soon"}"#.utf8)))

        let m = 60.0, h = 60 * m, d = 24 * h
        for (age, text) in [(-5, "just now"), (4.999, "just now"), (5, "5 seconds ago"), (59.999, "59 seconds ago"), (m, "1 minute ago"),
                            (59 * m, "59 minutes ago"), (h, "1 hour ago"), (23 * h, "23 hours ago"), (d, "1 day ago"), (29 * d, "29 days ago"),
                            (30 * d, "1 month ago"), (60 * d, "2 months ago"), (364 * d, "11 months ago"), (365 * d, "1 year ago"),
                            (3 * 365 * d + 10 * d, "3 years ago")] as [(TimeInterval, String)] {
            XCTAssertEqual(DeviceJSON.lastSeenText(age), text, "\(age) s")
        }
        XCTAssertNil(DeviceJSON.presenceText(nil, elapsed: 0))
        XCTAssertEqual(DeviceJSON.presenceText(.unrecorded, elapsed: 0), "Not seen since the server update")
        XCTAssertEqual(DeviceJSON.presenceText(.seen(ago: 55), elapsed: 10), "Last seen 1 minute ago", "Time since the list counts too")
    }

    func testConnectAddressShowsALocalQRCodeExceptForLocalOnlyHosts() {
        for origin in ["http://127.0.0.1:8080", "http://localhost:42817", "http://ferry.localhost", "http://[::1]:8080", "http://0.0.0.0:42817"] {
            XCTAssertTrue(DeviceJSON.isLocalOnly(origin), origin)
        }
        for origin in ["http://192.168.1.20:42817", "https://ferry.example.lan", "http://[fd00::1]:8080", "http://10.0.0.12:8080"] {
            XCTAssertFalse(DeviceJSON.isLocalOnly(origin), origin)
        }
        XCTAssertNotNil(ConnectQR.image(for: "http://192.168.1.20:42817"))
    }

    func testRevokeAsksFirstNeverOffersThisDeviceAndReportsRefusals() async throws {
        let service = ManagementService(), model = makeModel(client: service)
        await model.connect()
        defer { model.setActive(false) }
        model.openDevices()
        XCTAssertEqual(model.devices?.address, "http://127.0.0.1:8080")
        XCTAssertEqual(model.devices?.loading, true)
        await waitUntil { model.devices?.rows != nil && model.devices?.busy == false }
        XCTAssertEqual(model.devices?.rows, [Mgmt.mine, Mgmt.desk])
        XCTAssertEqual(service.deviceReads, 1)

        model.requestRevoke(Mgmt.mine)
        XCTAssertNil(model.devices?.confirm, "The current device is never offered")
        model.requestRevoke(Mgmt.desk)
        XCTAssertEqual(model.devices?.confirm, Mgmt.desk)
        model.cancelRevoke()
        XCTAssertNil(model.devices?.confirm)
        XCTAssertTrue(service.revokes.isEmpty, "Nothing is sent before confirmation")

        service.revokeError = FerryAPIError(status: 409, code: "cannot_revoke_device", message: "the current or last device cannot be revoked")
        model.requestRevoke(Mgmt.desk)
        model.confirmRevoke()
        XCTAssertEqual(model.devices?.revoking, Mgmt.peer)
        await waitUntil { model.devices?.busy == false }
        XCTAssertEqual(service.revokes, [Mgmt.peer])
        XCTAssertEqual(model.devices?.error, "Ferry can’t revoke “Desk”: it is this device or the last joined device.")
        XCTAssertEqual(model.devices?.rows, [Mgmt.mine, Mgmt.desk], "A refusal removes nothing")

        service.revokeError = nil
        service.rows = [Mgmt.mine]
        model.requestRevoke(Mgmt.desk)
        model.confirmRevoke()
        await waitUntil { model.devices?.busy == false && service.deviceReads == 2 }
        XCTAssertEqual(service.revokes, [Mgmt.peer, Mgmt.peer], "One DELETE per confirmation, never retried")
        XCTAssertEqual(model.devices?.rows, [Mgmt.mine], "The server's list is read again")
        XCTAssertNil(model.devices?.error)

        model.closeDevices()
        XCTAssertNil(model.devices)
    }

    func testUnauthorizedRevokeEndsTheSessionThroughTheUsualPath() async throws {
        let service = ManagementService(), model = makeModel(client: service)
        await model.connect()
        defer { model.setActive(false) }
        model.openDevices()
        await waitUntil { model.devices?.rows != nil && model.devices?.busy == false }
        service.revokeError = FerryClient.ClientError.unauthorized
        model.requestRevoke(Mgmt.desk)
        model.confirmRevoke()
        await waitUntil { model.phase == .setup }
        XCTAssertNil(model.devices)
        XCTAssertEqual(model.statusMessage, "This device is no longer connected.")
    }

    func testDeviceListReplyForAClosedScreenIsDropped() async throws {
        let service = ManagementService(), model = makeModel(client: service)
        await model.connect()
        defer { model.setActive(false) }
        service.holdNextRead = true
        model.openDevices()
        await waitUntil { service.holding }
        model.closeDevices()
        service.rows = [Mgmt.mine]
        model.openDevices()
        await waitUntil { model.devices?.rows != nil && model.devices?.busy == false }
        XCTAssertEqual(model.devices?.rows, [Mgmt.mine])
        service.release(with: [Mgmt.mine, Mgmt.desk])
        await waitUntil { service.releasedReturned }
        for _ in 0..<20 { await Task.yield() } // Let the stale reply unwind on the main actor.
        XCTAssertEqual(model.devices?.rows, [Mgmt.mine], "A reply for the closed screen never replaces the new one")
        XCTAssertNil(model.devices?.error)
    }

    // MARK: Routes

    func testManagementAndDeviceRoutesIgnoreTheTimelineScope() async throws {
        let client = FerryClient(session: URLSession(configuration: configuration()))
        let work = try ServerEndpoint("http://127.0.0.1:8080").scoped(Mgmt.work)
        URLStub.handler = { request in
            switch (request.httpMethod ?? "", request.url?.path ?? "") {
            case ("POST", "/api/v1/timelines"):
                XCTAssertEqual(try Mgmt.body(request) as? [String: String], ["name": "Trips"])
                return Mgmt.ok(request, 201, #"{"id":"\#(Mgmt.trips)","name":"Trips"}"#)
            case ("PATCH", "/api/v1/timelines/\(Mgmt.work)"):
                XCTAssertEqual(try Mgmt.body(request) as? [String: String], ["name": "Office", "expected_name": "Work"])
                return Mgmt.ok(request, 200, #"{"id":"\#(Mgmt.work)","name":"Office"}"#)
            case ("DELETE", "/api/v1/timelines/\(Mgmt.work)"):
                XCTAssertEqual(try Mgmt.body(request) as? [String: String], ["confirmation": "Delete timeline", "revision": Mgmt.revision])
                return Mgmt.ok(request, 200, #"{"id":"\#(Mgmt.work)","cleared":4}"#)
            case ("GET", "/api/v1/devices"):
                return Mgmt.ok(request, 200, #"{"devices":[{"id":"\#(Mgmt.me)","name":"Test iPhone","kind":"iphone","created_at":"2026-08-30T00:00:00Z"}]}"#)
            case ("DELETE", "/api/v1/devices/\(Mgmt.peer)"):
                return Mgmt.ok(request, 204, "")
            case ("DELETE", "/api/v1/devices/\(Mgmt.me)"):
                return Mgmt.ok(request, 409, #"{"error":{"code":"cannot_revoke_device","message":"the current or last device cannot be revoked"}}"#)
            default:
                XCTFail("Unexpected request: \(request.httpMethod ?? "") \(request.url?.path ?? "")"); throw URLError(.badURL)
            }
        }
        defer { URLStub.handler = nil }

        let created = try await client.createTimeline(endpoint: work, token: "device", name: "  Trips ")
        XCTAssertEqual(created, TimelineInfo(id: Mgmt.trips, name: "Trips"))
        let renamed = try await client.renameTimeline(endpoint: work, token: "device", id: Mgmt.work, name: "Office", expectedName: "Work")
        XCTAssertEqual(renamed, TimelineInfo(id: Mgmt.work, name: "Office"))
        let cleared = try await client.removeTimeline(endpoint: work, token: "device", id: Mgmt.work, revision: Mgmt.revision)
        XCTAssertEqual(cleared, 4)
        let listed = try await client.devices(endpoint: work, token: "device")
        XCTAssertEqual(listed.map(\.id), [Mgmt.me])
        try await client.revokeDevice(endpoint: work, token: "device", id: Mgmt.peer)
        do {
            try await client.revokeDevice(endpoint: work, token: "device", id: Mgmt.me)
            XCTFail("Expected a refusal")
        } catch {
            XCTAssertEqual((error as? FerryAPIError)?.status, 409)
            XCTAssertEqual((error as? FerryAPIError)?.code, "cannot_revoke_device")
        }
        // Refused before any request: Default is never renamed, and only a device ID enters the path.
        do { _ = try await client.renameTimeline(endpoint: work, token: "device", id: "default", name: "X", expectedName: "Default"); XCTFail("Default") }
        catch { XCTAssertEqual(error as? FerryClient.ClientError, .invalidResponse) }
        do { try await client.revokeDevice(endpoint: work, token: "device", id: "../timelines"); XCTFail("Not a device ID") }
        catch { XCTAssertEqual(error as? FerryClient.ClientError, .invalidResponse) }
        for path in ["/api/v1/timelines", "/api/v1/timelines/\(Mgmt.work)", "/api/v1/devices", "/api/v1/devices/\(Mgmt.peer)"] {
            XCTAssertEqual(work.url(path: path).path, path, "Server-wide routes ignore the scope")
        }
    }
}

@MainActor
private final class ManagementService: ScriptedServiceAPI {
    private let device = Device(id: Mgmt.me, name: "Test iPhone", createdAt: "2026-08-30T00:00:00Z")
    var catalog = Mgmt.catalog
    var createReply: TimelineInfo?
    var renameError: Error?
    var removeError: Error?
    var revokeError: Error?
    var rows = [Mgmt.mine, Mgmt.desk]
    var holdNextRead = false
    private(set) var holding = false
    private(set) var releasedReturned = false
    private var held: CheckedContinuation<[ConnectedDevice], Never>?
    private(set) var writes: [String] = []
    private(set) var revokes: [String] = []
    private(set) var catalogReads = 0
    private(set) var detailReads = 0
    private(set) var deviceReads = 0

    func release(with list: [ConnectedDevice]) { held?.resume(returning: list); held = nil }

    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim { AccessClaim(device: device, token: "token") }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64) async throws -> MessagesPage {
        MessagesPage(messages: [], nextCursor: after)
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { fatalError() }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload { fatalError() }

    func timelines(endpoint: ServerEndpoint, token: String) async throws -> [TimelineInfo] {
        catalogReads += 1
        return catalog
    }

    func timelineDetail(endpoint: ServerEndpoint, token: String, id: String) async throws -> TimelineDetail {
        detailReads += 1
        let info = catalog.first { $0.id == id } ?? TimelineInfo(id: id, name: "Missing")
        return TimelineDetail(info: info, revision: Mgmt.revision, messageCount: 4)
    }

    func createTimeline(endpoint: ServerEndpoint, token: String, name: String) async throws -> TimelineInfo {
        writes.append("create:\(name)")
        let room = createReply ?? TimelineInfo(id: Mgmt.trips, name: name)
        if createReply == nil { catalog.append(room) }
        return room
    }

    func renameTimeline(endpoint: ServerEndpoint, token: String, id: String, name: String, expectedName: String) async throws -> TimelineInfo {
        writes.append("rename:\(id):\(expectedName)->\(name)")
        if let renameError { throw renameError }
        catalog = catalog.map { $0.id == id ? TimelineInfo(id: id, name: name) : $0 }
        return TimelineInfo(id: id, name: name)
    }

    func removeTimeline(endpoint: ServerEndpoint, token: String, id: String, revision: String) async throws -> Int64 {
        writes.append("remove:\(id):\(revision)")
        if let removeError { throw removeError }
        catalog.removeAll { $0.id == id }
        return 4
    }

    func devices(endpoint: ServerEndpoint, token: String) async throws -> [ConnectedDevice] {
        deviceReads += 1
        if holdNextRead {
            holdNextRead = false; holding = true
            defer { releasedReturned = true }
            return await withCheckedContinuation { held = $0 }
        }
        return rows
    }

    func revokeDevice(endpoint: ServerEndpoint, token: String, id: String) async throws {
        revokes.append(id)
        if let revokeError { throw revokeError }
        rows.removeAll { $0.id == id }
    }
}
