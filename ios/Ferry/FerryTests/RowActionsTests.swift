import UIKit
import XCTest
@testable import Ferry

private enum Row {
    static func id(_ n: Int) -> String { String(format: "%032x", n) }
    static func text(_ n: Int) -> [String: Any] {
        ["id": id(n), "sequence": n, "kind": "text", "text": "row \(n)", "sender_name": "Fixture", "created_at": "2026-08-30T00:00:00Z"]
    }
    static func star(_ n: Int, _ on: Bool, _ sequence: Int) -> [String: Any] { ["id": id(n), "favorite": on, "sequence": sequence] }
    static func audio() throws -> MessagePayload {
        let row: [String: Any] = ["id": id(3), "sequence": 3, "kind": "file", "sender_name": "Fixture", "created_at": "2026-08-30T00:00:00Z",
                                  "file": ["name": "song.m4a", "media_type": "audio/mp4", "size": 10, "download_url": "/api/v1/files/\(id(3))"]]
        return try JSONDecoder().decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: row))
    }
}

extension FerryTests {
    // MARK: Favorite removal

    func testFavoriteRemovalAppliesOnlyToTheStarTheUserSaw() throws {
        let id = Row.id(1), session = UUID()
        XCTAssertNil(FavoriteRemoval(messageID: id, star: nil, session: session), "Adding never asks")
        XCTAssertNil(FavoriteRemoval(messageID: id, star: FavoriteChange(id: id, favorite: false, sequence: 4), session: session))
        XCTAssertNil(FavoriteRemoval(messageID: id, star: FavoriteChange(id: Row.id(2), favorite: true, sequence: 4), session: session))
        let seen = FavoriteChange(id: id, favorite: true, sequence: 4)
        let removal = try XCTUnwrap(FavoriteRemoval(messageID: id, star: seen, session: session))
        XCTAssertTrue(removal.applies(star: seen, listed: true, session: session))
        XCTAssertFalse(removal.applies(star: FavoriteChange(id: id, favorite: true, sequence: 7), listed: true, session: session),
                       "Unstarred and starred again elsewhere before the user confirmed")
        XCTAssertFalse(removal.applies(star: FavoriteChange(id: id, favorite: false, sequence: 5), listed: true, session: session), "Already removed")
        XCTAssertFalse(removal.applies(star: nil, listed: true, session: session), "Recalled")
        XCTAssertFalse(removal.applies(star: seen, listed: false, session: session), "The row left its view")
        XCTAssertFalse(removal.applies(star: seen, listed: true, session: UUID()), "Another session or timeline")
    }

    func testConfirmedFavoriteRemovalSendsNothingOnceTheStarChanged() async throws {
        let service = StarService(), model = makeModel(client: service)
        await model.connect()
        defer { model.setActive(false) }
        let message = try XCTUnwrap(model.messages.first)
        let seen = try XCTUnwrap(model.favoriteRemoval(for: message))
        XCTAssertTrue(model.removalApplies(seen, listed: true))
        XCTAssertFalse(model.removalApplies(seen, listed: false), "Favorites no longer lists the row")

        // Another device unstarred and starred it again while the dialog was open.
        service.stars = [Row.star(1, true, 7)]
        model.setActive(false); model.setActive(true)
        await waitUntil { model.favorites[message.id]?.sequence == 7 }
        XCTAssertEqual(model.favorites[message.id]?.sequence, 7)
        await model.confirmRemoval(seen, of: message)
        XCTAssertTrue(service.requests.isEmpty, "A stale confirmation never unstars")
        XCTAssertEqual(model.favorites[message.id]?.favorite, true)

        let current = try XCTUnwrap(model.favoriteRemoval(for: message))
        await model.confirmRemoval(current, of: message)
        XCTAssertEqual(service.requests, [message.id + " false"])
        XCTAssertEqual(model.favorites[message.id]?.favorite, false)
        XCTAssertNil(model.favoriteRemoval(for: message))
        await model.confirmRemoval(current, of: message)
        XCTAssertEqual(service.requests.count, 1, "Confirming the same removal twice sends one request")
    }

    // MARK: Search types

    func testSearchOffersTheChatFilterKindsWithOrWithoutText() async throws {
        XCTAssertEqual(HistoryFilter.search, [.all, .media, .gif, .link, .voice, .music, .document])
        XCTAssertEqual(HistoryFilter.search.map(\.filterLabel), ["All", "Media", "GIFs", "Links", "Voice", "Music", "Files"])
        XCTAssertEqual(Set(HistoryFilter.search), Set(HistoryFilter.chatFilters))
        let client = FerryClient(session: URLSession(configuration: configuration()))
        let endpoint = try ServerEndpoint("http://127.0.0.1:8080"), origin = endpoint.origin
        defer { URLStub.handler = nil }
        for kind in HistoryFilter.search {
            for (term, q) in [("", ""), ("  C++ pier ", "C%2B%2B%20pier")] where !(term.isEmpty && kind == .all) {
                let expected = "/api/v1/search?q=\(q)&kind=\(kind.rawValue)&before=0&limit=50"
                URLStub.handler = { request in
                    let url = try XCTUnwrap(request.url)
                    XCTAssertEqual(url.absoluteString.replacingOccurrences(of: origin, with: ""), expected)
                    return (HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: nil)!,
                            Data(#"{"messages":[],"has_more":false,"next_before":0,"favorite_changes":[]}"#.utf8))
                }
                let page = try await client.search(endpoint: endpoint, token: "session", term: term, kind: kind, before: 0)
                XCTAssertTrue(page.messages.isEmpty)
            }
        }
        URLStub.handler = { _ in XCTFail("An empty All search reached the network"); throw URLError(.badURL) }
        do { _ = try await client.search(endpoint: endpoint, token: "session", term: "  ", kind: .all, before: 0); XCTFail("Accepted") }
        catch { XCTAssertTrue(error is TransferIssue) }
    }

    // MARK: Timeline filters

    func testTimelineFilterLabelsAndToggleOrderMatchTheWeb() {
        XCTAssertEqual(TimelineFilterQuery.types.map(\.label), ["Media", "Files", "Links", "Music", "Voice", "GIFs"])
        var query = TimelineFilterQuery()
        XCTAssertTrue(query.isEmpty)
        XCTAssertEqual(query.typeText, "All")
        XCTAssertEqual(query.typeName, "Filter by type: all")
        query.kinds = TimelineFilterQuery.toggled(query.kinds, .link, order: TimelineFilterQuery.types)
        XCTAssertEqual(query.typeText, "Links")
        query.kinds = TimelineFilterQuery.toggled(query.kinds, .media, order: TimelineFilterQuery.types)
        query.kinds = TimelineFilterQuery.toggled(query.kinds, .gif, order: TimelineFilterQuery.types)
        XCTAssertEqual(query.kinds, [.media, .link, .gif], "Menu order, not tap order")
        XCTAssertEqual(query.typeText, "Media +2")
        XCTAssertEqual(query.typeName, "Filter by type: Media, Links, GIFs")
        query.kinds = TimelineFilterQuery.toggled(query.kinds, .link, order: TimelineFilterQuery.types)
        XCTAssertEqual(query.kinds, [.media, .gif])
        XCTAssertEqual(TimelineFilterQuery.tagText([]), "Tags")
        XCTAssertEqual(TimelineFilterQuery.tagText(["Work"]), "Work")
        XCTAssertEqual(TimelineFilterQuery.tagText(["Work", "Home"]), "2 tags")
        XCTAssertEqual(TimelineFilterQuery.tagName([]), "Filter by tag: all tags")
        XCTAssertEqual(query.title([]), "Media or GIFs")
        XCTAssertEqual(query.title(["Work", "Home"]), "Media or GIFs · Tags: Work or Home")
        XCTAssertEqual(TimelineFilterQuery(tags: ["a"]).title(["Work"]), "All · Tag: Work")
        XCTAssertFalse(TimelineFilterQuery(tags: ["a"]).isEmpty)
    }

    func testTimelineFilterSendsRepeatedKindsAndTags() async throws {
        let client = FerryClient(session: URLSession(configuration: configuration()))
        let endpoint = try ServerEndpoint("http://127.0.0.1:8080"), origin = endpoint.origin
        defer { URLStub.handler = nil }
        let a = String(repeating: "a", count: 32), b = String(repeating: "b", count: 32)
        let cases: [([HistoryFilter], [String], String)] = [
            ([.media, .link], [], "/api/v1/search?q=&kind=media&kind=link&before=0&limit=50"),
            ([], [a, b], "/api/v1/search?kind=all&before=0&limit=50&tag=\(a)&tag=\(b)"),
            ([.gif], [a], "/api/v1/search?kind=gif&before=0&limit=50&tag=\(a)"),
        ]
        for (kinds, tags, expected) in cases {
            URLStub.handler = { request in
                let url = try XCTUnwrap(request.url)
                XCTAssertEqual(url.absoluteString.replacingOccurrences(of: origin, with: ""), expected)
                return (HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: nil)!,
                        Data(#"{"messages":[],"has_more":false,"next_before":0,"favorite_changes":[]}"#.utf8))
            }
            _ = try await client.search(endpoint: endpoint, token: "session", term: "", kinds: kinds, tags: tags, before: 0)
        }
        URLStub.handler = { _ in XCTFail("A malformed filter reached the network"); throw URLError(.badURL) }
        let malformed: [([HistoryFilter], [String])] = [([.all, .media], []), ([.media, .media], []), ([], [a, a]), ([], ["Work"])]
        for (kinds, tags) in malformed {
            do { _ = try await client.search(endpoint: endpoint, token: "session", term: "", kinds: kinds, tags: tags, before: 0); XCTFail("Accepted") }
            catch { XCTAssertEqual(error as? FerryClient.ClientError, .invalidResponse) }
        }
    }

    // MARK: Playback gate

    func testTransientChromeKeepsChatPlayersWhileBackgroundEndsThem() throws {
        let model = makeModel(client: FerryClient()), message = try Row.audio(), selection = MessageSelection()
        let underMenu = MessageRow(model: model, message: message, visible: false, playable: true, selection: selection, inBatch: false)
        XCTAssertFalse(underMenu.active, "Image and link-preview reads still pause under the menu or a dialog")
        XCTAssertEqual(underMenu.playerActive, true, "The navigation menu, popovers and dialogs never end playback")
        let replaced = MessageRow(model: model, message: message, visible: false, playable: false, selection: selection, inBatch: false)
        XCTAssertEqual(replaced.playerActive, false, "A sheet, page, picker, filter or full-screen cover still ends it")
        let browser = MessageRow(model: model, message: message, visible: true, selection: selection, inBatch: false)
        XCTAssertNil(browser.playerActive, "Search, Favorites and the filter keep a single gate")
        XCTAssertTrue(browser.active)
        model.setActive(false)
        let background = MessageRow(model: model, message: message, visible: true, playable: true, selection: selection, inBatch: false)
        XCTAssertEqual(background.playerActive, false); XCTAssertFalse(background.active)
    }

    // MARK: Scrolling costs

    func testLinkedTextIsReusedPerTextAndSettingsAndStaysBounded() {
        let memory = LinkPreviewMemory()
        let text = "See https://github.com/ferry/cove and https://youtu.be/ABCDEFGHI_j"
        let first = memory.linked(text, previews: true, videos: true), fresh = LinkedMessageText(text)
        XCTAssertEqual(first.body, fresh.body)
        XCTAssertEqual(first.cards.map(\.token), fresh.cards.map(\.token))
        XCTAssertEqual(first.cards.count, 2)
        XCTAssertEqual(memory.linked(text, previews: true, videos: false).cards.map(\.token), LinkedMessageText(text, videos: false).cards.map(\.token))
        XCTAssertTrue(memory.linked(text, previews: false, videos: true).cards.isEmpty, "Display settings are part of the key")
        XCTAssertEqual(memory.linkedCount, 3)
        _ = memory.linked(text, previews: true, videos: true)
        XCTAssertEqual(memory.linkedCount, 3, "A repeated row body reuses the entry")
        for n in 0..<300 { _ = memory.linked("note \(n)", previews: true, videos: true) }
        XCTAssertEqual(memory.linkedCount, LinkPreviewMemory.linkedLimit.count)
        let large = String(repeating: "x", count: 60_000)
        for n in 0..<40 { _ = memory.linked(large + "\(n)", previews: true, videos: true) }
        XCTAssertGreaterThan(memory.linkedCount, 0)
        XCTAssertLessThanOrEqual(memory.linkedCount * 60_000, LinkPreviewMemory.linkedLimit.bytes)
    }

    func testBackgroundDecodeMatchesTheBoundedDecode() async throws {
        let png = try XCTUnwrap(Data(base64Encoded: "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="))
        let background = await ImageSample.decodeInBackground(png, maxPixel: 1600)
        XCTAssertEqual(background?.width, ImageSample.decode(png, maxPixel: 1600)?.cgImage?.width)
        XCTAssertEqual(background?.width, 1)
        let unreadable = await ImageSample.decodeInBackground(Data("not an image".utf8), maxPixel: 1600)
        XCTAssertNil(unreadable)
    }
}

@MainActor
private final class StarService: ScriptedServiceAPI {
    private let device = Device(id: "ios", name: "Test iPhone", createdAt: "2026-08-30T00:00:00Z")
    var stars: [[String: Any]] = []
    private(set) var requests: [String] = []

    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim { AccessClaim(device: device, token: "token") }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { fatalError() }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload { fatalError() }

    func history(endpoint: ServerEndpoint, token: String, source: HistorySource, before: Int64) async throws -> HistorySnapshot {
        let object: [String: Any] = ["messages": [Row.text(1)], "has_more": false, "next_before": 0, "favorite_changes": [Row.star(1, true, 4)],
                                     "next_cursor": 1, "next_retraction_cursor": 0, "next_edit_cursor": 0, "next_favorite_cursor": 4]
        return try JSONDecoder().decode(HistorySnapshot.self, from: JSONSerialization.data(withJSONObject: object))
    }

    // Every poll repeats the latest stars; an older sequence never overrides a newer change.
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64) async throws -> MessagesPage {
        let object: [String: Any] = ["messages": [Any](), "next_cursor": after, "retracted_ids": [Any](), "next_retraction_cursor": afterRetraction,
                                     "edited_messages": [Any](), "next_edit_cursor": 0, "favorite_changes": stars, "next_favorite_cursor": stars.isEmpty ? 4 : 7]
        return try JSONDecoder().decode(MessagesPage.self, from: JSONSerialization.data(withJSONObject: object))
    }

    func favorite(endpoint: ServerEndpoint, token: String, id: String, value: Bool) async throws -> FavoriteChange {
        requests.append("\(id) \(value)")
        return FavoriteChange(id: id, favorite: value, sequence: 9)
    }
}
