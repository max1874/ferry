# Grok-inspired Web UI delivery

> English | [简体中文](grok-web-ui.zh-Hans.md)

> This is the 2026-08-31 delivery record. “Current HEAD”, browser measurements and deployment results below refer to the revision under review at each step, not to current Ferry source or a live server address. The exclusions below (including search, theme switching and message editing) applied to those experiments, not to today’s Web app. For the current sidebar, Settings and timeline controls, see the [user guide](user-guide.md).

## S0 — Scope card

- **REQUESTED (Max)**: `ui 有点丑，开一个浏览器 1:1 复制 grok 的 ui` (“the UI is a bit ugly; open a browser and copy Grok's UI 1:1”).
- **Completion criterion**: locally running Ferry Web adopts, on desktop and mobile browsers, the spatial structure, sizing rhythm, corner radii, light/dark palette and bottom-pinned input experience of Grok's current home page, while keeping Ferry's messages, files, devices and password features.
- **Non-goals**: no iOS/Android changes; no Server/API/auth semantics changes; no copying of Grok's trademark, name, copy or proprietary graphics; no new dependency, theme account system or new persistent state.
- **INFERRED (excluded)**: manual theme switching, sidebar, search, Imagine, model picker, sign-in/sign-up.
- **REPO_REQUIRED**: keep the Ferry icon and device icons; separate Photos/Files entries; observable error states; real desktop/mobile browser journeys; relevant Go/Web checks, diff check, adversarial self-review and complete-file review.
- **Depth**: full; this is a whole visual rebuild across the access page, empty timeline, existing messages, composer, attachment menu, device settings and responsive layout, with no external contract change.
- **Budget**: at most 3 production files, no more than 450 net added lines, 0 new persistent mechanisms; 1 process file of at most 180 lines.
- **Execution budget**: 45 minutes; at most 2 ineffective browser acceptance attempts; external actions limited to read-only inspection of the public Grok UI and the final `origin/main` push.
- **Boundary plan**: real local Ferry Server + browser-harness; desktop 1383×997 and mobile 390×844 each check the empty state, existing messages, attachment menu and devices dialog. API tests are supporting evidence only and cannot replace page acceptance.
- **Expansion triggers**: stop and report immediately if the work needs backend/API changes, a fourth production file, a new dependency, Grok proprietary assets, or goes over budget.

Scope confirmed by Max's `go` on 2026-08-31.

## S1 — Design decision

**Observed**: At the time, Grok's public Web page used a borderless full-viewport canvas, icon-only top-left brand, lightweight top-right actions, a large centered brand, a roughly 760 px pill composer, near-black dark mode, and a bottom-pinned mobile composer. Before the redesign Ferry used a bordered top bar, a card-like access panel, a narrow ChatGPT-style feed, and a permanently bottom-pinned composer.

Candidates:

1. **Selected — retain the DOM/API state machine and replace HTML presentation plus CSS**. Existing `hidden` state remains authoritative; the empty timeline moves the same composer to Grok's central position, while a populated timeline returns it to the bottom. No new state or dependency.
2. **Rejected — CSS-only with unchanged markup**. It cannot produce the same brand/composer hierarchy or accessible icon buttons without brittle generated content.
3. **Rejected — rebuild with a frontend framework**. It duplicates the working request/session/render state machine and exceeds the approved mechanism budget.

Counterexample: if an existing message arrives and the composer remains centered over the feed, the selected design is insufficient. Verification must observe the composer move from the empty-state center to the timeline bottom after a real send.

Governing gates: `go test ./...`, `go vet ./...`, `node --check internal/webui/assets/app.js`, `scripts/check-repo.sh`, `git diff --check`, and real browser desktop/mobile journeys.

## S2 — Frozen ship checklist

1. **REQUESTED** — desktop empty state matches the inspected Grok spatial system: icon-only corner brand, light controls, centered Ferry identity, wide pill composer; browser screenshot and computed rectangles.
2. **REQUESTED** — mobile empty and populated states remain usable at 390×844, with safe-area-aware top controls and bottom composer after the first message; real browser send journey and screenshots.
3. **DESIGN_NECESSARY** — text send, Photos/Files chooser entry points, visible sending/error status, file download card, device list, revoke and password settings retain their existing DOM/API contracts; Go asset tests, JS syntax and browser interactions.
4. **REPO_REQUIRED** — light/dark system themes, focus visibility, reduced motion, Ferry/device icons and responsive dialogs remain accessible; DOM inspection and browser screenshots in both color schemes.
5. **REPO_REQUIRED** — full changed-file review, author 1–13 self-review, repository gates and final-HEAD browser replay pass before default commit/push.

Frozen journeys:

- Desktop 1383×997, empty Server: page shows centered Ferry identity and composer; type `desktop journey`, submit; the message appears with sender metadata and composer is pinned at the bottom.
- Desktop populated Server: open attachment menu; both Photos and Files entries are visible; open Devices; current device and password setting are visible; close without mutation.
- Mobile 390×844: reload the populated timeline; top actions fit, message content does not clip horizontally, composer remains reachable above the bottom safe area.
- Dark mode: replay the populated mobile page with `prefers-color-scheme: dark`; background, composer, menu/dialog and text remain legible.

## Superseded anonymous-reference delivery

The initial homepage redesign and compatibility fallbacks landed in `f414632`, the composer-focus repair in `24bc4a9`, and the later anonymous chat-page redesign in `3b59eee`; their detailed evidence was compacted here after authenticated Grok evidence invalidated the page structure. The durable regressions remain enforced by `TestCSSKeepsCompatibilityFallbacks` and `TestComposerFocusStaysOnRoundedContainer`.

## Actual-chat redesign — S0 scope card

- **REQUESTED (Max)**: `你觉和 grok 不像呢` (“don't you think it doesn't look like Grok?”), followed by `go` to continue.
- **Completion criterion**: the populated page of the Ferry deployed on the test server presents, at first glance, the information hierarchy of Grok's actual chat page: right-side sent bubbles, an avatar-free content stream, subdued metadata, a narrow body column and a bottom-pinned composer; text, file, device and password features remain usable.
- **Non-goals**: no copying of Grok's trademark, copy or proprietary assets; no fake AI replies, model picker, search, conversation list or account features; no changes to Server/API, auth, iOS, Android or persisted data.
- **INFERRED (excluded)**: a full left conversation sidebar, hidden features of signed-in Grok, theme switching and message editing.
- **REPO_REQUIRED**: keep Ferry/device icons, Photos and Files entries, and observable errors; real desktop/mobile browser journeys; relevant tests, diff check, complete-file review and adversarial self-review.
- **Depth**: full; existing messages, file cards, empty state, composer, devices panel and responsive layout must be rebuilt as one page system, with no external contract change.
- **Budget**: at most 3 production files, no more than 350 net added lines, 0 new persistent mechanisms; reuse this process file, at most 220 lines total.
- **Execution budget**: 60 minutes; at most 2 ineffective browser acceptance attempts; external actions limited to comparison with Grok's anonymous UI, the `origin/main` push and the existing test-server Ferry container deployment.
- **Boundary plan**: on a real local Ferry Server, verify desktop empty/populated states, file cards, devices panel and 390×844 mobile layout, then re-verify at the real entry point after the test server deployment. Content behind the anonymous Grok login wall is not guessed at.
- **Expansion triggers**: stop immediately if the work needs API/data-model changes, a fourth production file, a new dependency, proprietary assets, or goes over budget.

Read-only evidence: Grok anonymous desktop and mobile chat state captured in `/private/tmp/grok-live-chat-result.png` and `/private/tmp/grok-live-chat-mobile.png`; recording `grok-actual-chat-study` (18 frames). The login wall blocked assistant-response inspection, so only directly observed user-bubble, content-card, typography, spacing and responsive behavior enter the design.

Scope confirmed by Max's `go` on 2026-08-31 after the card was displayed.

### Actual-chat redesign — S1 decision

**Observed old semantics**: `renderMessage` creates a 34 px device avatar, then sender/time above text or file; CSS lays every item out as a left-aligned two-column row. This is why the page still reads as a conventional messenger even after the homepage shell changed.

1. **Selected — reuse the current DOM/API state machine, change message markup classes and the presentation layer**. Every Ferry event remains a message from one of the user's devices, so its content becomes a right-aligned Grok-style user bubble with compact device/time provenance below it. Empty state, composer, attachment and settings keep their existing owners and IDs.
2. **Rejected — add a Grok-like sidebar and conversation history**. Ferry has one shared timeline, so a fake sidebar would add controls with no product meaning.
3. **Rejected — identify “my” messages by sender name/kind and render two sides**. The API intentionally snapshots name/kind but exposes no sender device ID; the heuristic can misclassify two identically named devices.

Counterexample: if the avatar column, bold sender heading or full-width left-aligned row remains after a real send, the selected design has not solved the reported mismatch. Governing gates remain Web asset tests, JS parse, `go test ./...`, `go vet ./...`, `scripts/check-repo.sh`, `git diff --check`, and real desktop/mobile browser journeys. Status: **Decided by the confirmed scope**; no new mechanism or external contract.

### Actual-chat redesign — S2 frozen checklist

1. **REQUESTED** — a real desktop send renders a right-aligned rounded message bubble, with no avatar column or bold sender header; browser DOM/style assertion and screenshot.
2. **REQUESTED** — file messages use the same compact bubble language while filename, size and download behavior remain; static contract plus real populated-page inspection.
3. **DESIGN_NECESSARY** — device kind/name/time remain visible as quiet provenance below each message, preventing the requested icon work from disappearing; DOM assertion for SVG plus metadata.
4. **REPO_REQUIRED** — empty state, composer focus, Photos/Files, device/password panel, light/dark and 390×844 layout remain usable; existing tests plus real browser journeys.
5. **REPO_REQUIRED** — full repository gates, author attack/self-review, complete-file fresh pass, final-HEAD the test server browser replay, then commit/push/deploy.

Frozen journeys: desktop populated timeline checks bubble geometry and metadata; a new text send moves through the real API into that shape; attachment menu and Devices dialog remain operable; 390×844 populated light/dark pages have no horizontal overflow and keep the composer reachable. Expected failure witness: restoring `.message { grid-template-columns: 34px ... }` or appending `.avatar` must fail the new asset regression.

### Actual-chat redesign — S3 build and journeys

- Replaced semantics: the old left avatar column plus bold sender heading became a right-aligned content bubble with device SVG/name/time provenance below it; no API, state field, dependency or persistent mechanism changed.
- Real local Server (`127.0.0.1:42831`): text `actual chat journey` rendered in a `{x:924.98,w:162.52,right:1087.5}` bubble, no `.avatar`, with Mac SVG metadata; composer remained `{w:760,bottom:959}` and horizontal overflow was 0.
- Real file input uploaded `ferry-ui-sample.txt`; rendered file title, `19 B`, `.message-body`, and retained the download button. Photos/Files menu, Devices dialog, current device and `No password is required.` were observed.
- 390×844 light/dark: bubble ended at x=374, composer `{x:8,w:374,bottom:815}`, overflow 0. A 360-character message wrapped to 307.88 px without overflow; focused textarea outline was `none`, rounded composer remained 26 px.
- Kill probe: stopping the real Server changed connection to `Offline`, status to visible `Failed to fetch`, and the indicator to neutral `rgb(112,112,112)`; restarting recovered `Local` and cleared the error. Recordings: `ferry-actual-chat-local` (21), `ferry-actual-chat-final-local` (10), `ferry-actual-chat-edge` (7).

Builder seven-pattern record:

1. Two judges — Web asset tests and rendered Chromium both rejected the avatar-column shape and observed bubble/device provenance.
2. Extremes — zero messages, text/file messages, 360 characters, desktop and 390 px mobile all rendered; overflow stayed 0.
3. Equivalent spellings — N/A: no parser, normalization or protocol changed.
4. Defaults — light/dark system defaults both rendered; no new stored theme or omitted-field behavior.
5. Side doors — empty/populated timeline, file input, attachment menu, Devices/password panel and Offline/recovery were walked.
6. Policy gate — `TestMessagesUseCompactUserBubbles` rejects restored avatar/grid layout; `TestStatusAndSettingsButtonsKeepTruthfulStyling` fossilizes the two self-found regressions.
7. No self-certification — real Go Server, real Chromium send/upload and actual DOM geometry are the acceptance witnesses; unit tests are supporting evidence.

### Actual-chat redesign — S4 author self-review

1. Coupled state — no state/timer/cache changed; `rg 'renderMessage|welcome\.hidden|composerShell\.hidden' internal/webui/assets/app.js` enumerated the existing producers, and only rendered DOM order/classes changed.
2. Failure paths — no I/O branch changed; real Server kill/recovery preserved visible Offline/error and returned to Local.
3. Unchanged consumers — complete `app.js` read; `loadMessages` is the only `renderMessage` caller, and every JS-owned HTML ID remains; JS parse and Go tests passed.
4. Contract surfaces — `git diff -- api internal/ferry ios android cmd` was empty; no API/schema/DB/env/client contract changed.
5. Original reproduction — current desktop screenshot has a right bubble and no avatar/bold sender row; the exact old grid string is absent and test-forbidden.
6. Current-HEAD journey — CSS repair was followed by a fresh real-Server desktop/mobile/dialog replay; final local evidence is listed in S3.
7. Mechanism discrimination — `.message-body` geometry plus `avatar:false` witnesses the selected layout; restoring the old grid/avatar strings fails the regression test.
8. Regression scan — fixed two found regressions: false-green Offline status and transparent Save button; browser measured neutral Offline and an opaque bordered secondary button.
9. Scale/edge — zero state and a 360-character mobile message passed; file size limits and storage behavior are unchanged.
10. Contract attacks — the seven-pattern record above scopes parser/protocol attacks N/A and gives concrete UI probes for the rest.
11. Predicate producers — `rg connectionElement.textContent` enumerated Connect/Local/Offline/password producers; the indicator now inherits each status text color rather than asserting online.
12. Reversed findings — the old shared device/secondary selector question was replayed against both consumers; `.secondary` now restores raised background/border while `.device-button` remains minimal.
13. Pass limit — this is an author pre-filter, not an independent review; closure remains the finite S2 checklist plus complete-file fresh pass and deployed journey.

### Actual-chat redesign — S5/S6 review status

- **S5 author fresh pass** (not independent): complete final `index.html`, `app.css`, `app.js`, `web_test.go`, old implementation and this design were reread. Two requested-path regressions found in S4 were fixed and fossilized; the repaired full files and real journeys have no remaining author-known P0/P1. Repository gates passed: `go test ./...`, `go vet ./...`, JS parse, `scripts/check-repo.sh`, and `git diff --check`.
- **S6 N/A** — no API/protocol/schema/auth/data-integrity contract changed.
- Status before deployment: `local_candidate`; base `24bc4a9`; review provenance `author fresh pass`; semantic invalidations 0; candidate estimate: 3 production files, −1 net line, no new persistent mechanism.

### Actual-chat redesign — S7 deployed closure

- Subject `3b59eee` was pushed to `origin/main`, archived to the existing test-server deployment directory, built as `ferry:local` image `sha256:5394083373c3512b0b732c3e1884ee3831117630fe0860b3aa58f5b8e47e7200`, and restarted without removing the named data volume. `http://192.168.1.20:42817/` returned 200.
- Deployed desktop browser loaded 5 retained historical messages: all had right-aligned `.message-body`, 0 `.avatar`, and 5 device SVG provenance rows; the existing Android file rendered in a `{right:1087.5,w:491.63}` bubble, composer was `{w:760,bottom:959}`, connection `Local`, overflow 0.
- Deployed Devices showed 8 retained devices, `Current device: Mac browser`, and `No password is required.` Mobile 390×844 light/dark rendered the file bubble at `{x:66.13,w:307.88,right:374}`, composer `{x:8,w:374,bottom:815}`, overflow 0. Recording: `ferry-actual-chat-test-server` (10 frames).
- Checklist closure: S2 items 1–4 have final-subject browser evidence plus permanent asset tests; item 5 has full gates, author fresh-pass provenance, push and live deployment. No contract-class S6 gate applies. Journey script: deleted, transcript above.
- Final status: `shipped`; exact production subject `3b59eee`; review rounds 1 author fresh pass; semantic invalidations 0; landed production diff: 3 files, 56 lines added and 56 removed, no new persistent mechanism.

## Authenticated-reference correction

Max identified that anonymous/login-wall evidence was insufficient and completed the Grok login handoff. Recording `grok-authenticated-study` (21 frames) replaces the earlier visual assumptions: desktop sidebar/main are 257/1126 px; empty composer is `{x:444,y:413.5,w:752,h:60,radius:160}`; promo row is `{x:452,y:505.5,w:736,h:66,radius:16}`; chat content is 704 px; a user bubble is `{w:633.59,h:63,radius:24px 24px 8px}`; body background is `#050505`.

**S1 reopened — semantic invalidation 1.** The selected “no sidebar + two-row composer” design contradicts authenticated Grok and is removed. Replacement: a 257 px Ferry sidebar containing only real Ferry destinations (Timeline, Devices and current-server identity), a 704 px message column, the existing one-row 752×60 composer, and a meaningful empty-state server row. No fake search/history/model/AI functions.

**S2 replacement checks**: desktop at 1383×997 must measure sidebar 257, composer 752×60 and message column 704; existing messages retain device provenance and file download; mobile uses a compact rail without overflow; attachment, Devices/password, focus, Offline/recovery and light/dark checks remain. Production budget remains 3 files / ≤350 net lines / 0 persistent mechanisms; user authorization is the original 1:1 request plus the completed authenticated-browser handoff.

### Authenticated correction — S3/S4 evidence

- Real empty Server at 1383×997 measured sidebar/main `257/1126`, welcome y `321.5`, composer `{x:444,y:413.5,w:752,h:60}`, info row `{x:452,y:505.5,w:736,h:66}`, focus outline `none`, and overflow 0. Screenshot: `/private/tmp/ferry-authenticated-grok-empty-final.png`.
- Real populated Server measured message column `{x:468,w:704}`, right bubbles with device provenance and no avatar; Photos/Files and Devices/password side doors opened. Mobile 390×844 measured rail/main `56/334`, composer `{x:64,y:755,w:318,h:60}`, overflow 0.
- Forced light/dark produced readable white/`#050505` canvases. Kill probe changed Local to visible Offline/`Failed to fetch`; restarting recovered Local and cleared the error.
- Builder attack found viewport-state residue: mobile textarea height survived a desktop resize and made the composer 62 px. `resizeComposer` now runs on resize; the permanent test plus a mobile→desktop browser replay hold both states at 60 px.

Author adversarial review, pass 4 (author fresh pass, not independent):

1. Coupled state — new `sidebar.hidden` has only `showAccess/showApp` producers; the resize listener calls the existing idempotent height derivation; `rg` enumerated all producers.
2. Failure paths — no fetch branch changed; real kill/recovery exposed Offline/error and returned to Local.
3. Unchanged consumers — complete `index.html`, `app.css`, `app.js` and `web_test.go` reread; all JS-owned IDs and callers remain; JS parse and Go tests pass.
4. Contract surfaces — no API/schema/DB/env/client contract changed; presentation and static tests only.
5. Original reproduction — authenticated-reference rectangles now match exactly; the rectangular focus outline remains absent.
6. Current-HEAD journey — empty, populated, menu/dialog, light/dark and mobile→desktop resize were replayed after the final JS repair.
7. Mechanism discrimination — mobile first measured textarea 42/composer 60; desktop resize then measured textarea 40/composer 60, proving recalculation rather than min-height fallback.
8. Regression scan — author found and fixed the 62 px resize regression; 390 px and 1383 px overflow remained 0.
9. Scale/edge — zero and populated timelines passed; existing long-text wrapping/file ellipsis and payload behavior are unchanged.
10. Contract attacks — dual judges are embedded-resource tests plus real Chromium; parser/normalization/policy attacks are N/A because those boundaries did not change.
11. Predicate producers — `sidebar.hidden`, `welcome.hidden`, `composerShell.hidden`, connection text and status error producers were grepped before trusting CSS/visual state.
12. Reversed findings — prior “no sidebar” and two-row conclusions were invalidated, but their fake-function, responsive and truthful-status questions were rechecked against the replacement.
13. Pass limit — this is explicitly an author pre-filter; the finite gate is the replacement S2 checklist, complete-file read, machine gates and deployed browser replay.

### Authenticated correction — S5/S6 status

- **SHIP candidate, author fresh pass**: no known P0/P1/P2 after one repair round. `go test ./...`, `go vet ./...`, JS parse, repo policy and diff checks are required again at the final tree. No contract-class S6 gate applies.

### Authenticated correction — S7 deployed closure

- Subject `3158cea` was pushed, built on the test server as image `sha256:70d8ef9a9494d10cf364b53c1300f3268fa029c8bdb12df13f6d7aa82ef1539d`, and restarted with its existing data volume; `http://192.168.1.20:42817/` returned 200.
- Live desktop measured sidebar/main `257/1126`, message column 704, composer `{x:444,y:899,w:752,h:60}`, 5 retained messages, Local and overflow 0. Live mobile measured rail/main `56/334`, composer `{x:64,y:755,w:318,h:60}`, right bubble ending x=378 and overflow 0.
- Live Devices showed 8 retained devices, `Current device: Mac browser` and `No password is required.` Recording: `ferry-authenticated-grok-rebuild` (52 frames). Final status: `shipped`; one authenticated-reference semantic invalidation; review provenance: author fresh pass, no subagent per user decision.

## Current-device message alignment

- **Requested**: `本机发的在右边，其他发的在左边` (“messages sent from this device on the right, others on the left”). Done is exact device identity, not name/kind guessing; old messages without identity remain on the left.
- **Scope**: Server persistence/API projection plus Web rendering; iOS/Android visual alignment is excluded from this Web correction. Contract depth applies because the message response gains `is_current_device`; budget is 5 production files, ≤100 net lines and one nullable SQLite column, with no new service/dependency.
- **Decision**: persist nullable `sender_device_id` at the existing authenticated create seam, keep it private, and project only contextual `is_current_device` from list/create handlers. Counterexample: two devices named `iPhone` with the same kind must still render on opposite sides.
- **Frozen checks**: legacy DB migrates with old messages foreign; authenticated text/file creates retain sender identity; list responses differ by requesting device; Web maps strict boolean true to right and every other value to left; two real browser identities send and observe opposite sides at desktop/mobile widths.
- Status: `shipped`; implementation and author gates pass; Max explicitly waived the contract-class independent verifier on 2026-08-31 to preserve the standing no-subagent decision.

Alignment evidence and adversarial closure:

- **S3 behavior**: two real browser identities, both named/kind `Mac Web/browser`, sent A/B; each reload placed its own message right and its peer left. At 390 px, right ended x=378, left began x=68, overflow 0. Authenticated curl returned `Cache-Control: no-store`, contextual booleans and no `sender_device_id`.
- **S3 mutation**: temporarily replacing ID equality with sender-name equality made `TestMessageCurrentDeviceProjectionUsesIdentityNotName` fail; restoring ID equality passed.
- **Attacks 1–3**: dual judges were Store/API tests plus Chromium; legacy NULL, text, file, same-name peers and mobile were exercised; equivalent name/kind spellings could not collapse distinct IDs.
- **Attacks 4–7**: missing/legacy values fail left through strict `=== true`; direct legacy plus authenticated text/file/list/open-file paths were enumerated; the name-comparison mutation failed closed; two auth tokens and a no-store response exercised the identity/cache boundary.

Author adversarial review (fresh final tree, not independent):

1. Coupled state — persisted sender ID has create/scan producers; contextual boolean has only list/create response producers; `rg` enumerated both.
2. Failure paths — legacy NULL remains readable/left; malformed non-NULL ID fails closed; both have Store tests.
3. Unchanged consumers — complete Go/Web files were reread; additive JSON remains ignorable by current iOS/Android decoders.
4. Contract surfaces — exact response keys include the boolean and exclude raw ID; same-name identity test proves the boundary.
5. Original reproduction — authenticated A/B desktop rectangles proved own-right/peer-left.
6. Current-HEAD journey — the A/B and 390 px journeys were replayed after the final cache repair.
7. Mechanism discrimination — the same two messages reverse sides when only the device token changes; name-based mutation fails.
8. Regression scan — author found and fixed contextual-cache leakage with `no-store`; mobile overflow stayed 0.
9. Scale/edge — legacy, text, file, same-name and pagination paths pass; Ferry has one shared LAN space, not tenant partitioning.
10. Contract attacks — all seven required attack patterns are recorded above with machine/browser evidence.
11. Predicate producers — all `sender_device_id` and `is_current_device` reads/writes were grepped before trusting tests.
12. Reversed findings — the old all-right Web default is intentionally reversed; legacy messages remain left because identity is unknowable.
13. Pass limit — author S5 is green with no known P0/P1/P2; Max explicitly waived S6 after seeing the no-subagent conflict.

### Current-device alignment — S7 deployed closure

- Subject `c572b98` was pushed and deployed on the test server as image `sha256:1daba82f8096757c33975e41d42ecadb153c682c08a3d250d3ef2b86a6065b18`; container is running on the retained `ferry_ferry-data:/data` volume and `http://192.168.1.20:42817/healthz` returned 200.
- Live Chromium retained the five historical messages, then sent `deployed right-side check c572b98`; its bubble was current/right `{x:893.25,right:1172}` with overflow 0. A temporary same-kind peer observed `is_current_device:false`, `Cache-Control:no-store`, and no raw sender ID, then was revoked. Recording: `ferry-current-device-alignment-test-server` (7 frames); screenshot: `/private/tmp/ferry-current-device-alignment-test-server.png`.
