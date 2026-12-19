# Persistent image previews

> English | [简体中文](image-preview-cache.zh-Hans.md)

## Decision and boundaries

**Decided (Xalalau, 2026-12-10)**: Web, Android and iOS display lightweight server-generated thumbnails and keep them locally between launches. Only explicitly opening an image reads its full-size representation. Saving/exporting an original remains an explicit transfer of its unchanged bytes and name.

The [image-size policy](image-size.md) remains authoritative. A stored `presentation=file` never acquires a thumbnail or gallery admission. An admitted `image` uses the 64 MiB technical ceiling; an absent presentation retains the legacy 8 MiB rule. Changing Settings does not reclassify history. Avatars remain a separate published profile raster.

For this cache, two months means a fixed **60 days (5,184,000 seconds)** from generation, with no sliding renewal on reads. Expiration is a fallback, not recall synchronization. A physically disconnected device cannot learn a remote deletion until it reconnects; it must reconcile before exposing saved disk previews then.

## Ownership and deletion

A thumbnail belongs to the immutable original message ID. The same authenticated timeline routing protects original and thumbnail reads. The server writes preview metadata and the final cache filename behind a writer reservation that checks the live message and absence of recall intent. A decoder finishing after recall cannot republish the derivative. Manual deletion, message expiry, timeline cleanup and timeline deletion use the same durable recall path and unlink every owned derivative, including interrupted writes.

Clients reconcile the union of their entire retained disk inventory and displayed-image IDs with the authenticated global validation route, in batches of at most 256 IDs. The inventory spans inactive timelines: an opening newest-page cursor, which starts after old recalls, is insufficient, and a deleted timeline no longer supplies a feed. Missing originals, pending recalls and removed timelines all fail inventory validation. Only positive validation admits persisted entries into a new foreground session; failure leaves those entries unavailable until a later successful check.

Live recalls immediately purge persistent and decoded entries. Startup, foreground/reconnect and a bounded active-session refresh reconcile old entries; stale callbacks and writes are fenced by session generations and per-message invalidation. Manual unlock starts a fresh validation session even when the app never entered the background. Explicit connection retirement clears its cache. Scope is origin plus authenticated device (native storage hashes its origin/credential namespace); tokens are never saved as cache metadata or filenames.

## Resource budgets

| Resource | Bound and ownership |
| --- | --- |
| Server source | 64 MiB admitted input, at most 64 million pixels before decoding |
| Server generation | One source decode at a time, shared with full HEIC rendering |
| Thumbnail | First-frame JPEG on white, at most 786,432 pixels (1024 × 768 in area), 2048 px on the long edge and 384 KiB including the colour profile |
| Server derivative storage | 512 MiB and 4,096 entries, oldest generated derivatives evicted first |
| Client persistent storage | 128 MiB and 1,024 entries; expiry and budget eviction do not revoke displayed images |
| Native decoded cache | Existing 32 MiB budget for unowned entries; composed rows retain their own references until released |
| Web displayed previews | Each mounted figure owns its object URL; no count-based eviction of a still-mounted figure |
| Expanded viewer | Only the selected full image; the neighboring strip uses thumbnails |

The server preserves aspect ratio and never enlarges the source. An area limit keeps a tall screenshot legible (1206 × 2622 becomes 601 × 1307), while the long-edge limit bounds panoramas. To stay within 384 KiB, the encoder tries JPEG quality 72, then 60, 45 and 30 as needed. If none fits, the thumbnail is unavailable.

Thumbnails retain a readable RGB ICC profile from PNG, JPEG, WebP, HEIC or AVIF in one JPEG APP2 segment. The same rule applies to full HEIC renderings. This lets colour-managed viewers interpret Display P3 correctly. Gray and CMYK profiles would misdescribe the RGB output, so Ferry omits them, along with profiles too large for one segment (over 65,519 bytes).

Server thumbnail generation reads the original from disk only on a cache miss; ordinary hits open the existing derivative. Preview metadata is indexed by creation time. Expired derivatives are unavailable on reads, and the server's maintenance pass physically prunes them hourly and on startup. Successful generation enforces disk budgets. Interrupted partial files are removed during startup recovery. Clients prune on cache use and foreground maintenance; an inactive app cannot run cleanup while the OS has stopped it.

JPEG EXIF orientation is applied to the small result. HEIC and AVIF use bounded, orientation-aware decoders. PNG, JPEG, GIF, WebP, BMP and TIFF use registered Go decoders. Animated files use a still thumbnail; downloads preserve the original animation. Full viewers retain their existing format and animation support. An unsupported or invalid source retains a visible original-open/download action, without silently transferring the original as an automatic preview.

The additional pinned Go dependencies are `golang.org/x/image` (WebP and other raster decoders plus downsampling) and `github.com/gen2brain/gav1d` (AVIF). Both run in-process without requiring external imaging executables or CGO. The standard library and existing HEIC decoder cannot decode these additional common formats.

The Web timeline virtualizes individual image message articles, including members of a large photo batch, behind height-preserving spacers and an overscan window. Plain text and ordinary file cards keep their existing DOM behavior. A figure releases its object URL only after its article detaches; remounting uses the same figure and validated disk bytes, preserving manual preview intent. Focused editors, prepared replies, text selections and active media remain owned. Bulk selection exposes all loaded controls. Group metadata/actions and gallery order use logical message membership, so a spacer never means a deleted message. Native rows likewise retain bitmap leases on stable view containers.

Disk-budget eviction never withdraws deletion coverage from an image still displayed by a timeline, gallery or export. Two Web tabs reconcile unseen entries independently, and confirmed recall broadcasts to the same device namespace; a thumbnail decoder's 404 is not an original tombstone. Fixed expiry also releases continuously displayed previews without deleting a live message.

## Lifetime and compatibility

The HTTP thumbnail response stays `no-store`; clients own intentional persistence rather than relying on an opaque HTTP cache. Its remaining-lifetime header avoids requiring synchronized server/client clocks, and clients impose their own maximum age. No lookup extends the server's generation timestamp. Local clock reversal invalidates a record with an implausible creation time.

Web inventory reconciliation has a 15-second deadline covering local inventory, response headers and the complete validation body. Every thumbnail consumer, including gallery strip cells, has a 60-second read deadline. A cancelled reader releases its serial read slot without cancelling shared validation needed by other readers. Pausing or retiring the foreground session aborts shared validation and current reads; expired operations cannot publish late results. Changing the selected gallery image cancels and requeues unfinished strip reads behind the explicit original, while completed strip thumbnails and a selection unchanged by neighboring recall retain their resources.

Web decode waits also have a 60-second limit and listen to their owning request’s cancellation. Virtualizing a row, changing the selected image, dismissing an export preview or retiring the session releases its serial slot even if the browser never settles the old decode promise. Late decoder results are observed and cannot restore a retired object URL.

Persistent data is not encrypted by Ferry's local app lock. The lock gates UI and requests; platform application storage protections remain unchanged. User-requested downloads, copies and exports remain outside recall.

On the first startup after upgrading from Ferry 1.0.8 or earlier, the server drops old thumbnails and HEIC renderings once and regenerates them on demand. Originals stay intact. Web, iOS and Android use persistent cache format 2 and fetch thumbnails again as needed. Native apps prune format 1 files. Updated iOS and Android apps persist only responses marked `X-Ferry-Thumbnail-Format: 2`, so the smaller, unprofiled thumbnails from Ferry 1.0.8 remain available for the current session without surviving on disk. Web opens a separate database and requests deletion of the old one without waiting for older tabs to close.

The server still advertises `X-Ferry-Image-Previews: 1`. Servers without thumbnail support still allow explicit opening and downloading. The existing HEIC full-view rendering also shares the derivative expiry and disk budget.

| Client at server upgrade | What happens when it fetches a new thumbnail |
| --- | --- |
| FerryDrop for iOS 1.0.4 | Scales the long edge down to at most 512 px. Sharpness stays the same and the embedded profile restores the correct colours. |
| FerryDrop for Android 1.0.4 | Reads the colour profile but samples by powers of two to keep the long edge within 512 px. A 601 × 1307 thumbnail decodes to about 150 × 326 instead of the previous 235 × 512. Thumbnails look blurrier until the app is updated, so the Android update ships with this server. |
| Web tab opened before the upgrade | Rejects thumbnails wider or taller than 512 px and shows the file card until the tab is reloaded. |

## Finite acceptance checklist

1. Generate bounded previews for supported raster formats without altering originals; preserve stored and legacy image policy.
2. Reuse server derivatives and client disk bytes; opening the selected image alone reads its full bytes.
3. Retain thumbnails of mounted/composed messages beyond the old count budget; release display resources with their owning views.
4. Reconcile every cached timeline on restart/reconnect, including deletion during offline time and removal of the entire timeline.
5. Fence recall during decoding, response completion and disk-write completion; never resurrect deleted cache entries.
6. Expire server and client data without sliding renewal; enforce disk bounds independently of displayed ownership.
7. Preserve session isolation, named timeline routing, cancellation, original downloads and visible failure recovery.
8. Run server regression tests, browser storage/network/lifetime tests, and proportionate native tests/builds. Record missing native runtime evidence explicitly; source review is not a device test.

See the PR's **Validation** section for the exact commands and platform evidence associated with its final commit.
