# Ferry Product Core

> English | [简体中文](product-core.zh-Hans.md)

## Positioning

- **Decided (2026-08-29)**: Ferry is a cross-device LAN clipboard and file-sharing project that will ultimately be public and open source, and is self-hosted by its users.
- **Decided (2026-08-29)**: the product consists of an iOS App, an Android App, a Web app and a Server; the Web app and Server are self-hosted by the user.
- **Decided (2026-08-29)**: the main interaction is a chat timeline that follows ChatGPT's information hierarchy.
- **Decided (2026-08-30)**: the iOS App supports iOS 26 at minimum and uses Liquid Glass by default, without maintaining a visual fallback for older systems.
- **Decided (2026-08-30)**: every device uses the same join flow and device pairing codes are no longer used; the Server deployer chooses between joining directly without a password or configuring one shared access password.
- **Decided (2026-08-30)**: for the current milestone, devices that join Ferry on the same LAN are treated as trusted. There are no administrator accounts, device ownership or defences against grabbing the first device; the shared password is an optional entry barrier, not an account permission system.
- **Recommended**: the one-line definition is "ferry text and files to your other devices, as easily as messaging yourself".

## Target users and core problem

- **Inferred**: target users own several devices and want their data to stay on machines and a LAN they control.
- **Observed**: traditional file transfer usually splits text, files and history into separate entry points; this repository has not yet implemented anything that verifies the experience.
- **Recommended**: Ferry unifies this content in one chronological message stream that can be scrolled back through.

## Core actions

1. **Decided**: the user deliberately sends a piece of text or a file.
2. **Decided**: other connected devices see it in the same timeline.
3. **Decided**: the user copies the text, or previews and downloads the file.
4. **Requested (2026-11-01)**: the user can recall sent content. In the Web, Android and iOS clients, selecting several items and confirming once recalls them individually. Cancel changes nothing; failures must remain identifiable and retryable. Selection starts only from its own control, the confirmation states the actual nonzero count, and entering or leaving selection must not shift the timeline ([Recalling several messages](message-recall.md#recalling-several-messages-current-source)).

**Decided (2026-11-30)**: the removal action is labelled **Delete** on every client. After an incomplete batch, **Retry** sends only the remaining selection. **Stop** waits for the request already sent to finish and starts no further one; failed and unsent items remain selected.

**Decided (2026-11-01)**: any connected device can recall any message without a time limit. It removes the content from the server and updated clients' timelines, including stored file bytes. Copies, completed or in-flight downloads and backups remain outside recall. This includes legacy messages without a recorded sending device. See [Message recall](message-recall.md) for the acceptance contract and client upgrade boundary.

The first version sticks to deliberate sending. Automatically watching the system clipboard involves accidental transfer, privacy and platform background limits, and is not in the currently confirmed scope.

- **Decided (2026-09-09)**: Ferry never reads or writes any device's clipboard on its own. Content enters Ferry through the system's own paste and leaves through the copy control on each message. Automatic synchronisation was implemented once and withdrawn in full; the reasons and measured evidence are in `docs/clipboard-sync.md`.
- **Decided (2026-12-17)**: where the browser allows it (a Web page over HTTPS or on localhost), an image message's copy control copies the picture itself as PNG. Plain-HTTP pages keep only Save file, because browsers refuse image clipboard writes outside secure contexts. **Decided (2026-12-26)**: a group sent together can be copied at once from its own menu. Safari receives one item per image; browsers that accept a single clipboard item receive the images stacked into one picture, so one paste always brings them all. **Decided (2026-12-26)**: the iPhone and Android apps copy images too, one or a whole group, as one clipboard item per image ([Copying images out](native-image-paste.md#copying-images-out)).

- **Decided (2026-12-27)**, requested by Xalalau on 2026-12-22: Android and iOS accept [shares from other apps](features.md#share-from-another-app). **Decided (2026-12-31)**, replacing the choice of a timeline, the local password and FerryDrop's own share form: choosing FerryDrop in the share sheet always sends at once, with nothing more to tap. **Decided (2027-01-01)**, replacing the silent close on iPhone and the unconditional "Sending" notice on Android: both phones give immediate visual feedback without an opaque screen or extra button (a compact floating capsule on iPhone, a spinner and toast on Android), wait briefly for the server's confirmation so everyday LAN shares confirm as **Sent** (naming the timeline unless a local password is set), and otherwise hand off with **Sending in background** and close on their own. Content goes to the ordinary timeline last open in FerryDrop on that phone, never to Agent. A local password does not hold it back: a share only adds content and shows nothing that is in FerryDrop, and whoever can share already has the unlocked phone. Accepted on Android: any installed app can start a share itself and so post its own content to that timeline. The message can be deleted and nothing can be read back. **Decided (2026-12-30)**, replacing the foreground upload that kept the sheet open: on both phones the upload continues in the background, repeating for about an hour while the server cannot be reached. FerryDrop also reports what still needs attention: a notification without the file name if notifications are allowed, and in any case a message when it is opened, with **Try again** or **Don't send**. Each send carries an ID, so a Server from 1.0.16 on stores a repeated upload once. A share leaves the active timeline, drafts, replies and attachment queue untouched.

## First-run journey

- **Decided (2026-09-14)**: a first-time visitor to the GitHub repository must be able to use the README alone to deploy Ferry, join from a phone browser, copy a text and download a file. The default install pulls the published image with a small deployment bundle; cloning the repository or installing Go is not required.
- **Decided (2026-09-14)**: a phone or computer needs only a browser. Native apps are optional and are described separately from the Web journey, without download links that do not exist.
- **Decided (2026-09-14)**: an empty timeline tells the user what to send and offers **Connect another device**. The Devices page shows the server address, a copy control and a QR code generated locally in the browser. The code carries only the browser's current origin, never a device token or password, and it is not shown for a local-only address. The empty state follows the real message state, with no first-run flag or invented progress.
- **Decided (2026-09-14)**: this journey keeps the existing boundaries: private network, deliberate sending, optional shared password, no new HTTP API or database field.

Acceptance for the journey, recorded in `docs/release-process.md`:

1. From an empty directory, following the README, a deployment starts and its log names the address to open.
2. A real phone browser scans the QR code and joins, both without and with a password.
3. Text sent from one device is copied on the other; an image previews and a file downloads.
4. A restart keeps messages, files, device identities and the password; an existing source deployment moves to the image without losing them.

## Product principles

- **Decided**: the user deploys only the Ferry Server; the Web app is served by the same service.
- **Recommended**: the default space serves "my devices", not social relationships.
- **Recommended**: sending, failure, retry and download states must be clear; a chat appearance must not hide transfer errors.
- **Decided (2026-12-01)**: upgrading the Server must not break the apps already released. `GET /api/v1/messages` stays the feed they read: the same message, text and file fields, and only rows they can decode. Rows they would reject (today, files over the 64 MiB that the released Android app accepts) are left out before pagination, so a page never fails and their sync never ends early. A feature that adds message fields, kinds or larger files serves newer clients through its own route or opt-in parameter.
- **Decided (2026-08-31)**: in the chat timeline, messages sent by the current device appear on the right and messages sent by other devices appear on the left.
- **Decided (2026-12-02)**: in the Web, Android and iOS chat, scrolling away from the newest messages reveals a down-arrow above the composer. It returns to the newest message without sending the draft. New messages follow only while the reader is at the bottom, including this device's own text or file send. A Send that resizes the composer must preserve the position chosen before sending; scrolling during the request takes precedence over that initial position. Selecting messages must not trigger following. Opening the chat lands on the newest message without animating past the older ones, and stays there while images and previews above it load, until the reader scrolls or touches the chat.
- **Decided (2026-12-01)**: one toggle collapses the Web sidebar to an icon rail and expands it again without changing the current view, draft or selection. On desktop the choice is remembered in that browser. At 640 px wide or less the rail is the resting layout, and expanding it opens a temporary overlay that neither moves the timeline nor changes the saved desktop choice. Icon-only controls keep their accessible names, and the toggle states whether the sidebar is expanded. The privacy notice “Your data stays on this Ferry server.” is not a permanent footnote under the composer: it shows while the user hovers over, focuses or taps **Local** (the server icon in the rail), and never covers the page at rest.
- **Decided (2026-12-01)**: in the Web, Android and iOS chat, choosing files (several at once), pasting an image or dropping files onto the timeline adds them to a queue in the message field; nothing is sent until **Send**. On iOS the **+** menu offers **Files** and **Photos**; Photos takes several photos and videos in the order selected, through the system picker, so Ferry asks for no photo library permission; they arrive as the originals (HEIC and HEVC stay as they are). One Send uploads the queue in order, one message per file, each confirmed by the Server before the next starts. A failure stops there: that file keeps its reason and stays queued with the rest, and a retry never resends a file the Server already confirmed. **Decided (2026-12-27)**, replacing "while files are queued the text draft is kept and sent on its own": the same Send then publishes the text as its own message after the last file. A stop or a failure among the files keeps the text unsent; if only the text fails, a retry sends only the text. The Agent timeline keeps its caption. This queue does not transfer in the background: a native app that leaves the foreground stops it. Only a share from another app does (above).
- **Decided (2026-12-01)**: a HEIC or HEIF photo, which among the major browsers only Safari can display, still previews in the Web app: the Server renders it as a JPEG the first time it is viewed and keeps that beside the original until the message is recalled. Only the preview uses the rendering; downloading or saving gives the original. The later [persistent-preview policy](image-preview-cache.md) also applies a fixed 60-day expiry and shared disk budget to this derivative.
- **Decided (2026-11-30)**: Web message deletion uses Ferry confirmation dialogs with Delete wording, Cancel focused first, Escape dismissal and focus return. A pending decision cannot survive a session or view change or silently apply to a changed selection. Native dropdown styling preserves browser behavior and system fallbacks; its first controls arrive with Settings ([Web confirmations and native pickers](web-dialogs.md)).
- **Decided (2026-11-30)**: Web, Android and iOS have a dedicated **Settings** screen. Its shared access password affects new devices joining this server; it is not a local app lock. An empty password field cannot remove protection: removal is a separate confirmed action. Settings keeps chat drafts and never turns an unknown or stale server response into a successful save ([Settings](settings.md)).
- **Decided (2026-11-30)**: file transfer streams through disk, with a server-wide maximum from 1 byte to 56 GiB, default 512 MiB, controlled by a slider and numeric field in Settings on every client. Image previews and Android keyboard paste keep separate explicit memory bounds; released clients retain their closed 64 MiB feed ([Large files](large-files.md)).
- **Decided (2026-11-30)**: presentation preferences stay on each device; profile name and photo are explicitly shared on its server. YouTube thumbnails are a separate per-device opt-in ([Link previews](features.md#optional-link-previews)).
- **Decided (2026-12-13; requested by Xalalau, 2026-12-12)**: clients display UTC instants in their OS time zone by default, with an optional per-device override. The server does not choose a display zone; upgrades preserve existing local times until the user explicitly opts in ([Time display](time-display.md)).
- **Decided (2026-12-12)**: Web, Android and iOS use distinct navigation, canvas, panel, input and overlay surfaces in both Light and Dark while keeping native controls, semantic media/status colors and existing local appearance preferences; iOS keeps the system grouped backgrounds and system switch colors ([Design system](design-system.md), [appearance contract](settings.md#balanced-light-and-dark-surfaces)).
- **Decided (2026-12-04)**: link previews are one server-wide switch, default off and address-only, shown to every device under This server. A preview fetches links that any device sent, so no single device may turn that on for the others unseen; turning it on discloses that the server contacts the sites links from every device point to.
- **Decided (2026-11-30)**: Devices shows how long ago each device last authenticated, using the server's clock and elapsed time on the viewer's device. This provides device activity history without live online status, read receipts or automatic device removal ([Device last seen](device-presence.md)).
- **Decided (2026-11-30)**: an optional local storage indicator reports writable capacity on the server's attachment volume. Ring is the default; line, segments and hiding are presentation preferences. Reads are bounded and stop while the app is hidden or locked; an unavailable sample never masquerades as a full or empty volume ([Server storage](server-storage.md)).
- **Decided (2026-12-25)**, replacing the folding composer of 2026-12-06, 2026-12-12 and 2026-12-15 (Xalalau): on iPhone, Android and a narrow Web composer, writing happens in one row, which ends in the microphone, or in Send once there is something to send. Opening the keyboard moves none of its controls. Message expiry is chosen from **+** and shows there as a short duration. **Decided (2026-12-26)**: the row is one field without an outline that also holds **+**, in the manner of the ChatGPT iOS app, replacing the separate round **+** and the outlined field. The wide Web composer keeps its layout. Width and text-size changes preserve the same editor, draft, focus and selection ([Message composer](composer-layout.md)).
- **Recommended**: the UI follows ChatGPT's clear hierarchy, whitespace and composer structure without copying its trademarks, copy or brand assets.
- **Recommended**: privacy comes before a sense of magic; any future automatic synchronisation must be switched on explicitly and explain its boundaries.

- **Decided (2026-12-11; proposed by Xalalau)**: Web opens the latest own text in the current timeline with ↑ from an empty composer, saves an edit with Ctrl/⌘+Enter through the existing conflict checks, and starts its posted-text editor at seven rows. Native editors retain their existing expandable sizes ([Text editing](text-editing.md#web-editing-shortcuts)).

- **Decided (2026-11-30)**: any connected device can edit posted text with an explicit Save and version comparison. Concurrent changes require review; edited text keeps its original sender, identity and timeline position ([Text editing](text-editing.md)).

- **Decided (2026-11-30)**: an explicit Paste over 64 KiB can ask before queuing a .txt, queue directly or remain ordinary paste. It preserves the existing draft and never sends before Send ([Settings](settings.md#long-text-pasted-as-a-file)).

- **Decided (2026-11-30)**: an optional local password gates a client separately from the server join password. Native apps protect app-switcher snapshots while configured; Android also blocks screenshots. Native apps lock when they leave the foreground ([Local app lock](settings.md#local-app-lock)).

- **Decided (2026-11-30)**: profile photo framing supports move, zoom, rotation and reset before Save. Cancel changes no shared profile, and only the small resulting raster is published ([Photo framing](settings.md#profile-photo-framing)).

- **Decided (2026-11-30)**: native Change server opens above the current session with Cancel. Only a confirmed replacement retires the old session and its unsent work ([Changing server](change-server.md)).

- **Decided (2026-11-30)**: any connected device can star a message into a shared **Favorites** view; the star never copies the message, removing it asks first, and Delete removes the star with the message. Hiding Favorites is a local preference ([Shared favorites](features.md#shared-favorites)).

- **Decided (2026-11-30)**: message actions live in the fork's context menus (right-click, long-press, Shift+F10), and bulk selection is its own mode; the Copy/Recall icon row may return later ([Message menus](features.md#message-menus-and-selection)).

- **Decided (2026-11-30)**: files sent together can show as one group, which stays separate original messages. Group Save, Favorite, Unfavorite and Delete act only on the members shown when the action opens ([Files sent together](features.md#files-sent-together)).

- **Decided (2026-11-30)**: saving a file always saves its original bytes and name; an image preview, including a HEIC rendered as JPEG, is only a preview, and a started download is never reported as saved ([Save one file](features.md#save-one-file-and-preview-images)).
- **Decided (2026-12-27)**: on iPhone and Android an image saves straight into the photo library, from its menu and from the viewer, with its original bytes and name. iPhone asks only to add photos, never to read them; Android 10 and later saves into Pictures/Ferry without the download question. Saving to Files or Downloads stays available. The full-screen viewer gives the photo the whole screen, with Copy, Save and More at the bottom right; it replaces the top bar, the side arrows and the zoom buttons there ([Image gallery](features.md#browse-the-image-gallery)). The Web viewer is unchanged.

- **Decided (2026-11-30)**: opening an image browses the images already listed in the current view, in display order, loading only that image and nearby thumbnails ([Image gallery](features.md#browse-the-image-gallery)).

- **Decided (2026-11-30)**: Search is a literal, case-insensitive substring match over all current history, server-side, newest first; Go to message opens the exact original ([Search](features.md#search-the-full-history)).

- **Decided (2026-11-30)**: with a current server, chat opens at the latest 50 messages and loads older pages on scroll without moving the reader; released clients keep the closed feed ([Older messages](features.md#read-older-messages-on-demand)).

- **Decided (2026-11-30)**: one type filter (Media, Files, Links, Music, Voice, GIFs) searches the whole history from names, types and text, never by opening content or visiting links ([Type filter](features.md#filter-by-content-type)).

- **Decided (2026-11-30)**: a readable folder export (transcript plus originals) resumes from its receipts and is not a restorable backup; plain-HTTP browsers use the `ferry-export` CLI ([Folder export](features.md#export-a-readable-folder)).

- **Decided (2026-11-30)**: a full ZIP export streams from the server without keeping an archive and holds the messages that existed when it was requested ([ZIP export](features.md#download-an-export-as-zip-or-individual-files)).

- **Decided (2026-11-30)**: supported audio and video play inline from the server with Range requests and no re-encoding; playing is never reported as a download ([Inline media](features.md#play-attached-audio-and-video)).

- **Decided (2026-11-30)**: a play bar carries the current attachment across in-app views until Close, the end, or the session ends; it is foreground playback, not a background media service ([Play bar](features.md#keep-playback-in-the-play-bar)).

- **Decided (2026-11-30)**: the play bar's Go to message returns to the exact playing original, loading older pages when needed, without restarting playback or touching the draft ([Go to message](features.md#return-to-the-playing-message)).

- **Decided (2026-11-30)**: voice, photo and video captures go into the outgoing queue for review; nothing is sent before Send ([Capture](features.md#record-or-capture-before-sending)).

- **Decided (2026-11-30)**: a file Send shows the item count and the whole queue's byte progress; **Cancel** keeps the current file and the rest queued, and a file whose bytes all left the device is reported as possibly arrived, never as sent ([Upload progress](features.md#upload-progress-and-cancellation)).
- **Decided (2026-12-08; proposed by Xalalau)**: the Web desktop upload queue and progress panel use a distinct surface and border. Long queues remain bounded and scroll independently, with the composer and Cancel control reachable ([Upload progress](features.md#upload-progress-and-cancellation)).

- **Decided (2026-11-30)**: Chat, Search and Favorites share one message bubble with clickable http(s) addresses, the source device and edit details ([Message bubbles](features.md#message-bubbles-and-metadata)).

- **Decided (2026-12-04)**: every device lists every API token with its issuing device and last use, and can revoke it; only the issuing device regenerates one, and a secret is still shown only once ([API tokens](features.md#scoped-api-tokens)).

- **Decided (2026-11-30)**: API tokens are named, **Read only** or **Read and write**, shown once at creation, and can never manage devices, settings or timelines; revoking a token or its device ends access at once ([API tokens](features.md#scoped-api-tokens)).

- **Decided (2026-11-30)**: a server holds up to 64 timelines including Default, which cannot be renamed or removed. Every read and write stays in its timeline; released apps use Default. Clearing or removing a timeline needs its typed phrase and never touches another timeline ([Shared timelines](features.md#shared-timelines)).

- **Decided (2026-11-30)**: the server forgets devices that have not contacted it for 183 days, except devices with API tokens, and skips the check when no device at all contacted it for 30 days. A device without recorded contact from an older release counts from the upgrade. Its messages stay ([Devices](features.md#devices-and-forgotten-connections)).

- **Decided (2026-11-30)**: Settings are grouped by task and say whether a choice is this device's or the whole server's; the chat bar keeps filters on the left and Favorites, Search and More options on the right ([Settings](features.md#settings-by-task-and-scope), [Chat bar](features.md#chat-bar-navigation)).

- **Decided (2026-11-30)**: a message can expire after a chosen time, and a timeline can auto-clean messages older than an age limit, favorites included. Both are off until someone sets them; enabling or shortening auto-cleanup first shows how many messages it removes and asks ([Expiry and auto-cleanup](features.md#expiring-messages-and-auto-cleanup)).

- **Decided (2026-11-30)**: tags are shared with every timeline or belong to one; a server holds up to 64, each up to 32 characters. Filters match any chosen type and any chosen tag, and both groups when both are set ([Tags](features.md#tags), [Filters](features.md#multiple-tag-and-type-filters)).

- **Decided (2026-11-30)**: Android asks before downloading and saves into Downloads/Ferry on Android 10 and later, publishing a file only once it is complete ([Android downloads](features.md#android-saves-to-downloads)).


Current-source user behavior and feature boundaries are recorded in the [history, files and media guide](features.md). Shared favorites are shared message state; hiding their controls is a local preference and never removes another device's stars.

- **Current source ([issue #5](https://github.com/max1874/ferry/issues/5))**: Web, Android and iOS quote a message or file group without sending until Send; navigation resolves the exact original and never substitutes a missing one.

- **Current source ([issue #5](https://github.com/max1874/ferry/issues/5))**: Chat sender runs show shared profiles, preserve original device attribution, and regroup after paging and deletion.

- **Current source ([issue #5](https://github.com/max1874/ferry/issues/5))**: Notifications are local and opt-in at the system permission boundary; background scheduling is opportunistic, and a configured local lock hides previews.

- **Current source ([issue #5](https://github.com/max1874/ferry/issues/5))**: Performance work preserves the established reading position and transfer behavior while bounding group queries, asset transfers and test fixtures.

- **Current source ([issue #5](https://github.com/max1874/ferry/issues/5))**: Command menus only prepare explicit sends; queue revisions and one-use choices prevent stale UI from authorizing different work.

- **Current source ([issue #5](https://github.com/max1874/ferry/issues/5))**: AI setup is separate from issuing a restricted connector credential; token visibility and revocation are global, regeneration remains issuer-only.

- **Current source ([issue #5](https://github.com/max1874/ferry/issues/5))**: The managed Agent timeline is shared server history plus explicitly submitted connector turns; it remains distinct from user-created timelines and survives disabling AI.

- **Current source ([issue #5](https://github.com/max1874/ferry/issues/5))**: Agent media uses exact ordered admitted originals and atomic result publication; ambiguous uploads and turns never auto-replay.

- **Decided (Xalalau, 2026-12-05)**: Web, Android and iOS render CommonMark/GFM in every posted text message while creation and editing remain literal source. Copy, Forward, search and export preserve that source; safe-link and preview boundaries remain authoritative. This replaces the earlier Web-only Agent formatter. The parser dependency choice and acceptance boundary are recorded in [Markdown messages](message-markdown.md).

- **Current source ([issue #5](https://github.com/max1874/ferry/issues/5))**: Connector status communicates the observed bridge connection and does not introduce device presence or read receipts.

- **Current source ([issue #5](https://github.com/max1874/ferry/issues/5))**: An empty managed Agent timeline uses a conversation guide while ordinary timelines retain their device-sharing guide.

- **Current source ([issue #5](https://github.com/max1874/ferry/issues/5))**: Live Agent activity is transient, visible to authorized timeline operators, and never a durable message or a source of job authority.

- **Decided (Xalalau, 2026-12-05)**: Web, Android and iOS let a text editor permanently remove individual generated link previews on Save. Cancel publishes nothing; shared dismissals survive later text edits, preserve the source links and disappear when the message is deleted ([Text editing](text-editing.md#remove-a-preview)).
- **Decided (Xalalau, 2026-12-05)**: retained text revisions are readable in Web, Android and iOS and can be placed into the current editing draft. Only Save publishes restored text with normal concurrency review. Deleted history is unavailable and versions discarded before this feature are not invented ([Text editing](text-editing.md#read-and-restore-edit-history)).
- **Decided (Xalalau, 2026-12-05)**: when multiple timelines are active, Forward deliberately copies text to another active timeline, including Agent. It preserves the source and drafts; Agent submission follows the existing connector consent and permission boundary.
- **Decided (Xalalau, 2026-12-05)**: enabling New messages exposes a per-timeline mute/unmute shortcut before Auto-cleanup. Its icon and text reflect notification state, and muting suppresses both ordinary and Agent notifications on that device.

- **Decided (Xalalau, 2026-12-06)**: action menus pair their text labels with meaningful icons on Web, Android and iOS, using the existing Web actions as the parity reference. Message, file/group, attachment/capture and navigation actions keep their established order, availability, destructive treatment and accessible names; decorative icons do not add duplicate spoken labels. Value selectors retain their existing selection indicators.
- **Decided (Xalalau, 2026-12-05)**: Web, Android and iOS message action menus omit unavailable actions, text selection stays beside Copy, and destructive actions remain last. **Decided (2026-12-25)**, replacing the earlier Reply-first order: Copy comes first, as in other chat apps: Copy → Reply → Forward → Favorite → Tags → Edit → Delete. Saving a file or group takes Copy's place, after Copy image, or Copy *n* images for a group, where that is offered.
- **Decided (Xalalau, 2026-12-05)**: unsent composer text is retained locally per server, authenticated device and timeline across app restarts and timeline navigation. Recovery never sends, successful sends clear only their submitted draft version, and failures/newer typing retain text. Explicit connection retirement and local storage failures follow the boundaries in [Persistent text drafts](composer-drafts.md).

- **Decided (2026-12-08; proposed by Xalalau)**: **Maximum image size** in **Settings → Timeline & sending** is a shared server setting: 16 MiB by default, adjustable from 1 to 64 MiB in 1 MiB steps. Each new photo above that size is sent as a file with its original bytes and name; other photos in the batch remain images. Clients count only confirmed downgrades and show one batch notice with the Settings path, preserving that count across a partial retry. Stored image/file presentation does not change when the slider moves; legacy messages keep the 8 MiB preview bound, and avatar limits remain separate. Pasted images follow the server file limit, replacing the separate Android keyboard-paste ceiling in the 2026-11-30 large-file decision ([Image size](image-size.md)).
- **Decided (2026-12-08; proposed by Xalalau)**: Settings keeps its task groups. Maximum file size and Link previews move to **Timeline & sending**, alongside Maximum image size. Scope labels sit in smaller, muted text beside section subtitles or server-wide controls; top-level task headings do not contain scope labels ([Settings](settings.md)).
- **Decided (2026-12-08; proposed by Xalalau)**: Web, Android and iOS Select messages exposes eligible Copy, Forward, Favorites and Tags actions alongside Delete. Edit remains in the individual message context menu. The Forward picker shows destination timelines without a message preview. Copy preserves literal text; Forward copies text, files, photos and mixed selections in conversation order, retains the current draft, and never automatically replays confirmed or ambiguous writes. File copies remain available after deleting the source and require the server forwarding capability; Agent destinations accept only all-text selections. Selection actions remain reachable on phones, and feedback has a distinct surface that leaves the composer visible ([Selected message actions](message-selection.md)).

- **Decided (2026-12-11; proposed by Xalalau)**: Web, Android and iOS restore the last locally selected timeline after authentication, scoped to this server and device. A fresh catalog admits the saved target; an unavailable saved target falls back to Default. Explicit links and running views keep their own destination, and no draft is moved or sent ([Last timeline](last-timeline.md)).
- **Decided (2026-12-11; proposed by Xalalau)**: clicking a loaded timeline avatar opens its existing shared profile photo on Web, Android and iOS. Image viewers support bounded pinch zoom and panning; Web also supports the mouse wheel. Changing images or reopening a viewer restores fit, and Save still returns the original attachment ([Image inspection](image-inspection.md)).
- **Decided (2026-12-11; proposed by Xalalau)**: Web, Android and iOS retain bounded server-generated image thumbnails locally; full-size images load only on explicit opening. Live recall and whole-cache reconciliation on reconnect remove deleted originals' previews across every timeline; fixed 60-day expiry is a fallback. Mounted messages retain their visual thumbnails until their views release them, independently of disk eviction Clients request only server thumbnails: against a server without them, images show as file cards, so a release ships the server before the apps ([Persistent image previews](image-preview-cache.md)).
- **Decided (2026-12-11; proposed by Xalalau)**: Web individual exports show eligible image thumbnails directly, without a Preview button, using the timeline's shared persistent image cache. A local cache miss fetches the server thumbnail; no preview path automatically downloads an original. Stored image/file presentation and legacy limits remain authoritative, and explicit download returns the original ([Individual export previews](individual-export-previews.md)).
- **Decided (2026-12-12; proposed by Xalalau)**: Favorites, Search, tag filters and message-type filters support applicable right-click/native context actions and Select messages on Web, Android and iOS. Selection belongs to current result originals, including unloaded history; it never imports hidden chat copies or nonmatching group members. Bulk Copy/Forward preserve conversation order, result-removing acknowledgements stay counted, and query/filter/view/session changes retire decisions and selection ([Result contexts](message-selection.md#result-contexts)).

## Explicitly not doing now

- Friends, contacts, group management, live online indicators, read receipts and "typing" indicators.
- A third-party cloud-hosted account system.
- Automatically reading and uploading the system clipboard, or automatically writing received messages into it.
- Cross-device clipboard interoperability. Each device handles only its own clipboard.
- Exposure to untrusted networks by default; LAN access must be switched on explicitly, and public-Internet exposure waits for TLS and matching security configuration.
- **Decided (2026-09-13)**: a deployer's own TLS reverse proxy (a domain inside a private network or VPN) is a supported deployment, and the single origin must be declared explicitly with `-trusted-origin`; this does not change the "no public-Internet exposure" boundary.

## Criteria for feature proposals

First ask: **does it let the user ferry text or files between devices they control more directly and reliably?**

- Reduces sending steps, improves transfer reliability or makes history easier to find again: prioritise.
- Mainly serves social chat, content creation or cloud-drive management: not by default.
- Requires giving up self-hosting, data control or clear authorisation: reject, unless the user redefines the product core.
