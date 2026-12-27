import XCTest
@testable import Ferry

final class ImageZoomTests: XCTestCase {
    func testLetterboxCannotDriftAndZoomIsBounded() {
        let geometry = ImageZoomGeometry(image: CGSize(width: 800, height: 400), viewport: CGSize(width: 400, height: 400))
        XCTAssertEqual(geometry.panned(ImageZoomFrame(), by: CGSize(width: 1000, height: -1000)), ImageZoomFrame())
        XCTAssertEqual(geometry.zoomed(ImageZoomFrame(), to: 1000), ImageZoomFrame(zoom: 8))
        XCTAssertEqual(geometry.zoomed(ImageZoomFrame(zoom: 2, x: 100, y: 100), to: 0.1), ImageZoomFrame())
        XCTAssertEqual(geometry.panned(ImageZoomFrame(zoom: 2), by: CGSize(width: 10000, height: 10000)),
                       ImageZoomFrame(zoom: 2, x: 200, y: 0))
    }

    func testTouchedPointStaysFixedUntilAnEdgeIsReachedAndResizeReclamps() {
        let geometry = ImageZoomGeometry(image: CGSize(width: 800, height: 600), viewport: CGSize(width: 400, height: 300))
        let zoomed = geometry.zoomed(ImageZoomFrame(), to: 3, anchor: CGPoint(x: 40, y: -30))
        XCTAssertEqual((40 - zoomed.x) / zoomed.zoom, 40, accuracy: 0.000001)
        XCTAssertEqual((-30 - zoomed.y) / zoomed.zoom, -30, accuracy: 0.000001)
        let panned = geometry.panned(zoomed, by: CGSize(width: 10000, height: -10000))
        XCTAssertEqual(panned, ImageZoomFrame(zoom: 3, x: 400, y: -300))
        let rotated = ImageZoomGeometry(image: CGSize(width: 800, height: 600), viewport: CGSize(width: 200, height: 600))
        XCTAssertEqual(rotated.clamped(panned), ImageZoomFrame(zoom: 3, x: 200, y: 0))
    }

    func testASwipeStepsOrClosesOnlyAlongItsMainDirection() {
        XCTAssertEqual(ViewerSwipe.ended(CGSize(width: -90, height: 20)), .step(1))
        XCTAssertEqual(ViewerSwipe.ended(CGSize(width: 90, height: -20)), .step(-1))
        XCTAssertEqual(ViewerSwipe.ended(CGSize(width: 40, height: 120)), .close)
        XCTAssertNil(ViewerSwipe.ended(CGSize(width: 0, height: -200)))
        XCTAssertNil(ViewerSwipe.ended(CGSize(width: 60, height: 80)))
    }
}
