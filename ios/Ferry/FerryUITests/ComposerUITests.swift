import XCUIAutomation
import XCTest

/// Opt in with FERRY_UI_COMPOSER_KEYBOARD=1 when running only ComposerUITests on an isolated
/// iOS 26+ simulator with the existing FERRY_UI_SERVER / FERRY_UI_PASSWORD fixture, a connected
/// hardware keyboard and Full Keyboard Access enabled. The standard CI runs FerryTests only.
/// This exercises native Tab navigation, not assigned focus state.
@MainActor final class ComposerUITests: XCTestCase {
    func testCompactComposerKeyboardTraversalKeepsSendAvailable() throws {
        let bundle = Bundle(for: Self.self)
        try XCTSkipUnless(bundle.object(forInfoDictionaryKey: "FERRY_UI_COMPOSER_KEYBOARD") as? String == "1",
                          "Opt in with FERRY_UI_COMPOSER_KEYBOARD=1 after enabling the simulator hardware keyboard and Full Keyboard Access")
        let app = try connectedApp()
        let previousOrientation = XCUIDevice.shared.orientation
        XCUIDevice.shared.orientation = .portrait
        defer { XCUIDevice.shared.orientation = previousOrientation }
        let input = app.textViews["message-input"]
        let send = app.buttons["send-message"]
        XCTAssertTrue(input.waitForExistence(timeout: 5))
        XCTAssertFalse(send.exists, "Collapsed Send must be absent from the accessibility hierarchy")

        let timeline = app.scrollViews["chat-timeline"]
        XCTAssertTrue(timeline.exists)
        input.tap()
        input.typeText(" \n ")
        XCTAssertTrue(send.waitForExistence(timeout: 3))
        app.typeKey(.tab, modifierFlags: [])
        let microphone = app.buttons["voice-message"]
        wait(for: [XCTNSPredicateExpectation(predicate: NSPredicate(format: "hasFocus == true"),
                                             object: microphone)], timeout: 3)
        XCTAssertTrue(send.exists, "A blank draft must not hide Send while trailing controls retain keyboard focus")
        // The left inset is bare timeline background, including when the history is empty.
        timeline.coordinate(withNormalizedOffset: CGVector(dx: 0.02, dy: 0.25)).tap()
        wait(for: [XCTNSPredicateExpectation(predicate: NSPredicate(format: "exists == false"),
                                             object: send)], timeout: 3)
        XCTAssertEqual(input.value as? String, " \n ", "Dismissal preserves whitespace in the saved draft")

        let body = "composer keyboard " + UUID().uuidString
        input.tap()
        app.typeKey("a", modifierFlags: .command)
        input.typeText(body)
        XCTAssertTrue(send.waitForExistence(timeout: 3))
        timeline.coordinate(withNormalizedOffset: CGVector(dx: 0.02, dy: 0.25)).tap()
        wait(for: [XCTNSPredicateExpectation(predicate: NSPredicate(format: "hasFocus == false"),
                                             object: input)], timeout: 3)
        XCTAssertTrue(send.exists, "A nonblank draft keeps its writing row after an outside tap")
        XCTAssertEqual(input.value as? String, body)
        input.tap()
        XCTAssertTrue(send.isHittable)

        app.typeKey(.tab, modifierFlags: [])
        wait(for: [XCTNSPredicateExpectation(predicate: NSPredicate(format: "hasFocus == true"),
                                             object: microphone)], timeout: 3)
        XCTAssertEqual(input.value as? String, body, "Tab must move native focus, not enter a tab character")
        XCTAssertTrue(send.exists, "Passing through the microphone must keep Send available")

        app.typeKey(.tab, modifierFlags: [])
        wait(for: [XCTNSPredicateExpectation(predicate: NSPredicate(format: "hasFocus == true"),
                                             object: send)], timeout: 3)
        XCTAssertTrue(send.isHittable)
        app.typeKey(" ", modifierFlags: [])
        let posted = app.staticTexts.matching(NSPredicate(format: "identifier == 'message-text' AND label == %@", body)).firstMatch
        XCTAssertTrue(posted.waitForExistence(timeout: 10), "The keyboard action must complete before the composer can fold")
    }

    private func connectedApp() throws -> XCUIApplication {
        let bundle = Bundle(for: Self.self)
        let server = try XCTUnwrap(bundle.object(forInfoDictionaryKey: "FERRY_UI_SERVER") as? String)
        XCTAssertFalse(server.isEmpty, "Configure the existing real-server UI fixture")
        let password = bundle.object(forInfoDictionaryKey: "FERRY_UI_PASSWORD") as? String ?? ""
        let app = XCUIApplication()
        app.launch()
        if app.textFields["server-address"].waitForExistence(timeout: 2) {
            replace(app.textFields["server-address"], with: server)
            replace(app.textFields["device-name"], with: "iPhone Composer Test")
            replace(app.secureTextFields["access-password"], with: password)
            app.buttons["connect-device"].tap()
        }
        XCTAssertTrue(app.textViews["message-input"].waitForExistence(timeout: 10))
        return app
    }

    private func replace(_ field: XCUIElement, with value: String) {
        XCTAssertTrue(field.waitForExistence(timeout: 5))
        field.tap()
        let count = (field.value as? String)?.count ?? 0
        field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: count) + value)
    }
}
