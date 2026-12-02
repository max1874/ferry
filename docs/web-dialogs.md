# Web confirmations and native pickers

> English | [简体中文](web-dialogs.zh-Hans.md)

## Current behavior

The existing single-message and selected-message actions open one Ferry confirmation dialog. Its title, explanation and confirmation button use **Delete** wording. It gives the action and its scope before anything is removed, including the selected count and the reminder that saved copies remain outside Ferry.

The dialog uses the browser's native modal behavior: the background is inert, keyboard focus starts on **Cancel**, and Escape cancels. Cancel and Escape send no request, keep the draft and selection, and return focus to the action that opened the dialog. The destructive button requires an explicit choice. Text wraps and the actions remain reachable on narrow screens; colors follow the existing light and dark palette.

Polling continues while the decision is open. The selected message IDs are captured before it opens and checked again at confirmation; a peer recall cannot silently change what the user authorized. Losing the device session, changing views, replacing the stored device token or leaving the page cancels the pending decision. Returning to the timeline requires a fresh confirmation. A second action never queues behind an existing prompt.

This changes the presentation of the two existing confirmations. Their Server routes and deletion semantics remain the same.

## Native dropdown foundation

A small CSS enhancement themes native single-choice `select` pickers in browsers that support `appearance: base-select`. It keeps native selection and keyboard behavior, with selected, hover and focus states and a bounded picker that can open above the control when space requires it. Other browsers, multiple selection and list boxes keep the system picker.

This upstream revision has no `select` controls yet. The styles prepare the later Settings row; actual Settings choices and their browser coverage belong to that change. There is no extra dropdown controller or artificial control in this change.

## Verification

`internal/webui/bulk-recall.test.cjs` exercises the shipped page with controlled API responses. It covers Cancel and Escape with focus and draft preservation, one explicit single-message deletion at a 320 px viewport, a batch whose targets change during the prompt, view and session invalidation, and the existing batch failure and retry behavior.

`scripts/web-chat.test.cjs` keeps the real-Server two-client recall journey and now chooses through the Ferry dialog. Run the browser checks serially with the repository's usual `FERRY_BROWSER_DRIVER`, `FERRY_CHROMIUM` and `FERRY_BIN` settings.
