# Message recall

> English | [简体中文](message-recall.zh-Hans.md)

**Current naming:** Web, Android and iOS use **Delete**, **Deleting…** and **Deleted** for this action. A partial or stopped batch offers **Retry**. Earlier releases and the dated design below use Recall; the deletion contract, API and upgrade boundary are unchanged.

## Contract and acceptance — 2026-11-01

Max requested recall of sent content. Decided by Max: any connected device in the trusted space can recall any text, image or file without a time limit, including messages from other devices and legacy messages. Device names and original sender identities do not restrict recall; no new account or ownership system is introduced.

The essential readings are the recipient's timeline and the original file download: a recipient first receives the content, then loses it after recall, and the old download URL and any issued download ticket return 404. After a recipient reconnects or the server restarts, the content remains absent. Normal sending, text copy, image preview and byte-preserving downloads still work.

Finite acceptance:

1. Send text and a file; a second identity receives them and downloads the original bytes.
2. Cancel recall; the content stays. Confirm recall; it disappears on the sender and recipient.
3. Recall an older message after later messages were read, and catch up more than one page of recalls after reconnecting.
4. Another connected device can recall it, including legacy content; a revoked identity cannot recall through an already authenticated request. Retries from any connected device are idempotent.
5. A late poll, send response or image fetch does not restore recalled content. Clear its image cache and dismiss an open preview when the row disappears.
6. Restart with the same storage; content stays absent and interrupted file deletion is completed. Report actual client/runtime coverage separately from builds and CI.

Recall cannot erase copies, completed or in-flight downloads, or backups. Only message IDs and completion sequences remain in the retraction ledger; message bodies and file metadata are deleted. A durable intent precedes unlink. Only after unlink succeeds does one transaction remove the message and assign its retraction sequence. Unlink failure leaves the message and retry control available and publishes no recall; retrying or reopening the store completes cleanup.

## Synchronisation and upgrade boundary

Message sequences and retraction sequences are independent. Clients carry both cursors, apply recalls before appending a page, remember recalled IDs for the session and drain both paginated streams. A message cursor advances only from a fetched page, not a send response. Polling remains the existing foreground mechanism.

Upgrade the server before the clients. New clients can still read/send against older servers, but recall returns an error. Older clients ignore the added retraction fields and can retain already loaded content until reconnect/reload; they cannot provide live recall. The new Web client is served with the server. Native app updates require their separate authorised distribution.

## Scoped interface design

Only timeline rows and recall confirmation change. Their job is to copy/open received content and remove a mistaken send. Keep navigation, composer, typography, colours, spacing and successful send behaviour. Recall is a visible trash icon in the message action row under the content, next to Copy, on every connected device. While pending, disable that action and label it Recalling…; failures retain the row and use the existing error area so the user can retry. Empty timelines use the existing empty state. Deleting a row does not scroll the user to the bottom.

iOS uses a native confirmation dialog with a destructive Recall and Cancel, following the Mail discard-draft analogy in Apple's [Action sheets](https://developer.apple.com/design/human-interface-guidelines/action-sheets#Best-practices): destructive choices use the destructive role and Cancel dismisses. The dialog states the all-device scope and saved-copy limit. The visible action avoids relying on a hidden context menu ([Context menus](https://developer.apple.com/design/human-interface-guidelines/context-menus#Best-practices), which requires a visible alternative to hidden context actions). Add no haptic. Icons are 18 pt/dp, 36 pt/dp apart on the phones (below Apple's 44 pt and Material's 48 dp, accepted for this row); on the Web the targets are 32 px for a mouse and 40 px for touch. Android uses a Material confirmation dialog; Web uses the browser confirmation. No new navigation structure is introduced.

## Recalling several messages (current source)

Requested with product core action 4; shipped in Ferry v1.0.6 (Web), Android 1.0.2 (4) and iOS FerryDrop 1.0.2.

**Result views (Xalalau, 2026-12-12).** Favorites, Search and tag/type filters reuse this deletion contract with a selection scoped to their current originals. The current entry points, shared action menu and context invalidation rules are defined in [Selected message actions](message-selection.md#result-contexts).

**Contract.** Selection is a client feature built on the same per-message `DELETE` as single-message deletion. There is no batch endpoint and no server or wire change, so it works with any server that supports message deletion and has the same upgrade boundary. One confirmation covers the batch; the client then deletes the confirmed items one at a time, with at most one request in flight.

**Entering and selecting.** Web has **Select messages** above the timeline, Android **Select** in the top bar, iOS **Select messages** (checklist icon) in the toolbar; each is offered when the timeline has messages and no single deletion is pending. While selecting, a tap or click anywhere on a row toggles it, also on an image or a file card. The row's own Copy, Delete, Save and preview controls are out of reach, and single-message deletion is unavailable. The checkbox sits in the line above the content. On this device's right-aligned rows it follows the time, at the outer edge. On other devices' rows the Web puts it before the source icon, while Android and iOS put it after the time. The line keeps the checkbox's height in both modes, and the action row keeps its place, hidden, while selecting, so entering or leaving selection does not move the bubbles. The Web shows the count, Cancel and Delete above the timeline, with the result beside them. Android replaces its top bar with Cancel, the count and Delete, and the composer with a summary of the same height. iOS puts Cancel and Delete (with the count) in the toolbar and the summary above the composer. Delete stays disabled at zero. Cancel leaves selection without changing anything, as do Escape on Web (outside the composer) and Back on Android. Arriving messages do not scroll the timeline while selecting.

**Confirmation.** One dialog per batch, in each platform's usual form (browser confirmation, Material dialog, iOS confirmation dialog with a destructive Delete). It states the actual count, that deletion applies to all devices, and that copies, downloads and backups outside Ferry remain. Cancel there keeps the selection. The confirmed scope is a set of message IDs, not row positions: a message that arrives later never joins it, and the selection cannot change while the batch runs.

**Results and retry.** A deleted item leaves the timeline and the selection. A failed item stays selected with its reason under its row. A summary counts the batch, for example `Deleted 2 of 3. 1 failed.`; all clients also count items never sent after Stop. A partial batch is never reported as complete. **Retry** then sends only what is still selected. Changing the selection starts a new scope and restores the **Delete** label. When every item succeeds in the ordinary timeline, selection ends. Result views retain their empty selection and confirmed feedback until Cancel or a context change. A confirmed retraction counts as deleted even when another device performed it; leaving the results because of an unstar or tag change alone is not a deletion.

**Interruptions.** All three clients offer **Stop** during a batch: the request already sent may have committed, so it is allowed to resolve, and no further request starts. On Web, Stop becomes a disabled **Stopping…** while that request settles. Failed and unsent items stay selected for Retry; successful deletions are never undone. Leaving the foreground also stops a native app's batch. An item that another device deletes meanwhile leaves the selection and is not requested. A revoked device ends the batch and returns to joining instead of offering a retry. A disconnect or a new session ends selection, and a late response from the old session cannot change the new one. On Web, opening Devices ends selection unless a batch is running.

**Accessibility.** Each row offers one selection control named `Select message from <sender>: <first 80 characters or file name>`, which reports whether it is selected. The native apps hide the row's own content and controls from assistive technologies while selecting and add a failure to that control's value or description. The Web uses native checkboxes (Space toggles) and status regions for the count and the result.

Finite acceptance:

1. Cancel before confirming, and Cancel in the dialog, send nothing.
2. Confirming N items sends N per-item requests, one at a time.
3. A failure keeps exactly that item selected with its reason, the summary reads as partial, and the retry sends only that item.
4. Another device's deletion or a new message during selection or a batch neither changes the confirmed scope nor moves a checkmark to another row.
5. Stop lets the sent request finish, starts no other, and retains failed and unsent items for Retry. A revoked device, a disconnect or a new session ends the batch, and no late response changes the new session.
6. Entering or leaving selection does not move the bubbles.
