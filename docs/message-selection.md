# Selected message actions

> English | [简体中文](message-selection.zh-Hans.md)

**Requested (Xalalau, 2026-12-07)**: Select messages exposes Copy, Forward, Favorites, Tags and Delete, including on phones. Edit stays in the individual message context menu. Selecting a message is an explicit choice, independent of its sender. This adds no server permissions and does not change the established Delete contract.

## Behavior

Copy is available when every selected item is text. It uses original text, including Markdown source, in conversation order, separated by a blank line; selected files are never silently skipped. Forward accepts text, files, photos and mixed selections. Its picker lists destination timelines without a message preview and sends separate copies in conversation order. File copies preserve names, media types and bytes, with independent message IDs and downloads that survive deletion of the source. The current composer draft and original messages stay unchanged.

File and mixed forwarding requires a server advertising `X-Ferry-Message-Forward: 1` on session/join. On that server, ordinary destinations use `POST /api/v1/timelines/{destination}/messages/forward` with `source_timeline_id`, `source_message_id` and `source_edit_sequence` (the captured text revision, or zero for a file). The server checks the live source and normal destination write/size limits before creating a copy. Clients retain the existing text-only route on older servers and do not offer file forwarding there. Selections containing a file omit Agent destinations; all-text forwarding to Agent retains its existing explicit disclosure and receipt flow.

A Forward dialog freezes source IDs, text/edit versions and file metadata. A source edit or deletion requires review before the remaining messages can be sent. A confirmed original is removed from selection and never replayed by continuing the same attempt. Stop finishes the current message without starting another. A rejected message stops the batch; a response that cannot establish whether the write arrived blocks resending. An Agent receipt check is read-only and never sends the next message. Sending the remainder requires another explicit action. Agent forwarding keeps its existing destination checks and disclosure.

Favorites applies to texts and files. A mixed selection adds missing stars; an entirely starred selection offers removal with confirmation. Completed changes keep the selection so another action can use it. A failed update stops the batch. An interrupted or incomplete attempt retains its original direction and identifies the remaining messages; retry excludes confirmed changes. An unknown response may mean the change has already been applied. Only an explicit retry may reconcile current versions and repeat the same idempotent SET for unconfirmed IDs; it never inverts the original direction. A changed selection requires a new decision.

Tags applies to texts and files and exposes all, some or none of the selection carrying a tag. Each tag offers separate Apply and Remove actions, so polling or a failed write cannot reverse a retry's intention. Applying a mixed tag fills the gaps; removing it affects only the selected messages and preserves other tags. Each server request respects the 200-message limit. Web offers one atomic tag operation for up to 200 selected messages; native clients can process larger selections in bounded requests. Selection stays available after tagging.

Edit is available from the individual message context menu outside selection mode, preserving the existing editor, explicit Save, conflict review and edit history. Delete has its own toolbar button beside the actions menu on Web, Android and iOS. It retains its existing count-specific confirmation, Stop and retry behavior. On Android and iOS, the toolbar button shows the count in Delete and Retry.

The action controls are reachable by touch without long-pressing a selected message. On the Web, a compact button opens a keyboard-accessible, viewport-bounded popup; the count, Cancel and Delete remain visible at 320 px. A tag submenu returns to the same actions with Back or Escape. Opening or closing actions must not move the timeline. Selection feedback uses a subtly contrasting surface and clear border above the composer in both themes, with its own reserved space so the message input stays visible.

## Result contexts

**Requested (Xalalau, 2026-12-12)**: Favorites, Search, tag filters and message-type filters support the same applicable message context actions and **Select messages** on Web, Android and iOS. Right-click, the native touch context gesture and the platform keyboard menu route open actions without entering selection. The header's **Select messages** action (inside **More options** on Web and Android) starts an empty selection in the current results. A message or represented file-group menu can start selection with that original or those members selected. Select messages appears before Delete; destructive actions remain last.

The current result list owns the action scope, including originals older than the loaded chat. A hidden chat row with the same ID is not a substitute. Results remain newest first; Copy and Forward use creation order, oldest first, regardless of tap order. A group contributes only its represented matching members, including collapsed members. Loading another page does not select new arrivals or add hidden siblings.

Selection stays in its initiating result view. Copy, Forward, Favorites, Tags and Delete reuse their existing eligibility, confirmation, receipts, Stop and retry rules. Removing a star in Favorites or the matched tag in a filter can remove a row from results and selection. A valid acknowledgement still counts as confirmed when its own row disappears. Empty result selections keep their controls and feedback until Cancel or a context change. Changing the query, refreshing/replacing a filter, changing timelines, leaving the view or retiring the session invalidates selection and pending decisions. A queued completion cannot authorize a write or paint feedback into a new selection.

Results offer Reply on individual messages. It explicitly opens the freshly resolved original and composer without sending or replacing unsent text. Whole-group Reply stays in the timeline: a filtered group cannot prove that it represents the entire original send, and the server resolves a group quote to that whole send. Web Edit likewise opens the original and existing editor; native clients retain their existing editor presentation. Go to message stays separate and unavailable during selection. These navigation actions are not implicit side effects of opening a menu or starting selection. Clear history, auto-cleanup and other whole-timeline controls remain outside result-selection menus.

Web reuses its message frame, action builder, context menu, file-group layout and selection actions. Each result list owns its original rows; the active result map admits actions and frozen row identities fence queued operations. One toolbar follows the active surface, and feedback has reserved space even when the composer is hidden. Native clients reuse their message/context components and selection services with an explicit result source and context identity. Preserve this ownership when adding another result view.

## Finite acceptance checklist

- [ ] With zero, one and several selected items, expose only eligible actions; include received messages whenever the existing context action permits them.
- [ ] Copy preserves literal source and conversation order even when items were selected in a different order. A selected file is never silently omitted.
- [ ] Forward keeps source and draft intact, sends separate ordered text/file/photo copies to the chosen destination, and never repeats confirmed messages after Stop or a recoverable failure. Copied files retain their metadata and bytes after deleting the originals.
- [ ] A changed/deleted source, lost session or ambiguous write cannot authorize another send. An Agent receipt check cannot POST the next item. File selections omit Agent destinations; older servers retain text forwarding without silently dropping files.
- [ ] Mixed favorites add missing stars; removal requires confirmation. After a partial removal, Retry continues removal only for the remaining IDs.
- [ ] Tags reports mixed state and changes exactly the selected IDs while preserving unrelated tags. A failed request remains visible and selection remains available.
- [ ] The selection menu omits Edit, while individual text editing remains available outside selection mode. Delete keeps its existing confirmation and partial-failure semantics.
- [ ] Phone-sized Web layouts keep controls and menus inside the viewport, support tap and keyboard dismissal, and preserve the reading position. Native controls remain reachable with large text.

- [ ] In Favorites, Search, tag and type results, open menus and select older originals absent from the loaded chat without navigating. Verify literal chronological Copy/Forward and unchanged drafts.
- [ ] Group selection includes only represented matches. Hidden same-ID chat copies and nonmatching siblings cannot become targets. Result groups omit whole-group Reply; individual Reply preserves the draft and quotes only its original.
- [ ] Unfavorite, tag removal and Delete prune results while retaining acknowledged counts, remaining-only retries and visible feedback.
- [ ] Query/filter/session changes retire decisions and selection; late completions cannot start another write or update a replacement selection.

Browser tests exercise real packaged-server behavior and deliberately held or failed requests. Native unit tests cover selection eligibility and ordering. Passing these checks is not a claim of native-device or cross-device LAN acceptance.
