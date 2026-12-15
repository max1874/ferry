import CoreGraphics
import XCTest
@testable import Ferry

@MainActor final class ComposerLayoutTests: XCTestCase {
    private let leading = CGSize(width: 106, height: 50)
    private let trailing = CGSize(width: 104, height: 50)
    private let microphone = CGSize(width: 50, height: 50)
    private var editorInsets: CGFloat { 2 * MessageInput.horizontalInset }

    private func metrics(width: CGFloat, bodySize: CGFloat = 17, focused: Bool = true, draft: String = "", attachments: Bool = false) -> ComposerLayoutMetrics {
        ComposerLayoutMetrics(width: width, leading: leading, trailing: trailing,
                              minimumEditorWidth: ComposerLayoutMetrics.minimumWritingWidth(bodyPointSize: bodySize) + editorInsets,
                              isFocused: focused, draft: draft, hasAttachments: attachments, compactTrailing: microphone)
    }

    func testNarrowComposerGivesTypingTheWholeRowAboveEveryControl() {
        let layout = metrics(width: 320)
        XCTAssertFalse(layout.inline)
        let (frames, height) = layout.frames(editorHeight: 120)
        XCTAssertEqual(frames[1], CGRect(x: 0, y: 0, width: 320, height: 120))
        for control in [frames[0], frames[2]] {
            XCTAssertGreaterThanOrEqual(control.minY, frames[1].maxY + layout.spacing)
            XCTAssertFalse(control.intersects(frames[1]))
        }
        XCTAssertEqual(frames[0].minX, 0)
        XCTAssertEqual(frames[2].maxX, 320)
        XCTAssertEqual(height, 180)
    }

    func testWideComposerKeepsEnoughUsableWritingSpaceAndDoesNotOverlapControls() {
        let layout = metrics(width: 760)
        XCTAssertTrue(layout.inline)
        let (frames, height) = layout.frames(editorHeight: 90)
        XCTAssertGreaterThanOrEqual(frames[1].width - editorInsets, 204)
        XCTAssertEqual(frames[1].minX - frames[0].maxX, layout.spacing)
        XCTAssertEqual(frames[2].minX - frames[1].maxX, layout.spacing)
        XCTAssertEqual(frames.map(\.maxY), [height, height, height])
        XCTAssertEqual(frames[2].maxX, layout.width)
    }

    func testInlineBoundaryReservesTextInsetsInsteadOfCountingThemAsWritingSpace() {
        // 106 + 104 controls + 20 gaps + 204 usable body-font points + 8 text-view insets.
        XCTAssertFalse(metrics(width: 441).inline)
        let fitting = metrics(width: 442)
        XCTAssertTrue(fitting.inline)
        XCTAssertEqual(fitting.editorWidth - editorInsets, 204)
        XCTAssertEqual(ComposerLayoutMetrics.minimumWritingWidth(bodyPointSize: 12), 200)
    }

    func testLargeTypeAndWiderExpiryControlRequireTheFullWidthEditor() {
        XCTAssertTrue(metrics(width: 600).inline)
        let enlarged = metrics(width: 600, bodySize: 34)
        XCTAssertFalse(enlarged.inline)
        XCTAssertEqual(enlarged.editorWidth, 600)
        let withoutExpiry = ComposerLayoutMetrics(width: 440, leading: CGSize(width: 50, height: 50), trailing: trailing,
                                                  minimumEditorWidth: 204 + editorInsets)
        let withWideExpiry = ComposerLayoutMetrics(width: 440, leading: CGSize(width: 140, height: 50), trailing: trailing,
                                                   minimumEditorWidth: 204 + editorInsets)
        XCTAssertTrue(withoutExpiry.inline)
        XCTAssertFalse(withWideExpiry.inline)
        XCTAssertEqual(withWideExpiry.editorWidth, 440)
    }

    func testIdleNarrowComposerCollapsesAndFocusRestoresTheWritingRow() {
        let idle = metrics(width: 320, focused: false)
        XCTAssertTrue(idle.collapsed)
        XCTAssertTrue(idle.inline)
        let (frames, height) = idle.frames(editorHeight: 41)
        XCTAssertEqual(height, 50)
        XCTAssertEqual(frames[1].width, 144)
        XCTAssertEqual(frames.map(\.maxY), [height, height, height])
        XCTAssertFalse(frames[1].intersects(frames[0]))
        XCTAssertFalse(frames[1].intersects(frames[2]))

        let editing = metrics(width: 320, focused: true)
        XCTAssertFalse(editing.collapsed)
        XCTAssertFalse(editing.inline)
        XCTAssertEqual(editing.editorWidth, 320)
    }

    func testCollapseRequiresBothLostFocusAndATrimmedEmptyDraft() {
        for draft in ["", " \t\r\n", "\u{00A0}\u{2003}\u{2028}"] {
            let idle = metrics(width: 320, focused: false, draft: draft)
            XCTAssertTrue(idle.collapsed, "Whitespace alone must not keep the writing row open")
            XCTAssertTrue(idle.hidesSend)
            XCTAssertFalse(metrics(width: 320, focused: true, draft: draft).collapsed,
                           "Editor or trailing-control focus keeps the writing row available")
            XCTAssertFalse(metrics(width: 760, focused: false, draft: draft).collapsed)
        }
        for draft in ["text", " \n draft \t", "\u{200B}"] {
            let idle = metrics(width: 320, focused: false, draft: draft)
            XCTAssertFalse(idle.collapsed, "Losing focus must not hide a nonblank draft")
            XCTAssertFalse(idle.hidesSend)
            XCTAssertEqual(idle.editorWidth, 320)
            XCTAssertTrue(metrics(width: 760, focused: false, draft: draft).inline)
        }
        let attachment = metrics(width: 320, focused: false, draft: " \n ", attachments: true)
        XCTAssertTrue(attachment.collapsed)
        XCTAssertFalse(attachment.hidesSend, "A blank draft never hides Send for a pending attachment")
    }

    func testIdleCollapseKeepsATapTargetAndLeavesWideLayoutUnchanged() {
        XCTAssertFalse(metrics(width: 219, focused: false).collapsed)
        let minimumTarget = metrics(width: 220, focused: false)
        XCTAssertTrue(minimumTarget.collapsed)
        XCTAssertEqual(minimumTarget.editorWidth, 44)

        let wideIdle = metrics(width: 760, focused: false)
        let wideEditing = metrics(width: 760, focused: true)
        XCTAssertFalse(wideIdle.collapsed)
        XCTAssertTrue(wideIdle.inline)
        XCTAssertEqual(wideIdle.frames(editorHeight: 90).rects,
                       wideEditing.frames(editorHeight: 90).rects)
    }

    func testExceptionallyNarrowControlsWrapWithoutTakingSpaceAwayFromTyping() {
        let layout = metrics(width: 190, focused: false)
        let (frames, height) = layout.frames(editorHeight: 70)
        XCTAssertEqual(frames[1].width, 190)
        XCTAssertGreaterThanOrEqual(frames[0].minY, frames[1].maxY + layout.spacing)
        XCTAssertGreaterThanOrEqual(frames[2].minY, frames[0].maxY + layout.spacing)
        XCTAssertEqual(height, frames[2].maxY)
        for frame in frames {
            XCTAssertGreaterThanOrEqual(frame.minX, 0)
            XCTAssertLessThanOrEqual(frame.maxX, layout.width)
        }
    }

    func testReclaimedSendWidthDoesNotMoveTheWideAdmissionBoundary() {
        // Without Send this editor has more than the writing budget, but the complete controls
        // still require a writing row. Focus must expand it instead of oscillating into wide mode.
        let idle = metrics(width: 400, focused: false)
        XCTAssertTrue(idle.needsWritingRow)
        XCTAssertTrue(idle.collapsed)
        XCTAssertTrue(idle.hidesSend)
        XCTAssertEqual(idle.editorWidth, 224)
        XCTAssertGreaterThan(idle.editorWidth, idle.minimumEditorWidth)
        XCTAssertFalse(metrics(width: 400, focused: true).inline)
        XCTAssertTrue(metrics(width: 441, focused: false).hidesSend)
        XCTAssertFalse(metrics(width: 442, focused: false).hidesSend)
    }

    func testQueuedOrPreparingAttachmentRestoresSendAndLastRemovalGivesItsSpaceBack() {
        let idle = metrics(width: 320, focused: false)
        let queued = metrics(width: 320, focused: false, attachments: true)
        XCTAssertTrue(idle.hidesSend)
        XCTAssertTrue(queued.collapsed)
        XCTAssertFalse(queued.hidesSend)
        XCTAssertEqual(queued.editorWidth, 90)
        XCTAssertEqual(idle.editorWidth - queued.editorWidth, trailing.width - microphone.width)
        XCTAssertEqual(metrics(width: 320, focused: false).frames(editorHeight: 41).rects,
                       idle.frames(editorHeight: 41).rects)
        XCTAssertFalse(metrics(width: 760, focused: false, attachments: true).hidesSend)
    }

    func testAttachmentKeepsSendAndUsesStackedFallbackWhenAllControlsCannotFit() {
        XCTAssertTrue(metrics(width: 250, focused: false).hidesSend)
        let queued = metrics(width: 250, focused: false, attachments: true)
        XCTAssertFalse(queued.collapsed)
        XCTAssertFalse(queued.hidesSend)
        XCTAssertFalse(queued.inline)
        XCTAssertEqual(queued.editorWidth, 250)
        XCTAssertEqual(queued.frames(editorHeight: 41).rects[2].size, trailing)
    }
}
