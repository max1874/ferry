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

@MainActor final class NativeTagsContractTests: XCTestCase {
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

}
