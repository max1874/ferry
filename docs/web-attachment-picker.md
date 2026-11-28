# Web attachment picker

> English | [简体中文](web-attachment-picker.zh-Hans.md)

> **Historical picker design:** v1.0.5 offered **Photos** and **Files** and staged one attachment at a time. The checks, CSP details and deployment results below refer to the single-attachment implementations of 2026-08-30 and 2026-09-01, not to current HEAD. In the current Web source, picking multiple photos or files, or dropping files into chat, adds them to a queue. In ordinary chat, a first drop is refused if there is a text draft; use **+** instead to keep the draft. Remove unwanted files before pressing **Send**. Each file becomes a separate message; pasting an image queues the first pasted image. The Photos `accept` hint does not guarantee a particular system picker.

## Scope card

- **REQUESTED — Max, 2026-08-30**: the Web `+` must not go straight to a file chooser; phone users need a clear, direct way to pick media from their photo library.
- **Done**: tapping `+` shows two entries, “Photos” and “Files”; Photos requests only images/videos, Files keeps any file; both reuse the existing attachment preview and send flow after selection; the menu closes on outside click and Escape.
- **Non-goals**: no camera launch, no multi-select, no Server API change, no change to the native iOS attachment entry.
- **Depth**: focused.
- **Budget**: three production files (`index.html`, `app.css`, `app.js`) and directly related tests; no dependency, persistence or protocol change.
- **Boundary proof**: a Web handler contract test plus a real mobile-viewport browser journey, proving separately that Photos and Files route to different inputs.

## Evidence and decision

- **Observed**: the original `+` was a label directly wrapping a file input with no `accept` attribute, so it only had generic file-chooser semantics.
- **Decided**: `+` first opens Ferry's own two-choice menu; Photos uses `accept="image/*,video/*"`, Files sets no `accept`.
- **Decided**: no `capture`; the user asked for a photo-library entry, which must not be forced into a camera entry.

## Ship checklist

1. `+` shows Photos / Files, with ARIA expanded state kept in sync.
2. Photos synchronously triggers the media input; Files synchronously triggers the generic input.
3. Either choice keeps only one current attachment and reuses the existing send and clear flow.
4. Outside click, Escape and entering the access state all close the menu.
5. Go tests, race, vet, JavaScript syntax, Docker build and `git diff --check` pass.
6. Both current HEAD and the test server deployment pass a real browser journey.
7. The 13-item adversarial self-review and one independent focused review are complete before push.

## Verification

- Full Go suite, race suite, vet, JavaScript syntax and `git diff --check` passed on the current worktree.
- Final current-worktree Docker image build passed as `sha256:ca7b08…` after the accessibility fix.
- Mobile browser journey at 390×844: Photos has `accept=image/*,video/*`; Files has no restriction; coordinate clicks produced counters `{photo: 1, file: 1}` with no cross-trigger; a real PNG selected through Photos rendered the attachment chip, sent successfully, then cleared both inputs; Escape and outside click closed the picker. Recording: `<browser-harness recordings>/ferry-web-attachment-picker-head3` (11 frames, repository-external).

## Adversarial self-review

Conclusion: **ship candidate after independent review and deployment proof**. Pass 1 found and fixed an ARIA menu-pattern mismatch and a stale-open-menu path in `showAccess(clearCredential=false)`; pass 2 found no new production finding.

1. Coupled state — `attachmentMenu.hidden`, `aria-expanded`, two input values and composer derived state have one mutator/helper or explicit change listeners; `rg -n 'selectedAttachment|clearAttachment|setAttachmentMenuOpen|photoInput|fileInput|attachmentMenu' internal/webui/assets/app.js` enumerated every reader/writer.
2. Failure paths — picker cancellation emits no change and preserves the prior selection; empty inputs yield `null`; send failure preserves the selected input through the existing catch path; current-head browser proved successful cleanup.
3. Unchanged code — the same `rg` found all former `fileInput` consumers at access reset, composer derivation, submit and remove; each now uses the shared attachment helper where required.
4. Contract surfaces — `git diff --stat` is limited to embedded Web HTML/CSS/JS, one Web test and this document; Server route, schema, database and environment are unchanged.
5. Original reproduction — current-head mobile browser no longer opens a picker directly from `+`; it visibly opens Photos / Files first (`menu.hidden=false`, focus `choose-photos`).
6. Current-HEAD journey — recording `ferry-web-attachment-picker-head3` read actual selected filename, post-send message title and normal final status, not HTTP status alone.
7. Mechanism discrimination — in one rendered page, overridden native input click methods observed Photos `{photo:1,file:0}` then Files `{photo:1,file:1}`; the unrestricted file input could not satisfy the Photos-only witness.
8. Regression scan — candidate regression was losing arbitrary-file send; Files retained empty `accept`, route counter incremented only `file`, and the existing full Go/race suite passed.
9. Scale/edge — zero selection remains normal text mode; a single selection is enforced by inputs without `multiple`; upload size and server isolation were not changed. Evidence: browser selected one photo with the other input at count zero.
10. Contract-level attacks — N/A: no network, persistence, authorization or cross-client contract changed.
11. Predicate producers — all producers of menu hidden/expanded and both file counts are enumerated by the item 1 grep; initial HTML state is hidden/false and every runtime menu transition uses `setAttachmentMenuOpen`.
12. Reversed findings — removing ARIA `menu/menuitem` retained normal button accessibility; moving close outside the credential-clear branch covers every `showAccess` caller listed by `rg -n 'showAccess\(' internal/webui/assets/app.js`.
13. Pass limit — author review does not self-certify; independent focused review and the test server current-deployment replay remain explicit checklist gates.

## Independent focused review

- Pass 1: **not ship**, one P2. Closing the choice group hid the focused choice and left `document.activeElement` on `body`, so keyboard and assistive-technology users could lose their place after cancelling the system picker.
- Resolution: each Photos / Files handler now restores focus to the visible `+` button before synchronously triggering its native input. Current-head browser replay observed `active=attach` after both branches while preserving `{photo:1,file:1}` routing.
- Pass 2: **SHIP**, no remaining P0/P1/P2. Independent recording: `<browser-harness recordings>/ferry-attachment-independent-rereview` (repository-external).

## Deployment

- Source commit `30372f0` was pushed to `origin/main`.
- The test server rebuilt and ran image `sha256:b83c6c…` at `http://192.168.1.20:42817`; Compose recreated the container/network without removing the named data volume, and the live timeline retained its historical text and file messages.
- Direct LAN checks returned `{"status":"ok"}` and served HTML containing the Photos button and `accept="image/*,video/*"` contract.
- Live 390×844 browser replay observed two inline SVG icons, Photos-only then Files-only routing `{photo:1,file:1}`, focus restored to `attach` after both choices, and no cross-trigger. Recording: `<browser-harness recordings>/ferry-web-attachment-picker-test-server` (6 frames, repository-external).
- Known verification boundary: mobile Chromium emulation proves Ferry's responsive UI, DOM contract and routing; the actual iOS system photo-library sheet still requires the user's physical-iPhone tap test.

## Clipboard image paste — 2026-09-01

- Requested: “输入框不支持直接粘贴图片？” (“the input box can't paste images directly?”). Done is image clipboard data becoming the existing single attachment chip and using the existing file-send path; ordinary pasted text remains text. Native apps, multi-image paste, and a new upload mechanism are excluded.
- Focused design: one nullable in-memory `pastedAttachment` joins the two existing picker inputs at `selectedAttachment`; every existing clear/success path clears it, and choosing a picker file replaces it. Only an actual `image/*` file prevents the browser's default paste.
- Frozen checks: native Cmd-V image shows `image.png`, disables text mode and enables Send; sending produces a file message and clears the chip; native Cmd-V text inserts exact text without a chip; existing Photos/Files replacement and remove behavior remain.
- Local final-tree Chromium used the real system clipboard and native Paste command: a PNG produced `{chip:true,name:image.png,textDisabled:true,sendDisabled:false}`, sent as a visible `image.png` file message, then plain text produced `{chip:false,text:"plain clipboard text"}`. Recording: `ferry-paste-image-local` (9 frames).
- Author adversarial pass: all attachment producers were enumerated; cancellation preserves the prior attachment, picker selection replaces paste, remove/success clear it, non-image paste returns before `preventDefault`, first image only matches Ferry's existing single-file contract, and Server limits/errors remain shared. No protocol/schema/auth change; no subagent per Max's standing decision.
- Shipped: source `36527dd`; full Go tests/vet, JS syntax, repository policy and diff checks passed. The test server runs image `sha256:5e5118848901e902216929c47ae974889988cc458235deda2adb9c51d27c5ef9` with retained `ferry_ferry-data:/data`; `/healthz` returned 200. Deployed Chromium accepted `deployed-paste.png` into the chip, enabled Send, and remove restored empty text mode without posting a test message. Recording: `ferry-paste-image-test-server` (5 frames).

## Grok-style attachment presentation — 2026-09-01

- Requested after screenshot feedback: inspect real Grok image/file attachment states and replace Ferry's full-width filename bar. Scope is Web attachment presentation and the narrow image-preview CSP source; upload/API/native clients are unchanged.
- Authenticated Grok observation, without sending: its image chip is 40×40 with a 34×34 object-cover preview, 9 px inner radius and hover remove control; its file chip is a content-width 40 px pill with a 20 px document icon, truncated name and 24 px remove button. Both sit above the input row and make the 752 px composer 112 px high. Recording: `grok-attachment-reference` (6 frames).
- Decision: Ferry uses the same geometry and type-specific presentation, with an always discoverable scaled remove control on touch. Object URLs are revoked whenever attachment identity changes; large images are not copied into base64.
- Root cause/contract: the first real render exposed CSP blocking `blob:` in `img-src`. The policy now permits `blob:` for images only while script/style/connect/object/base/frame/form directives remain byte-for-byte pinned by `TestStaticWebAndSecurityHeadersShareHandler`.
- Local final-tree journey: image `{chip:40×40,preview:34×34,natural:1794×364,composer:752×111}`; ordinary file `{chip:248.45×40,remove:24×24,composer:752×111}`; 390 px file view stayed inside composer x=64…382 with overflow 0. Record: `ferry-grok-attachment-style-local` (8 frames).
- Frozen closure: image and file selection, pasted image, remove, successful send cleanup, desktop/mobile geometry, CSP exact test, full repository gates, push and the test server replay. Author review only and no subagent per Max's standing decision.
- Shipped: source `c186afc`; the test server image `sha256:ae5f4d37183971f9a7fd93bc1c48d86d88e5c27a0d85a28ca5556b913aae416b` runs with retained `ferry_ferry-data:/data`, exact CSP and `/healthz` 200. Live image measured `40×40`/preview `34×34` and live file `248.45×40`/remove `24×24`; both made the 752 px composer 111 px high with overflow 0, then were removed without sending. Recording: `ferry-grok-attachment-style-test-server` (6 frames).

## Readable image preview correction — 2026-09-01

- Requested after real-use feedback: attachment work must be exercised visually; the 40×40 square must not turn a wide screenshot into an unreadable white speck.
- Root cause: the Grok-derived fixed square uses `object-fit: cover`, so extreme aspect ratios discard nearly all useful pixels. The same 1658×350 screenshot was pasted into authenticated Grok and the deployed Ferry before changing the rule.
- Decision: image previews preserve their full aspect ratio and fit within 220×96; the image chip sizes to the actual preview, while ordinary file chips and the upload/API path remain unchanged.
- Failure behavior: if a file claims an image media type but cannot render, the pending attachment falls back to the ordinary filename chip instead of collapsing into an empty image box; changing the attachment resets that fallback.
- Frozen journey: paste the reported screenshot, inspect preview geometry/content, remove it, paste again, send it, inspect the resulting timeline item, and repeat the pending state at 390×844 without overflow.

### Final-tree evidence and adversarial review

- Authenticated Grok reference: the exact reported PNG was uploaded and rendered in Grok's 40×40 attachment slot. Recording: `ferry-attachment-grok-reference` (3 frames).
- Original Ferry reproduction: the exact PNG rendered as a 34×34 square inside a 40×40 chip; the 752 px composer became 111 px high. Recording: `ferry-attachment-bug-repro` (3 frames).
- Current candidate: the 1730×382 browser-decoded image renders at 220×48.57, its chip is 228×56.57, the close control is visible, and the 752 px composer is 127.57 px high. At 390×844 the same chip stays within the 318 px composer with overflow 0. Delete restores empty text mode; a second paste sends successfully and produces the expected 50.5 KB timeline item. Recording: `ferry-readable-image-preview-final-subject` (8 frames).

1. Coupled state — `previewAttachment`, `previewURL` and `previewFailed` are all owned by `updateComposer`; `rg` found no other producer except the image error listener, which compares `currentSrc` with the current object URL so a stale error from a replaced image cannot poison the new preview.
2. Failure paths — a deliberately corrupt `.png` fell back to `file-chip` with its filename visible and Send enabled; remove then cleared it. Upload/send failures still retain the selected attachment through the unchanged catch path.
3. Unchanged consumers — `selectedAttachment`, access reset, successful submit, picker change and remove callers were reread; CSS does not alter their state transitions.
4. Contract surfaces — `git diff --stat` changes only embedded Web CSS/JS, its static test and this document; API, database, CSP, auth and native clients are unchanged.
5. Original reproduction — the same user-provided wide PNG was replayed before and after the change; the unreadable square became a full-aspect 220 px preview.
6. Current-HEAD journey — `ferry-readable-image-preview-final-subject` ran after the final stale-error guard and observed corrupt fallback, rendered geometry, delete, repaste, send completion and the actual timeline title/size/status.
7. Mechanism discrimination — the rendered width changed from fixed 34 to 220 while natural aspect `1730/382` matched rendered aspect `220/48.57`; a corrupt image took the non-image fallback instead of satisfying the preview check.
8. Regression scan — an ordinary `README.md` selection remained a 154.02×40 filename chip with a 24×24 remove control and overflow 0. Recording: `ferry-readable-image-file-regression-final` (4 frames).
9. Scale/edge — the reported extreme-wide screenshot and corrupt-image case were exercised; the 390 px viewport retained 77…305 chip bounds inside composer 64…382 with overflow 0.
10. Contract-level attacks — N/A: no external protocol, persistence, authorization or universal boundary changed.
11. Predicate producers — `rg -n 'previewAttachment|previewURL|previewFailed|fileChip|filePreview' internal/webui/assets/app.js` enumerates selection-change reset, error producer, rendering consumers and cleanup.
12. Reversed findings — enlarging the preview raised corrupt-image collapse as a new question; it now falls back to the existing ordinary-file presentation, and ordinary files were separately replayed.
13. Pass limit — author full pass only; no subagent per Max's standing decision. The test server deployment and live browser replay provide the required user-surface closure.

### Deployment closure

- Source `571df86` was pushed to `origin/main`; the test server runs retained-volume image `sha256:a484a4401d5e9404f0341df60f15d1f2ebf1162136f534d8c7923cba0922455f`, and `/healthz` returned `{"status":"ok"}`.
- On `http://192.168.1.20:42817`, the exact reported PNG again measured preview 220×48.57, chip 228×56.57, visible remove control and desktop overflow 0. Removing it restored text focus and disabled Send.
- At deployed 390×844, the chip stayed x=77…305 inside composer x=64…382 with overflow 0. Re-pasting and sending created one real 50.5 KB timeline item with the exact filename, cleared the pending chip and returned the normal privacy status. Recording: `ferry-readable-image-preview-test-server-final` (6 frames).

Status: shipped and visually exercised on the deployed test-server instance.

## Attachment composer radius correction — 2026-09-01

- Requested after final screenshot review: a taller attachment composer must not retain the text-only `999px` capsule radius and balloon into a large empty pill.
- Root cause: the preview size fix changed composer height from about 60 to 132 px, but the unconditional radius stayed at `999px`; overflow checks passed while the silhouette was still visually wrong.
- Decision: text-only composer remains a pill; any selected attachment derives a `has-attachment` class and uses a 32 px panel radius. Clearing or sending the attachment removes the class through the same `updateComposer` state derivation.
- Frozen journey: paste the reported screenshot on desktop and mobile, inspect radius and silhouette, remove it and prove the pill returns, then re-paste and send successfully on the deployed test-server.

### Local candidate evidence and adversarial review

- Original deployed reproduction with the reported PNG measured composer `752×132.19`, radius `999px`; recording `ferry-attachment-radius-bug-repro` (3 frames).
- Final local desktop measured the same height with radius `32px`; at 390×844 the panel was `318×132.19`, the preview stayed inside it and overflow was 0. The resulting screenshots were visually inspected, not accepted from geometry alone. Recording: `ferry-attachment-radius-local-final` (4 frames).
- Removing the attachment produced class `composer`, height 60 and radius `999px`; repasting used `32px`, sending succeeded, created the expected timeline item, then restored the 60 px pill and normal status. Recording: `ferry-attachment-radius-local-send` (4 frames).

1. Coupled state — `has-attachment` is derived only in `updateComposer` from `selectedAttachment`; no second attachment flag exists.
2. Failure paths — send failure retains the selected attachment and therefore the panel radius; remove/success/access reset clear selection and re-derive the pill.
3. Unchanged consumers — every `updateComposer` caller was enumerated; none bypasses selection derivation.
4. Contract surfaces — CSS class only; no API, storage, auth, CSP or native-client change.
5. Original reproduction — same reported PNG changed from a 999 px stadium silhouette to a 32 px panel.
6. Current-HEAD journey — desktop/mobile paste, visual screenshot, remove, repaste and send all ran after the final class/test edit.
7. Mechanism discrimination — attachment present yielded `has-attachment/32px`; the same page after clear yielded no class/999px.
8. Regression scan — text-only composer returned to exactly 60 px and its existing pill radius after both remove and send.
9. Scale/edge — 390 px viewport kept the 318 px panel inside x=64…382 with horizontal overflow 0.
10. Contract-level attacks — N/A: no boundary contract changed.
11. Predicate producers — `rg -n 'has-attachment|updateComposer\(' internal/webui/assets` found the sole class producer and every recomputation caller.
12. Reversed findings — preview size remained valid; the missed question was the parent silhouette, now checked independently from child bounds.
13. Pass limit — author full pass only; no subagent per Max's standing decision. Final test-server replay supplies user-surface closure.

### Deployment closure

- Source `040c300` was pushed to `origin/main`; the test server runs retained-volume image `sha256:0c5183aa08ff1f832231b47da74d031f3ca8b42a65041868cbf9f0c7ccb101ce`, and `/healthz` returned `{"status":"ok"}`.
- Deployed desktop and 390×844 screenshots were visually inspected with the exact reported PNG. Attachment state measured radius 32 px; mobile panel was `318×132.19` with overflow 0.
- Remove restored class `composer`, height 60, radius 999 px and text focus. Re-paste used 32 px, a real 64.2 KB message sent successfully, and completion restored the normal pill/status. Recording: `ferry-attachment-radius-test-server-final` (6 frames).

Status: shipped and visually exercised on the deployed test-server instance.
