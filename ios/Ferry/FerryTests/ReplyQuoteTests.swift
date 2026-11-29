import XCTest
@testable import Ferry

extension FerryTests {
    private func replyRow(_ reply: String?) throws -> MessagePayload {
        let extra = reply.map { #","reply_to":"# + $0 } ?? ""
        let json = #"{"id":"m2","sequence":2,"kind":"text","text":"yes","sender_name":"Phone","created_at":"2026-11-28T10:00:00Z""# + extra + "}"
        return try JSONDecoder().decode(MessagePayload.self, from: Data(json.utf8))
    }

    func testReplyReferenceDecodesLiveUnavailableAndMalformedOriginals() throws {
        let id = String(repeating: "a", count: 32)
        XCTAssertNil(try replyRow(nil).replyTo)
        XCTAssertNil(try replyRow("null").replyTo)

        let text = try XCTUnwrap(try replyRow(#"{"id":"\#(id)","available":true,"sequence":1,"kind":"text","sender_name":"Mac","text":"Meet at the pier?"}"#).replyTo)
        XCTAssertTrue(text.live)
        XCTAssertEqual(text.id, id)
        XCTAssertEqual(text.sequence, 1)
        XCTAssertEqual(text.sender, "Mac")
        XCTAssertEqual(text.excerpt, "Meet at the pier?")

        let file = try XCTUnwrap(try replyRow(#"{"id":"\#(id)","available":true,"sequence":3,"kind":"file","sender_name":"","file":{"name":"a.png","media_type":"image/png"}}"#).replyTo)
        XCTAssertTrue(file.live)
        XCTAssertEqual(file.sender, "Unknown device")
        XCTAssertEqual(file.excerpt, "a.png · image/png")

        let gone = try XCTUnwrap(try replyRow(#"{"id":"\#(id)","available":false}"#).replyTo)
        XCTAssertFalse(gone.live, "A recalled original is only unavailable")
        for malformed in [#""x""#, #"{"id":"\#(id)","available":true}"#, #"{"id":"short","available":true,"sequence":1,"kind":"text"}"#,
                          #"{"id":"\#(id)","available":true,"sequence":0,"kind":"text"}"#] {
            let ref = try XCTUnwrap(try replyRow(malformed).replyTo, "A present reference still marks a reply")
            XCTAssertFalse(ref.live, malformed)
        }
    }

    func testReplyPreviewTextMatchesTheWeb() {
        XCTAssertEqual(ReplyText.sender(name: "Phone", agent: true), "Agent")
        XCTAssertEqual(ReplyText.sender(name: "", agent: false), "Unknown device")
        XCTAssertEqual(ReplyText.excerpt(text: "hi", fileName: nil, fileType: nil), "hi")
        XCTAssertEqual(ReplyText.excerpt(text: nil, fileName: "b.pdf", fileType: "application/pdf"), "b.pdf · application/pdf")
        XCTAssertEqual(ReplyText.unavailable, "Original message unavailable")
    }

    func testReplySendsNameTheOriginalExactlyAsTheWeb() throws {
        func object(_ data: Data) throws -> NSDictionary { try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? NSDictionary) }
        let original = String(repeating: "b", count: 32), id = String(repeating: "c", count: 32)
        XCTAssertEqual(try object(MessageExpiry.textBody("yes", expiresIn: nil, replyTo: original)),
                       ["text": "yes", "reply_to": original] as NSDictionary)
        XCTAssertEqual(try object(MessageExpiry.textBody("yes", expiresIn: nil)), ["text": "yes"] as NSDictionary)
        XCTAssertEqual(try object(IntegrationJSON.interactionBody(id: id, revision: "r1", kind: .prompt, text: "/stop", callback: nil, replyTo: original)),
                       ["id": id, "revision": "r1", "kind": "prompt", "text": "/stop", "reply_to": original] as NSDictionary)
        XCTAssertThrowsError(try IntegrationJSON.interactionBody(id: id, revision: "r1", kind: .command, text: "/stop", callback: nil, replyTo: original))
        XCTAssertThrowsError(try IntegrationJSON.interactionBody(id: id, revision: "r1", kind: .prompt, text: "", callback: nil,
                                                                 files: [String(repeating: "d", count: 32)], replyTo: original))
        XCTAssertThrowsError(try IntegrationJSON.interactionBody(id: id, revision: "r1", kind: .prompt, text: "x", callback: nil, replyTo: "short"))
    }

    func testServerFeaturesComeFromTheSessionHeaders() throws {
        let url = try XCTUnwrap(URL(string: "http://127.0.0.1:8080/api/v1/session"))
        let both = HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: ["X-Ferry-Replies": "1", "X-Ferry-Sender-Photos": "1"])
        XCTAssertEqual(ServerFeatures(headers: both), ServerFeatures(replies: true, senderPhotos: true))
        let older = HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: [:])
        XCTAssertEqual(ServerFeatures(headers: older), ServerFeatures())
        XCTAssertEqual(ServerFeatures(headers: nil), ServerFeatures())
    }

    private func groupFile(_ name: String, _ sequence: Int, batch: String?) throws -> MessagePayload {
        var row: [String: Any] = ["id": String(repeating: String(sequence), count: 32), "sequence": sequence, "kind": "file",
                                  "sender_name": "Mac", "created_at": "2026-11-28T10:00:00Z",
                                  "file": ["name": name, "media_type": "audio/mpeg", "size": 1, "download_url": "/api/v1/files/\(sequence)"]]
        if let batch { row["batch_id"] = batch }
        return try JSONDecoder().decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: row))
    }

    func testGroupReplyQuotesTheWholeSendThroughItsFirstFileAsTheWeb() throws {
        let batch = String(repeating: "c", count: 32)
        let b = try groupFile("Dock b.mp3", 5, batch: batch), a = try groupFile("Harbor.mp3", 4, batch: batch)
        let c = try groupFile("Dock c.mp3", 6, batch: batch)
        // Listed out of order: the first file is the lowest sequence; the count is every listed file.
        let target = try XCTUnwrap(GroupReply([b, c, a]))
        XCTAssertEqual(target.first, a)
        XCTAssertEqual(target.count, 3)
        XCTAssertNil(GroupReply([a]), "One file is not a group")
        let other = try groupFile("Other.mp3", 7, batch: String(repeating: "d", count: 32))
        XCTAssertNil(GroupReply([a, other]), "Two sends are not one group")
        let x = try groupFile("x.mp3", 1, batch: nil), y = try groupFile("y.mp3", 2, batch: nil)
        XCTAssertNil(GroupReply([x, y]), "Files without a send are not a group")

        // Composer preview and sent quote read the same, as on Web.
        XCTAssertEqual(ReplyText.excerpt(a, group: target.count), "3 files · Harbor.mp3")
        XCTAssertEqual(ReplyText.excerpt(a), "Harbor.mp3 · audio/mpeg", "A file's own Reply still quotes that file")
        XCTAssertEqual(ReplyText.excerpt(text: nil, fileName: "Harbor.mp3", fileType: "audio/mpeg", groupCount: 3), "3 files · Harbor.mp3")
    }

    func testGroupReplyQuoteIsUnavailableOnceTheGroupIsGone() throws {
        let id = String(repeating: "a", count: 32)
        func ref(_ extra: String, kind: String = "file") throws -> ReplyRef {
            try XCTUnwrap(try replyRow(#"{"id":"\#(id)","available":true,"sequence":3,"kind":"\#(kind)","sender_name":"Mac","file":{"name":"Harbor.mp3","media_type":"audio/mpeg"}"# + extra + "}").replyTo)
        }
        let group = try ref(#","group_count":3"#)
        XCTAssertTrue(group.live)
        XCTAssertTrue(group.group, "Its jump highlights the group")
        XCTAssertEqual(group.excerpt, "3 files · Harbor.mp3")
        let single = try ref("")
        XCTAssertTrue(single.live)
        XCTAssertFalse(single.group)
        XCTAssertEqual(single.excerpt, "Harbor.mp3 · audio/mpeg")
        for gone in [#","group_count":1"#, #","group_count":0"#, #","group_count":"3""#] {
            XCTAssertFalse(try ref(gone).live, "Below two files the quote says Original message unavailable: \(gone)")
        }
        XCTAssertFalse(try ref(#","group_count":3"#, kind: "text").live, "Only a file stands for a send")
    }

    func testGroupReplySendsSetReplyToGroupExactlyAsTheWeb() throws {
        func object(_ data: Data) throws -> NSDictionary { try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? NSDictionary) }
        let original = String(repeating: "b", count: 32), id = String(repeating: "c", count: 32)
        XCTAssertEqual(try object(MessageExpiry.textBody("both?", expiresIn: nil, replyTo: original, replyGroup: true)),
                       ["text": "both?", "reply_to": original, "reply_to_group": true] as NSDictionary)
        XCTAssertThrowsError(try MessageExpiry.textBody("both?", expiresIn: nil, replyGroup: true))
        XCTAssertEqual(try object(IntegrationJSON.interactionBody(id: id, revision: "r1", kind: .prompt, text: "both?", callback: nil,
                                                                  replyTo: original, replyGroup: true)),
                       ["id": id, "revision": "r1", "kind": "prompt", "text": "both?", "reply_to": original, "reply_to_group": true] as NSDictionary)
        XCTAssertThrowsError(try IntegrationJSON.interactionBody(id: id, revision: "r1", kind: .prompt, text: "x", callback: nil, replyGroup: true))

        let url = try XCTUnwrap(URL(string: "http://127.0.0.1:8080/api/v1/session"))
        let groups = HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: ["X-Ferry-Replies": "1", "X-Ferry-Reply-Groups": "1"])
        XCTAssertEqual(ServerFeatures(headers: groups), ServerFeatures(replies: true, replyGroups: true))
    }
}
