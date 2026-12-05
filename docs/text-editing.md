# Editing posted text

> English | [简体中文](text-editing.zh-Hans.md)

Current source supports editing posted text on Web, Android and iOS. Any connected device can edit any text message, including one sent by another device. Original sender, creation time, identity and timeline position stay unchanged. A visible Edited marker identifies the change and its editor, named as senders are: the editor's shared name beside its connection name, resolved when the edit is read. An edit already on screen keeps the editor's name until that message is edited again or the timeline reloads. Files cannot be edited.

Edit opens a draft. Cancel discards it; Save is the only publishing action. Text must contain a non-whitespace character and fit within 64 KiB in UTF-8. Leaving the editing view, changing session or locking the app discards the active editor without submitting it.

Each save includes the exact version that was opened or explicitly reviewed. If another device changes the text first, the server returns a conflict instead of overwriting it. The editor preserves the draft, shows the latest posted text and requires **Use this version** (or the native review action) before another Save. Reviewing does not publish. An uncertain response is never retried automatically.

Clients poll edits independently from newly posted messages and deletions. They apply only newer versions, so a delayed successful response cannot replace a newer edit. Deleted messages do not reappear. Deletion while editing reports that the message was deleted and keeps the draft readable for copying, without replacing the unsent composer draft.

## Editor space

**Decided (Xalalau, 2026-12-05)**: give posted-text editing three times its previous visible-height allowance. Web keeps its native vertical resize handle and raises the ceiling from 50vh to 150vh. Android grows through up to 18 lines instead of six, inside the existing scrollable dialog. iOS adds an accessible height slider from 220 to 660 points. Enlarging the field changes only the local editing view; publishing still requires Save, and Cancel keeps the posted message.

Acceptance: enlarge a multiline draft beyond the previous allowance, reach Save and Cancel through the page/dialog scroll, and confirm resizing preserves both the draft and conflict review.

## Compatibility and acceptance

`after_edit=0` opts in to the modern feed. The presence of `next_edit_cursor` and `edited_messages` announces editing; older servers leave Edit unavailable. A save uses `PUT /api/v1/messages/{id}/text` with `text` and `expected_edit_sequence`. Legacy message projections retain their original fields.

Verify two clients editing the same row, Cancel without a request, a rejected stale version, explicit review followed by Save, independent edit pagination, deletion during editing and a late response after another edit or session change. Copy must use the current posted text. Edits should preserve the position of a reader browsing older messages, while a reader at the bottom continues following the latest content.
