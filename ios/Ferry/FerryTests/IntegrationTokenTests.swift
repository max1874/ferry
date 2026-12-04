import XCTest
@testable import Ferry

extension FerryTests {
    func testAITokenKeepsGlobalIssuerMetadataAndBoundScope() throws {
        let id = String(repeating: "a", count: 32), issuer = String(repeating: "b", count: 32), timeline = String(repeating: "c", count: 32)
        let object: [String: Any] = ["tokens": [["id": id, "name": "AI connector", "scope": "ai_bridge", "last4": "abcd",
                                               "timeline_id": timeline, "device_id": issuer, "device_name": "Other phone",
                                               "last_used_at": "2026-12-04T13:40:00Z"]]]
        let rows = try IntegrationJSON.list(JSONSerialization.data(withJSONObject: object))
        XCTAssertEqual(rows.count, 1)
        XCTAssertEqual(rows[0].deviceID, issuer)
        XCTAssertEqual(rows[0].deviceName, "Other phone")
        XCTAssertNotNil(rows[0].lastUsed)
        XCTAssertEqual(rows[0].scope, .ai)
        let body = try XCTUnwrap(JSONSerialization.jsonObject(with: IntegrationJSON.createBody(name: "AI connector", scope: .ai, timeline: timeline)) as? [String: String])
        XCTAssertEqual(body["timeline_id"], timeline)
        XCTAssertEqual(body["scope"], "ai_bridge")
        XCTAssertThrowsError(try IntegrationJSON.createBody(name: "AI connector", scope: .ai, timeline: nil))
        XCTAssertThrowsError(try IntegrationJSON.createBody(name: "Reader", scope: .read, timeline: timeline))
    }
}
