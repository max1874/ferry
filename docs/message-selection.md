# Selected message actions

> English | [简体中文](message-selection.zh-Hans.md)

**Requested (Xalalau, 2026-12-07)**: Select messages exposes the actions already offered by message context menus, including on phones. Selecting a message is an explicit choice, independent of its sender. This adds no server permissions and does not change the established Delete contract.

## Behavior

Copy and Forward are available when every selected item is text. They use original text, including Markdown source, in conversation order; neither silently skips selected files. Copy separates messages with a blank line. Forward shows the chosen destination and sends separate messages in that order. The current composer draft and original messages stay unchanged.

A Forward dialog freezes text and edit versions. A source edit or deletion requires review before the remaining messages can be sent. A confirmed original is removed from selection and never replayed by continuing the same attempt. Stop finishes the current message without starting another. A rejected message stops the batch; a response that cannot establish whether the write arrived blocks resending. An Agent receipt check is read-only and never sends the next message. Sending the remainder requires another explicit action. Agent forwarding keeps its existing destination checks and disclosure.

Favorites applies to texts and files. A mixed selection adds missing stars; an entirely starred selection offers removal with confirmation. Completed changes keep the selection so another action can use it. An interrupted or incomplete attempt retains its original direction and identifies the remaining messages; retry excludes confirmed changes. An unknown response may mean the change has already been applied. Only an explicit retry may reconcile current versions and repeat the same idempotent SET for unconfirmed IDs; it never inverts the original direction. A changed selection requires a new decision.

Tags applies to texts and files and exposes all, some or none of the selection carrying a tag. Each tag offers separate Apply and Remove actions, so polling or a failed write cannot reverse a retry's intention. Applying a mixed tag fills the gaps; removing it affects only the selected messages and preserves other tags. Each server request respects the 200-message limit. Web offers one atomic tag operation for up to 200 selected messages; native clients can process larger selections in bounded requests. Selection stays available after tagging.

Edit opens the existing editor only for exactly one selected text message, preserving explicit Save, conflict review and edit history. Delete retains its existing count-specific confirmation, Stop and retry behavior.

The action controls are reachable by touch without long-pressing a selected message. On the Web, a compact button opens a keyboard-accessible, viewport-bounded popup; the count, Cancel and Delete remain visible at 320 px. A tag submenu returns to the same actions with Back or Escape. Opening or closing actions must not move the timeline.

## Finite acceptance checklist

- [ ] With zero, one and several selected items, expose only eligible actions; include received messages whenever the existing context action permits them.
- [ ] Copy preserves literal source and conversation order even when items were selected in a different order. A selected file is never silently omitted.
- [ ] Forward keeps source and draft intact, sends separate ordered copies to the chosen destination, and never repeats confirmed messages after Stop or a recoverable failure.
- [ ] A changed/deleted source, lost session or ambiguous write cannot authorize another send. An Agent receipt check cannot POST the next item.
- [ ] Mixed favorites add missing stars; removal requires confirmation. After a partial removal, Retry continues removal only for the remaining IDs.
- [ ] Tags reports mixed state and changes exactly the selected IDs while preserving unrelated tags. A failed request remains visible and selection remains available.
- [ ] Edit is available for one text only; Delete keeps its existing confirmation and partial-failure semantics.
- [ ] Phone-sized Web layouts keep controls and menus inside the viewport, support tap and keyboard dismissal, and preserve the reading position. Native controls remain reachable with large text.

Browser tests exercise real packaged-server behavior and deliberately held or failed requests. Native unit tests cover selection eligibility and ordering. Passing these checks is not a claim of native-device or cross-device LAN acceptance.
