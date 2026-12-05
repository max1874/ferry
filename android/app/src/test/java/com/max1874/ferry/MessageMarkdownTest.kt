package com.max1874.ferry

import org.junit.Assert.*
import org.junit.Test

class MessageMarkdownTest {
    private val groups = listOf(1..3, 4..6, 7..8, 9..11, 12..14)

    private fun datedMessage(blankAfterDate: Boolean): String = groups.mapIndexed { day, items ->
        "**2026-12-" + (day + 1).toString().padStart(2, '0') + "**\n" +
            (if (blankAfterDate) "\n" else "") +
            items.joinToString("\n") { number -> "$number. **Action $number** — *review this item*." }
    }.joinToString("\n\n")

    private fun text(block: MarkdownBlock): String = when (block) {
        is MarkdownBlock.Prose -> block.content.text
        is MarkdownBlock.Code -> block.text
        is MarkdownBlock.Quote -> block.children.joinToString("\n", transform = ::text)
        is MarkdownBlock.Listing -> block.items.joinToString("\n") { it.marker + " " + it.children.joinToString("\n", transform = ::text) }
        is MarkdownBlock.Table -> block.rows.joinToString("\n") { row -> row.joinToString(" | ") { it.content.text } }
        MarkdownBlock.Rule -> "---"
    }
    private fun text(document: MessageMarkdown) = document.blocks.joinToString("\n", transform = ::text)
    private fun prose(source: String) = (parseMessageMarkdown(source).blocks.single() as MarkdownBlock.Prose).content
    private fun numbers(document: MessageMarkdown) = Regex("(?m)^(\\d+)\\. ").findAll(text(document)).map { it.groupValues[1].toInt() }.toList()

    @Test fun datedContinuedNumbersWithoutBlankLinesKeepTheirVisibleLineBreaks() {
        val source = datedMessage(blankAfterDate = false)
        val document = parseMessageMarkdown(source)
        assertFalse(document.literalFallback)
        assertEquals((1..14).toList(), numbers(document))
        // Only the block beginning at 1 can interrupt its preceding date paragraph under CommonMark.
        assertEquals(1, document.blocks.filterIsInstance<MarkdownBlock.Listing>().size)
        for (start in listOf(4, 7, 9, 12)) {
            val paragraph = document.blocks.filterIsInstance<MarkdownBlock.Prose>().single { "\n$start. " in it.content.text }
            assertTrue(paragraph.content.styles.any { it.kind == MarkdownStyleKind.Strong })
            assertTrue(paragraph.content.styles.any { it.kind == MarkdownStyleKind.Emphasis })
        }
        assertFalse(text(document).contains("**"))
        assertTrue(source.contains("**2026"))
    }

    @Test fun standardOrderedListsKeepTheirIndependentStartNumbers() {
        val document = parseMessageMarkdown(datedMessage(blankAfterDate = true))
        val lists = document.blocks.filterIsInstance<MarkdownBlock.Listing>()
        assertEquals(listOf("1.", "4.", "7.", "9.", "12."), lists.map { it.items.first().marker })
        assertEquals((1..14).toList(), numbers(document))
    }

    @Test fun nestedListsKeepStructureMarkersAndLooseParagraphs() {
        val document = parseMessageMarkdown("""
            3. Parent

               - Child **bold**

                 9. Inner *italic*
                 10. Another

            4. Next parent
        """.trimIndent())
        val outer = document.blocks.single() as MarkdownBlock.Listing
        assertEquals(listOf("3.", "4."), outer.items.map { it.marker })
        assertFalse(outer.tight)
        val bullets = outer.items.first().children.filterIsInstance<MarkdownBlock.Listing>().single()
        assertEquals("•", bullets.items.single().marker)
        val inner = bullets.items.single().children.filterIsInstance<MarkdownBlock.Listing>().single()
        assertEquals(listOf("9.", "10."), inner.items.map { it.marker })
        assertTrue((inner.items.first().children.single() as MarkdownBlock.Prose).content.styles.any { it.kind == MarkdownStyleKind.Emphasis })
    }

    @Test fun inlineStylesEscapesEntitiesAndCodeUseRenderedOffsets() {
        val content = prose("""**bold _both_** *italics* ~~gone~~ `**literal**` \*escaped\* &amp; "quotes" -- ...""")
        assertEquals("""bold both italics gone **literal** *escaped* & "quotes" -- ...""", content.text)
        fun values(kind: MarkdownStyleKind) = content.styles.filter { it.kind == kind }.map { content.text.substring(it.start, it.end) }
        assertEquals(listOf("bold both"), values(MarkdownStyleKind.Strong))
        assertEquals(listOf("both", "italics"), values(MarkdownStyleKind.Emphasis))
        assertEquals(listOf("gone"), values(MarkdownStyleKind.Strike))
        assertEquals(listOf("**literal**"), values(MarkdownStyleKind.Code))
        assertTrue(content.links.isEmpty())
    }

    @Test fun gfmStrikeAcceptsOneOrTwoMatchingTildesAndLeavesThreeLiteral() {
        val content = prose("~one~ ~~two~~ ~~~three~~~")
        assertEquals("one two ~~~three~~~", content.text)
        assertEquals(listOf("one", "two"), content.styles.filter { it.kind == MarkdownStyleKind.Strike }
            .map { content.text.substring(it.start, it.end) })
    }

    @Test fun softAndHardBreaksAreVisibleNewlinesWithoutSmartPunctuation() {
        assertEquals("first\nsecond\nthird\nfourth", prose("first\nsecond  \nthird\\\nfourth").text)
        assertEquals("\"straight\" -- ...", prose("\"straight\" -- ...").text)
    }

    @Test fun headingsQuotesAndRulesKeepTheirBlockRoles() {
        val document = parseMessageMarkdown("# One\n\nTitle\n-----\n\n> **Quoted**\n>\n> - child\n\n---")
        assertEquals(listOf(1, 2), document.blocks.filterIsInstance<MarkdownBlock.Prose>().map { it.heading })
        val quote = document.blocks.filterIsInstance<MarkdownBlock.Quote>().single()
        assertEquals("Quoted", (quote.children.first() as MarkdownBlock.Prose).content.text)
        assertTrue(quote.children.last() is MarkdownBlock.Listing)
        assertSame(MarkdownBlock.Rule, document.blocks.last())
    }

    @Test fun inlineReferenceAndAutomaticLinksResolveSafeDestinations() {
        val content = prose("""
            [Docs][ref] and [escaped](https://example.org/a\(b\)) <https://example.org/auto> www.example.org

            [ref]: https://example.org/ref?a=1&b=2
        """.trimIndent())
        assertEquals(listOf("https://example.org/ref?a=1&b=2", "https://example.org/a(b)",
            "https://example.org/auto", "http://www.example.org"), content.links.map { it.url })
        assertEquals(listOf("Docs", "escaped", "https://example.org/auto", "www.example.org"),
            content.links.map { content.text.substring(it.start, it.end) })
    }

    @Test fun unicodeAndNestedStylesDoNotShiftLinkHitRanges() {
        val content = prose("🚢 [**ação**](https://example.org/path)")
        val link = content.links.single()
        assertEquals("ação", content.text.substring(link.start, link.end))
        assertEquals(3, link.start) // The boat uses two UTF-16 code units, followed by one space.
        assertEquals(link.start, content.styles.single().start)
        assertEquals(link.end, content.styles.single().end)
    }

    @Test fun unsafeSchemesCredentialsAndMisleadingAuthoritiesStayInert() {
        val rejected = listOf("javascript:alert(1)", "JaVaScRiPt:alert(1)", "data:text/html,x", "file:///tmp/x",
            "intent://app", "//example.org/path", "mailto:person@example.org", "https://user@example.org/path",
            "https://%65xample.org/path", "https://example.org:65536/path", "https://example.org/a\u202eb",
            "https://example.org/a\nb", "https://example.org/a b")
        rejected.forEach { assertNull(it, safeMarkdownDestination(it)) }
        assertNull(safeMarkdownDestination("https://example.org/" + "é".repeat(2048)))
        assertEquals("http://lan:42817/path", safeMarkdownDestination("http://lan:42817/path"))
        assertEquals("HTTPS://EXAMPLE.ORG/a?q=1#part", safeMarkdownDestination("HTTPS://EXAMPLE.ORG/a?q=1#part"))
        val rendered = parseMessageMarkdown("[unsafe](javascript:alert(1)) [file](file:///tmp/x) <person@example.org>")
        assertTrue(rendered.links().isEmpty())
        assertTrue(text(rendered).contains("unsafe"))
        assertTrue(text(rendered).contains("person@example.org"))
    }

    @Test fun htmlIsLiteralAndCannotCreateLinksOrRequests() {
        val block = "<script>\nhttps://example.org/in-script\nalert(1)\n</script>"
        val document = parseMessageMarkdown(block)
        assertEquals(block, text(document))
        assertTrue(document.links().isEmpty())
        assertTrue(markdownPreviewLinks(block, document).isEmpty())
        val inline = """before <img src="https://example.org/image" onerror="run()"> after"""
        assertEquals(inline, prose(inline).text)
        assertTrue(prose(inline).links.isEmpty())
    }

    @Test fun imageAltIsReadableAndOnlyItsExplicitSafeLinkCanBeOpened() {
        val source = "![**chart**][image]\n\n[image]: https://example.org/chart.png"
        val document = parseMessageMarkdown(source)
        assertEquals("Image: chart", text(document))
        assertEquals("https://example.org/chart.png", document.links().single().url)
        assertFalse(document.links().single().preview)
        assertTrue(markdownPreviewLinks(source, document).isEmpty())
        val nested = parseMessageMarkdown("![https://example.org/alt](https://example.org/image.png)")
        assertTrue(nested.links().all { !it.preview })
        assertEquals(1, nested.links().size)
        assertTrue(parseMessageMarkdown("![alt](javascript:run())").links().isEmpty())
        val wrapped = parseMessageMarkdown("[![alt](https://example.org/image.png)](https://example.org/page)")
        assertEquals("https://example.org/page", wrapped.links().single().url)
        assertFalse(wrapped.links().single().preview)
    }

    @Test fun inlineAndFencedAndIndentedCodeNeverCreateLinks() {
        val source = """
            `https://example.org/inline`

            ~~~kotlin
            **literal**
            https://example.org/fenced
            ~~~

                https://example.org/indented
        """.trimIndent()
        val document = parseMessageMarkdown(source)
        assertTrue(document.links().isEmpty())
        assertTrue(markdownPreviewLinks(source, document).isEmpty())
        val code = document.blocks.filterIsInstance<MarkdownBlock.Code>()
        assertEquals(listOf("kotlin", ""), code.map { it.language })
        assertEquals("**literal**\nhttps://example.org/fenced", code.first().text)
        assertEquals("https://example.org/indented", code.last().text)
    }

    @Test fun tablesKeepAlignmentHeaderRolesInlineStylesAndEscapedPipes() {
        val table = parseMessageMarkdown("""
            | Name | Amount | Notes |
            | :--- | ---: | :---: |
            | **item** | 12 | `a\|b` |
        """.trimIndent()).blocks.single() as MarkdownBlock.Table
        assertEquals(listOf(3, 3), table.rows.map { it.size })
        assertTrue(table.rows.first().all { it.header })
        assertTrue(table.rows.last().none { it.header })
        assertEquals(listOf(MarkdownAlignment.Left, MarkdownAlignment.Right, MarkdownAlignment.Center),
            table.rows.first().map { it.alignment })
        assertEquals("item", table.rows.last()[0].content.text)
        assertEquals(MarkdownStyleKind.Strong, table.rows.last()[0].content.styles.single().kind)
        assertEquals("a|b", table.rows.last()[2].content.text)
        assertEquals(MarkdownStyleKind.Code, table.rows.last()[2].content.styles.single().kind)
    }

    @Test fun taskListsKeepCheckedAndUncheckedStateIncludingNestedItems() {
        val listing = parseMessageMarkdown("- [x] Done\n- [ ] Pending\n  - [X] Nested").blocks.single() as MarkdownBlock.Listing
        assertEquals(listOf(true, false), listing.items.map { it.checked })
        assertEquals("Done", (listing.items.first().children.single() as MarkdownBlock.Prose).content.text)
        val nested = listing.items.last().children.filterIsInstance<MarkdownBlock.Listing>().single()
        assertTrue(nested.items.single().checked!!)
        assertFalse(text(MessageMarkdown(listOf(listing))).contains("[x]"))
    }

    @Test fun orderedTasksKeepTheirNumbersBesideTheReadOnlyCheckbox() {
        val listing = parseMessageMarkdown("7. [x] Done\n8. [ ] Pending").blocks.single() as MarkdownBlock.Listing
        assertEquals(listOf("7. ☑", "8. ☐"), listing.items.map(::markdownListMarker))
    }

    @Test fun previewAdmissionIsTheIntersectionOfExistingTokensAndVisibleNonImageLinks() {
        val source = """
            https://example.org/plain

            [inline](https://example.org/inline)

            [reference][ref]

            ![alt][image]

            ~~~
            https://example.org/code
            ~~~

            [ref]: https://example.org/ref
            [image]: https://example.org/image
        """.trimIndent()
        val document = parseMessageMarkdown(source)
        assertEquals(listOf("https://example.org/plain", "https://example.org/ref"),
            markdownPreviewLinks(source, document).map { it.url })
        assertTrue(document.links().any { it.url == "https://example.org/inline" })
        assertFalse(document.links().any { it.url == "https://example.org/code" })
    }

    @Test fun utf8LimitFallsBackToCompleteLiteralTextWithNoPreviewAdmission() {
        val source = "https://example.org/ " + "é".repeat(MARKDOWN_MAX_BYTES / 2)
        val document = parseMessageMarkdown(source)
        assertTrue(document.literalFallback)
        assertEquals(source, text(document))
        assertTrue(document.links().isEmpty())
        assertTrue(markdownPreviewLinks(source, document).isEmpty())
        assertFalse(parseMessageMarkdown("a".repeat(MARKDOWN_MAX_BYTES)).literalFallback)
    }

    @Test fun excessiveDepthFallsBackWithoutTruncatingTheOriginal() {
        val source = "> ".repeat(100) + "https://example.org/deep"
        val document = parseMessageMarkdown(source)
        assertTrue(document.literalFallback)
        assertEquals(source, text(document))
        assertTrue(markdownPreviewLinks(source, document).isEmpty())
        assertFalse(parseMessageMarkdown("> ".repeat(20) + "normal quote").literalFallback)
    }

    @Test fun excessiveNodeCountFallsBackWithoutTruncatingTheOriginal() {
        val source = "*x* ".repeat(3000)
        assertTrue(source.length < MARKDOWN_MAX_BYTES)
        val document = parseMessageMarkdown(source)
        assertTrue(document.literalFallback)
        assertEquals(source, text(document))
        assertTrue(document.links().isEmpty())
    }

    @Test fun incompleteLiveMarkdownAndOrdinaryPlainTextStayReadable() {
        assertEquals("**unfinished\n4. next line", text(parseMessageMarkdown("**unfinished\n4. next line")))
        assertEquals("2 * 3 = 6\nnext line", prose("2 * 3 = 6\nnext line").text)
        assertFalse(parseMessageMarkdown("").literalFallback)
    }
}
