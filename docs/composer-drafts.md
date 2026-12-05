# Persistent text drafts

> English | [简体中文](composer-drafts.zh-Hans.md)

**Decided (Xalalau, 2026-12-05)**: unsent composer text survives closing and reopening Ferry and leaving and returning to a timeline on Web, Android and iOS. This is local draft recovery, not a server message or synchronization between devices.

## Ownership and lifecycle

Each draft belongs to the server origin, authenticated device identity and timeline, including Default and Agent. Restoring it only fills the composer; it never sends a message, runs an Agent command or uploads anything. Whitespace and line breaks are retained. Ordinary view navigation and the local app lock keep the text. A new identity must never inherit another identity's draft, and an offline read or failed connection attempt must not erase it.

Saved text alone no longer requires a discard confirmation to switch timelines. Queued attachments, reply context, existing-message edits and uncertain Agent work keep their established navigation checks. These runtime objects are not serialized with the text. Permanently deleting a timeline still follows its existing draft/discard requirements.

A confirmed successful send clears only the draft version submitted by that send. Text typed afterwards stays intact, even if an older request completes late. Failed and uncertain sends keep the draft, and recovery never automatically repeats a request. Emptying the composer removes its saved text. An explicit confirmed replacement of the connection or confirmed revocation retires only that connection's known authenticated draft namespace; cancelling or failing a replacement preserves them.

## Local persistence boundary

Drafts remain on this browser or native installation and have no expiry while retained. The local password remains an interface gate, not content encryption. Draft recovery waits for the current identity and local access gate; it does not expose another connection's stored text. Clearing Ferry's local data removes the drafts too.

Persistence accepts up to 1 MiB of UTF-8 text, including text longer than the 64 KiB send limit so it can be shortened later. A size, storage or quota failure is visible and keeps the current text in memory; it must not silently truncate the draft or evict other drafts. The user must be able to retry or deliberately clear the unsaved text before leaving it behind.

## Acceptance

- Type text with whitespace and newlines, reopen the app/document, and recover the exact text in the same timeline.
- Keep distinct text in two ordinary timelines and Agent; switch among them and reopen without sending anything.
- Verify server and device identities remain isolated, including after a confirmed replacement or revocation.
- Preserve text after a failed or uncertain send; clear it after a confirmed success only when no newer draft has replaced it.
- Clear the input and reopen: no old draft returns. Lock/unlock and transient offline errors preserve it.
- Show storage/size failures without truncation, false persistence claims or automatic requests; retain the existing checks for attachments and other unsent work.
