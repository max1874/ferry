import XCTest
@testable import Ferry

final class FavoritesTests: XCTestCase {
    func testRemovalCannotClearAReplacementStarOrAnotherSession() throws {
        let session = UUID()
        let initial = FavoriteChange(id: "message", favorite: true, sequence: 1)
        let decision = try XCTUnwrap(FavoriteRemoval(messageID: initial.id, star: initial, session: session))
        XCTAssertTrue(decision.applies(star: initial, listed: true, session: session))
        XCTAssertFalse(decision.applies(star: FavoriteChange(id: initial.id, favorite: true, sequence: 3), listed: true, session: session))
        XCTAssertFalse(decision.applies(star: FavoriteChange(id: initial.id, favorite: false, sequence: 2), listed: true, session: session))
        XCTAssertFalse(decision.applies(star: initial, listed: false, session: session))
        XCTAssertFalse(decision.applies(star: initial, listed: true, session: UUID()))
    }
}
