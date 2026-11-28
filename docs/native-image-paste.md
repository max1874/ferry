# Image paste in the iOS and Android apps

> English | [简体中文](native-image-paste.zh-Hans.md)

> **Version boundary:** v1.0.5 already supported deliberate image paste into a single attachment slot. The tests below are the original implementation record. In the current source, Paste prepares a file, not a timeline message. iOS can append a pasted image to its queue; Android accepts one image snapshot only when the queue is empty. Only Send publishes it. Android limits pasted images to 16 MiB; the iOS source sets a 64 MiB paste limit (source review only). For larger images, attach the file instead, up to 512 MiB per file.

## Problem

- **Observed (Max, 2026-10-11, FerryDrop build 4)**: a screenshot copied on the iPhone could not be pasted into the FerryDrop message field. Image paste existed only in the Web app (2026-09-01, `web-attachment-picker.md`), whose scope excluded the native apps; that was the boundary of one task, not a product decision.
- **Decided (Max, 2026-10-11)**: pasting an image is basic behaviour; iOS, Android and the Web must all support it.
- Original acceptance criterion (with a previewable test image): with only an image on the system clipboard, the system Paste command in the message field turns it into the composer's single attachment, sending it produces an image message that every client previews, and pasted text still pastes as text.

## Why the old fields could not do it

- iOS: SwiftUI `TextField` is bound to a `String`. With only an image on the pasteboard, Paste inserted nothing (reproduced on build 4 in the Simulator, 2026-10-11).
- Android: Compose `contentReceiver` only works on the `TextFieldState` text field; the value-based `OutlinedTextField` cannot receive non-text content.
- iOS uploads always said `Content-Type: application/octet-stream`. The server uses the part's normalized media type. The old generic type made a photo appear as a file card. Picked documents now use the filename extension’s MIME type when known; `image/*` is necessary but not sufficient for preview. Today all three clients cap inline image previews at 8 MiB; saving the original is independent of preview.

## Mechanism

- iOS: the message field is a `UITextView` (`MessageInput.swift`). `paste(_:)` takes the first image off the pasteboard; PNG, JPEG, GIF and WebP keep their bytes, anything else (HEIC, TIFF) is re-encoded as PNG when it has alpha and JPEG otherwise. The bytes live in the selection (`SelectedFile.Contents.pasted`) because no file owns them. `canPerformAction` checks `hasImages` to offer Paste; the app reads the image bytes inside `paste(_:)`, not on a timer. The 64 MiB check is on the resulting encoded data, not a limit on peak memory while decoding or re-encoding.
- Android: `86ded73` used a `TextFieldState` field with `contentReceiver`. Current `MessageInput.kt` hosts a native `EditText` (`PasteEditor`) in Compose. Its Paste and clipboard receive-content handlers prefer the first `content://` image URI over accompanying text. `FerryViewModel.pasteContent` calls `ContentStore.snapshot` during preparation, while the grant is available. It checks the reported size, counts the actual bytes, and retains them in `SelectedContent` rather than reopening the clipboard URI on Send. The editor is disabled while files are queued.
- Both implementations originally reused the single 64 MiB attachment slot. Both now send through the ordinary file queue; Paste does not publish or consume the existing text draft.

## Pitfalls met during verification

- Xcode 27 Device Hub copies the Mac clipboard into the Simulator when its Paste menu is used, replacing whatever was put there with `simctl`. The image has to be placed on the Simulator pasteboard immediately before Paste is pressed.
- The Android emulator's Chrome did not open its long-press menu for injected touches, and the system share sheet had no Copy action, so the Android check put a `content://` image on the clipboard from a throwaway helper app with its own ContentProvider, the way a screenshot tool does.

## Original acceptance record (`86ded73`, October 11–12, 2026)

- iOS Simulator, iOS 26.5, local Server: with only `public.png` on the pasteboard, Paste produced the `image.png 438 KB` attachment; Send stored `file|image.png|image/png|438423` (the seed's exact size) and the timeline previewed it, as did the Web app. Build 4 under the same steps produced nothing. Six pasted lines grew the field to five lines and then scrolled.
- Android emulator (API 37): Paste on an image clip produced `Screenshot_20261011.png 428.1 KB`; the clipboard was then replaced with text, and Send still stored `image/png`, 438423 bytes, previewed in the timeline. Pasting text and sending it stored the text and emptied the field.
- After the review fixes (2026-10-12) both apps were rebuilt and the image paste → send path repeated: iOS stored message 2 and Android message 3, each `image/png`, 438423 bytes. In that iOS build the field was disabled until Remove or Send. In current iOS source, a nonempty queue alone does not disable the editor.
- Not verified here: whether iOS Safari offers Paste in the Web app's `<textarea>` when the pasteboard holds only an image. The simulator results above do not answer that question.
