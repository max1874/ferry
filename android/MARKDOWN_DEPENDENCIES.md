# Android Markdown dependencies

> English | [简体中文](MARKDOWN_DEPENDENCIES.zh-Hans.md)

**Decided (Xalalau, 2026-12-05)**: posted messages use CommonMark with GitHub-style tables, strikethrough, task lists and automatic links. Android parses that syntax with [commonmark-java 0.33.0](https://github.com/commonmark/commonmark-java/tree/commonmark-parent-0.33.0) and renders its syntax tree using the existing Compose UI. Android and Compose do not supply a CommonMark/GFM parser; a parser maintained against the specification avoids a separate regular-expression dialect and does not require a WebView.

The direct dependencies are `org.commonmark:commonmark`, `commonmark-ext-autolink`, `commonmark-ext-gfm-strikethrough`, `commonmark-ext-gfm-tables` and `commonmark-ext-task-list-items`, all pinned to `0.33.0`. The autolink extension includes `org.nibor.autolink:autolink:0.12.0`. CommonMark's Android minimum is API 24; Ferry keeps API 26. These libraries perform local parsing, without networking, image loading or an HTML execution surface.

The native renderer controls actionable HTTP(S) destinations and preserves Ferry's existing preview admission. The original message remains the source for editing, copying, forwarding, literal search and compact quotes. The shared display contract and limits belong to the feature documentation, not to these libraries' HTML renderers.

## License distribution

The complete notices are included in the APK as raw resources:

- commonmark-java and its extensions: BSD 2-Clause, [commonmark_java_license.txt](app/src/main/res/raw/commonmark_java_license.txt).
- autolink-java: MIT, [autolink_java_license.txt](app/src/main/res/raw/autolink_java_license.txt).

No third-party parser source is copied into Ferry; Gradle resolves the pinned Maven artifacts.
