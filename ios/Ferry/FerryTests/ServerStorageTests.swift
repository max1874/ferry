import XCTest
@testable import Ferry

final class ServerStorageTests: XCTestCase {
    func testMalformedVolumeCapacityNeverReachesTheIndicator() throws {
        for pair in [(available: -1, total: 100), (available: 101, total: 100), (available: 0, total: 0)] {
            let data = Data("{\"available_bytes\":\(pair.available),\"total_bytes\":\(pair.total)}".utf8)
            XCTAssertThrowsError(try JSONDecoder().decode(ServerStorage.self, from: data))
        }
        let data = Data(#"{"available_bytes":25,"total_bytes":100}"#.utf8)
        let sample = try JSONDecoder().decode(ServerStorage.self, from: data)
        XCTAssertEqual(sample.percentUsed, 75)
    }
}
