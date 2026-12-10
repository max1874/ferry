# Individual export image previews

> English | [简体中文](individual-export-previews.zh-Hans.md)

## Evidence and decision

**Observed (2026-12-10)**: [PR #36](https://github.com/max1874/ferry/pull/36) introduced the Web individual-download list with a preview only after a real pointer movement over a PNG/JPEG filename. The preview required a recognizable encoded header and a maximum edge of 4096 pixels. [PR #101](https://github.com/max1874/ferry/pull/101) subsequently preserved each file's image/file presentation in this list. It did not remove ordinary small PNG/JPEG previews.

The export manifest carried the original name and byte count but no MIME type. An image renamed without a PNG/JPEG extension, a WebP/HEIC photo, or a camera image with one edge above 4096 pixels could therefore have an Image glyph without a thumbnail, even while the timeline could preview it. Touch and keyboard users had no preview gesture: Enter and click deliberately downloaded the original.

**Decided (Xalalau, 2026-12-10)**: identify eligible raster images from their stored MIME type, retain a conservative extension fallback for old manifests, and use the existing image policy and 64-million-pixel limit. Keep real hover and add a separate **Preview** action for touch and keyboard. Preparing the list, laying it out, and moving focus do not request image bytes. Download and Enter on the named download still return the original.

## Boundaries

- Stored `presentation: file` never becomes previewable, including after a settings change. A new `image` follows the 64 MiB ceiling; a legacy item without presentation keeps its 8 MiB ceiling. The server's original bytes, name and MIME type are unchanged.
- PNG/JPEG dimensions are checked before decoding when their header is available; supported raster formats are checked again after browser decoding. A 5000-pixel-wide panorama can fit the pixel budget. Unsupported or corrupt data reports **Preview unavailable**, while its original remains downloadable.
- HEIC/HEIF use the existing server JPEG rendering on older servers. Other compatible-server reads remain bounded by the stored byte count. No generic fallback can make an SVG or another document into an image preview.
- An optional shared thumbnail loader lets the image-cache implementation supply its persistent JPEG preview. It accepts only a JPEG up to 384 KiB with an encoded maximum edge of 512 pixels. A loader failure, including a thumbnail 404, never triggers an automatic original read and never removes the export item. Only a missing loader or an explicit null result selects the older-server compatibility path.
- Only one export preview is decoded at a time. Leaving a hovered row, changing list page, closing Export, hiding/locking the app or changing identity cancels the request and releases the object URL. A preview selected explicitly remains until replaced, closed with Preview/Esc, or the list is left. Releasing that rendered image does not invalidate persistent thumbnail storage. An authoritative deletion can also invalidate the active or pending preview for that exact message; another message's invalidation leaves it alone.
- Browser decode waits are cancellable and limited to 60 seconds. A decoder left pending after source removal cannot retain the serial preview slot or publish a late image.
- The additive manifest MIME field is optional. Existing Web, Android, iOS and CLI export parsers continue reading the fields they know; original download URLs and transcript content do not change.

## Other platforms

**Observed (2026-12-10)**: Android's Export dialog and iOS's Archive Export screen offer complete ZIP and resumable folder exports. Their “one file at a time” option is an incremental folder writer, not the Web list of individual download buttons. Neither screen contains a historical thumbnail list to restore. This change fixes the Web list, including mobile browsers, and preserves both native export formats. Native source review is not real-device export acceptance.

## Finite acceptance

1. Prepare a list containing renamed PNG, wide PNG, WebP and HEIC images; preparation and passive focus fetch no image bytes.
2. Preview each through keyboard or touch without starting a download; moving to another preview releases the first image.
3. Download the HEIC entry and compare its exact original bytes, not the JPEG rendering.
4. Keep a policy-classified file unavailable to preview, preserve the legacy byte ceiling and reject an image over 64 million pixels.
5. Close the list during a delayed read; no late image or stale status may reappear.
6. Exercise the optional thumbnail loader: no original read on success, failure or thumbnail 404; the item remains available.
7. Retain original ZIP, folder receipts, manifest revision checks, paging, cancellation and original-download behavior.
