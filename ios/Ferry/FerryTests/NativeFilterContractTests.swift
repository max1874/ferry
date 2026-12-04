import XCTest
@testable import Ferry

@MainActor final class NativeFilterContractTests: XCTestCase {
    func testTimelineFilterLabelsAndToggleOrderMatchTheWeb() {
        XCTAssertEqual(TimelineFilterQuery.types.map(\.label), ["Media", "Files", "Links", "Music", "Voice", "GIFs"])
        var query = TimelineFilterQuery()
        XCTAssertTrue(query.isEmpty)
        XCTAssertEqual(query.typeText, "All")
        XCTAssertEqual(query.typeName, "Filter by type: all")
        query.kinds = TimelineFilterQuery.toggled(query.kinds, .link, order: TimelineFilterQuery.types)
        XCTAssertEqual(query.typeText, "Links")
        query.kinds = TimelineFilterQuery.toggled(query.kinds, .media, order: TimelineFilterQuery.types)
        query.kinds = TimelineFilterQuery.toggled(query.kinds, .gif, order: TimelineFilterQuery.types)
        XCTAssertEqual(query.kinds, [.media, .link, .gif], "Menu order, not tap order")
        XCTAssertEqual(query.typeText, "Media +2")
        XCTAssertEqual(query.typeName, "Filter by type: Media, Links, GIFs")
        query.kinds = TimelineFilterQuery.toggled(query.kinds, .link, order: TimelineFilterQuery.types)
        XCTAssertEqual(query.kinds, [.media, .gif])
        XCTAssertEqual(TimelineFilterQuery.tagText([]), "Tags")
        XCTAssertEqual(TimelineFilterQuery.tagText(["Work"]), "Work")
        XCTAssertEqual(TimelineFilterQuery.tagText(["Work", "Home"]), "2 tags")
        XCTAssertEqual(TimelineFilterQuery.tagName([]), "Filter by tag: all tags")
        XCTAssertEqual(query.title([]), "Media or GIFs")
        XCTAssertEqual(query.title(["Work", "Home"]), "Media or GIFs · Tags: Work or Home")
        XCTAssertEqual(TimelineFilterQuery(tags: ["a"]).title(["Work"]), "All · Tag: Work")
        XCTAssertFalse(TimelineFilterQuery(tags: ["a"]).isEmpty)
    }

}
