# Editing posted text

> English | [简体中文](text-editing.zh-Hans.md)

Current source supports editing posted text on Web, Android and iOS. Any connected device can edit any text message, including one sent by another device. Original sender, creation time, identity and timeline position stay unchanged. A visible Edited marker identifies the change and its editor, named as senders are: the editor's shared name beside its connection name, resolved when the edit is read. An edit already on screen keeps the editor's name until that message is edited again or the timeline reloads. Files cannot be edited.

Edit opens a draft. Cancel discards it; Save is the only publishing action. Text must contain a non-whitespace character and fit within 64 KiB in UTF-8. Leaving the editing view, changing session or locking the app discards the active editor without submitting it.

Each save includes the exact version that was opened or explicitly reviewed. If another device changes the text first, the server returns a conflict instead of overwriting it. The editor preserves the draft, shows the latest posted text and requires **Use this version** (or the native review action) before another Save. Reviewing does not publish. An uncertain response is never retried automatically.

Clients poll edits independently from newly posted messages and deletions. They apply only newer versions, so a delayed successful response cannot replace a newer edit. Deleted messages do not reappear. Deletion while editing reports that the message was deleted and keeps the draft readable for copying, without replacing the unsent composer draft.

## Read and restore edit history

Open **Edit history** in the editor to read retained versions, newest first. Load more to reach earlier versions. Each entry identifies its editor and its time when known. Choosing a version places that text in the current draft; only **Save** publishes it, against the current reviewed message version. It does not rewind the live edit version or erase intervening history. Concurrent edits still require explicit review.

The server retains the original text when the first edit is saved, then each saved version. For messages edited before this upgrade, only the text still present at upgrade can be preserved as a baseline; earlier discarded versions and unknown edit times cannot be reconstructed. History is confined to the message's timeline and disappears with message deletion, expiry or timeline cleanup. Copies in backups remain outside deletion.

## Compatibility and acceptance

`GET /api/v1/messages/{id}/text-history` lists retained revisions newest first with an exclusive `before` cursor and `limit` (default 50, maximum 100). Named timelines have the same scoped endpoint. `X-Ferry-Text-History: 1` on join and session responses advertises support; earlier servers keep ordinary text editing usable. A failed history write rolls back the text edit and version too.


`after_edit=0` opts in to the modern feed. The presence of `next_edit_cursor` and `edited_messages` announces editing; older servers leave Edit unavailable. A save uses `PUT /api/v1/messages/{id}/text` with `text` and `expected_edit_sequence`. Legacy message projections retain their original fields.

Verify two clients editing the same row, Cancel without a request, a rejected stale version, explicit review followed by Save, independent edit pagination, deletion during editing and a late response after another edit or session change. Copy must use the current posted text. Edits should preserve the position of a reader browsing older messages, while a reader at the bottom continues following the latest content.

History acceptance: restore changes only the draft until Save, which compares the currently reviewed version. A failed or late history read cannot replace a newer draft or completed save. Wrong-timeline and pending-deletion reads are unavailable; physical deletion removes revisions. Upgrades preserve only known text, without inventing old versions or times.
