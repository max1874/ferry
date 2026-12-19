# Maximum image size and per-message presentation

> English | [简体中文](image-size.zh-Hans.md)

## Product contract

**Maximum image size** is a server-wide setting under **Settings → Timeline & sending**, beside Maximum file size and Link previews. Its default is **16 MiB**. The slider offers **1–64 MiB in 1 MiB steps**; moving it changes the example, and only **Save** changes the server.

Each newly published image is classified separately using its actual stored byte count. An image at or below the limit is a photo; an image above it is an ordinary file. A mixed batch continues in order: two oversized photos become two file cards while smaller photos remain photos. Classification preserves the uploaded **bytes, filename and MIME type**. The server does not resize, recompress, mislabel, or reject a photo merely because it exceeds the image limit.

The independent **Maximum file size** still applies to uploads. An image beyond that limit cannot be stored. Raising the image setting does not raise the file limit, avatar limit, supported formats, or pixel/decode limits.

Only confirmed upload receipts contribute to the batch notice:

> 2 photos sent as files. Increase Maximum image size in Settings → Timeline & sending to keep photos as images.

One photo uses singular wording. Partial sends retain the confirmed count while the remaining queue is reviewed or retried; a confirmed original is never counted twice. An ambiguous upload response does not count as success. The notice appears when the send stops or finishes, not as a warning on every picker opening.

## API and authorization

Servers advertise **X-Ferry-Image-Limit: 1** in successful join and session response headers. The session JSON additionally carries **max_image_bytes**.

| Request | Body | Successful response |
| --- | --- | --- |
| GET /api/v1/settings/image-limit | None | 200 with max_image_bytes |
| PUT /api/v1/settings/image-limit | max_image_bytes and expected_max_image_bytes | 200 with the saved max_image_bytes |

Both values are integer byte counts from **1,048,576 through 67,108,864**, inclusive. The API accepts exact byte values within that range; clients must compare the exact value read, even though the slider writes whole MiB. Strings, fractions, nulls, missing/extra keys and oversized JSON are rejected. These settings require an authenticated joined device; integration tokens do not grant permission to change or read server settings.

A stale expected value returns **409 image_limit_changed**. The client reads the current value and asks for review before another explicit save. A lost response requires a fresh read; it must not silently replay a write. The setting persists across server restarts.

## Stored metadata and historical messages

Modern file metadata gains the optional field **presentation**:

| Value | Meaning on an updated client |
| --- | --- |
| image | This image was within the image limit when published; preview reads may accept up to 64 MiB. |
| file | Show as an ordinary file. Do not load an inline preview or include it in the image gallery. |
| Absent | Legacy message: preserve the existing 8 MiB preview policy. |

All messages still use kind=file for attachments. Newly stored image/* uploads explicitly receive either image or file; non-image files omit the field. The classification is committed with the message under the database writer, using the setting at publication and the bytes actually copied, including multipart uploads without Content-Length. AI-generated artifacts use the same classification without changing AI attachment admission or invocation limits.

The nullable schema migration leaves old rows untouched. Changing the setting never reinterprets the whole history. File downloads retain their original metadata and bytes regardless of presentation. Modern feeds, history, lookup and export projections preserve the field; the original closed legacy feed keeps its established JSON shape. The server refuses derived HEIC previews for messages marked file.

A fresh server-side copy that passes through normal file creation is a new publication and is classified using the then-current limit. Its bytes, filename and MIME stay intact; clients must not demand the source and copy have the same presentation.

Updated clients do not offer editing on servers without the capability; native Settings shows update guidance and retains legacy preview behavior. Older clients may ignore the new field and apply their earlier preview rules, so the per-message presentation contract requires updated clients.

## Preview resources

The 64 MiB ceiling admits larger compressed images; it does not promise every camera format or RAW file can be rendered.

- iOS and Android serialize image reading and decoding. They decode server thumbnails at the supplied resolution, up to 786,432 pixels (1024 × 768 in area) with a 2048 px long edge. The 32 MiB decoded-cache budget applies only to images without a rendered-row owner. Rendered rows keep their thumbnails until virtualization releases the row, expiry or recall. Explicitly expanded originals retain the existing 1600-pixel display downsampling and 64,000,000 source-pixel guard. A failed or unsupported decode leaves the original file available. Profile-photo validation keeps its separate bounds.
- On iOS a decoded standalone image fills the rounded bubble edge to edge. Its width in points follows the decoded pixel width, with a 120 pt minimum to keep small images easy to tap and a 260 pt maximum. The visible frame preserves the image ratio between 3:4 and 2:1 and crops more extreme shapes to the nearest limit. Tap to see the full composition. Group tiles, loading indicators and file cards keep their usual layout.
- Web serializes image reading and decoding. Rendered timeline rows own their decoded thumbnails until virtualization, expiry or recall; persistent cache eviction does not blank those rows. The gallery keeps a five-cell thumbnail window and reads only its explicitly selected original. Original reads retain the 64 MiB encoded-data and 64,000,000 source-pixel bounds. Available PNG/JPEG dimensions are checked before decode, and actual dimensions are checked afterwards. Thumbnail byte, dimension and disk budgets follow the [persistent-preview policy](image-preview-cache.md).
- Large neighboring gallery photos are not prefetched merely because another photo is selected. Images evicted from cache can be previewed again explicitly. Native preview requests check actual received bytes and the stored length, including chunked responses.

A higher limit can consume more download bandwidth, compressed-data memory, decoding time and temporary storage. Downsampling and bounded caches reduce retained display memory, but do not make a 64 MiB decode cost-free. Link-preview network consent and avatar processing remain separate.

## Native clipboard intake

Android copies an image content URI into an owned disk snapshot while its temporary read grant is available. iOS prefers the image provider's file representation and copies it inside the provider callback, before the system removes that temporary file. Queue removal, cancellation and session disposal release these copies. Neither path needs to hold a whole encoded photo until Send, and neither imposes the previous Android 16 MiB clipboard ceiling.

If an iOS pasteboard only provides encoded data, that data is preserved; larger data-only images are staged to disk instead of being rejected at the old 64 MiB pasted-data threshold. A provider that offers only a UIImage has no original encoded file to preserve, so the existing one-time PNG/JPEG encoding fallback remains. The image policy classifies the bytes actually uploaded. System Photos/item providers may choose their own representation; Ferry does not claim byte identity with an inaccessible original asset.

See [native image paste](native-image-paste.md) and [large-file transfers](large-files.md) for ownership and transfer boundaries.

## Verification checklist

1. Read the capability and exact setting; save at both bounds; reject malformed and stale values and integration-token access.
2. Upload a mixed batch with an image at the boundary, oversized photos and a non-image file; verify per-item receipts, unchanged bytes/MIME/names, and exactly the confirmed fallback count.
3. Change the setting during a stream and after publication; the first uses the publication-time value, and the second leaves history unchanged.
4. Reopen the store and verify persisted image/file/legacy values, ordinary downloads, and refusal of derived previews for file presentation.
5. Exercise clipboard snapshot ownership, partial send/retry notices, settings conflicts, bounded preview reads and old-server fallback.
6. Review native lifecycle, decoder and UI behavior in Xcode/Android tooling. Written tests or source review alone do not establish a native build or physical-device result.
