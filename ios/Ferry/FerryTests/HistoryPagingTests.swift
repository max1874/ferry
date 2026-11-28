import XCTest
@testable import Ferry

// Use distinct creation, recall, edit and favorite marks; a page's last
// visible creation sequence is deliberately *not* the creation high-water.
private enum Fixture {
    static func id(_ n: Int) -> String { String(format: "%032x", n) }
    static func row(_ n: Int, edit: Int = 0) -> [String: Any] {
        ["id": id(n), "sequence": n, "kind": "text", "text": "row \(n) v\(edit)", "edit_sequence": edit,
         "sender_name": "Fixture", "created_at": "2026-08-30T00:00:00Z"]
    }
    static func star(_ n: Int, _ on: Bool, _ sequence: Int) -> [String: Any] {
        ["id": id(n), "favorite": on, "sequence": sequence]
    }
    static func delta(cursor: Int, recall: Int, edit: Int, star: Int, messages: [[String: Any]] = [],
                      retracted: [String] = [], edits: [[String: Any]] = [], stars: [[String: Any]] = []) throws -> MessagesPage {
        let bytes = try JSONSerialization.data(withJSONObject: ["messages": messages, "next_cursor": cursor,
            "retracted_ids": retracted, "next_retraction_cursor": recall, "edited_messages": edits, "next_edit_cursor": edit,
            "favorite_changes": stars, "next_favorite_cursor": star])
        return try JSONDecoder().decode(MessagesPage.self, from: bytes)
    }
    static func data(_ sequences: [Int], more: Bool = false, stars: [[String: Any]] = [], high: Int = 160, markShift: Int = 0) throws -> Data {
        try JSONSerialization.data(withJSONObject: ["messages": sequences.map { row($0) }, "has_more": more,
            "next_before": more ? sequences.last! : 0, "favorite_changes": stars,
            "next_cursor": high, "next_retraction_cursor": 12 + markShift, "next_edit_cursor": 13 + markShift, "next_favorite_cursor": 140 + markShift])
    }
}

extension FerryTests {
    func testHistoryAndSearchWireContractUses50ExclusiveBeforeAndSparseStars() async throws {
        let client = FerryClient(session: URLSession(configuration: configuration()))
        let endpoint = try ServerEndpoint("http://127.0.0.1:8080")
        let origin = endpoint.origin
        let latest = try Fixture.data(Array((101...150).reversed()), more: true, stars: [Fixture.star(103, false, 2)])
        let earlier = try Fixture.data([100]), starred = try Fixture.data([88], stars: [Fixture.star(88, true, 14)])
        URLStub.handler = { request in
            XCTAssertEqual(request.httpMethod, "GET")
            XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer session")
            let url = try XCTUnwrap(request.url)
            let data: Data
            switch url.absoluteString.replacingOccurrences(of: origin, with: "") {
            case "/api/v1/messages?history=timeline&limit=50": data = latest
            case "/api/v1/messages?history=timeline&limit=50&before=101": data = earlier
            case "/api/v1/messages?history=favorites&limit=50&before=99": data = starred
            case "/api/v1/search?q=C%2B%2B&kind=text&before=101&limit=50": data = earlier
            case "/api/v1/messages?after=160&limit=50&after_retraction=12&live_only=1&after_edit=13&after_favorite=140",
                 "/api/v1/messages?after=87&limit=1&after_retraction=12&live_only=1":
                data = Data(#"{"messages":[],"next_cursor":160,"retracted_ids":[],"next_retraction_cursor":12,"edited_messages":[],"next_edit_cursor":13,"favorite_changes":[],"next_favorite_cursor":140}"#.utf8)
            default: XCTFail("Unexpected page request: \(url)"); throw URLError(.badURL)
            }
            return (HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: nil)!, data)
        }
        defer { URLStub.handler = nil }
        let page = try await client.history(endpoint: endpoint, token: "session", source: .timeline, before: 0)
        XCTAssertEqual(page.results.messages.count, 50); XCTAssertEqual(page.results.next_before, 101)
        XCTAssertEqual(page.results.favorite_changes.first?.favorite, false)
        let last = try await client.history(endpoint: endpoint, token: "session", source: .timeline, before: 101)
        XCTAssertEqual(last.results.next_before, 0)
        let stars = try await client.history(endpoint: endpoint, token: "session", source: .favorites, before: 99)
        XCTAssertEqual(stars.results.messages.first?.id, Fixture.id(88))
        let matches = try await client.search(endpoint: endpoint, token: "session", term: "C++", kind: .text, before: 101)
        XCTAssertEqual(matches.messages.first?.sequence, 100)
        _ = try await client.messages(endpoint: endpoint, token: "session", after: 160, afterRetraction: 12, afterEdit: 13, afterFavorite: 140)
        _ = try await client.messages(endpoint: endpoint, token: "session", after: 87, afterRetraction: 12, limit: 1)
    }

    func testLegacyForwardOrSearchEnvelopeIsNotAnEmptyPage() async throws {
        let client = FerryClient(session: URLSession(configuration: configuration()))
        let endpoint = try ServerEndpoint("http://127.0.0.1:8080")
        URLStub.handler = { request in
            let url = try XCTUnwrap(request.url)
            let old = url.path.hasSuffix("search") ? #"{"messages":[],"has_more":false,"next_before":0}"# : #"{"messages":[],"next_cursor":0}"#
            return (HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: nil)!, Data(old.utf8))
        }
        defer { URLStub.handler = nil }
        for source in [HistorySource.timeline, .favorites] {
            do { _ = try await client.history(endpoint: endpoint, token: "session", source: source, before: 0); XCTFail("Legacy feed accepted") }
            catch { XCTAssertTrue(error.localizedDescription.contains("Update your Ferry server")) }
        }
        do { _ = try await client.search(endpoint: endpoint, token: "session", term: "old", kind: .all, before: 0); XCTFail("Legacy search accepted") }
        catch { XCTAssertTrue(error.localizedDescription.contains("Update your Ferry server")) }
    }

    func testPagingRejectsWrongOrderBoundaryAndUnrelatedOrMissingStar() throws {
        func validate(_ ids: [Int], _ changes: [[String: Any]] = [], only: Bool = false) throws {
            let page = try JSONDecoder().decode(HistoryResults.self, from: Fixture.data(ids, stars: changes))
            try page.validate(before: 101, favoritesOnly: only)
        }
        XCTAssertThrowsError(try validate([101])); XCTAssertThrowsError(try validate([4, 5]))
        XCTAssertThrowsError(try validate([4, 4])); XCTAssertThrowsError(try validate(Array((1...51).reversed())))
        XCTAssertThrowsError(try validate([4], [Fixture.star(3, true, 5)]))
        XCTAssertThrowsError(try validate([4], Array(repeating: Fixture.star(4, true, 5), count: 2)))
        XCTAssertThrowsError(try validate([4], only: true))
        XCTAssertThrowsError(try validate([4], [Fixture.star(4, false, 5)], only: true))
    }

    func testDemandPagesDoNotReplayChatOrAdvanceLiveCursors() async throws {
        let service = PagingService(), model = makeModel(client: service)
        await model.connect()
        defer { model.setActive(false) }
        await waitUntil { service.polls.count == 1 }
        XCTAssertEqual(service.timelineRequests, [0]); XCTAssertTrue(service.favoriteRequests.isEmpty); XCTAssertTrue(service.searchRequests.isEmpty)
        XCTAssertEqual(service.polls, [[160, 12, 13, 140]])
        XCTAssertEqual(model.messages.map(\.sequence), (101...150).map { Int64($0) })

        let favorites = try await model.loadFavorites(before: 0)
        var ids = Set(favorites.results.messages.map(\.id))
        let first = model.favoriteRows(ids: ids, before: favorites.results.next_before, since: favorites.next_favorite_cursor)
        XCTAssertEqual(first.map(\.sequence), (40...89).reversed().map { Int64($0) })
        XCTAssertEqual(service.favoriteRequests, [0]); XCTAssertEqual(model.messages.count, 50)
        let more = try await model.loadFavorites(before: favorites.results.next_before)
        ids.formUnion(more.results.messages.map(\.id))
        XCTAssertEqual(model.favoriteRows(ids: ids, before: more.results.next_before, since: favorites.next_favorite_cursor).last?.sequence, 8)
        XCTAssertEqual(service.favoriteRequests, [0, 40])

        let search = try await model.search("row", kind: .all, before: 0)
        XCTAssertEqual(search.messages.count, 50); XCTAssertEqual(service.searchRequests, [0])
        XCTAssertEqual(model.favorites[Fixture.id(42)]?.favorite, false)
        let next = try await model.search("row", kind: .all, before: search.next_before)
        XCTAssertEqual(next.messages.map(\.sequence), [1]); XCTAssertEqual(service.searchRequests, [0, 2])
        XCTAssertEqual(model.messages.count, 50); XCTAssertEqual(model.timelineBefore, 101)

        let earlier = Task { try await model.loadEarlier() }
        await waitUntil { service.holdingEarlier }
        let duplicate = try await model.loadEarlier(); XCTAssertFalse(duplicate)
        // A poll finishes while the stale older page is still in flight.
        try service.releasePoll()
        await waitUntil { model.messages.last?.sequence == 161 }
        XCTAssertFalse(model.messages.contains { $0.sequence == 56 }, "An edit outside chat must not load its original")
        service.releaseEarlier()
        let applied = try await earlier.value; XCTAssertTrue(applied)
        XCTAssertEqual(service.timelineRequests, [0, 101]); XCTAssertEqual(model.timelineBefore, 51)
        XCTAssertFalse(model.messages.contains { $0.sequence == 55 }, "Recall wins over a late history page")
        XCTAssertEqual(model.messages.first { $0.sequence == 56 }?.editSequence, 19)
        XCTAssertEqual(model.favorites[Fixture.id(57)]?.favorite, false, "Stale page star must not undo an unstar")
        XCTAssertEqual(Set(model.messages.map(\.id)).count, model.messages.count)
        let final = try await model.loadEarlier(); XCTAssertTrue(final)
        let atEnd = try await model.loadEarlier(); XCTAssertFalse(atEnd)
        XCTAssertEqual(service.timelineRequests, [0, 101, 51]); XCTAssertEqual(model.timelineBefore, 0)
        model.setActive(false); model.setActive(true)
        await waitUntil { service.polls.count >= 2 }
        XCTAssertEqual(service.polls.last, [161, 18, 19, 150], "Later history/search marks must never skip a live event")
    }

    func testPrefetchNeedsDirectionalTouchWithinOneViewportAndRearmsOnlyOnNewDrag() {
        typealias S = HistoryPrefetch.Sample
        let far = S(top: 900, bottomGap: 500, viewport: 600)
        let top = S(top: 600, bottomGap: 800, viewport: 600)
        let nearer = S(top: 590, bottomGap: 810, viewport: 600)
        var intent = HistoryPrefetch()
        XCTAssertFalse(intent.consume(from: far, to: top, edge: .earlier, available: true), "Layout or a jump isn't a drag")
        intent.beginDrag()
        XCTAssertFalse(intent.consume(from: far, to: S(top: 601, bottomGap: 799, viewport: 600), edge: .earlier, available: true))
        XCTAssertFalse(intent.consume(from: nearer, to: top, edge: .earlier, available: true), "Wrong direction")
        XCTAssertTrue(intent.consume(from: far, to: top, edge: .earlier, available: true))
        XCTAssertFalse(intent.consume(from: top, to: nearer, edge: .earlier, available: true), "No chain when a request completes")
        intent.beginDrag()
        XCTAssertFalse(intent.consume(from: top, to: far, edge: .more, available: false), "Loading, covered or exhausted")
        XCTAssertFalse(intent.consume(from: top, to: S(top: 600, bottomGap: 500, viewport: 600), edge: .more, available: true), "Resize isn't downward scroll")
        XCTAssertTrue(intent.consume(from: top, to: far, edge: .more, available: true), "Fetch before the bottom button enters view")
        intent.beginDrag(); intent.reset()
        XCTAssertFalse(intent.consume(from: top, to: far, edge: .more, available: true), "Idle, query switch or dismissal revokes intent")
    }

    func testFollowingIncomingMessagesUsesPreviousBottomNotProximityToEarlierEdge() {
        let end = ChatTailSample(sequence: 150, bottomGap: 0), halfway = ChatTailSample(sequence: 150, bottomGap: 1200)
        let arrived = ChatTailSample(sequence: 151, bottomGap: 300)
        XCTAssertFalse(halfway.shouldFollow(arrived, userScrolling: false), "Even at rest in the initial 50, leave the reader alone")
        XCTAssertTrue(end.shouldFollow(arrived, userScrolling: false), "Use the gap before, not after, the new row arrived")
        XCTAssertFalse(end.shouldFollow(arrived, userScrolling: true))
        XCTAssertFalse(end.shouldFollow(halfway, userScrolling: false), "Prepends and layout changes leave the tail sequence alone")
        XCTAssertFalse(arrived.shouldFollow(end, userScrolling: false), "A recall isn't an append")
    }

    func testFullAdvancingLiveStreamsDrainConsecutivelyWithoutWalkingHistory() async throws {
        let service = PagingService(), model = makeModel(client: service)
        let live = 161...210
        let stars = live.map { Fixture.star($0, true, $0 - 20) }
        let stalled = try Fixture.delta(cursor: 211, recall: 62, edit: 63, star: 190, messages: [Fixture.row(211)], stars: stars)
        XCTAssertFalse(stalled.hasBacklog(after: 210, retraction: 62, edit: 63, favorite: 190), "A different stream's progress can't drain repeated stars")
        XCTAssertFalse(MessagesPage(messages: [], nextCursor: 210).hasBacklog(after: 160, retraction: 0, edit: 0, favorite: 0))
        service.queuedDeltas = [
            try Fixture.delta(cursor: 160, recall: 62, edit: 13, star: 140, retracted: (101...150).map(Fixture.id)),
            try Fixture.delta(cursor: 210, recall: 62, edit: 13, star: 140, messages: live.map { Fixture.row($0) }),
            try Fixture.delta(cursor: 210, recall: 62, edit: 63, star: 140, edits: live.map { Fixture.row($0, edit: $0 - 147) }),
            try Fixture.delta(cursor: 210, recall: 62, edit: 63, star: 190, stars: stars), stalled
        ]
        await model.connect(); defer { model.setActive(false) }
        // Default test deadline is shorter than even one idle polling interval.
        await waitUntil { model.latestSequence == 211 }
        XCTAssertEqual(service.polls, [[160,12,13,140], [160,62,13,140], [210,62,13,140], [210,62,63,140], [210,62,63,190]])
        XCTAssertEqual(service.timelineRequests, [0]); XCTAssertEqual(model.timelineBefore, 101)
        XCTAssertEqual(model.messages.first?.sequence, 161); XCTAssertEqual(model.messages.first?.editSequence, 14)
        XCTAssertEqual(model.favorites[Fixture.id(210)]?.favorite, true)
    }

    func testHeadRefreshKeepsOlderLiveFavoriteAcrossWatermarkAndCursorChange() async throws {
        let service = PagingService(), model = makeModel(client: service)
        await model.connect(); defer { model.setActive(false) }
        var window = FavoriteWindow()
        let head = try await model.loadFavorites(before: 0)
        window.apply(head, requestedBefore: 0, model: model)
        let older = try await model.loadFavorites(before: window.before)
        window.apply(older, requestedBefore: 40, model: model)
        XCTAssertEqual(window.before, 0)
        _ = try await model.search("row", kind: .all, before: 2) // Known payload 1; not on either Favorites page.
        await waitUntil { service.holdingPoll }
        service.finishPoll(try Fixture.delta(cursor: 160, recall: 12, edit: 13, star: 142,
                                            stars: [Fixture.star(1, true, 141), Fixture.star(6, true, 142)]))
        await waitUntil { model.unknownStarRevision > 0 }
        XCTAssertEqual(window.rows(in: model).last?.sequence, 1)
        let ids = (40...90).reversed().filter { $0 != 57 }
        service.headOverride = try Fixture.data(ids, more: true, stars: ids.map { Fixture.star($0, true, $0 == 90 ? 144 : $0) }, markShift: 4)
        let refreshed = try await model.loadFavorites(before: 0)
        window.apply(refreshed, requestedBefore: 0, model: model)
        XCTAssertEqual(window.before, 40, "Unresolved live star 6 requires an older seek")
        XCTAssertEqual(window.rows(in: model).last?.sequence, 1, "Known live star 1 is below the new seek and absent from the refreshed head")
        XCTAssertFalse(window.rows(in: model).contains { $0.sequence == 57 }, "An omitted star *inside* the refreshed head is no longer a member")
        service.queuedDeltas = [try Fixture.delta(cursor: 160, recall: 12, edit: 13, star: 145, stars: [Fixture.star(57, false, 143), Fixture.star(90, true, 144), Fixture.star(1, false, 145)])]
        model.setActive(false); model.setActive(true)
        await waitUntil { model.favorites[Fixture.id(1)]?.favorite == false }
        XCTAssertFalse(window.rows(in: model).contains { $0.sequence == 1 }, "Pinning an ID must not pin its star state")
    }

    func testTargetedJumpRejectsNeighborAndRequiresExactIDAndSequence() async throws {
        let service = PagingService(), model = makeModel(client: service)
        await model.connect(); defer { model.setActive(false) }
        let hit = try XCTUnwrap((try JSONDecoder().decode(HistoryResults.self, from: Fixture.data([88]))).messages.first)
        for (id, seq) in [(89, 89), (87, 88), (88, 89), (88, 88)] {
            var row = Fixture.row(seq); row["id"] = Fixture.id(id)
            service.jumpPage = try Fixture.delta(cursor: seq, recall: 12, edit: 13, star: 140, messages: [row])
            do {
                let original = try await model.locate(hit)
                XCTAssertEqual(id, 88); XCTAssertEqual(seq, 88); XCTAssertEqual(original, hit)
            } catch { XCTAssertFalse(id == 88 && seq == 88); XCTAssertFalse(model.messages.contains { $0.sequence < 101 }) }
        }
        XCTAssertEqual(service.jumps, [87,87,87,87]); XCTAssertEqual(model.timelineBefore, 101)
        await waitUntil { service.holdingPoll }; try service.releasePoll()
    }

    func testBrowserTeardownDropsEditedBodiesButKeepsVersionFloors() async throws {
        let service = PagingService(), model = makeModel(client: service)
        await model.connect(); defer { model.setActive(false) }
        let stars = try await model.loadFavorites(before: 0)
        let stale = try XCTUnwrap(stars.results.messages.first { $0.sequence == 56 })
        await waitUntil { !service.polls.isEmpty }; try service.releasePoll()
        await waitUntil { !model.isCurrentHit(stale) }
        let ids = Set([Fixture.id(6), Fixture.id(56)])
        // A standalone edit+star on 6 has no loaded original. Its body must
        // not become a persistent record; 56 is temporarily owned by Favorites.
        let rows = model.favoriteRows(ids: ids, before: 56, since: 150)
        XCTAssertEqual(rows.map(\.sequence), [56]); XCTAssertEqual(rows.first?.editSequence, 19)
        model.releaseHistoryRows()
        XCTAssertTrue(model.favoriteRows(ids: ids, before: 56, since: 150).isEmpty)
        XCTAssertFalse(model.isCurrentHit(stale)); XCTAssertEqual(model.messages.count, 51)
    }

    func testUnsupportedSnapshotStopsBeforePollingAndCanBeRetriedAfterUpgrade() async throws {
        let service = PagingService(), model = makeModel(client: service)
        service.unsupported = true
        await model.connect()
        XCTAssertEqual(model.phase, .offline); XCTAssertTrue(model.needsHistoryUpgrade); XCTAssertNil(model.timelineBefore)
        model.setActive(false); model.setActive(true)
        XCTAssertEqual(service.timelineRequests, [0]); XCTAssertTrue(service.polls.isEmpty)
        service.unsupported = false; model.retryAfterUpgrade()
        await waitUntil { service.holdingPoll }; try service.releasePoll()
        model.setActive(false)
        XCTAssertFalse(model.needsHistoryUpgrade); XCTAssertEqual(model.messages.count, 50)
    }

    func testDisconnectDiscardsInFlightOlderPageAndItsContinuation() async throws {
        let service = PagingService(), model = makeModel(client: service)
        await model.connect()
        let load = Task { try await model.loadEarlier() }
        await waitUntil { service.holdingEarlier && !service.polls.isEmpty }
        model.disconnect()
        service.releaseEarlier(); try service.releasePoll()
        if case .success = await load.result { XCTFail("Old page must be cancelled") }
        XCTAssertNil(model.timelineBefore); XCTAssertTrue(model.messages.isEmpty); XCTAssertTrue(model.favorites.isEmpty)
    }
}

@MainActor
private final class PagingService: ScriptedServiceAPI {
    let device = Device(id: "ios", name: "Phone", createdAt: "2026-08-30T00:00:00Z")
    var timelineRequests: [Int64] = [], favoriteRequests: [Int64] = [], searchRequests: [Int64] = [], polls: [[Int64]] = []
    var unsupported = false
    var queuedDeltas: [MessagesPage] = [], jumpPage: MessagesPage?, jumps: [Int64] = [], headOverride: Data?
    private var earlier: CheckedContinuation<Void, Never>?, poll: CheckedContinuation<MessagesPage, Never>?
    var holdingEarlier: Bool { earlier != nil }
    func releaseEarlier() { earlier?.resume(); earlier = nil }
    var holdingPoll: Bool { poll != nil }
    func finishPoll(_ page: MessagesPage) { poll?.resume(returning: page); poll = nil }
    func releasePoll() throws {
        let bytes = try JSONSerialization.data(withJSONObject: ["messages": [Fixture.row(161)], "next_cursor": 161,
            "retracted_ids": [Fixture.id(55)], "next_retraction_cursor": 18,
            "edited_messages": [Fixture.row(6, edit: 17), Fixture.row(56, edit: 19)], "next_edit_cursor": 19,
            "favorite_changes": [Fixture.star(42, false, 142), Fixture.star(6, true, 145), Fixture.star(57, false, 150)], "next_favorite_cursor": 150])
        finishPoll(try JSONDecoder().decode(MessagesPage.self, from: bytes))
    }
    func history(endpoint: ServerEndpoint, token: String, source: HistorySource, before: Int64) async throws -> HistorySnapshot {
        let bytes: Data
        if source == .favorites {
            favoriteRequests.append(before)
            if before == 0, let headOverride { return try JSONDecoder().decode(HistorySnapshot.self, from: headOverride) }
            let rows = before == 0 ? Array((40...89).reversed()) : [8]
            bytes = try Fixture.data(rows, more: before == 0, stars: rows.map { Fixture.star($0, true, $0) })
        } else {
            timelineRequests.append(before)
            if unsupported { throw FerryClient.ClientError.pagedHistoryUnavailable }
            switch before {
            case 0: bytes = try Fixture.data(Array((101...150).reversed()), more: true)
            case 101:
                await withCheckedContinuation { earlier = $0 }
                bytes = try Fixture.data(Array((51...100).reversed()), more: true, stars: [Fixture.star(57, true, 57)])
            case 51: bytes = try Fixture.data([8], high: 999, markShift: 800)
            default: throw FerryClient.ClientError.invalidResponse
            }
        }
        return try JSONDecoder().decode(HistorySnapshot.self, from: bytes)
    }
    func search(endpoint: ServerEndpoint, token: String, term: String, kind: HistoryFilter, before: Int64) async throws -> HistoryResults {
        searchRequests.append(before)
        let rows = before == 0 ? Array((2...51).reversed()) : [1]
        return try JSONDecoder().decode(HistoryResults.self, from: Fixture.data(rows, more: before == 0,
            stars: before == 0 ? [Fixture.star(42, false, 142)] : []))
    }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64?, afterFavorite: Int64?, limit: Int) async throws -> MessagesPage {
        if limit == 1, let jumpPage {
            jumps.append(after); XCTAssertNil(afterEdit); XCTAssertNil(afterFavorite)
            return jumpPage
        }
        XCTAssertEqual(limit, 50)
        polls.append([after, afterRetraction, afterEdit ?? -1, afterFavorite ?? -1])
        if !queuedDeltas.isEmpty { return queuedDeltas.removeFirst() }
        if polls.count == 1 { return await withCheckedContinuation { poll = $0 } }
        return MessagesPage(messages: [], nextCursor: after)
    }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64) async throws -> MessagesPage { throw FerryClient.ClientError.invalidResponse }
    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim { AccessClaim(device: device, token: "session") }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { throw FerryClient.ClientError.invalidResponse }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload { throw FerryClient.ClientError.invalidResponse }
}
