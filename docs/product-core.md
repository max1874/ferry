# Ferry Product Core

> English | [简体中文](product-core.zh-Hans.md)

## Positioning

- **Decided (Max, 2026-08-29)**: Ferry is a cross-device LAN clipboard and file-sharing project that will ultimately be public and open source, and is self-hosted by its users.
- **Decided (Max, 2026-08-29)**: the product consists of an iOS App, an Android App, a Web app and a Server; the Web app and Server are self-hosted by the user.
- **Decided (Max, 2026-08-29)**: the main interaction is a chat timeline that follows ChatGPT's information hierarchy.
- **Decided (Max, 2026-08-30)**: the iOS App supports iOS 26 at minimum and uses Liquid Glass by default, without maintaining a visual fallback for older systems.
- **Decided (Max, 2026-08-30)**: every device uses the same join flow and device pairing codes are no longer used; the Server deployer chooses between joining directly without a password or configuring one shared access password.
- **Decided (Max, 2026-08-30)**: for the current milestone, devices that join Ferry on the same LAN are treated as trusted. There are no administrator accounts, device ownership or defences against grabbing the first device; the shared password is an optional entry barrier, not an account permission system.
- **Recommended**: the one-line definition is "ferry text and files to your other devices, as easily as messaging yourself".

## Target users and core problem

- **Inferred**: target users own several devices and want their data to stay on machines and a LAN they control.
- **Observed**: traditional file transfer usually splits text, files and history into separate entry points; this repository has not yet implemented anything that verifies the experience.
- **Recommended**: Ferry unifies this content in one chronological message stream that can be scrolled back through.

## Core actions

The Android chat features below are also the target for the native iOS source, using iOS pickers, security-scoped folders and foreground transfers. The iOS port's source coverage is not evidence of an Apple build or device acceptance. The physical-keyboard Enter preference is Web-only.

1. **Decided**: the user deliberately sends a piece of text or a file. Picking or dropping multiple files into the Web or Android timeline queues them. Only Send publishes them, one timeline item per file; retry must not resend files already acknowledged. The current Web, Android and server builds accept each file through 512 MiB inclusive; the limit is independent of whether the client can display it inline.
2. **Decided**: other connected devices see it in the same timeline.
3. **Decided**: the user copies the text, or previews and downloads the file. HTTP(S) URLs are clickable, including in address-only mode. Site cards describe the URL locally; special video/repository cards add detail when the URL identifies an item. Do not contact third parties on message receipt. Loading a YouTube thumbnail is a separate, explicit action.
4. **Requested (Max, 2026-11-01)**: the user can recall sent content. In the Web and Android clients, selecting several items and confirming once recalls them individually. Cancel changes nothing; failures must remain identifiable and retryable.
5. In the Web and Android clients, any joined device in the trusted space can correct published **text**. Keep the original message ID, sender and position; identify the last editor separately. Cancelling must not publish; a stale edit must not overwrite a newer one or restore a recalled message. Connected clients catch up on edits independently of new messages.
6. Export is a foreground queue of individual files in a chosen folder, not a ZIP or a database backup. Repeat exports to the same destination must skip completed attachments even after reopening the app. Write `conversation.txt` in chronological order with timestamps, current text and relative attachment references. A Web browser without writable-folder support must still offer normal transcript and attachment downloads; requesting a download is not proof of a saved file. Failed writes are not completed items; existing exported copies survive recall.
7. Search the full live timeline on the server for message text, links and filenames. Results point to the original message, including items older than the first page. Do not index attachment contents or send searches to third parties.
8. Any joined device can add or remove a shared favorite on text or a file. The last committed state is shared with all updated clients. Removing a star never removes content. Recalling the original removes it from Favorites too.

9. Settings belong to this installation (Web: this browser profile and origin). A local name or photo changes only the local header. An optional opening password gates the conversation, not the server and not stored files. The existing shared join password belongs under **Settings → Server access**, never in two places.
10. Right-click or long-press a message for all applicable actions, without a permanent action strip or per-action settings. Only the separate **Select messages** control opens bulk selection, never right-click or long-press. Reveal checkboxes to the right of the timestamp without shifting the timeline. Checkboxes serve only bulk deletion; Cancel is non-destructive, and Delete requires a nonempty selection and confirmation. Show the origin as an accessible icon, with the sender on hover where supported; put the edit indicator before the time. Theme, message size, density, image previews and link display are local preferences. External YouTube thumbnails always require an explicit request.
11. Group files only when their sender explicitly sent them together; never infer a batch by time. A send appears as one expanded bubble, with previewable photos arranged in a mosaic. This is not an archive: each member keeps its own identity, download and actions. Grouping and offering to prepare an oversized paste as a UTF-8 `.txt` are initially on. Ask before preparing by default. Pasting never publishes; messages are searchable by content and files by name. Appearance uses fictional messages to preview theme, size and spacing without exposing chat history. When a local password is set, its empty current-password field shows a fixed mask and a Remove button; removal still requires the current password. There is no language switcher.

**Decided (Max, 2026-11-01)**: any connected device can recall any message without a time limit. It removes the content from the server and updated clients' timelines, including stored file bytes. Copies, completed or in-flight downloads and backups remain outside recall. This includes legacy messages without a recorded sending device. See [Message recall](message-recall.md) for the acceptance contract and client upgrade boundary.

The first version sticks to deliberate sending. Automatically watching the system clipboard involves accidental transfer, privacy and platform background limits, and is not in the currently confirmed scope.

- **Decided (Max, 2026-09-09)**: Ferry never reads or writes any device's clipboard on its own. Content enters Ferry through the system's own paste and leaves through the copy control on each message. Automatic synchronisation was implemented once and withdrawn in full; the reasons and measured evidence are in `docs/clipboard-sync.md`.

## First-run journey

- **Decided (Max, 2026-09-14)**: a first-time visitor to the GitHub repository must be able to use the README alone to deploy Ferry, join from a phone browser, copy a text and download a file. Upstream uses a published image and deployment bundle.
- **Fork default (Xalalau/ferry)**: clone the fork and build its server and Web app with Docker Compose; the host does not need Go.
- **Decided (Max, 2026-09-14)**: a phone or computer needs only a browser. Native apps are optional and are described separately from the Web journey, without download links that do not exist.
- **Decided (Max, 2026-09-14)**: an empty timeline tells the user what to send and offers **Connect another device**. The Devices page shows the server address, a copy control and a QR code generated locally in the browser. The code carries only the browser's current origin, never a device token or password, and it is not shown for a local-only address. The empty state follows the real message state, with no first-run flag or invented progress.
- **Decided (Max, 2026-09-14)**: this journey keeps the existing boundaries: private network, deliberate sending, optional shared password, no new HTTP API or database field.

Acceptance for the journey, recorded in `docs/release-process.md`:

1. From an empty directory, following the README, a deployment starts and its log names the address to open.
2. A real phone browser scans the QR code and joins, both without and with a password.
3. Text sent from one device is copied on the other; an image previews and a file downloads.
4. A restart keeps messages, files, device identities and the password; an existing source deployment moves to the image without losing them.

## Product principles

- **Decided**: the user deploys only the Ferry Server; the Web app is served by the same service.
- **Recommended**: the default space serves "my devices", not social relationships.
- **Recommended**: sending, failure, retry and download states must be clear; a chat appearance must not hide transfer errors.
- **Decided (Max, 2026-08-31)**: in the chat timeline, messages sent by the current device appear on the right and messages sent by other devices appear on the left.
- **Recommended**: the UI follows ChatGPT's clear hierarchy, whitespace and composer structure without copying its trademarks, copy or brand assets.
- **Recommended**: privacy comes before a sense of magic; any future automatic synchronisation must be switched on explicitly and explain its boundaries.

## Explicitly not doing now

- Friends, contacts, group management, presence, read receipts and "typing" indicators.
- A third-party cloud-hosted account system.
- Automatically reading and uploading the system clipboard, or automatically writing received messages into it.
- Cross-device clipboard interoperability. Each device handles only its own clipboard.
- Exposure to untrusted networks by default; LAN access must be switched on explicitly, and public-Internet exposure waits for TLS and matching security configuration.
- **Decided (Max, 2026-09-13)**: a deployer's own TLS reverse proxy (a domain inside a private network or VPN) is a supported deployment, and the single origin must be declared explicitly with `-trusted-origin`; this does not change the "no public-Internet exposure" boundary.

## Criteria for feature proposals

First ask: **does it let the user ferry text or files between devices they control more directly and reliably?**

- Reduces sending steps, improves transfer reliability or makes history easier to find again: prioritise.
- Mainly serves social chat, content creation or cloud-drive management: not by default.
- Requires giving up self-hosting, data control or clear authorisation: reject, unless the user redefines the product core.
