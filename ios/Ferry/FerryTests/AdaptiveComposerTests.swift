import Observation
import SwiftUI
import UIKit
import XCTest
@testable import Ferry

/// Uses the production container and text view. Fixed native control sizes make width assertions
/// independent of simulator typography; the app UI test covers the actual controls and keyboard order.
@MainActor final class AdaptiveComposerTests: XCTestCase {
    func testRealContainerPreservesEditorSelectionAndMarkedTextAcrossLayoutChanges() async throws {
        let state = ComposerFixtureState()
        let controller = UIHostingController(rootView: ComposerFixture(state: state))
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let previous = scene.windows.first(where: \.isKeyWindow)
        let window = UIWindow(windowScene: scene)
        window.rootViewController = controller
        window.makeKeyAndVisible()
        defer { window.endEditing(true); window.isHidden = true; previous?.makeKeyAndVisible() }

        await settle(controller) { self.input(in: controller.view)?.isCollapsed == true && !state.sendEnabled }
        let editor = try XCTUnwrap(input(in: controller.view))
        XCTAssertEqual(editor.bounds.width, 144, accuracy: 0.5)
        XCTAssertEqual(editor.placeholder.text, "Message")

        state.text = "First line\nSecond line\nThird line"
        await settle(controller) { editor.text == state.text && !editor.isCollapsed && state.sendEnabled }
        editor.selectedRange = NSRange(location: 6, length: 4)
        let selection = editor.selectedRange
        state.width = 400
        await settle(controller) { editor.bounds.width == 400 && !editor.isCollapsed }
        XCTAssertTrue(input(in: controller.view) === editor)
        XCTAssertEqual(editor.text, state.text)
        XCTAssertEqual(editor.selectedRange, selection)
        XCTAssertNil(editor.layer.mask, "An unfocused nonblank draft keeps its full writing row")

        state.focused = true
        await settle(controller) { editor.isFirstResponder && !editor.isCollapsed && state.sendEnabled }
        XCTAssertTrue(input(in: controller.view) === editor)
        XCTAssertEqual(editor.bounds.width, 400, accuracy: 0.5)
        XCTAssertEqual(editor.selectedRange, selection)
        XCTAssertNil(editor.layer.mask)
        XCTAssertEqual(editor.placeholder.text, state.hint)

        editor.setMarkedText("仮", selectedRange: NSRange(location: 1, length: 0))
        editor.delegate?.textViewDidChange?(editor)
        let marked = try XCTUnwrap(editor.markedTextRange)
        let markedText = editor.text(in: marked)
        let composingSelection = editor.selectedRange
        let draft = editor.text
        state.width = 760
        await settle(controller) { editor.bounds.width > 500 }
        XCTAssertTrue(input(in: controller.view) === editor)
        XCTAssertEqual(editor.text, draft)
        XCTAssertEqual(editor.selectedRange, composingSelection)
        XCTAssertEqual(editor.text(in: try XCTUnwrap(editor.markedTextRange)), markedText)
        editor.unmarkText()
    }

    func testNativeFocusDismissalCollapsesOnlyWhitespaceAndPreservesTheDraft() async throws {
        let state = ComposerFixtureState()
        let controller = UIHostingController(rootView: ComposerFixture(state: state))
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let previous = scene.windows.first(where: \.isKeyWindow)
        let window = UIWindow(windowScene: scene)
        window.rootViewController = controller
        window.makeKeyAndVisible()
        defer { window.endEditing(true); window.isHidden = true; previous?.makeKeyAndVisible() }

        await settle(controller) { self.input(in: controller.view)?.isCollapsed == true }
        let editor = try XCTUnwrap(input(in: controller.view))
        state.text = " \t\n\u{00A0} "
        state.focused = true
        await settle(controller) { editor.isFirstResponder && !editor.isCollapsed && state.sendEnabled }
        editor.selectedRange = NSRange(location: 1, length: 2)
        let selection = editor.selectedRange
        XCTAssertTrue(editor.resignFirstResponder())
        await settle(controller) { !state.focused && editor.isCollapsed && !state.sendEnabled }
        XCTAssertFalse(editor.isFirstResponder)
        XCTAssertTrue(input(in: controller.view) === editor)
        XCTAssertEqual(editor.text, " \t\n\u{00A0} ")
        XCTAssertEqual(editor.selectedRange, selection)

        state.focused = true
        state.text = " first line\nsecond line "
        await settle(controller) { editor.isFirstResponder && editor.text == state.text && !editor.isCollapsed }
        XCTAssertTrue(editor.resignFirstResponder())
        state.hint = "Write your reply"
        await settle(controller) {
            !state.focused && !editor.isFirstResponder && editor.placeholder.text == state.hint
        }
        XCTAssertFalse(editor.isCollapsed)
        XCTAssertTrue(state.sendEnabled)
        XCTAssertEqual(editor.bounds.width, 320, accuracy: 0.5)
        XCTAssertEqual(editor.text, " first line\nsecond line ")

        // Clearing a draft while already unfocused re-evaluates the same predicate.
        state.text = " \n "
        await settle(controller) { editor.isCollapsed && !state.sendEnabled }
        XCTAssertTrue(input(in: controller.view) === editor)
        XCTAssertEqual(editor.text, state.text)
        XCTAssertEqual(state.sends, 0)
    }

    func testRealContainerRestoresSendForAttachmentsAndContextualHintOnlyOutsideCollapse() async throws {
        let state = ComposerFixtureState()
        let controller = UIHostingController(rootView: ComposerFixture(state: state))
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let previous = scene.windows.first(where: \.isKeyWindow)
        let window = UIWindow(windowScene: scene)
        window.rootViewController = controller
        window.makeKeyAndVisible()
        defer { window.endEditing(true); window.isHidden = true; previous?.makeKeyAndVisible() }

        await settle(controller) { self.input(in: controller.view)?.isCollapsed == true && !state.sendEnabled }
        let editor = try XCTUnwrap(input(in: controller.view))
        let compactWidth = editor.bounds.width
        state.hint = "Write your reply"
        state.hasAttachments = true
        await settle(controller) { state.sendEnabled && !editor.isEditable && editor.bounds.width < compactWidth }
        XCTAssertTrue(input(in: controller.view) === editor)
        XCTAssertEqual(editor.bounds.width, 90, accuracy: 0.5)
        XCTAssertEqual(editor.placeholder.text, "Message")
        XCTAssertEqual(state.sends, 0)

        state.hasAttachments = false
        await settle(controller) { !state.sendEnabled && editor.isEditable && editor.bounds.width == compactWidth }
        XCTAssertEqual(editor.placeholder.text, "Message")
        state.width = 760
        await settle(controller) { state.sendEnabled && !editor.isCollapsed }
        XCTAssertEqual(editor.placeholder.text, "Write your reply")
        XCTAssertFalse(editor.isFirstResponder)
        XCTAssertEqual(state.sends, 0)
    }

    private func input(in view: UIView) -> PastingTextView? {
        if let input = view as? PastingTextView { return input }
        for child in view.subviews {
            if let input = input(in: child) { return input }
        }
        return nil
    }

    private func settle(_ controller: UIViewController, until ready: () -> Bool) async {
        for _ in 0..<100 {
            controller.view.setNeedsLayout()
            controller.view.layoutIfNeeded()
            if ready() { return }
            try? await Task.sleep(for: .milliseconds(10))
        }
        XCTFail("The production composer did not settle into the expected layout")
    }
}

@MainActor @Observable private final class ComposerFixtureState {
    var width: CGFloat = 320
    var text = ""
    var focused = false
    var hasAttachments = false
    var hint = "Send to other devices"
    var sendEnabled = true
    var sends = 0
}

private struct ComposerFixture: View {
    @Bindable var state: ComposerFixtureState
    @FocusState private var trailingFocus: ComposerTrailingFocus?

    var body: some View {
        AdaptiveComposer(minimumEditorWidth: 204 + 2 * MessageInput.horizontalInset,
                         isFocused: state.focused, draft: state.text, hasAttachments: state.hasAttachments,
                         trailingFocus: $trailingFocus) {
            Button("Attach") { }.frame(width: 106, height: 50)
        } editor: { collapsed in
            MessageInput(hint: state.hint, text: $state.text, isFocused: $state.focused,
                         isEnabled: !state.hasAttachments, isCollapsed: collapsed,
                         onPasteImage: { _ in }, onLongPaste: nil)
        } microphone: {
            Button("Voice") { }.frame(width: 50, height: 50)
        } send: {
            ComposerSendProbe(state: state).frame(width: 44, height: 50)
        }
        .frame(width: state.width)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
    }
}

private struct ComposerSendProbe: View {
    let state: ComposerFixtureState
    @Environment(\.isEnabled) private var isEnabled

    var body: some View {
        Button("Send") { state.sends += 1 }
            .onChange(of: isEnabled, initial: true) { _, enabled in state.sendEnabled = enabled }
    }
}
