# Individual export image previews

> English | [简体中文](individual-export-previews.zh-Hans.md)

## Evidence and decision

**Observed (2026-12-10)**: [PR #36](https://github.com/max1874/ferry/pull/36) introduced the Web individual-download list with a preview only after a real pointer movement over a PNG/JPEG filename. The preview required a recognizable encoded header and a maximum edge of 4096 pixels. [PR #101](https://github.com/max1874/ferry/pull/101) subsequently preserved each file's image/file presentation in this list. It did not remove ordinary small PNG/JPEG previews.

The export manifest carried the original name and byte count but no MIME type. An image renamed without a PNG/JPEG extension, a WebP/HEIC photo, or a camera image with one edge above 4096 pixels could therefore have an Image glyph without a thumbnail, even while the timeline could preview it.

**Decided (Xalalau, 2026-12-10, revised)**: show eligible image thumbnails directly in the individual-download list, without hover or a separate **Preview** button. Identify raster images from stored MIME metadata, retaining the conservative extension fallback for older manifests. Reuse the timeline's shared image cache from [PR #102](https://github.com/max1874/ferry/pull/102); this feature depends on that cache integration. Clicking or pressing Enter on the named download still explicitly requests the original.

## Boundaries

- Stored `presentation: file` never becomes previewable, including after a settings change. A new `image` follows the 64 MiB ceiling; a legacy item without presentation keeps its 8 MiB ceiling. The server's original bytes, name and MIME type are unchanged.
- Manifest preparation collects metadata and the transcript first. Once the current page is mounted, its eligible rows automatically request shared cached thumbnails. On a local cache miss, the same loader fetches the server thumbnail and persists it under the timeline's validation, expiry and identity rules. Opening Export never downloads originals as an image-preview fallback.
- The shared loader is required. A missing capability, null result, invalid thumbnail or failed read displays **Preview unavailable** without removing the download item. Only an explicit original download uses the original endpoint. There is no older-server original-image preview path.
- Export uses the timeline's [format 2 cache and colour profile policy](image-preview-cache.md). Static JPEG thumbnails are limited to 384 KiB including any embedded ICC profile. Export checks both the encoded header and the decoded image against the same limits of 786,432 pixels (1024 × 768 in area) and 2048 px on the long edge. Unsupported, corrupt or over-budget source images remain downloadable.
- A page contains at most 25 attachment rows. Reads and decodes run one at a time, while every successful thumbnail stays rendered for the lifetime of its row. At four bytes per RGBA pixel, 25 maximum-area thumbnails occupy 75 MiB of pixel data. Moving the pointer or keyboard focus, or requesting another download, does not discard these images.
- Changing page, closing Export, hiding/locking the app or changing identity cancels queued and active work and releases all row-owned object URLs. Releasing display ownership leaves the shared persistent cache intact. Browser decode waits are cancellable and limited to 60 seconds; a stalled or late decoder cannot retain the serial lane or publish a retired image.
- Every queued, loading and displayed thumbnail is included in the cache's resident inventory, even after its persistent entry is evicted. Authoritative deletion or expiry invalidates only that message's row, cancels its pending work and releases its URL. Another row remains rendered. Offline deletion is reconciled by the shared cache before reuse when the client reconnects.
- The additive manifest MIME field is optional. Existing Web, Android, iOS and CLI export parsers continue reading the fields they know; original download URLs, ZIP/folder exports and transcript content do not change.

## Other platforms

**Observed (2026-12-10)**: Android's Export dialog and iOS's Archive Export screen offer complete ZIP and resumable folder exports. Their “one file at a time” option is an incremental folder writer, not the Web list of individual download buttons. Neither screen contains a historical thumbnail list to restore. This change fixes the Web list, including mobile browsers, and preserves both native export formats. Native source review is not real-device export acceptance.

## Finite acceptance

1. Prepare a list containing renamed PNG, wide PNG, WebP and HEIC images. Current-page thumbnails appear without hover, touch or keyboard activation, with no Preview button or original GET.
2. A cold cache fetches server thumbnails; closing/reopening the list reuses them. Timeline and Export share the same persistent entries.
3. Keep every loaded row visible across pointer/focus changes. Paging cancels old work, releases old URLs and loads only the new page.
4. Download the HEIC entry and compare its exact original bytes, not the JPEG thumbnail.
5. Keep a policy-classified file unavailable to preview, preserve the legacy byte ceiling, and reject invalid or oversized thumbnail data.
6. Close or change page during a delayed read or decode; queued old-page reads never start and stale results never reappear.
7. Evict persistent entries while two export thumbnails remain rendered, delete the second image and reconcile. Only the deleted row loses its thumbnail, proving the resident inventory includes more than the first row.
8. A missing loader, null result, failure or thumbnail 404 never reads the original; its download row remains available.
9. Retain original ZIP, folder receipts, manifest revision checks, paging, cancellation and explicit original-download behavior.
