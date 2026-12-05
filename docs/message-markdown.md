# Markdown in displayed messages

> English | [简体中文](message-markdown.zh-Hans.md)

**Decided (Xalalau, 2026-12-05)**: Web, Android and iOS render Markdown in every posted text message, including ordinary timelines, prompts and Agent answers. Creating or editing a message remains a plain-text source field. This changes presentation, not the stored message or sending protocol.

## Reading and writing

The dialect is CommonMark with GitHub Flavored Markdown tables, strikethrough, task lists and autolinks. The displayed body supports headings, paragraphs, emphasis, nested lists and quotes, ordered-list start numbers, thematic breaks, inline and fenced/indented code, escaped punctuation, entities and reference links. Tables and long code can scroll horizontally within the message. Visual indentation stops accumulating after four nested lists/quotes so deeper content stays readable on narrow screens. Task checkboxes show the posted state and do not edit or send anything when activated.

Soft line breaks remain visible line breaks in Ferry. This preserves ordinary multiline clipboard text and messages with a bold date followed immediately by numbered lines. CommonMark only permits an ordered list beginning at 1 to interrupt an existing paragraph: a later numbered block immediately following a bold date may therefore remain paragraph text, but its numbers and separate lines stay visible. With a separating blank line, a list starting at 4, 7, 9 or 12 uses that actual start number. Ferry does not rewrite the source to force another interpretation.

Chat, Search, Favorites and content/tag-filtered results use the same displayed body. The composer, message editor, Copy, Select text, Forward and exports retain the exact original Markdown. Search continues matching that original text. Compact reply quotes remain source excerpts; opening the original shows its formatted body. Live Agent prose uses the same rendering boundary where it is displayed as prose; tool input and output remain literal diagnostic content.

## Links and remote content

A Markdown link is active only when its destination passes Ferry's existing HTTP(S) link validation. Unsafe or unsupported destinations keep their readable label. Raw HTML is shown as literal text, and never becomes application markup or executable content. Markdown images show their alternative text with an explicit safe link to the image, without silently downloading it. The existing attachment-image viewer remains unchanged.

Generated preview cards retain the existing server/device consent, dismissal and lifecycle controls. Rendering does not broaden the server's URL scanner: only a URL accepted by that scanner and also rendered as an ordinary safe link may produce a card. A URL that appears solely inside code, raw HTML or Markdown image syntax cannot cause a preview request. Reference or escaped destinations can be clickable without becoming a new reason to fetch a preview.

Draft preview rows can keep their removal control, but metadata and thumbnails may load only for links that are also eligible in the posted message. Editing never authorizes a new preview request before Save.

## Implementation boundary

The old Web-only Agent formatter was a partial custom parser; Android and iOS only detected literal links. Completing block and inline syntax requires a parser with a defined dialect. For this requested feature, use pinned parser dependencies with native platform rendering: vendored Marked 18.4.0 on Web, commonmark-java 0.33.0 and its GFM extensions on Android, and the Swift project's swift-cmark 0.9.0 on iOS. They parse locally; Web needs no CDN or runtime package installation. Native message layout stays in Compose and SwiftUI. Record dependency versions and license notices with the source.

Rendering accepts at most 64 KiB of UTF-8 source, a nesting depth of 64 and 8,192 presentation nodes. Unsupported parser results, errors or exceeded bounds fall back to the complete literal source, with no generated preview requests. The fallback never truncates or modifies the message. Raw text remains authoritative for copying, editing, forwarding and export.

## Acceptance

- Show the same bold/italic text and all 14 numbered items from a date-separated message on Web, Android and iOS, including the variant without blank lines after bold dates.
- Preserve start numbers in actual ordered lists, nested bullets/quotes, escaped markers and Unicode text.
- Render tables, task lists, strike, headings, code and reference links in ordinary and Agent messages, including Search and Favorites.
- Show the exact Markdown markers in creation/editing and round-trip the same source through Save, Copy, Forward and export.
- Keep HTML and code inert; reject unsafe link destinations and never fetch a remote image or preview solely because parsing found it.
- Exercise malformed and bounded inputs, light/dark appearance, narrow layouts and the existing preview opt-ins and dismissals.
