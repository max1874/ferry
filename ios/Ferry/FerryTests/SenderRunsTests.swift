import UIKit
import XCTest
@testable import Ferry

extension FerryTests {
    private func senderRow(_ id: String, _ sequence: Int, name: String = "Phone", device: String? = nil, photo: String? = nil,
                           displayName: String? = nil, agent: Bool = false, batch: String? = nil) throws -> MessagePayload {
        var row: [String: Any] = ["id": id, "sequence": sequence, "sender_name": name, "sender_kind": "iphone",
                                  "created_at": "2026-11-28T10:00:00Z"]
        if let batch {
            row["kind"] = "file"; row["batch_id"] = batch
            row["file"] = ["name": "\(id).txt", "media_type": "text/plain", "size": 1, "download_url": "/api/v1/files/\(id)"]
        } else { row["kind"] = "text"; row["text"] = id }
        if let device { row["sender_id"] = device }
        if let photo { row["sender_photo"] = photo }
        if let displayName { row["sender_display_name"] = displayName }
        if agent { row["agent"] = true }
        return try JSONDecoder().decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: row))
    }

    func testSenderFieldsDecodeAndMalformedOnesFallBack() throws {
        let device = String(repeating: "a", count: 32), photo = String(repeating: "f", count: 16)
        let row = try senderRow("m1", 1, device: device, photo: photo)
        XCTAssertEqual(row.senderID, device)
        XCTAssertEqual(row.senderPhoto, photo)
        let bad = try senderRow("m2", 2, device: "short", photo: "xyz")
        XCTAssertNil(bad.senderID)
        XCTAssertNil(bad.senderPhoto)
    }

    func testConsecutiveBlocksOfOneSenderFormOneRun() throws {
        let a = String(repeating: "a", count: 32), b = String(repeating: "b", count: 32), batch = String(repeating: "c", count: 32)
        let rows = [
            try senderRow("m1", 1, name: "Phone", device: a),
            try senderRow("m2", 2, name: "Phone renamed", device: a),         // Same device: same run, whatever the name.
            try senderRow("m3", 3, name: "Mac", device: b, batch: batch),
            try senderRow("m4", 4, name: "Mac", device: b, batch: batch),      // One group block.
            try senderRow("m5", 5, name: "Mac", device: b),
            try senderRow("m6", 6, name: "Agent", agent: true),
            try senderRow("m7", 7, name: "Agent", agent: true),
            try senderRow("m8", 8, name: "Old", device: nil),
            try senderRow("m9", 9, name: "Phone", device: a),
        ]
        let blocks = TimelineBlock.collect(rows, grouped: true)
        XCTAssertEqual(blocks.map(\.id), ["m1", "m2", "batch:" + batch, "m5", "m6", "m7", "m8", "m9"])
        XCTAssertEqual(SenderRuns.starts(blocks), ["m1", "batch:" + batch, "m6", "m8", "m9"])
        XCTAssertEqual(SenderRuns.key(rows[5]), "agent\nAgent")
        XCTAssertEqual(SenderRuns.key(rows[7]), "name\nOld\niphone")
        XCTAssertEqual(SenderRuns.initial("  éclair"), "É")
        XCTAssertEqual(SenderRuns.initial(" "), "?")
        XCTAssertTrue(SenderRuns.starts([]).isEmpty)
    }

}
