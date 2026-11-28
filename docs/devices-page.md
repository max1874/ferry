# Devices main-page navigation

> English | [简体中文](devices-page.zh-Hans.md)

> This records the move from a Devices dialog to a main page. In the current Web app, **Devices** is for joining and revoking devices. Passwords are on the separate **Settings** page: choose the **Access** shortcut, then **Authentication**. The local app lock applies to this browser; the shared password applies to new devices joining the server. **Integrations** has separate controls for ordinary API tokens (`read` or `read_write`) and the managed timeline’s AI token (`ai_bridge`). Enabling AI does not issue a token. An authorized device must generate it separately; disabling AI stops connector work, not the stored grant. Only the issuing device manages its tokens; revoking that device invalidates them. The manager lists metadata, not secrets. It returns a new secret on creation or regeneration; a configured local lock requires a fresh password check in the browser, not a password sent to the server.

The current **Devices** page lists joined identities. **Decided (Victor, 2026-11-28)**: beside each other device’s join date, Web, Android and iOS show how long ago it was last seen, in seconds, minutes, hours, days, months or years, to help decide which devices to revoke. “Last seen” is the last request made with that device’s own token (joining counts); an integration or AI connector token it owns does not count. The server keeps the exact time in memory and writes it at most once a minute, and sends its clock with the list so ages don’t depend on the reader’s clock. While the page is shown, clients tick the ages and read the list again every ten seconds. A device not seen since the server started recording reads “Not seen since the server update”. This is not live presence: a device that is open but asleep or offline stops being seen. It shows the browser’s origin, a Copy control and, except for local-only hosts, a locally generated QR code. The code contains no password or token. Only other devices have a Revoke button. The current Android and iOS sources have a native **Devices** screen in the menu: the server address with Copy and Share, joined devices, and Revoke for other devices after a confirmation (the Web page revokes on click). iOS also shows the locally generated QR code; Android shows none because it has no system QR encoder. The measurements below predate the current compact sidebar, which can expand as an overlay at widths of 640 px or less.

## Original scope and decision (`6dd8416`)

- Requested (Max, 2026-09-01): clicking the left-side Devices item must not open a disconnected panel on the far right; visual interactions must be exercised before delivery.
- Done: Timeline and Devices are peer main views controlled by the sidebar. Devices replaces the timeline content, has no modal/backdrop/close affordance, and Timeline returns to the unchanged composer.
- Non-goals: device/password API behavior, revoke confirmation, URL routing, native clients, or a broader sidebar redesign.
- Root cause: `Devices` was styled as navigation but called `dialog.showModal()` on a right-anchored 430 px dialog. The trigger's spatial/semantic promise and result contradicted each other.
- Design at that revision: two sidebar buttons shared one `activeView`; `selectView` derives main-view visibility and `aria-current`. The Devices page uses the same content column on desktop and the same 56 px rail on mobile.

## Frozen checklist and local journey for the original two-view layout

1. Initial authenticated view is Timeline with composer visible and `aria-current=page`.
2. Clicking Devices hides Timeline/composer, shows the main Devices page immediately beside the sidebar, and moves active styling/ARIA without a dialog.
3. Device list and password status load; enabling then disabling a local test password produces truthful terminal statuses.
4. Clicking Timeline restores its content/composer and keeps keyboard focus on the selected navigation item.
5. Desktop 1383×997 and mobile 390×844 have no horizontal overflow; rows, revoke control and password card remain inside content bounds.
6. Full Go tests/vet, JS parse, repository policy, diff check, push, retained-volume test-server build, and deployed click-through pass.

Local final-tree evidence at base `e13b71a`: desktop sidebar ended x=257 and Devices page began x=257; content was 760 px centered at x=440. Devices click produced `{timelineHidden:true,devicesHidden:false,composerHidden:true,devicesActive:page}` with two rows and `No password is required.` Password enable/disable both reached truthful success text. Timeline click reversed every view predicate. At 390 px, page x=56…390, content/card/rows x=72…374, overflow 0. Recording: `ferry-devices-page-local` (18 frames).

## Author adversarial review

1. Coupled state — `activeView` has one owner and `selectView` derives visibility/active/ARIA; all producers were grepped.
2. Failure paths — device/settings failures stay visible in the Devices status; 401 still returns to access through existing paths.
3. Unchanged consumers — complete HTML, relevant CSS/JS and Web tests reread; Timeline messaging, polling, upload and settings APIs are unchanged.
4. Contract surfaces — no network/schema/storage contract changed; DOM removes dialog semantics and adds main-view navigation semantics intentionally.
5. Original reproduction — deployed dialog measured x=935 while its trigger lived in sidebar x=0…257; the replacement page starts at sidebar edge.
6. Milestone journey — desktop/mobile screenshots and clicks followed the final compact desktop button repair.
7. Mechanism discrimination — both content visibility and `aria-current` reverse when only the clicked navigation button changes.
8. Regression scan — composer accidentally remaining visible was the primary candidate; it is hidden on Devices and restored on Timeline.
9. Scale/edge — the deployed eight-device list, mobile rows, revoke controls and password card all fit without horizontal overflow.
10. Contract attacks — N/A; no external protocol, auth policy, persistence, or universal boundary changed.
11. Predicate producers — every `conversationElement.hidden`, `devicesPage.hidden`, `composerShell.hidden`, active class and `aria-current` writer was enumerated.
12. Reversed findings — the former dialog location is rejected; device loading/error/password questions were rechecked on the main page.
13. Pass limit — the delivery record describes author review and browser click-through, not an independent review or a standing review policy.

## Shipped evidence

- Source commit: `6dd8416` (`fix: make Devices a main navigation view`).
- The test server image: `sha256:fa26f3aa4cf616adcdbd4abe1fe3f5d869f282c1552c703ae2d361d11a74b186`; the deployment record (`5f134a4`) reported container `ferry` running and `/healthz` returned `{"status":"ok"}`.
- Desktop 1383×997: the Devices page starts at x=257 immediately after the sidebar, its 760 px content column is centered, all eight retained devices render, there is one `This device`, no dialog exists, and horizontal overflow is 0.
- Mobile 390×844: the page is x=56…390, content and every row are x=72…374, the password card follows the list, and horizontal overflow is 0. Returning to Timeline restores the message list and composer, puts focus on Timeline, and resets scroll to the top.
- Deployed interaction recording: `ferry-devices-page-test-server` (10 frames). Final screenshots: `/private/tmp/ferry-devices-page-test-server-desktop.png`, `/private/tmp/ferry-devices-page-test-server-mobile.png`, and `/private/tmp/ferry-devices-page-test-server-mobile-return-timeline.png`.

`5f134a4` records this deployment, not the status or dimensions of a current instance. The named recordings and temporary screenshots are not included in the repository.
