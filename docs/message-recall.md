# Message recall

> English | [简体中文](message-recall.zh-Hans.md)

> **v1.0.5:** the trash icon under a message asks for confirmation before recalling that one item. The contract and interface design below describe that release.
>
> **Current source:** Web, iOS and Android offer single-message recall and **Select messages** for confirmed, per-item deletion. The native apps operate on Default; named timelines and their clear/remove controls are on Web. On Web, **Delete** opens a Ferry dialog with **Cancel** focused. Press Escape to keep the message. The Web category filter is read-only: return to **All messages** to select items for deletion or to clear history. **Clear history** requires `Delete all` and applies to the entire selected timeline, not just the loaded pages. It is not **Remove timeline**, which requires `Delete timeline`. If the server reports `timeline_cleanup_incomplete`, recall intents have been recorded, but cleanup has not finished for every item. See the [user guide](user-guide.md) before clearing a timeline.

## Contract and acceptance — 2026-11-01

Max requested recall of sent content. Decided by Max: any connected device in the trusted space can recall any text, image or file without a time limit, including messages from other devices and legacy messages. Device names and original sender identities do not restrict recall; no new account or ownership system is introduced.

The essential readings are the recipient's timeline and the original file download: a recipient first receives the content, then loses it after recall, and new authorized requests to the old file URL and new requests using its single-file ticket return 404. After a recipient reconnects or the server restarts, the content remains absent. Normal sending, text copy, image preview and byte-preserving downloads still work.

Finite acceptance:

1. Send text and a file; a second identity receives them and downloads the original bytes.
2. Cancel recall; the content stays. Confirm recall; it disappears on the sender and recipient.
3. Recall an older message after later messages were read, and catch up more than one page of recalls after reconnecting.
4. Another connected device can recall it, including legacy content; a revoked identity cannot recall through an already authenticated request. Retries from any connected device are idempotent.
5. A late poll, send response or image fetch does not restore recalled content. Clear its image cache and dismiss an open preview when the row disappears.
6. Restart with the same storage; content stays absent and interrupted file deletion is completed. Report actual client/runtime coverage separately from builds and CI.

Recall removes the live message and unlinks its server attachment; it is not secure erasure of the underlying storage. It cannot retrieve copied text, saved or in-flight downloads, exports, inputs already received by a connector or earlier backups. In current Web, if someone has already changed the text in an open editor, recall can leave their unsent edit available locally to copy or discard; it does not republish it. Restoring a pre-recall backup restores the history and files in that snapshot.

In v1.0.5 the completion ledger retains the message ID and retraction sequence, not a copy of the body or file metadata. A durable intent precedes unlink; only then does a transaction remove the message and publish its completion sequence. On unlink failure that release kept the row available for retry. In current source the intent also records the timeline ID and immediately excludes the item from new live-history and file reads. Already displayed rows can remain until a completion is published. Retry or store startup resumes pending cleanup; if the underlying error persists, cleanup can still fail.

**Decided (Victor, 2026-11-28)**, current source: an expiring message and a timeline’s **Auto-cleanup** end in this same recall. A server sweeper runs at startup and then about every ten seconds. It records recall intents for live messages whose expiry has passed or that reached their timeline’s auto-cleanup age, and completes them through the existing path: the same retraction stream, file unlink and removal of stars and tags. It has no device requester and no HTTP route. Rounding never deletes early; a due message can stay for about ten more seconds, or longer when cleanup fails and is retried on a later round. Clients do not hide an expired message themselves; they wait for the recall. The limits above on what recall can retrieve apply unchanged.

## Synchronisation and upgrade boundary

Message sequences and retraction sequences are independent. Clients carry both cursors, apply recalls before appending a page, remember recalled IDs for the session and drain both paginated streams. A message cursor advances only from a fetched page, not a send response. Polling remains the existing foreground mechanism.

When upgrading from a version without recall, upgrade the server before the clients. Clients from the single-message recall release could still read and send against the preceding server, but recall returned an error. Clients predating recall ignore retraction fields and can retain already loaded content until reconnect/reload; they cannot provide live recall. The new Web client is served with the server. Native app updates require their separate authorised distribution.

**Coverage:** the release record reports real Android send, original-byte download and cross-device recall for v1.0.4 (APK 1.0.0, build 2). For v1.0.5 the replacement APK (1.0.1, build 3) was installed and launched, but the phone could not reach its server. The new rows were exercised on Web and iOS Simulator; physical-iPhone recall remained deferred. These are [observations for those releases](release-process.md), not a three-platform hardware journey or acceptance of the current source.

## Scoped interface design (v1.0.5)

Only timeline rows and recall confirmation change. Their job is to copy/open received content and remove a mistaken send. Keep navigation, composer, typography, colours, spacing and successful send behaviour. Recall is a visible trash icon in the message action row under the content, next to Copy, on every connected device (layout and its 2026-11-01 decision in [DESIGN.md](../DESIGN.md)). While pending, disable that action and label it Recalling…; failures retain the row and use the existing error area so the user can retry. Empty timelines use the existing empty state. Deleting a row does not scroll the user to the bottom.

iOS uses a native confirmation dialog with a destructive Recall and Cancel, following the Mail discard-draft analogy in Apple's [Action sheets](https://developer.apple.com/design/human-interface-guidelines/action-sheets#Best-practices): destructive choices use the destructive role and Cancel dismisses. The dialog states the all-device scope and saved-copy limit. The visible action avoids relying on a hidden context menu ([Context menus](https://developer.apple.com/design/human-interface-guidelines/context-menus#Best-practices), which requires a visible alternative to hidden context actions). Add no haptic; target sizes are in DESIGN.md. Android uses a Material confirmation dialog; v1.0.5 used the browser confirmation on Web. No new navigation structure is introduced.
