import XCTest
@testable import Ferry

@MainActor final class MessageSelectionTests: XCTestCase {
    func testCopyKeepsLiteralSourcesInTimelineOrderWithoutDroppingFiles() throws {
        let first = try message(1, text: "**first**\nline two")
        let second = try message(2, text: "/literal")
        let selected = MessageSelection.ordered([second, first, first], ids: [second.id, first.id])
        XCTAssertEqual(selected.map(\.id), [first.id, second.id])
        XCTAssertEqual(MessageSelection.text(selected), "**first**\nline two\n\n/literal")
        XCTAssertNil(MessageSelection.text([]))
        XCTAssertNil(MessageSelection.text([first, try message(3, file: true)]),
                     "Mixed selections must never silently omit attachments")
        XCTAssertEqual(MessageSelection.editable([first]), first)
        XCTAssertNil(MessageSelection.editable([first, second]))
        XCTAssertNil(MessageSelection.editable([try message(3, file: true)]))
    }

    func testStopSettlesCurrentRequestAndRetrySkipsItsConfirmedMessage() async throws {
        let rows = try [message(1), message(2), message(3)]
        let batch = MessageSelectionBatch(rows)
        var calls: [String] = []
        await batch.run(isCurrent: { true }) { members in
            calls.append(members[0].id)
            batch.stop()
            return [members[0].id: .confirmed]
        }
        XCTAssertEqual(calls, [rows[0].id])
        XCTAssertEqual(batch.confirmed, 1)
        XCTAssertEqual(batch.remaining.map(\.id), [rows[1].id, rows[2].id])
        XCTAssertFalse(batch.busy)

        await batch.run(isCurrent: { true }) { members in
            calls.append(members[0].id)
            return [members[0].id: .confirmed]
        }
        XCTAssertEqual(calls, rows.map(\.id))
        XCTAssertEqual(batch.confirmed, 3)
        XCTAssertTrue(batch.remaining.isEmpty)
    }

    func testDefiniteFailureStopsInOrderAndRetriesOnlyRemainingMessages() async throws {
        let rows = try [message(1), message(2), message(3)]
        let batch = MessageSelectionBatch(rows)
        var calls: [String] = []
        await batch.run(isCurrent: { true }) { members in
            let id = members[0].id
            calls.append(id)
            return [id: id == rows[1].id ? .failed("Server refused") : .confirmed]
        }
        XCTAssertEqual(calls, [rows[0].id, rows[1].id])
        XCTAssertEqual(batch.remaining.map(\.id), [rows[1].id, rows[2].id])
        await batch.run(isCurrent: { true }) { members in
            calls.append(members[0].id)
            return [members[0].id: .confirmed]
        }
        XCTAssertEqual(calls, [rows[0].id, rows[1].id, rows[1].id, rows[2].id])
        XCTAssertEqual(batch.confirmed, 3)
    }

    func testAmbiguousWriteIsNeverResentAndReceiptCanResolveIt() async throws {
        let rows = try [message(1), message(2), message(3)]
        let batch = MessageSelectionBatch(rows)
        var calls: [String] = []
        await batch.run(isCurrent: { true }) { members in
            let id = members[0].id
            calls.append(id)
            return [id: id == rows[1].id ? .unknown("Reply lost") : .confirmed]
        }
        XCTAssertEqual(calls, [rows[0].id, rows[1].id])
        XCTAssertEqual(batch.remaining.map(\.id), [rows[2].id])
        XCTAssertEqual(batch.unknown, 1)
        await batch.run(isCurrent: { true }) { members in
            calls.append(members[0].id)
            return [members[0].id: .confirmed]
        }
        XCTAssertEqual(calls, rows.map(\.id))
        batch.confirm(rows[1].id)
        XCTAssertEqual(batch.confirmed, 3)
        XCTAssertEqual(batch.unknown, 0)
        XCTAssertTrue(batch.remaining.isEmpty)
    }

    func testExplicitFavoriteRetryExcludesSuccessAndRecognizesUnconfirmedSets() async throws {
        let rows = try [message(1), message(2)]
        let batch = MessageSelectionBatch(rows)
        var calls: [String] = []
        await batch.run(isCurrent: { true }) { members in
            let id = members[0].id
            calls.append(id)
            return [id: id == rows[0].id ? .confirmed : MessageSelectionBatch.favoriteFailure(URLError(.timedOut))]
        }
        XCTAssertEqual(batch.confirmed, 1)
        XCTAssertEqual(batch.unconfirmed, 1)
        XCTAssertEqual(batch.remaining.map(\.id), [rows[1].id])
        // An explicit retry reads current stars first; an already satisfied SET needs no new write.
        await batch.run(isCurrent: { true }) { members in
            XCTAssertEqual(members.map(\.id), [rows[1].id])
            return [members[0].id: .confirmed]
        }
        XCTAssertEqual(calls, rows.map(\.id))
        XCTAssertEqual(batch.confirmed, 2)
        XCTAssertEqual(batch.unconfirmed, 0)
    }

    func testTagChunksRespectLimitAndUnconfirmedMembersAreNotRetried() async throws {
        let rows = try (1...205).map { try message($0) }
        let batch = MessageSelectionBatch(rows)
        var sizes: [Int] = []
        await batch.run(chunkSize: TagJSON.maxMessages, isCurrent: { true }) { members in
            sizes.append(members.count)
            return Dictionary(uniqueKeysWithValues: members.map { ($0.id, MessageSelectionResult.confirmed) })
        }
        XCTAssertEqual(sizes, [200, 5])
        XCTAssertEqual(batch.confirmed, 205)

        let incomplete = MessageSelectionBatch(Array(rows.prefix(3)))
        var calls: [[String]] = []
        await incomplete.run(chunkSize: 2, isCurrent: { true }) { members in
            calls.append(members.map(\.id))
            return [members[0].id: .confirmed] // A partial receipt cannot claim the missing ID succeeded.
        }
        XCTAssertEqual(calls, [[rows[0].id, rows[1].id]])
        XCTAssertEqual(incomplete.unknown, 1)
        XCTAssertEqual(incomplete.remaining.map(\.id), [rows[2].id])
    }

    func testSessionChangeRejectsLateReceiptAndNeverStartsTheNextRequest() async throws {
        let rows = try [message(1), message(2)]
        let batch = MessageSelectionBatch(rows)
        var current = true
        var calls = 0
        await batch.run(isCurrent: { current }) { members in
            calls += 1
            current = false
            return [members[0].id: .confirmed]
        }
        XCTAssertEqual(calls, 1)
        XCTAssertEqual(batch.confirmed, 0, "A previous session must not update the new view")
        XCTAssertFalse(batch.busy)
    }

    func testNoConcurrentOrEmptyBatchesAndFailureClassification() async throws {
        let row = try message(1)
        let batch = MessageSelectionBatch([row])
        var calls = 0
        await batch.run(isCurrent: { true }) { members in
            calls += 1
            await batch.run(isCurrent: { true }) { _ in
                XCTFail("A repeated action must not start another batch")
                return [:]
            }
            return [members[0].id: .confirmed]
        }
        XCTAssertEqual(calls, 1)
        await MessageSelectionBatch([]).run(isCurrent: { true }) { _ in
            XCTFail("An empty selection sends nothing")
            return [:]
        }
        XCTAssertEqual(MessageSelectionBatch.writeFailure(FerryAPIError(status: 409, code: "changed", message: "Changed")),
                       .failed("Changed"))
        if case .unknown = MessageSelectionBatch.writeFailure(URLError(.timedOut)) {} else {
            XCTFail("A timeout can follow a committed write")
        }
        if case .unknown = MessageSelectionBatch.writeFailure(FerryAPIError(status: 408, code: "timeout", message: "Timed out")) {} else {
            XCTFail("HTTP 408 does not prove refusal")
        }
    }

    private func message(_ sequence: Int, text: String? = nil, file: Bool = false) throws -> MessagePayload {
        let id = String(format: "%032x", sequence)
        var row: [String: Any] = [
            "id": id, "sequence": sequence, "kind": file ? "file" : "text",
            "sender_name": "Other device", "created_at": "2026-12-07T10:00:00Z"
        ]
        if file {
            row["file"] = ["name": "notes.txt", "media_type": "text/plain", "size": 7,
                           "download_url": "/api/v1/files/" + id] as [String: Any]
        } else { row["text"] = text ?? "message \(sequence)" }
        return try JSONDecoder().decode(MessagePayload.self, from: JSONSerialization.data(withJSONObject: row))
    }
}
