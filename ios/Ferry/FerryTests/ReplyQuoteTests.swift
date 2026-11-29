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
}
