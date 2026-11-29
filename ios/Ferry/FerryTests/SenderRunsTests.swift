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

    func testSenderPhotosKeepTheNewestRevisionAndOnlyTheCurrentRequestSettles() throws {
        let device = String(repeating: "a", count: 32), old = String(repeating: "1", count: 16), new = String(repeating: "2", count: 16)
        let photos = SenderPhotos()
        let first = try senderRow("m1", 1, device: device, photo: old)
        photos.note(first)
        XCTAssertEqual(photos.revision(for: first), old)
        photos.note(try senderRow("m2", 2, device: device, photo: new))
        XCTAssertEqual(photos.revision(for: first), new, "The newest read wins for earlier rows too")
        photos.note(try senderRow("m3", 3, device: device))
        XCTAssertNil(photos.revision(for: first), "A removed photo reaches earlier rows")

        let key = SenderRuns.photoKey(device: device, revision: new), stale = UUID(), current = UUID()
        photos.begin(key, ticket: stale, task: Task {})
        photos.begin(key, ticket: current, task: Task {})
        photos.finish(key, ticket: stale, image: UIImage(), failed: false)
        XCTAssertNil(photos.images[key], "A replaced request never settles")
        XCTAssertFalse(photos.needsLoad(key))
        photos.finish(key, ticket: current, image: nil, failed: false)
        XCTAssertTrue(photos.needsLoad(key), "An interrupted request may be asked again")
        photos.begin(key, ticket: current, task: Task {})
        photos.finish(key, ticket: current, image: nil, failed: true)
        XCTAssertFalse(photos.needsLoad(key), "A refused photo keeps the fallback")
        photos.retain([])
        XCTAssertTrue(photos.needsLoad(key), "Released with its run start")
        photos.reset()
        XCTAssertTrue(photos.latest.isEmpty)
    }

    func testSharedNamesDecodeAndRunsPreferThemOverTheDeviceName() throws {
        let device = String(repeating: "a", count: 32)
        let named = try senderRow("m1", 1, name: "iPhone", device: device, displayName: "  Ana ")
        XCTAssertEqual(named.senderDisplayName, "Ana")
        XCTAssertNil(try senderRow("m2", 2, device: device, displayName: "   ").senderDisplayName, "A blank name is absent")
        XCTAssertNil(try senderRow("m3", 3, device: device).senderDisplayName)

        let photos = SenderPhotos()
        XCTAssertEqual(photos.name(for: named), "Ana", "Unread senders use the row's own name")
        photos.note(named)
        let earlier = try senderRow("m0", 0, name: "iPhone", device: device)
        XCTAssertEqual(photos.name(for: earlier), "Ana", "The newest read reaches earlier rows")
        photos.note(try senderRow("m4", 4, name: "iPhone", device: device))
        XCTAssertEqual(photos.name(for: named), "iPhone", "A removed name falls back to the device name")
        photos.setOwn(device: device, name: "Bea")
        XCTAssertEqual(photos.name(for: earlier), "Bea")
        let agent = try senderRow("m5", 5, name: "Agent", displayName: "Ana", agent: true)
        XCTAssertEqual(photos.name(for: agent), "Agent", "The Agent keeps its name")
        photos.reset()
        XCTAssertTrue(photos.names.isEmpty)
    }

    func testDevicesListCarriesTheSharedName() throws {
        let a = String(repeating: "a", count: 32), b = String(repeating: "b", count: 32)
        let json = """
        {"devices":[{"id":"\(a)","name":"iPhone","kind":"iphone","created_at":"2026-11-28T10:00:00Z","display_name":"Ana"},
                    {"id":"\(b)","name":"Mac","kind":"mac","created_at":"2026-11-28T10:00:00Z","display_name":7}]}
        """
        let rows = try DeviceJSON.list(Data(json.utf8))
        XCTAssertEqual(rows.map(\.displayName), ["Ana", nil], "A malformed name is absent, not a broken list")
        XCTAssertEqual(rows.map(\.title), ["Ana · iPhone", "Mac"])
    }

    func testProfileNameIsWrittenOnlyWhenTheServerDiffers() {
        XCTAssertNil(SenderRuns.nameUpdate(local: "Ana", remote: "Ana"))
        XCTAssertNil(SenderRuns.nameUpdate(local: " Ana ", remote: "Ana"), "Compared trimmed, as the server stores it")
        XCTAssertNil(SenderRuns.nameUpdate(local: "", remote: nil))
        XCTAssertNil(SenderRuns.nameUpdate(local: "  ", remote: nil), "A blank name is no name")
        XCTAssertEqual(SenderRuns.nameUpdate(local: "Ana", remote: nil), .some("Ana"))
        XCTAssertEqual(SenderRuns.nameUpdate(local: "Bea", remote: "Ana"), .some("Bea"))
        XCTAssertEqual(SenderRuns.nameUpdate(local: "", remote: "Ana"), .some(nil), "Clearing it removes it from the server")
    }
}
