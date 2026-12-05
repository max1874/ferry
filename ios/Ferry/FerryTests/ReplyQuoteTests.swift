import XCTest
@testable import Ferry

final class ReplyQuoteTests: XCTestCase {
    private let id = String(repeating: "a", count: 32)

    private func quote(_ values: [String: Any]) throws -> ReplyRef {
        try JSONDecoder().decode(ReplyRef.self, from: JSONSerialization.data(withJSONObject: values))
    }

    func testResolvedGroupUsesSharedNameAndDisappearingGroupCannotOpen() throws {
        var values: [String: Any] = ["id": id, "available": true, "sequence": 1, "kind": "file",
            "sender_name": "Phone", "sender_display_name": " Ada ", "group_count": 3,
            "file": ["name": "first.png", "media_type": "image/png"]]
        let live = try quote(values)
        XCTAssertTrue(live.live)
        XCTAssertEqual(live.sender, "Ada")
        XCTAssertEqual(live.excerpt, "3 files · first.png")
        values["group_count"] = 1
        XCTAssertFalse(try quote(values).live)
        XCTAssertFalse(try quote(["id": id, "available": false]).live)
        XCTAssertFalse(try quote(["id": id, "available": true]).live)
    }

    func testReplyBodyKeepsOnlyTheReferenceAndFailsClosedForInvalidIDs() throws {
        let body = try XCTUnwrap(JSONSerialization.jsonObject(with: MessageExpiry.textBody("Answer",
            expiresIn: 60, replyTo: id, replyGroup: true)) as? [String: Any])
        XCTAssertEqual(Set(body.keys), ["text", "expires_in", "reply_to", "reply_to_group"])
        XCTAssertEqual(body["reply_to"] as? String, id)
        XCTAssertEqual(body["reply_to_group"] as? Bool, true)
        XCTAssertThrowsError(try MessageExpiry.textBody("Answer", expiresIn: nil, replyTo: "short"))
        XCTAssertThrowsError(try MessageExpiry.textBody("Answer", expiresIn: nil, replyGroup: true))
    }

    func testWholeGroupTargetRequiresOneSendAndUsesItsFirstFile() throws {
        func file(_ number: Int, batch: String) throws -> MessagePayload {
            try JSONDecoder().decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: [
                "id": String(repeating: String(number), count: 32), "sequence": number,
                "kind": "file", "sender_name": "Phone", "created_at": "2026-11-28T10:00:00Z",
                "batch_id": batch, "file": ["name": "file\(number).png", "media_type": "image/png",
                    "size": 1, "download_url": "/api/v1/files/\(number)"]]))
        }
        let first = try file(1, batch: id), second = try file(2, batch: id)
        XCTAssertEqual(GroupReply([second, first])?.first, first)
        XCTAssertEqual(GroupReply([second, first])?.count, 2)
        XCTAssertNil(GroupReply([first]))
        XCTAssertNil(GroupReply([first, try file(3, batch: String(repeating: "b", count: 32))]))
    }
}
