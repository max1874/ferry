# Image paste in the iOS and Android apps

> English | [简体中文](native-image-paste.zh-Hans.md)

## Problem

- **Observed (Max, 2026-10-11, FerryDrop build 4)**: a screenshot copied on the iPhone could not be pasted into the FerryDrop message field. Image paste existed only in the Web app (2026-09-01, `web-attachment-picker.md`), whose scope excluded the native apps; that was the boundary of one task, not a product decision.
- **Decided (Max, 2026-10-11)**: pasting an image is basic behaviour; iOS, Android and the Web must all support it.
- Done means: with only an image on the system clipboard, the system Paste command in the message field turns it into the composer's single attachment, sending it produces an image message that every client previews, and pasted text still pastes as text.
- **Decided (Max, 2026-12-08)**: a pasted photo larger than [Maximum image size](image-size.md) arrives as a file card with its original bytes, like any other photo.

## Why the old fields could not do it

- iOS: SwiftUI `TextField` is bound to a `String`. With only an image on the pasteboard, Paste inserted nothing (reproduced on build 4 in the Simulator, 2026-10-11).
- Android: Compose `contentReceiver` only works on the `TextFieldState` text field; the value-based `OutlinedTextField` cannot receive non-text content.
- iOS uploads always said `Content-Type: application/octet-stream`. The Server stores the part's Content-Type as the message's media type and every client previews only `image/*`, so even a picked photo from iOS arrived as a file card. Picked files now send the type of their filename extension.

## Current mechanism

- iOS uses a UITextView (MessageInput.swift). Only the user's explicit Paste command reads image content. It first asks an image item provider for a file representation and copies that file into owned private disk storage before the provider callback ends. PNG, JPEG, GIF, WebP, HEIC and HEIF keep their supplied bytes and MIME type (the Server renders HEIC and HEIF for browsers, as for Photos); if only that encoded data is offered, Ferry stages it to disk. Other formats, such as TIFF or an app's private type, are re-encoded as PNG when they have alpha and JPEG otherwise, so every client can preview the result. A UIImage-only source has no original encoded file to preserve, so the existing PNG/JPEG fallback encodes once.
- Android uses the TextFieldState OutlinedTextField with contentReceiver. The first image content URI goes to FerryViewModel.pasteContent, which immediately creates a diskSnapshot while the temporary read grant is valid. Clipboard replacement cannot invalidate the queued copy. Text delivered together with an image is dropped, as on Web. The previous 16 MiB in-memory clipboard ceiling no longer rejects an otherwise admissible image.
- A pasted image joins the existing ordered file queue. Paste never sends and does not erase the text draft. The ordinary Maximum file size governs admission; the separate [Maximum image size](image-size.md) classifies each confirmed new upload as a photo or an ordinary file, preserving bytes/name/MIME. Only photos above that threshold contribute to the aggregate completion notice. A partial retry does not count already confirmed originals again.
- Removing or discarding a queued file releases its private copy; cancellation retires pending provider callbacks and partial copies. Native transfers remain foreground-only. The iOS Photos menu requests the system's current representation; neither Photos nor a clipboard provider guarantees access to the original library asset, so Ferry preserves the representation it actually receives rather than claiming impossible original-byte identity.
- On iOS the **+** menu fills the same queue from **Photos** (several photos and videos) or **Files** (several files). See the [product core](product-core.md#product-principles) and [large-file boundaries](large-files.md).

## Copying images out

- **Decided (Max, 2026-12-26)**: a photo's menu starts with **Copy image** and a file group's menu with **Copy *n* images**, for the images among its shown members: at most 20, and 128 MiB together.
- Each image is its own clipboard item, the way the system's photo apps copy a selection. How many of them one paste takes is up to the receiving app; Ferry's own message field takes the first.
- PNG, JPEG and GIF keep their bytes, and WebP too on Android. HEIC and the rest, which few apps accept, become JPEG, or PNG on iPhone when they are transparent. On Android the converted copy is at most 4096 pixels on its longer side. HEIC cannot be converted before Android 9.
- All images are read before the single clipboard write. Leaving Ferry, locking, disconnecting or switching timelines stops the copy and leaves the clipboard as it was: a write that lands later could replace what another app has copied since. For the same reason a copy does not write when something else was copied while its images loaded, in Ferry or elsewhere; on Android it does not write while another window has focus either.
- On iPhone the pasteboard takes the bytes themselves. Android's clipboard holds `content://` addresses, so the copied images stay in `copied-images/` in the private cache and are served by a provider that only the pasting app may read from. They have to outlive Ferry's process and its lock, so they go when the next copy replaces them, or when this connection is removed.

The dated acceptance results below describe the original paste feature, not validation of these newer image-policy or disk-snapshot changes.

## Pitfalls met during verification

- **Observed (2026-12-26)**: Device Hub also sends what an app copies in the Simulator to the Mac clipboard, replacing what was there. Verify a copy with a build that writes to a named `UIPasteboard`.
- Xcode 27 Device Hub copies the Mac clipboard into the Simulator when its Paste menu is used, replacing whatever was put there with `simctl`. The image has to be placed on the Simulator pasteboard immediately before Paste is pressed.
- The Android emulator's Chrome did not open its long-press menu for injected touches, and the system share sheet had no Copy action, so the Android check put a `content://` image on the clipboard from a throwaway helper app with its own ContentProvider, the way a screenshot tool does.

## Acceptance (2026-10-11)

- iOS Simulator, iOS 26.5, local Server: with only `public.png` on the pasteboard, Paste produced the `image.png 438 KB` attachment; Send stored `file|image.png|image/png|438423` (the seed's exact size) and the timeline previewed it, as did the Web app. Build 4 under the same steps produced nothing. Six pasted lines grew the field to five lines and then scrolled.
- Android emulator (API 37): Paste on an image clip produced `Screenshot_20261011.png 428.1 KB`; the clipboard was then replaced with text, and Send still stored `image/png`, 438423 bytes, previewed in the timeline. Pasting text and sending it stored the text and emptied the field.
- After the review fixes (2026-10-12) both apps were rebuilt and the image paste → send path repeated: iOS stored message 2 and Android message 3, each `image/png`, 438423 bytes. On iOS the field reports itself disabled while an attachment is selected and becomes editable again after Remove or Send.
- Not verified here: whether iOS Safari offers Paste in the Web app's `<textarea>` when the pasteboard holds only an image. Max will check it on a phone.
