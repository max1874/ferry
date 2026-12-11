# Editing posted text

> English | [简体中文](text-editing.zh-Hans.md)

Current source supports editing posted text on Web, Android and iOS. Any connected device can edit any text message, including one sent by another device. Original sender, creation time, identity and timeline position stay unchanged. A visible Edited marker identifies the change and its editor, named as senders are: the editor's shared name beside its connection name, resolved when the edit is read. An edit already on screen keeps the editor's name until that message is edited again or the timeline reloads. Files cannot be edited.

Edit opens a draft. Cancel discards it; Save is the only publishing action. Text must contain a non-whitespace character and fit within 64 KiB in UTF-8. Leaving the editing view, changing session or locking the app discards the active editor without submitting it.

Each save includes the exact version that was opened or explicitly reviewed. If another device changes the text first, the server returns a conflict instead of overwriting it. The editor preserves the draft, shows the latest posted text and requires **Use this version** (or the native review action) before another Save. Reviewing does not publish. An uncertain response is never retried automatically.

Clients poll edits independently from newly posted messages and deletions. They apply only newer versions, so a delayed successful response cannot replace a newer edit. Deleted messages do not reappear. Deletion while editing reports that the message was deleted and keeps the draft readable for copying, without replacing the unsent composer draft.

## Remove a preview

The editor lists the message's eligible website and YouTube cards below the text. Use a card's **×** to remove its preview, then **Save**. A preview-only change can be saved without changing the text. **Cancel** discards these removals. The original URL stays clickable.

Dismissal belongs to the shared message and its exact original URL token. Once saved, that token's card stays hidden on updated clients after reload and later text edits. An older client editing the text without the new field cannot clear the dismissal. Other URLs keep their cards. The server also rejects metadata requests for a dismissed URL. This does not delete a file attachment or its original bytes.

## Editor space

**Decided (Xalalau, 2026-12-05)**: give posted-text editing three times its previous visible-height allowance. Web keeps its native vertical resize handle and raises the ceiling from 50vh to 150vh. Android grows through up to 18 lines instead of six, inside the existing scrollable dialog. iOS adds an accessible height slider from 220 to 660 points. Enlarging the field changes only the local editing view; publishing still requires Save, and Cancel keeps the posted message.

**Decided (Xalalau, 2026-12-10)**: Web opens the posted-message editor at seven text rows, three more than its previous four, while keeping the same resize handle and 150vh maximum. **Assessed**: Android already grows with multiline text through 18 lines in a scrollable dialog, and iOS starts at 220 points with its 660-point height control. Retain those native defaults: forcing another three empty lines would reduce the space available to the keyboard and actions without giving either editor a new capability. This is a source-level usability assessment, not real-device acceptance.

Acceptance: the Web editor starts at seven rows; Save and Cancel stay reachable on a narrow viewport. Enlarge a multiline draft beyond the previous allowance and confirm resizing preserves both the draft and conflict review.

## Web editing shortcuts

**Decided (Xalalau, 2026-12-10)**: press **↑** in a completely empty composer to edit the most recent available text sent by this device in the current timeline. Files and other devices' messages are skipped. The lookup includes messages outside the mounted history window and focuses the editor without sending or changing the composer draft. An empty result reports that this device has no editable message in this timeline. The ordinary Edit action still works on any editable text.

A current server is read newest first, in bounded pages. An editing-capable older server uses independent forward pages; neither lookup advances the timeline's live cursors. Typing, moving focus, leaving the view, hiding or locking the app, or changing session invalidates an unfinished lookup. Only the selected original is mounted, so the lookup does not keep the rest of history in memory.

**Ctrl+Enter** (or **⌘+Enter**) in the editor uses the same Save action and version comparison as the button. **Esc** still cancels. Keyboard saving cannot bypass invalid/unchanged text, an in-flight save, or explicit conflict review. Composition and repeated keydown events do not start either shortcut. Closing an editor opened with ↑ returns focus to the composer; editors opened through a message action retain their existing focus return.

Acceptance: exercise an own message older than 50 peer messages in a named timeline, a newer own file, an empty-own timeline, whitespace in the composer, IME, held keys, typing while a lookup is pending, a duplicate save attempt and a concurrent edit requiring review. Confirm that Ctrl+Enter commits one version and Esc publishes none.

## Read and restore edit history

Open **Edit history** in the editor to read retained versions, newest first. Load more to reach earlier versions. Each entry identifies its editor and its time when known. Choosing a version places that text in the current draft; only **Save** publishes it, against the current reviewed message version. It does not rewind the live edit version or erase intervening history. Concurrent edits still require explicit review.

The server retains the original text when the first edit is saved, then each saved version. For messages edited before this upgrade, only the text still present at upgrade can be preserved as a baseline; earlier discarded versions and unknown edit times cannot be reconstructed. History is confined to the message's timeline and disappears with message deletion, expiry or timeline cleanup. Copies in backups remain outside deletion.

## Compatibility and acceptance

The optional `dismissed_previews` array on a text Save permanently adds exact original URL tokens. Omission or `[]` retains previous dismissals. A message retains up to 128 tokens, each at most 4096 UTF-8 bytes. `X-Ferry-Preview-Dismissal: 1` on join and session responses advertises support; earlier servers keep ordinary text editing usable. Save commits text, version and dismissals together; a stale or failed Save publishes none of them.

`GET /api/v1/messages/{id}/text-history` lists retained revisions newest first with an exclusive `before` cursor and `limit` (default 50, maximum 100). Named timelines have the same scoped endpoint. `X-Ferry-Text-History: 1` on join and session responses advertises support; earlier servers keep ordinary text editing usable. A failed history write rolls back the text edit and version too.

`after_edit=0` opts in to the modern feed. The presence of `next_edit_cursor` and `edited_messages` announces editing; older servers leave Edit unavailable. A save uses `PUT /api/v1/messages/{id}/text` with `text` and `expected_edit_sequence`. Legacy message projections retain their original fields.

Verify two clients editing the same row, Cancel without a request, a rejected stale version, explicit review followed by Save, independent edit pagination, deletion during editing and a late response after another edit or session change. Copy must use the current posted text. Edits should preserve the position of a reader browsing older messages, while a reader at the bottom continues following the latest content.

Preview removal acceptance: Cancel publishes nothing; preview-only Save synchronizes to peers and survives reload/restart and later text edits. Removing a card preserves its clickable source text and other distinct cards. Failed/stale edits cannot partially remove previews. Deletion removes the dismissal set.

History acceptance: restore changes only the draft until Save, which compares the currently reviewed version. A failed or late history read cannot replace a newer draft or completed save. Wrong-timeline and pending-deletion reads are unavailable; physical deletion removes revisions. Upgrades preserve only known text, without inventing old versions or times.
