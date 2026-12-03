import XCTest
@testable import Ferry

final class GalleryIndexTests: XCTestCase {
    func testWrapAndPrefetchWindowRemainWithinTheVisibleGallery() {
        XCTAssertEqual(GalleryIndex.step(count: 3, index: 0, delta: -1), 2)
        XCTAssertEqual(GalleryIndex.step(count: 3, index: 2, delta: 1), 0)
        XCTAssertEqual(GalleryIndex.window(count: 1, index: 0, automatic: true), [0])
        XCTAssertEqual(GalleryIndex.window(count: 3, index: 0, automatic: false), [0])
        XCTAssertEqual(GalleryIndex.window(count: 3, index: 0, automatic: true), [0, 1, 2])
    }
}
