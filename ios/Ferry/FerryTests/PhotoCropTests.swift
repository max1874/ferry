import XCTest
@testable import Ferry

final class PhotoCropTests: XCTestCase {
    func testPanningFollowsTheFingerAfterAQuarterTurn() {
        let crop = PhotoCrop(width: 400, height: 300)
        let frame = crop.zoomed(crop.turned(crop.centered(), 90), 2)
        let moved = crop.panned(frame, dx: 10, dy: 0, view: 100)
        XCTAssertEqual(moved.cx, 200, accuracy: 1e-9)
        XCTAssertEqual(moved.cy, 165, accuracy: 1e-9)
        XCTAssertEqual(crop.panned(frame, dx: 1, dy: 1, view: 0), frame)
    }

    func testEveryRotatedCropStaysInsideItsSourceAfterExtremeDrags() {
        for shape in [PhotoCrop(width: 400, height: 300), PhotoCrop(width: 300, height: 900), PhotoCrop(width: 1024, height: 17)] {
            for degrees in stride(from: -180.0, through: 180.0, by: 15) {
                for zoom in [1.0, 1.37, 3.0] {
                    for (dx, dy) in [(1e6, 1e6), (-1e6, 1e6), (1e6, -1e6), (-1e6, -1e6)] {
                        let frame = shape.panned(shape.zoomed(shape.turned(shape.centered(), degrees), zoom), dx: dx, dy: dy, view: 100)
                        for corner in shape.corners(frame) {
                            XCTAssertGreaterThanOrEqual(corner.x, -1e-6)
                            XCTAssertLessThanOrEqual(corner.x, shape.width + 1e-6)
                            XCTAssertGreaterThanOrEqual(corner.y, -1e-6)
                            XCTAssertLessThanOrEqual(corner.y, shape.height + 1e-6)
                        }
                    }
                }
            }
        }
    }
}
