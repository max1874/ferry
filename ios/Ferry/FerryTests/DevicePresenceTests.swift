import XCTest
@testable import Ferry

final class DevicePresenceTests: XCTestCase {
    func testDevicesReadOptionalLastSeenWithoutChangingTheListContract() throws {
        let dates: [String?] = [nil, "2026-01-01T10:00:00.123456789Z"]
        for seen in dates {
            var row = ["id": "0123456789abcdef0123456789abcdef", "name": "Phone", "kind": "iphone", "created_at": "2026-01-01T00:00:00Z"]
            row["last_seen_at"] = seen
            let data = try JSONSerialization.data(withJSONObject: ["devices": [row]])
            let device = try XCTUnwrap(DeviceJSON.list(data).first)
            XCTAssertEqual(device.name, "Phone")
            XCTAssertEqual(device.lastSeenAt, seen)
            XCTAssertNil(device.presence)
            if seen != nil { XCTAssertNotNil(device.lastSeenAt.flatMap(DeviceJSON.instant)) }
        }
    }

    func testPresenceUsesServerTimeAndAgesBetweenReads() throws {
        var row = ["id": "0123456789abcdef0123456789abcdef", "name": "Phone", "kind": "iphone",
                   "created_at": "2000-01-01T00:00:00Z", "last_seen_at": "2000-01-01T00:01:00Z"]
        func presence() throws -> DevicePresence? {
            let data = try JSONSerialization.data(withJSONObject: ["devices": [row], "server_time": "2000-01-01T00:03:00Z"])
            // Throw outside XCTUnwrap: it records an error thrown inside it as a failure of its own.
            let devices = try DeviceJSON.list(data)
            return try XCTUnwrap(devices.first).presence
        }
        let seen = try presence()
        XCTAssertEqual(seen, .seen(ago: 120))
        XCTAssertEqual(DeviceJSON.presenceText(seen, elapsed: 60), "Last seen 3 minutes ago")
        row["last_seen_at"] = "2000-01-01T00:04:00Z"
        XCTAssertEqual(DeviceJSON.presenceText(try presence(), elapsed: 0), "Last seen just now")
        row["last_seen_at"] = nil
        XCTAssertEqual(try presence(), .unrecorded)
        row["last_seen_at"] = "invalid"
        XCTAssertThrowsError(try presence())
    }
}
