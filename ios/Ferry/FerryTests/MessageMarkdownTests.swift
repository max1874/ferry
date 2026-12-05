import XCTest
import SwiftUI
import UIKit
@testable import Ferry

@MainActor final class MessageMarkdownTests: XCTestCase {
    func testDateParagraphsKeepTheFourteenNumbersWithoutInventingListBoundaries() throws {
        let source = """
        **06/12/2026**
        1. **One** with *detail*
        2. Two
        3. Three

        **07/12/2026**
        4. **Four** with *detail*
        5. Five
        6. Six

        **08/12/2026**
        7. Seven
        8. Eight

        **09/12/2026**
        9. Nine
        10. Ten
        11. Eleven

        **10/12/2026**
        12. Twelve
        13. Thirteen
        14. Fourteen
        """
        let value = MessageMarkdown(source)
        XCTAssertFalse(value.literalFallback)
        let lists = orderedLists(value.blocks)
        XCTAssertEqual(lists.map(\.start), [1], "Only a 1 marker interrupts the preceding date paragraph")
        XCTAssertEqual(lists.first?.items.count, 3)
        let paragraphs = inlineText(value.blocks)
        for number in 4...14 {
            XCTAssertTrue(paragraphs.contains { String($0.characters).contains("\n\(number). ") },
                          "A non-list source marker must stay visible on its own line: \(number)")
        }
        let four = try XCTUnwrap(paragraphs.first { String($0.characters).contains("Four") })
        XCTAssertTrue(try traits(of: "Four", in: four).contains(.stronglyEmphasized))
        XCTAssertTrue(try traits(of: "detail", in: four).contains(.emphasized))
    }

    func testBlankSeparatedListsUseTheirExplicitStartsAndNestedListsKeepTheirOwnStart() throws {
        let source = """
        **First**

        1. One
        2. Two
        3. Three

        **Second**

        4. Four
        5. Five
        6. Six

        **Third**

        7. Seven
        8. Eight

        **Fourth**

        9. Nine
        10. Ten
        11. Eleven

        **Fifth**

        12. Twelve
        13. Thirteen
        14. Fourteen
        """
        let value = MessageMarkdown(source)
        XCTAssertFalse(value.literalFallback)
        let lists = orderedLists(value.blocks)
        XCTAssertEqual(lists.map(\.start), [1, 4, 7, 9, 12])
        XCTAssertEqual(lists.map { $0.items.count }, [3, 3, 2, 3, 3])
        XCTAssertEqual(lists.map { $0.start + $0.items.count - 1 }, [3, 6, 8, 11, 14])

        let nested = MessageMarkdown("4. Parent\n\n   7. Nested\n   8. Next\n\n5. Sibling")
        let outer = try XCTUnwrap(orderedLists(nested.blocks).first)
        XCTAssertEqual(outer.start, 4)
        XCTAssertEqual(outer.items.count, 2)
        let inner = try XCTUnwrap(orderedLists(outer.items[0].blocks).first)
        XCTAssertEqual(inner.start, 7)
        XCTAssertEqual(inner.items.count, 2)
    }

    func testInlineFormattingEscapesAndEntitiesDoNotRewritePlainPunctuation() throws {
        let value = MessageMarkdown(#"**bold and *nested*** ~~gone~~ ~single~ `code` \*literal\* &amp; café 中文 -- "quotes""#)
        let text = try XCTUnwrap(inlineText(value.blocks).first)
        XCTAssertEqual(String(text.characters), #"bold and nested gone single code *literal* & café 中文 -- "quotes""#)
        XCTAssertTrue(try traits(of: "bold", in: text).contains(.stronglyEmphasized))
        XCTAssertTrue(try traits(of: "nested", in: text).contains([.stronglyEmphasized, .emphasized]))
        XCTAssertTrue(try traits(of: "gone", in: text).contains(.strikethrough))
        XCTAssertTrue(try traits(of: "single", in: text).contains(.strikethrough))
        XCTAssertTrue(try traits(of: "code", in: text).contains(.code))
        XCTAssertFalse(try traits(of: "*literal*", in: text).contains(.emphasized))
    }

    func testSoftAndHardBreaksStayVisibleInMultilineMessages() throws {
        let value = MessageMarkdown("First\nSecond  \nThird\\\nFourth")
        XCTAssertEqual(inlineText(value.blocks).map { String($0.characters) }, ["First\nSecond\nThird\nFourth"])
        XCTAssertFalse(value.literalFallback)
    }

    func testFencedIndentedAndInlineCodeKeepLiteralContentWithoutLinksOrCards() throws {
        let source = """
        ```swift
        https://www.swift.org/code **literal**
        let x = "<unsafe>"
        ```

            https://www.swift.org/indented *literal*

        `https://www.swift.org/inline`
        """
        let linked = LinkedMessageText(source)
        XCTAssertTrue(linked.cards.isEmpty)
        XCTAssertTrue(linked.markdown.previewLinks.isEmpty)
        XCTAssertTrue(links(linked.markdown.blocks).isEmpty)
        let code = linked.markdown.blocks.compactMap { block -> String? in
            if case .code(let text) = block { return text }; return nil
        }
        XCTAssertEqual(code.count, 2)
        XCTAssertTrue(code[0].contains("**literal**"))
        XCTAssertTrue(code[1].contains("*literal*"))
        let inline = try XCTUnwrap(inlineText(linked.markdown.blocks).first)
        XCTAssertTrue(try traits(of: "https://www.swift.org/inline", in: inline).contains(.code))
    }

    func testHTMLStaysLiteralAndCannotAuthorizePreviewRequests() {
        let source = "<script>alert('x')</script>\n\n<div>\nhttps://www.swift.org/hidden\n</div>"
        let linked = LinkedMessageText(source)
        XCTAssertFalse(linked.markdown.literalFallback)
        XCTAssertTrue(linked.cards.isEmpty)
        XCTAssertTrue(links(linked.markdown.blocks).isEmpty)
        XCTAssertTrue(linked.markdown.blocks.contains { if case .literal(let raw) = $0 { raw.contains("<script>") } else { false } })
        let inline = MessageMarkdown("before <img src=\"https://www.swift.org/image\" onerror=\"bad()\"> after")
        XCTAssertTrue(links(inline.blocks).isEmpty)
        XCTAssertTrue(inlineText(inline.blocks).contains { String($0.characters).contains("<img ") })
    }

    func testLinksUseTheValidatedOriginalDestinationIncludingFragmentsAndQueries() throws {
        let source = """
        [**Reference**][guide], <https://example.org/angle> and www.example.org
        [escaped](https://example.org/a\\(b\\))

        [guide]: https://github.com/max1874/ferry?tab=readme-ov-file#start "Title"
        """
        let value = MessageMarkdown(source)
        let destinations = Set(links(value.blocks).map(\.absoluteString))
        XCTAssertEqual(destinations, [
            "https://github.com/max1874/ferry?tab=readme-ov-file#start",
            "https://example.org/angle", "http://www.example.org", "https://example.org/a(b)"
        ])
        let text = try XCTUnwrap(inlineText(value.blocks).first)
        XCTAssertTrue(try traits(of: "Reference", in: text).contains(.stronglyEmphasized))
        XCTAssertFalse(String(text.characters).contains("[guide]"))
    }

    func testUnsafeSchemesCredentialsRelativeLinksAndControlsNeverBecomeTappable() {
        let destinations = ["javascript:alert(1)", "data:text/html,bad", "file:///private/data", "mailto:a@example.org",
                            "/relative", "//example.org/path", "https://user:secret@example.org/path",
                            "https://example.org\\bad", "https://example.org/\u{202E}bad", "https://example.org/\nwrong"]
        for destination in destinations {
            XCTAssertNil(MessageMarkdown.safeLink(destination), destination)
        }
        let value = MessageMarkdown("[script](javascript:alert(1)) [data](data:text/html,bad) [file](file:///tmp/a) [mail](mailto:a@example.org) [relative](/path)")
        XCTAssertTrue(links(value.blocks).isEmpty)
        XCTAssertTrue(value.previewLinks.isEmpty)
        XCTAssertFalse(value.literalFallback)
    }

    func testImagesRenderOnlyAnExplicitSafeLinkAndAltTextWithoutCards() throws {
        let source = "![A **small** image](https://www.swift.org/picture.png) ![unsafe](javascript:bad) ![](/relative)"
        let linked = LinkedMessageText(source)
        let text = try XCTUnwrap(inlineText(linked.markdown.blocks).first)
        XCTAssertEqual(String(text.characters), "Image: A small image Image: unsafe Image")
        XCTAssertEqual(links(linked.markdown.blocks).map(\.absoluteString), ["https://www.swift.org/picture.png"])
        XCTAssertTrue(linked.markdown.previewLinks.isEmpty)
        XCTAssertTrue(linked.cards.isEmpty)
        let wrapped = MessageMarkdown("[![alt](https://www.swift.org/image)](https://www.swift.org/target)")
        XCTAssertEqual(links(wrapped.blocks).map(\.absoluteString), ["https://www.swift.org/target"])
        XCTAssertTrue(wrapped.previewLinks.isEmpty, "A link whose label is an image cannot authorize a card")
    }

    func testGFMTableAlignmentEscapedPipesAndInlineCells() throws {
        let source = """
        | Left | Center | Right |
        | :--- | :---: | ---: |
        | **bold** | a\\|b | [link](https://www.swift.org/table) |
        | next | *middle* | `code` |
        """
        let value = MessageMarkdown(source)
        guard case .table(let columns, let header, let rows) = try XCTUnwrap(value.blocks.first) else {
            return XCTFail("Expected a native table")
        }
        XCTAssertEqual(columns, [.leading, .center, .trailing])
        XCTAssertEqual(header.map { String($0.characters) }, ["Left", "Center", "Right"])
        XCTAssertEqual(rows.count, 2)
        XCTAssertEqual(String(rows[0][1].characters), "a|b")
        XCTAssertTrue(try traits(of: "bold", in: rows[0][0]).contains(.stronglyEmphasized))
        XCTAssertTrue(try traits(of: "middle", in: rows[1][1]).contains(.emphasized))
        XCTAssertTrue(try traits(of: "code", in: rows[1][2]).contains(.code))
        XCTAssertEqual(links(value.blocks).map(\.absoluteString), ["https://www.swift.org/table"])
    }

    func testHeadingsQuotesRulesAndNestedTaskListsKeepTheirSemantics() throws {
        let source = """
        # Heading

        > quoted *text*

        - [ ] Open
        - [x] Done
          - Nested

        ---
        """
        let value = MessageMarkdown(source)
        XCTAssertFalse(value.literalFallback)
        XCTAssertTrue(value.blocks.contains { if case .heading(1, _) = $0 { true } else { false } })
        XCTAssertTrue(value.blocks.contains { if case .quote = $0 { true } else { false } })
        XCTAssertTrue(value.blocks.contains(.divider))
        let items = try XCTUnwrap(value.blocks.compactMap { block -> [MessageMarkdown.Item]? in
            if case .list(start: nil, tight: _, items: let items) = block { return items }; return nil
        }.first)
        XCTAssertEqual(items.map(\.checked), [false, true])
        XCTAssertTrue(items[1].blocks.contains { if case .list = $0 { true } else { false } })
    }

    func testPreviewCandidatesRequireBothRawScannerAuthorityAndARenderedLink() {
        let source = """
        https://www.swift.org/visible

        ```
        https://www.swift.org/code
        ```

        <div>
        https://www.swift.org/html
        </div>

        [Label](https://www.swift.org/markdown-only)

        ![Image](https://www.swift.org/image)
        """
        let linked = LinkedMessageText(source)
        XCTAssertEqual(linked.cards.map(\.token), ["https://www.swift.org/visible"])
        XCTAssertTrue(linked.markdown.previewLinks.contains("https://www.swift.org/markdown-only"))
        XCTAssertFalse(linked.markdown.previewLinks.contains("https://www.swift.org/image"))
        XCTAssertEqual(LinkedMessageText(source, dismissed: ["https://www.swift.org/visible"]).cards.count, 0)
        XCTAssertTrue(LinkedMessageText(source, previews: false).cards.isEmpty)

        let onlyHiddenReference = LinkedMessageText("[unused]: https://www.swift.org/unseen")
        XCTAssertTrue(onlyHiddenReference.cards.isEmpty)
        let alsoVisible = LinkedMessageText("```\nhttps://www.swift.org/same\n```\n\nhttps://www.swift.org/same")
        XCTAssertEqual(alsoVisible.cards.map(\.token), ["https://www.swift.org/same"])
    }

    func testEditorPreviewResourcesKeepNewCardsVisibleWithoutFetchingUntilSaved() {
        let website = "https://www.swift.org/posted"
        let video = "https://www.youtube.com/watch?v=abcdefghijk"
        let newVideo = "https://www.youtube.com/watch?v=lmnopqrstuv"
        let posted = LinkedMessageText(website + "\n" + video)
        let draft = LinkedMessageText(website + "\n" + video + "\n" + newVideo)
        let beforeSave = PreviewResourcePolicy(draft, posted: posted)

        XCTAssertEqual(draft.cards.map(\.token), [website, video, newVideo], "The new address and remove button remain available")
        XCTAssertEqual(draft.cards.filter { beforeSave.allows($0.token) }.map(\.token), [website, video])
        XCTAssertEqual(draft.cards.filter { $0.videoID != nil && beforeSave.allows($0.token) }.map(\.token), [video])
        XCTAssertFalse(beforeSave.allows(newVideo), "Neither metadata nor a direct thumbnail may fetch a draft-only URL")

        let afterSave = PreviewResourcePolicy(draft, posted: draft)
        XCTAssertTrue(afterSave.allows(newVideo))
        XCTAssertNotEqual(beforeSave, afterSave)
        XCTAssertEqual(PreviewResourcePolicy(draft), afterSave, "Posted message display uses its own eligible cards")
    }

    func testEditorPreviewResourcesCannotPromoteCodeHTMLOrImagesBeforeSave() {
        let video = "https://www.youtube.com/watch?v=abcdefghijk"
        let draft = LinkedMessageText(video)
        let hiddenSources = [
            "```\n" + video + "\n```",
            "<div>\n" + video + "\n</div>",
            "![image](" + video + ")"
        ]
        for source in hiddenSources {
            let posted = LinkedMessageText(source)
            XCTAssertTrue(posted.cards.isEmpty)
            let beforeSave = PreviewResourcePolicy(draft, posted: posted)
            XCTAssertFalse(beforeSave.allows(video), "Taking a URL out of hidden source cannot authorize any resource before Save")
            XCTAssertEqual(draft.cards.count, 1, "The draft still has a removable placeholder")
            XCTAssertTrue(PreviewResourcePolicy(draft, posted: draft).allows(video))
        }

        let allowed = PreviewResourcePolicy(draft, posted: draft)
        let backInCode = LinkedMessageText("```\n" + video + "\n```")
        let denied = PreviewResourcePolicy(backInCode, posted: draft)
        XCTAssertNotEqual(allowed.tokens, denied.tokens, "Losing eligibility changes the task's authorized-token identity")
        XCTAssertTrue(denied.tokens.isEmpty)
    }

    func testEditorPreviewResourcesRespectFallbackDismissalsAndExactTokens() {
        let video = "https://www.youtube.com/watch?v=abcdefghijk"
        let shortVideo = "https://youtu.be/abcdefghijk"
        let posted = LinkedMessageText(video)
        let draft = LinkedMessageText(video)
        let dismissed = LinkedMessageText(video, dismissed: [shortVideo])
        XCTAssertTrue(dismissed.cards.isEmpty)
        XCTAssertFalse(PreviewResourcePolicy(draft, posted: dismissed).allows(video))
        XCTAssertFalse(PreviewResourcePolicy(dismissed, posted: posted).allows(video))
        XCTAssertFalse(PreviewResourcePolicy(LinkedMessageText(shortVideo), posted: posted).allows(shortVideo),
                       "A provider-equivalent URL does not replace the exact posted authorization token")

        let fallback = LinkedMessageText(String(repeating: "a", count: MessageMarkdown.maximumBytes) + "\n" + video)
        XCTAssertTrue(fallback.markdown.literalFallback)
        XCTAssertFalse(PreviewResourcePolicy(draft, posted: fallback).allows(video))
        XCTAssertFalse(PreviewResourcePolicy(fallback, posted: posted).allows(video))
    }

    func testByteNodeAndDepthLimitsFallBackToTheCompleteSourceWithoutCards() {
        let exactly = String(repeating: "é", count: MessageMarkdown.maximumBytes / 2)
        XCTAssertFalse(MessageMarkdown(exactly).literalFallback)
        let sources = [
            exactly + "é https://www.swift.org/too-large",
            String(repeating: "> ", count: MessageMarkdown.maximumDepth + 1) + "https://www.swift.org/too-deep",
            String(repeating: "*a* ", count: 3000) + "https://www.swift.org/too-many-nodes"
        ]
        for source in sources {
            let linked = LinkedMessageText(source)
            XCTAssertTrue(linked.markdown.literalFallback)
            XCTAssertEqual(linked.markdown.blocks, [.literal(source)])
            XCTAssertTrue(linked.cards.isEmpty)
            XCTAssertTrue(linked.markdown.previewLinks.isEmpty)
        }
    }

    func testSelectionAndReplyExcerptsRemainTheUnformattedMessageSource() throws {
        let source = "**date**\n4. *literal source*\n\n[link](https://www.swift.org)"
        let data = try JSONSerialization.data(withJSONObject: [
            "id": String(repeating: "a", count: 32), "sequence": 1, "kind": "text",
            "text": source, "sender_name": "Other phone", "created_at": "2026-12-05T10:00:00Z"
        ])
        let message = try JSONDecoder().decode(MessagePayload.self, from: data)
        XCTAssertFalse(MessageMarkdown(message.text ?? "").literalFallback)
        XCTAssertEqual(SelectText.offered(message, selecting: false), source)
        XCTAssertEqual(SelectText.current(message.id, in: [message]), source)
        XCTAssertEqual(ReplyText.excerpt(message), source)
    }

    func testIncompleteLiveAnswersRemainReadableUntilFormattingCloses() throws {
        let partial = MessageMarkdown("**Partial answer")
        XCTAssertFalse(partial.literalFallback)
        XCTAssertEqual(inlineText(partial.blocks).map { String($0.characters) }, ["**Partial answer"])

        let completed = MessageMarkdown("**Partial answer**")
        let text = try XCTUnwrap(inlineText(completed.blocks).first)
        XCTAssertEqual(String(text.characters), "Partial answer")
        XCTAssertTrue(try traits(of: "Partial answer", in: text).contains(.stronglyEmphasized))

        let openFence = MessageMarkdown("```swift\nhttps://www.swift.org/live **literal**")
        XCTAssertFalse(openFence.literalFallback)
        guard case .code(let code) = try XCTUnwrap(openFence.blocks.first) else {
            return XCTFail("An unfinished fence remains a readable code block")
        }
        XCTAssertTrue(code.contains("https://www.swift.org/live **literal**"))
        XCTAssertTrue(openFence.previewLinks.isEmpty)
        XCTAssertTrue(links(openFence.blocks).isEmpty)

        let unfinishedItem = MessageMarkdown("7. **still arriving")
        let list = try XCTUnwrap(orderedLists(unfinishedItem.blocks).first)
        XCTAssertEqual(list.start, 7)
        XCTAssertEqual(inlineText(list.items[0].blocks).map { String($0.characters) }, ["**still arriving"])
    }

    func testCodeAndWideTablesHaveNonzeroHeightInsideANarrowMessageBubble() {
        let samples = [
            "```\n" + String(repeating: "long code ", count: 30) + "\nsecond\nthird\n```",
            "| First | Second | Third |\n| --- | --- | --- |\n| a long cell with wrapping content | more content | last |"
        ]
        for source in samples {
            let view = MessageMarkdownView(content: MessageMarkdown(source)).messageBubble(mine: false)
            let controller = UIHostingController(rootView: view)
            let size = controller.sizeThatFits(in: CGSize(width: 320, height: 2000))
            XCTAssertTrue(size.width.isFinite && size.height.isFinite)
            XCTAssertLessThanOrEqual(size.width, 320)
            XCTAssertGreaterThan(size.height, 45, "Horizontal scroll must not collapse the block")
        }
    }

    private func orderedLists(_ blocks: [MessageMarkdown.Block]) -> [(start: Int, items: [MessageMarkdown.Item])] {
        blocks.compactMap { block in
            if case .list(let start?, _, let items) = block { return (start, items) }
            return nil
        }
    }

    private func inlineText(_ blocks: [MessageMarkdown.Block]) -> [AttributedString] {
        blocks.flatMap { block -> [AttributedString] in
            switch block {
            case .paragraph(let text), .heading(_, let text): [text]
            case .quote(let nested): inlineText(nested)
            case .list(_, _, let items): items.flatMap { inlineText($0.blocks) }
            case .table(_, let header, let rows): header + rows.flatMap { $0 }
            default: []
            }
        }
    }

    private func traits(of needle: String, in text: AttributedString) throws -> InlinePresentationIntent {
        let range = try XCTUnwrap(text.range(of: needle))
        return text[range].inlinePresentationIntent ?? []
    }

    private func links(_ blocks: [MessageMarkdown.Block]) -> [URL] {
        inlineText(blocks).flatMap { $0.runs.compactMap(\.link) }
    }
}
