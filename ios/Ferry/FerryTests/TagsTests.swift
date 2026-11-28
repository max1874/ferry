import UIKit
import XCTest
@testable import Ferry

private enum TagFixture {
    static func id(_ n: Int) -> String { String(format: "%032x", n) }
    static let alpha = String(repeating: "a", count: 32)
    static let beta = String(repeating: "b", count: 32)
    static let gamma = String(repeating: "c", count: 32)
    static let other = String(repeating: "e", count: 32)
    static func revision(_ n: Int) -> String { String(format: "%032x", 0xf000 + n) }

    static func text(_ n: Int, tags: [String] = []) -> [String: Any] {
        var row: [String: Any] = ["id": id(n), "sequence": n, "kind": "text", "text": "row \(n)", "sender_name": "Fixture",
                                  "created_at": "2026-08-30T00:00:00Z"]
        if !tags.isEmpty { row["tags"] = tags }
        return row
    }

    /// Alpha is shared, Beta belongs to Default, Gamma to another timeline. Sorted by name.
    static var catalog: [String: Any] {
        ["revision": revision(1), "tags": [
            ["id": alpha, "name": "Alpha", "color": "blue", "scope": "all", "count": 1],
            ["id": beta, "name": "Beta", "color": "red", "scope": "timeline", "timeline_id": ServerEndpoint.defaultTimeline, "count": 0],
            ["id": gamma, "name": "Gamma", "color": "green", "scope": "timeline", "timeline_id": other, "count": 1],
        ]]
    }

    static func feed(after: Int64, tagCursor: Int, changes: [[String: Any]]) -> [String: Any] {
        ["messages": [Any](), "next_cursor": after, "retracted_ids": [Any](), "next_retraction_cursor": 0,
         "edited_messages": [Any](), "next_edit_cursor": 0, "favorite_changes": [Any](), "next_favorite_cursor": 0,
         "tag_changes": changes, "next_tag_cursor": tagCursor, "tags_revision": revision(1)]
    }
}

extension FerryTests {
    // MARK: Tags

    func testTagWireShapesAreValidated() throws {
        let decoder = JSONDecoder()
        let catalog = try decoder.decode(TagCatalog.self, from: JSONSerialization.data(withJSONObject: TagFixture.catalog))
        XCTAssertEqual(catalog.available(in: ServerEndpoint.defaultTimeline).map(\.name), ["Alpha", "Beta"],
                       "A timeline offers the shared tags and its own")
        XCTAssertEqual(catalog.available(in: TagFixture.other).map(\.name), ["Alpha", "Gamma"])
        XCTAssertEqual(catalog.tag(TagFixture.alpha)?.shared, true)

        let bad: [[String: Any]] = [
            ["id": TagFixture.alpha, "name": "X", "color": "blue", "scope": "all", "timeline_id": ServerEndpoint.defaultTimeline, "count": 0],
            ["id": TagFixture.alpha, "name": "X", "color": "blue", "scope": "timeline", "count": 0],
            ["id": TagFixture.alpha, "name": "X", "color": "", "scope": "all", "count": 0],
            ["id": TagFixture.alpha, "name": "X", "color": 5, "scope": "all", "count": 0],
            ["id": "not-hex", "name": "X", "color": "blue", "scope": "all", "count": 0],
        ]
        for row in bad {
            XCTAssertThrowsError(try decoder.decode(TagInfo.self, from: JSONSerialization.data(withJSONObject: row)), "\(row)")
        }

        // The palette grows on the server: an unknown color is shown as gray, a known new one as itself.
        XCTAssertEqual(TagColor.allCases.count, 27)
        for (raw, color) in [("chartreuse", TagColor.gray), ("magenta", .magenta), ("brown", .brown)] {
            let row: [String: Any] = ["id": TagFixture.alpha, "name": "X", "color": raw, "scope": "all", "count": 0]
            XCTAssertEqual(try decoder.decode(TagInfo.self, from: JSONSerialization.data(withJSONObject: row)).color, color)
        }

        let unsorted = TagFixture.text(1, tags: [TagFixture.beta, TagFixture.alpha])
        XCTAssertThrowsError(try decoder.decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: unsorted)))
        let tagged = try decoder.decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: TagFixture.text(1, tags: [TagFixture.alpha])))
        XCTAssertEqual(tagged.tags, [TagFixture.alpha])

        // The tag stream is all three keys or none.
        var partial = TagFixture.feed(after: 0, tagCursor: 3, changes: [])
        partial.removeValue(forKey: "tags_revision")
        XCTAssertThrowsError(try decoder.decode(MessagesPage.self, from: JSONSerialization.data(withJSONObject: partial)))
        let reordered = TagFixture.feed(after: 0, tagCursor: 9, changes: [["id": TagFixture.id(1), "tags": [Any](), "sequence": 8],
                                                                          ["id": TagFixture.id(2), "tags": [Any](), "sequence": 7]])
        XCTAssertThrowsError(try decoder.decode(MessagesPage.self, from: JSONSerialization.data(withJSONObject: reordered)))

        XCTAssertEqual(TagJSON.nameProblem("   "), "Enter a tag name.")
        XCTAssertNil(TagJSON.nameProblem(" Work "))
        XCTAssertNotNil(TagJSON.nameProblem(String(repeating: "a", count: 33)))
        XCTAssertEqual(TagPills.pillName("Twelve chars"), "Twelve chars")
        XCTAssertEqual(TagPills.pillName("Thirteen char"), "Thirteen cha…")
    }

    func testTagConfirmationsStateTheExactScopeAndCount() {
        let shared = TagInfo(id: TagFixture.alpha, name: "Alpha", color: .blue, timelineID: nil, count: 3)
        let delete = TagConfirm(kind: .delete, tag: shared, timeline: .defaultTimeline, count: 3, revision: TagFixture.revision(1))
        XCTAssertEqual(delete.title, "Delete tag “Alpha”?")
        XCTAssertEqual(delete.message, "It will be removed from 3 messages, in all timelines. The messages stay.")
        let local = TagInfo(id: TagFixture.beta, name: "Beta", color: .red, timelineID: ServerEndpoint.defaultTimeline, count: 1)
        let deleteLocal = TagConfirm(kind: .delete, tag: local, timeline: .defaultTimeline, count: 1, revision: TagFixture.revision(1))
        XCTAssertEqual(deleteLocal.message, "It will be removed from 1 message. The messages stay.")
        let keep = TagConfirm(kind: .keepOnlyHere(TagUpdate(scope: .keepOnly(ServerEndpoint.defaultTimeline))), tag: shared,
                              timeline: .defaultTimeline, count: 0, revision: TagFixture.revision(1))
        XCTAssertEqual(keep.title, "“Alpha” will belong only to “Default”.")
        XCTAssertEqual(keep.message, "No messages in other timelines use it.")
        let removing = TagConfirm(kind: .keepOnlyHere(TagUpdate(scope: .keepOnly(ServerEndpoint.defaultTimeline))), tag: shared,
                                  timeline: .defaultTimeline, count: 2, revision: TagFixture.revision(1))
        XCTAssertEqual(removing.message, "It will be removed from 2 messages in other timelines. The messages stay.")
    }

    func testTagsSyncFromTheSnapshotAndTheStreamAndShowOnlyAvailableTags() async throws {
        let service = TagService(), model = makeModel(client: service)
        await model.connect()
        defer { model.setActive(false) }
        await waitUntil { model.tags.catalog != nil }
        XCTAssertEqual(model.tags.supported, true)
        XCTAssertEqual(model.tags.cursor, 5, "The stream starts at the snapshot's mark")
        let first = try XCTUnwrap(model.messages.first { $0.id == TagFixture.id(1) })
        XCTAssertEqual(model.tags.shown(first, in: model.timeline.id).map(\.name), ["Alpha"], "Another timeline's tag is never shown")

        // Another device adds Beta: the feed reports it after the cursor.
        service.changes = [["id": TagFixture.id(1), "tags": [TagFixture.alpha, TagFixture.beta], "sequence": 6]]
        service.tagCursor = 6
        model.setActive(false); model.setActive(true)
        await waitUntil { model.tags.states[first.id]?.sequence == 6 }
        XCTAssertEqual(model.tags.shown(first, in: model.timeline.id).map(\.name), ["Alpha", "Beta"])
        XCTAssertTrue(service.tagAfters.contains(5), "Polls ask for tag changes after the cursor")

        // An older state never overrides a newer one.
        model.tags.absorb([first], mark: 5, model: model)
        XCTAssertEqual(model.tags.states[first.id]?.sequence, 6)
    }

    func testTagToggleIsOneAtomicRequestForTheMembersThatNeedIt() async throws {
        let service = TagService(), model = makeModel(client: service)
        await model.connect()
        defer { model.setActive(false) }
        await waitUntil { model.tags.catalog != nil }
        let alpha = try XCTUnwrap(model.tags.catalog?.tag(TagFixture.alpha))
        XCTAssertEqual(model.tags.mark(alpha.id, members: model.messages), .partial)

        model.tags.toggle(alpha, members: model.messages, key: "batch:x", model: model)
        XCTAssertEqual(model.tags.pending, [TagFixture.id(2)], "Only the member that lacks it")
        await waitUntil { model.tags.pending.isEmpty }
        XCTAssertEqual(service.assignments, ["\(TagFixture.id(2)) +\(alpha.id)"])
        XCTAssertEqual(model.tags.mark(alpha.id, members: model.messages), .all)

        model.tags.toggle(alpha, members: model.messages, key: "batch:x", model: model)
        await waitUntil { model.tags.pending.isEmpty }
        XCTAssertEqual(service.assignments.last, "\(TagFixture.id(1)),\(TagFixture.id(2)) -\(alpha.id)", "A checked tag comes off every member")
        XCTAssertEqual(model.tags.mark(alpha.id, members: model.messages), .absent)

        // Another timeline's tag is never applied here.
        let gamma = try XCTUnwrap(model.tags.catalog?.tag(TagFixture.gamma))
        model.tags.toggle(gamma, members: model.messages, key: "batch:x", model: model)
        XCTAssertTrue(model.tags.pending.isEmpty)
        XCTAssertEqual(service.assignments.count, 2)

        // A refusal is reported, never retried, and leaves nothing pending.
        service.refuse = true
        model.tags.toggle(alpha, members: model.messages, key: "batch:x", model: model)
        await waitUntil { model.tags.pending.isEmpty }
        XCTAssertEqual(service.assignments.count, 3)
        XCTAssertNotNil(model.tags.failures["batch:x"])
    }

    func testDisconnectDropsEveryTagState() async throws {
        let service = TagService(), model = makeModel(client: service)
        await model.connect()
        await waitUntil { model.tags.catalog != nil }
        model.tags.open(model: model)
        XCTAssertNotNil(model.tags.panel)
        model.disconnect()
        XCTAssertNil(model.tags.catalog)
        XCTAssertNil(model.tags.panel)
        XCTAssertNil(model.tags.cursor)
        XCTAssertTrue(model.tags.states.isEmpty)
    }

    func testOlderServerHasNoTags() async throws {
        let model = makeModel(client: TaglessService())
        await model.connect()
        defer { model.setActive(false) }
        await waitUntil { model.tags.supported != nil }
        XCTAssertEqual(model.tags.supported, false)
        XCTAssertNil(model.tags.cursor)
        let row = try JSONDecoder().decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: TagFixture.text(1)))
        XCTAssertNil(TagMenuContext(model: model, members: [row], key: row.id), "No Tags submenu on a server without tags")
    }
}

/// History with tag marks, a catalog and an assignment route that keeps each message's set.
@MainActor
private final class TagService: ScriptedServiceAPI {
    private let device = Device(id: "ios", name: "Test iPhone", createdAt: "2026-08-30T00:00:00Z")
    var changes: [[String: Any]] = []
    var tagCursor = 5
    var refuse = false
    private(set) var tagAfters: [Int64?] = []
    private(set) var assignments: [String] = []
    private var sets: [String: [String]] = [TagFixture.id(1): [TagFixture.alpha, TagFixture.gamma]]
    private var sequence: Int64 = 20

    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim { AccessClaim(device: device, token: "token") }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { fatalError() }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload { fatalError() }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64) async throws -> MessagesPage {
        MessagesPage(messages: [], nextCursor: after)
    }

    func history(endpoint: ServerEndpoint, token: String, source: HistorySource, before: Int64) async throws -> HistorySnapshot {
        let object: [String: Any] = ["messages": [TagFixture.text(2), TagFixture.text(1, tags: [TagFixture.alpha, TagFixture.gamma])],
                                     "has_more": false, "next_before": 0, "favorite_changes": [Any](), "next_cursor": 2,
                                     "next_retraction_cursor": 0, "next_edit_cursor": 0, "next_favorite_cursor": 0,
                                     "next_tag_cursor": 5, "tags_revision": TagFixture.revision(1)]
        return try JSONDecoder().decode(HistorySnapshot.self, from: JSONSerialization.data(withJSONObject: object))
    }

    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64?, afterFavorite: Int64?,
                  afterTag: Int64?, limit: Int) async throws -> MessagesPage {
        tagAfters.append(afterTag)
        let object = TagFixture.feed(after: after, tagCursor: tagCursor, changes: changes)
        return try JSONDecoder().decode(MessagesPage.self, from: JSONSerialization.data(withJSONObject: object))
    }

    func tags(endpoint: ServerEndpoint, token: String) async throws -> TagCatalog {
        try JSONDecoder().decode(TagCatalog.self, from: JSONSerialization.data(withJSONObject: TagFixture.catalog))
    }

    func setMessageTags(endpoint: ServerEndpoint, token: String, ids: [String], add: [String], remove: [String]) async throws -> [TagChange] {
        assignments.append(ids.joined(separator: ",") + " " + add.map { "+" + $0 }.joined() + remove.map { "-" + $0 }.joined())
        if refuse { throw FerryAPIError(status: 409, code: "tag_not_allowed", message: "That tag is not available in this timeline.") }
        return ids.map { id in
            let next = Set(sets[id] ?? []).union(add).subtracting(remove).sorted()
            sets[id] = next
            sequence += 1
            return TagChange(id: id, tags: next, sequence: sequence)
        }
    }
}

/// An older server: history without tag marks.
@MainActor
private final class TaglessService: ScriptedServiceAPI {
    private let device = Device(id: "ios", name: "Test iPhone", createdAt: "2026-08-30T00:00:00Z")
    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim { AccessClaim(device: device, token: "token") }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload { fatalError() }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload { fatalError() }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64) async throws -> MessagesPage {
        MessagesPage(messages: [], nextCursor: after)
    }
}
