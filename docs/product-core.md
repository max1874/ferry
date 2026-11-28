# Ferry Product Core

> English | [简体中文](product-core.zh-Hans.md)

## Positioning

- **Decided (Max, 2026-08-29)**: Ferry is a public, open-source LAN clipboard and file-sharing project that users host for their own devices.
- **Decided (Max, 2026-08-29)**: the product consists of an iOS App, an Android App, a Web app and a Server; the Web app and Server are self-hosted by the user.
- **Decided (Max, 2026-08-29)**: the main interaction is a chat timeline that follows ChatGPT's information hierarchy.
- **Decided (Max, 2026-08-30)**: the iOS App supports iOS 26 at minimum and uses Liquid Glass by default, without maintaining a visual fallback for older systems.
- **Decided (Max, 2026-08-30)**: every device uses the same join flow and device pairing codes are no longer used; the Server deployer chooses between joining directly without a password or configuring one shared access password.
- **Decided (Max, 2026-08-30)**: for the current milestone, devices that join Ferry on the same LAN are treated as trusted. There are no administrator accounts, device ownership or defences against grabbing the first device; the shared password is an optional entry barrier, not an account permission system.
- **Recommended**: the one-line definition is "ferry text and files to your other devices, as easily as messaging yourself".

## Target users and core problem

- **Inferred**: target users own several devices and want their data to stay on machines and a LAN they control.
- **Observed**: traditional file transfer usually splits text, files and history into separate entry points. Tests for transfers between browsers do not verify a complete Web, iOS and Android journey on real devices.
- **Recommended**: keep text and files together in chronological order within each shared timeline.

## Core actions

These four actions already exist in [v1.0.5](releases/1.0.5.md), with one shared timeline, one attachment at a time and a 64 MiB file limit:

1. **Decided**: the user deliberately sends text or a file.
2. **Decided**: other connected devices see it in the same timeline.
3. **Decided**: the user copies the text, or previews and downloads the file.
4. **Decided (Max, 2026-11-01)**: any connected device can recall any message without a time limit, including legacy messages with no recorded sender. Recall removes content from the server and updated clients, including stored file bytes. Copies, completed or in-flight downloads and backups remain outside recall. See [Message recall](message-recall.md) for the acceptance contract and client upgrade boundary.

**Decided (Max, 2026-09-09)**: Ferry never reads or writes a device's clipboard on its own. Content enters through the user's Paste command and leaves through a copy control. Automatic clipboard monitoring risks accidental disclosure. The earlier synchronization feature was withdrawn because it still required Ferry to be in the foreground; see [Clipboard synchronization](clipboard-sync.md) for the measurements.

### Current source: changes since v1.0.5

The following requirements describe unreleased changes. The iOS source uses native pickers, security-scoped folders and foreground transfers for the Android chat and file workflows. Source review does not establish an Apple build or device acceptance. The physical-keyboard Enter preference, group actions and group ZIP, attachment gallery, photo crop editor and inline video player described below are Web features, not claims of native parity.

1. Picking or dropping multiple files into the Web or Android timeline queues them. Only Send publishes them, one timeline item per file; retry must not resend files already acknowledged. Sending a Web file queue does not send a text draft with the attachments. In the Web composer, the default physical-keyboard setting is Enter to send and Shift+Enter for a new line; the alternative is Ctrl/⌘+Enter to send and Enter for a new line. The server and clients now set the file limit to 512 MiB inclusive; the limit is independent of whether the client can display it inline.
2. Other connected devices see the item when viewing the same timeline. The native apps use Default only.
3. HTTP(S) URLs are clickable, including in address-only mode. Keep the original address clickable once. In card mode, an eligible link visible in the active chat, Favorites or Search can automatically show its published title, description or same-origin image, requested through the Ferry Server. Show only useful results: no load/retry control, repeated address or empty card. For recognized YouTube videos, the server looks up the published title and optional description; the client requests the thumbnail independently. Show available parts without inventing a title or description. On Web, the title opens the original video. Only activating a thumbnail loads the fixed-host privacy-enhanced player; show any description below the media, up to two lines. Keep the original link even if embedding is refused. Remove the player when leaving the view or disabling its preview. **Show YouTube video previews** off suppresses video previews; **Address only** suppresses all link previews. No background scraping, publisher HTML execution by the preview fetcher, external preview aggregator, forwarded Ferry credentials or private-network preview targets. See [Privacy](../PRIVACY.md) for the player’s origin-only referrer boundary.
4. In the Web and Android clients, selecting several items and confirming once recalls them individually. Cancel changes nothing; failures must remain identifiable and retryable.
5. In the Web and Android clients, any joined device in the trusted space can correct published **text**. Keep the original message ID, sender and position; identify the last editor separately. Cancelling must not publish; a stale edit must not overwrite a newer one or restore a recalled message. Connected clients catch up on edits independently of new messages.
6. Folder export is a foreground queue of original files. Repeat exports to the same destination skip completed attachments even after reopening the app. Write `conversation.txt` in chronological order with timestamps, current text and relative attachment references. For browsers without a folder picker, **Download all (.zip)** must issue one browser download, not a save dialog per file. Stream the transcript and original attachments in ZIP Store format (no compression); never stage or retain the ZIP on the server. This full-export ZIP is a complete conversation snapshot. In contrast, Web **Save group** streams only the requested original files of one displayed group, with no transcript. Neither ZIP is incremental or a restorable database backup. The individual download list shows each file’s name, type and size immediately, without fetching the original. Only hovering over an eligible image loads its thumbnail; keyboard focus alone does not. Enter still downloads the chosen file. A sent response does not prove a file was saved. Failed writes are not completed items; existing exported copies survive recall.
7. Search the full live timeline on the server for message text, links and filenames. Results point to the original message, including items older than the first page. Do not index attachment contents or send search terms to third parties. Search results and Favorites use the chat’s current message layout, font, spacing, image and link preview settings. Render only matched or starred members of a group. Keep each member's **Go to message** action; never substitute a nearby message.
8. Any joined device can add or remove a shared favorite on text or a file. The last committed state is shared with all updated clients. In the Web timeline and Favorites, ask before removing a shared star; cancelling leaves it untouched. Removing a star never removes content. Recalling the original removes it from Favorites too.

9. Settings belong to this installation (Web: this browser profile and origin). A local name or photo identifies this installation, not the sender of stored messages. Local profile shows a larger preview of the photo before you replace or remove it. On Web, viewing the saved photo is separate from choosing its replacement. Choosing opens a local pan, zoom and rotation editor with the area outside the crop dimmed. Only **Save** stores the framed pixels; **Cancel**, closing or locking must preserve the old avatar. Never upload the source or crop. An optional opening password gates the conversation, not the server and not stored files. Settings groups the local lock and shared join password in one Authentication section. Each has one editable password field and its own actions. When configured, that empty field shows a fixed mask with Remove beside it; no credential is prefilled. Confirm removal of the shared join password before allowing new devices in without it. For the local lock, reuse the same field to verify the real current password on a change or removal. A blank save cannot remove either password.
10. Right-click or long-press a message for all applicable actions, without a permanent action strip or per-action settings. While the Web context menu is open, highlight the exact target without moving it. Only the separate **Select messages** control opens bulk selection, never right-click or long-press. On left-aligned message and group headers, reveal the checkbox before the source icon; on right-aligned headers, keep it after the timestamp. Entering or leaving selection must not shift the timeline. Checkboxes serve only bulk deletion; the Web group checkbox reflects none, some or all of its members selected and toggles the represented files together. Confirm the actual nonzero count before recall; Cancel is non-destructive. Show the origin as an accessible icon, with the sender on hover where supported; put the edit indicator before the time. Theme, message size, density, image previews and link display are local preferences. The automatic YouTube thumbnail setting also belongs to each installation.
11. Group files only when their sender explicitly sent them together; never infer a batch by time. A send appears as one expanded bubble, with previewable photos arranged in a mosaic. Each member keeps its identity, download and menu. On Web the header or background also has a **group** menu, distinct from a file tile’s menu. Snapshot the exact file IDs represented in the originating view, not every file ever sent under that batch ID. Save only those originals as one ZIP or add missing shared stars. Confirm the affected count before unstarring or recalling. Never include hidden search/favorite siblings, replace a failed group ZIP with a full export, or report a partial recall as complete. Grouping and offering to prepare an oversized paste as a UTF-8 `.txt` are initially on. Ask before preparing by default. Pasting never publishes; messages are searchable by content and files by name. Appearance uses fictional messages to preview theme, size and spacing. Timeline content has its own compact live sample of grouping, inline images and link previews. Neither sample uses chat history or contacts outside sites. There is no language switcher.
12. The Web attachment gallery browses only eligible, already listed images (up to 8 MiB each) in the originating chat, Search or Favorites view. Exclude hidden and collapsed content. With at least two images, the side arrows and arrow keys cycle in both directions across the ends; a single image has no next or previous. Keep the selected thumbnail centered, limit image reads to a small window and respect tap-to-preview. **Save** uses the current original bytes and filename. Do not mix in link thumbnails, local profile photos or an unseen page of history.

13. In Web chat, Search and Favorites, audio and video attachments keep their filename, size and original download. Show a media icon and play inline using native controls below the card. Video offers fullscreen where the browser supports it; the file heading remains a separate download button. Listing history must not request playback links or media bytes. Play opens only the selected file; users can pause and seek in either direction without server-side transcoding. The Android and iOS sources also offer separate play and save actions on audio/video attachment rows in Default. Use foreground platform players and release them when the row or session is no longer active. Codec support depends on the device. Failed playback must not prevent saving the original.

14. In the Web, Android and iOS chat composers, microphone access starts only on an explicit tap. Stop prepares an ordinary audio attachment locally; only Send publishes it, and discarding a take publishes nothing. Recording is foreground-only and limited to ten minutes. Preserve other drafts and queued files. Permission denial, an interrupted recording or a late permission result after leaving must not start an upload or record into another session.

15. In Android and iOS chat, a camera button beside the microphone opens the system camera for a photo or video. Confirming the capture adds one ordinary attachment to the outgoing queue, not to shared history. Only **Send** publishes it. Cancelling, denying permission or returning from a camera opened in an old session must leave the existing files and text draft untouched.

### Server storage indicator

**Decided**: Web, Android and iOS show the available headroom on the server’s attachment volume, not the client’s disk or the size of the chat. In **Settings → Appearance**, each installation can hide the indicator without losing its selected style. The ring around the server icon is on by default; a continuous line and segments are alternatives.

- Fill grows with the occupied fraction (`1 − available / total`). All styles keep the same continuous color scale: blue through 50% occupied, then through teal and green toward yellow at 80%, then toward red, reaching red at 95%.
- At rest show no capacity text. Hovering, focusing or tapping the indicator reveals available space, total capacity and percentage used. The existing Web server privacy notice remains accessible.
- Only a joined, unlocked, visible client with the feature enabled reads capacity. A missing, failed or invalid reading must not be presented as a full or empty disk.

### Browsing long histories

Opening a conversation must show the latest **50** messages without replaying earlier history. Older messages, shared favorites and search matches are read in pages of **50**. As the reader scrolls toward the end of the loaded range, fetch the next page before that edge enters view. Do not walk the history while idle, shift the message under the reader’s eyes, or require a button press for ordinary scrolling. The visible chat window must not limit what Search, Favorites, clear history or full export can reach. Loading an older page must not advance the live feed or move the message being read out of view. The Web individual-download list pages through **25 attachments** at a time with keyboard- and touch-accessible Previous and Next controls; the transcript is separate from that count.

In Web chat, scrolling away from the bottom reveals a down-arrow above the composer. It returns to the end without sending a draft or loading more history. While the arrow is visible, incoming messages must not pull the reader away from older ones.

The Web timeline’s top bar filters the entire current timeline, not just the loaded chat bubbles. Offer All messages, Media, Files, Links, Music, Voice and GIFs. Filtering is a browsing action: preserve the draft and timeline, exclude nonmatching batch members, and never apply a whole-timeline deletion to a filtered selection.

## Web sidebar acceptance (current source)

Web Settings stays searchable on one page. Group profile and appearance, timeline and sending, and access and integrations by task. Section shortcuts must work with keyboard and touch without changing the current timeline, submitting a form or discarding an in-progress setting. Clearly distinguish this browser’s preferences and lock from server-wide access and connector settings.

- On desktop, toggling between the full sidebar and compact icons must keep the current view and timeline. Reopening Ferry in the same browser must restore the choice. At viewport widths of **640 px or less**, the compact sidebar must expand as a temporary overlay, without changing the saved desktop choice.
- In the expanded sidebar, place the collapse toggle to the right of the profile name, separate from the avatar that opens Local profile. In compact mode, the expand toggle replaces the avatar. To reach the profile, expand first and select the avatar, or use **Settings → Local profile**.
- In both layouts, all navigation destinations, the profile and timeline controls must remain reachable by keyboard and touch. Icon-only controls need accessible names; the toggle must indicate whether the sidebar is expanded.
- In both layouts, leave a visible gap between the **Settings** navigation item and the server status below it. Do not show a permanent privacy footnote. In ordinary timelines, show “Your data stays on this Ferry server.” only when the user hovers over, focuses or taps **Local** (the server icon in compact mode). In the managed AI timeline, distinguish where history is stored from where submitted prompts are processed. The tooltip must not cover the UI at rest.

## Shared timelines (Web and Server)

In the current source, a user can keep separate histories on one Ferry Server, for example work files and family photos. A timeline organizes what joined devices share; it is not a private room. Any joined device using the timeline-aware API may read messages, send content or clear history in that timeline. Only ordinary named timelines can be renamed or removed. Devices and the join password belong to the server. The local profile, opening lock and display preferences belong to the installation, not the timeline.

Acceptance criteria:

- After upgrading, **Default** must contain the existing history, attachments and stars and retain its export identity so prior export receipts still apply. Unscoped clients (including the native apps and CLI exporter) must continue to use Default only. The original v1.0.5 message feed must retain its wire fields and paginate past files larger than its 64 MiB limit without hiding subsequent messages or recalls. The full Default feed and exports retain the originals.
- In the expanded sidebar, show the current timeline in a native select directly below the avatar; no dialog is needed to select a timeline. Only in compact mode, show a timeline switcher icon immediately below the expand toggle. It must open the same management dialog as the expanded rail, with the native quick switcher first. Keep the switcher and controls out of the chat header. In either layout, selecting a different name must initiate the switch without a separate Open action.
- Keep native keyboard selection and type-ahead. Where customizable selects are supported, the open list must follow Ferry’s theme, wrap long names and scroll without widening the sidebar or dialog. The closed control may ellipsize the selected name. Elsewhere, retain the system picker rather than requiring a styled list. Across the Web app, a themed dropdown opens below its control when it fits, even if there is more room above. Use subtly different neutral fills for hover and selection; keep the checkmark on the selected option.
- Keep the expanded selector on one slim row with a single **Manage timelines** icon. Both layouts share the same Add, Rename and Remove actions. Adding opens the new timeline; renaming changes the current name without navigating, losing drafts or replacing its ID, files or history. A concurrent rename must not silently overwrite the name another device chose. Neither **Default** nor the managed **Agent** timeline can be renamed or removed. Removing an ordinary named timeline still requires a separate destructive confirmation.
- Two Web tabs must be able to work in different timelines. Switching must not send a draft or queued file to the wrong timeline or display a late response from the previous one. History, Search, Favorites, previews, files and exports must stay within the chosen timeline; a removed timeline must show an error, not redirect a write to Default.
- **Clear history** must recall every live message in that timeline, including unloaded items, and remove its stored attachments and stars without touching another timeline. Keep the timeline for reuse, including when clearing Default or the managed Agent. Removing an ordinary named timeline must also remove its entry. After a clear, clients must receive recalls from their existing cursors, without resetting the feed. Neither action can retrieve copies, downloads or backups.
- Before either destructive action, identify the timeline and message count. Require the exact, untranslated phrase `Delete timeline` to remove the timeline or `Delete all` to clear its history. Neither phrase confirms the other action. Cancellation or locking must discard the confirmation. Reject a stale revision and require a fresh review; do not report failed cleanup as success.

## Integration tokens (Web and Server, current source)

A tool can work with shared text and files without receiving a joined device’s credentials. An API token grants **Read only** (`read`) or **Read and write** (`read_write`) access. Sends and edits are attributed to the issuing device; a token does not add a device. Acceptance criteria:

- **Settings → Integrations → Manage API tokens** starts with no default token. A joined device can create, list, regenerate and revoke its own named API tokens, not another device’s. Existing tokens keep their values and scopes. The secret is shown only on creation or regeneration, after a fresh local password check if the Web app lock is set. The server authorizes management with the device bearer, not the local password.
- On Default and named timelines, `read` (the default) and `read_write` can list timelines, read timeline details, read and search messages, fetch the export manifest and download files directly. Only `read_write` can also send text or files, edit text, change shared favorites or recall individual messages.
- Neither scope grants device, session or security settings access, token management, timeline creation, clearing or removal, download-ticket issuance or status, or link previews. Existing clients keep their device tokens; join (with an optional shared password), health checks and already-issued ticket URLs are unchanged.
- Tokens survive ordinary restarts. Regenerating or revoking a token immediately invalidates the old secret for new requests. Revoking the owning device invalidates all of its tokens.

## Optional local AI (Web and Server, unreleased)

A joined device with AI access can deliberately send text to one local Pi session and share its answer across devices. This is not a private assistant or a way to process the rest of Ferry. [Setup and recovery](user-guide.md#local-ai).

- A new or upgraded installation must start with AI off unless previously enabled. Under the standard policy, a joined device can check **AI compatibility** in **Settings → Integrations**, then select **Generate AI token** for pi-ferry. The checkbox alone must not create a token or submit work. Only the issuing device can manage the token (`ai_bridge`) via **Manage AI token**. Existing restrictions on which devices may operate AI still apply.
- On first enable, allocate a managed timeline; never adopt an existing `Agent` by name. Protection follows the immutable bound timeline ID, even if the server allocated `Agent (2)` or the timeline was renamed in an earlier version.
- Disabling local AI must hide only that managed row from the timeline catalog and Web selector, and hide its Open control in **Settings → Integrations**. A user-created `Agent` stays listed and can still be renamed or removed. Re-enabling must show the same managed ID and history.
- With the connector online, send a prompt from one operator’s browser and read the attributed reply in another. `/status` must make no model call. Given a reply with two choices, racing clicks must admit only one follow-up to the same session. Return attributed final text, not tool events or reasoning. `/abort` targets only an owned active turn; `/stop` also cancels waiting turns. In Default and other ordinary timelines `/status` stays literal. Reading history, sending files, editing, starring and exporting never start a turn.
- With the connector offline, stale permissions or no validated local provider, do not send prompts to another session, timeline or cloud service. Reconcile by request ID after a lost acknowledgement; never rerun an uncertain turn. Disabling AI, clearing the managed timeline or revoking credentials must invalidate stale results and buttons. Editing or recalling a source must not restore it through a late reply.
- Catalog visibility is not access control: even with AI disabled, joined devices and `read`/`read_write` tokens retain their existing access to history by timeline ID. Reading history does not grant AI control. In the updated Web app, its links are address-only even in Search and Favorites; the server must not fetch previews there. Reading older pages must keep the reader’s place as replies arrive. Test these journeys on desktop and phone Web; they are acceptance criteria, not device-test results.

## First-run journey

- **Decided (Max, 2026-09-14)**: a first-time visitor to the GitHub repository must be able to use the README alone to deploy Ferry, join from a phone browser, copy a text and download a file. For v1.0.5, the release’s Compose bundle pulls its matching published image; neither Git nor Go is required.
- To try unreleased features, build the Server and embedded Web app from the current source using Docker Compose. This path does not need Go on the host. For existing data, [back up before changing versions](user-guide.md).
- **Decided (Max, 2026-09-14)**: a phone or computer needs only a browser. Native apps are optional and are described separately from the Web journey, without download links that do not exist.
- **Decided (Max, 2026-09-14)**: an empty timeline tells the user what to send and offers **Connect another device**. The Devices page shows the server address, a copy control and a QR code generated locally in the browser. The code carries only the browser's current origin, never a device token or password, and it is not shown for a local-only address. The empty state follows the real message state, with no first-run flag or invented progress.
- **Decided (Max, 2026-09-14)**: this journey keeps the existing boundaries: private network, deliberate sending, optional shared password, no new HTTP API or database field.

Acceptance for the journey, recorded in `docs/release-process.md`:

1. From an empty directory, following the README, a deployment starts and its log names the address to open.
2. A real phone browser scans the QR code and joins, both without and with a password.
3. Text sent from one device is copied on the other; an image previews and a file downloads.
4. A restart keeps messages, files, device identities and the password; moving a source deployment to a compatible image keeps the same data. This is not a rollback procedure for a database already migrated by a newer server.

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
