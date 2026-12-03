import XCTest
@testable import Ferry

final class ArchiveValidationTests: XCTestCase {
    func testManifestRejectsTraversalAndForeignDownloads() throws {
        let id = String(repeating: "a", count: 32)
        func page(name: String, path: String, download: String) throws -> ArchivePage {
            let data = try JSONSerialization.data(withJSONObject: [
                "archive_id": id, "revision": "v1", "next_cursor": 1, "has_more": false,
                "items": [["id": id, "sequence": 1, "entry": "file\n", "file": [
                    "name": name, "path": path, "download_url": download, "size": 4
                ]]]
            ])
            return try JSONDecoder().decode(ArchivePage.self, from: data)
        }
        let good = try page(name: "report.txt", path: "files/\(id)-report.txt", download: "/api/v1/files/\(id)")
        XCTAssertNoThrow(try good.validate(after: 0, revision: "v1"))
        XCTAssertThrowsError(try good.validate(after: 0, revision: "v2"))
        XCTAssertThrowsError(try page(name: "../report.txt", path: "files/\(id)-report.txt", download: "/api/v1/files/\(id)").validate(after: 0, revision: nil))
        XCTAssertThrowsError(try page(name: "report.txt", path: "files/\(id)-report.txt", download: "https://other.example/file").validate(after: 0, revision: nil))
    }
    func testArchiveNamesUseUnicodeScalarsAndPreserveShortExtension() {
        XCTAssertEqual(ArchivePage.basename("a/é📷.txt"), "a___.txt")
        let long = ArchivePage.basename(String(repeating: "x", count: 200) + ".jpeg")
        XCTAssertEqual(long.count, 120)
        XCTAssertTrue(long.hasSuffix(".jpeg"))
    }
}
