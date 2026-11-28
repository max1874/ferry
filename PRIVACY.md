# Privacy policy

> English | [简体中文](PRIVACY.zh-Hans.md)

Source policy revision: 2026-11-28 (unreleased)

This document describes the Ferry Server, its Web app, and the FerryDrop iOS and Android apps built from the current source. For the tagged release, see the [v1.0.5 privacy policy](https://github.com/max1874/ferry/blob/v1.0.5/PRIVACY.md) (effective 2026-10-16). The link previews, local profiles, named timelines, optional AI connectors and conversation exports described below are unreleased changes, not features of v1.0.5.

## The short version

You send messages and files to the Ferry Server that you, or someone you trust, run on your own network. No project-operated service receives a copy, and there is no Ferry account to create. If you enable AI compatibility, a connector you choose can receive explicitly submitted inputs; check where it processes and stores them. Link cards are on by default in the current source. Displaying a link can contact its public website or YouTube to build a preview. On Web, playing a YouTube thumbnail makes a separate connection from your browser to YouTube’s embedded player. To keep link previews off the network, choose **Address only** for links under **Settings → Timeline content** on each device.

## What the apps store on your device

- **The Server address** you enter in a native app, so it can reconnect. The Web app uses the origin you opened. Android also keeps the device name you enter. On iOS the join screen starts with the device name supplied by iOS. You can edit it before joining. The app sends the join name to your Server but does not save it locally.
- **A device token** issued by your Ferry Server when the device joins. iOS keeps it in the Keychain; Android encrypts it with a key held in the Android Keystore. Android excludes app data from system backups. The Web app stores its token in browser storage for that Ferry origin.
- **Voice drafts** are captured only when you tap the microphone and grant permission. The built-in recorder stops at ten minutes. The Web recorder needs a secure context (such as HTTPS or localhost); on a plain HTTP LAN origin the browser offers an audio picker instead. Stopping prepares a local attachment, not a shared message. Ferry does not record in the background or upload a discarded take. The Ferry Server does not transcribe recordings. If you explicitly send one to an AI connector, check that connector’s speech settings and processing policy first.
- **Server storage indicator:** while joined, unlocked and in the foreground with the indicator enabled, the client periodically asks your Ferry Server for the available and total bytes on its attachment volume. It does not inspect your device’s storage, list files or disclose a filesystem path. The visibility and style preferences stay on this installation.
- **Camera attachments (Android and iOS):** you choose when to open the system camera. Confirming a photo or video prepares a local attachment; Ferry uploads it only when you press Send. Ferry does not add it to your photo library. The camera may include metadata such as the capture time or location in the file you share.
- Files you choose to save leave Ferry and go wherever you save them: on iOS, a location you pick in Files; on Android, a location such as Downloads. Folder export keeps local completion records so a later export to the same destination can skip saved files. Recall cannot remove these exported copies.

The apps do not read your clipboard in the background or include analytics, advertising or crash-reporting SDKs. With link cards enabled, displaying an eligible ordinary link in the active timeline, Favorites or Search asks your Ferry Server to request the public page and, if available, a small same-origin image. The same applies when browsing visible matches in the Web timeline’s Links filter. The filter and text search run on your Ferry Server, not at the publisher. The publisher sees the server’s outgoing IP and the page path and query, which may contain private information. The server does not send URL fragments, your browser cookies, Ferry credentials or surrounding chat text to the publisher. Nothing contacts an external preview aggregator or executes the page. No useful metadata means no card, not an invitation to sign in.

For a recognized YouTube video there are three distinct contacts:

- **Details (automatic):** the Ferry Server asks YouTube for the published title and can read the description from the video’s public watch page. YouTube sees the server’s outgoing IP and a canonical video ID, not the sender’s original tracking parameters or the surrounding message.
- **Thumbnail (automatic):** the client independently requests the image from `i.ytimg.com`. Google sees the client’s IP and video ID. The Web request omits cookies and the `Referer` header, but the browser can still identify the Ferry origin in its `Origin` header.
- **Player (Web, only on activation):** activating the thumbnail loads an iframe from `www.youtube-nocookie.com`. Privacy-enhanced mode does not mean anonymous playback: the provider receives the IP and video ID, may receive the Ferry origin (scheme, hostname or LAN IP, and port) as a referrer, and can make further requests as you watch. Ferry does not send its page path, query, chat text or device token to the player. Opening the title or original address instead navigates to the original URL, including any parameters in that link, without a Ferry referrer.

Turn off **Show YouTube video previews** to suppress YouTube details, thumbnails and inline players, or choose **Address only** to turn off all link previews. Neither setting prevents you from opening the original link yourself or takes back a request already made.

The optional profile photo, display alias, appearance, composer preferences and opening-password verifier stay in the local app or browser profile. Choosing a Web profile photo opens a local editor; **Save** stores the crop for this browser and Ferry origin, not the source image. **Cancel** leaves the previous avatar alone. Neither the photo nor the crop is uploaded or shared with other devices. The opening password is not submitted to Ferry and is not disk encryption. If you explicitly choose to prepare a long paste as a `.txt`, it stays in the outgoing queue until you press Send. Multi-file sends may include a batch identifier so other clients can display the files together; each attachment is still separate.

## What the Ferry Server stores

In addition to the optional AI data described below, the Server stores:

- timeline names and which timeline each message belongs to. Names and histories are shared with joined devices; creating a timeline in the Web app does not limit who may read or clear it;
- the current text of each message and uploaded files as sent, with each file's name, type and size. The original send time and sender device's name, kind and ID remain on the message. Edited text also records the last editor's device name and an edit sequence for synchronization. Ferry does not offer a revision history; editing cannot change copies or backups made earlier;
- the shared favorite state for marked or previously unmarked messages and its synchronization version. Favorites are visible to all joined devices, not private to the device that set them;
- for each joined device, its name, its kind, when it joined, and a hash of its token;
- a verifier for the optional shared access password;
- for each API token or AI token, its name, ID, scope, issuing device, hash and last four characters. For the dedicated AI token, Ferry also stores the bound timeline ID. The server does not store the full secret.

This data lives in the Server's data directory on the machine that runs it. The Server's log records startup settings and errors; it does not log message contents. Whoever runs the Server controls this data, including backups and deletion. Revoking a device in the Web app invalidates its bearer and its API and AI tokens for new requests. Changing the shared join password does not revoke them.

On Web, **Save group** requests only the original file IDs represented in that group in the current view; **Download all (.zip)** includes the selected timeline’s transcript and live attachments. Neither adds a backup or temporary archive to the server’s disk. Ferry reads the original files and streams the ZIP to the browser; only a short-lived download grant is held in memory. Copies or partial downloads saved by your browser, and any buffering by a separate reverse proxy, are outside Ferry’s control.

## Optional AI connectors (Web and Server)

Checking **AI compatibility** (off by default) in **Settings → Integrations** does not send history to a model. When an authorized joined device submits text, a command or a reply choice in the managed timeline, the browser sends it to Ferry, not to a model endpoint. An external connector implementing the [Ferry protocol](docs/ai-connector-protocol.md) uses its restricted AI token to claim that input and return a result. The token cannot browse Ferry history, download arbitrary files or access the clipboard. Prompts, final replies and files are **shared Ferry messages**, readable by other joined devices and tools with read-only or read-and-write API tokens. The updated Web app shows links there without previews, including in Search and Favorites; the server refuses preview requests for that timeline. Older clients may still request thumbnails independently.

With media support negotiated, pressing **Send** uploads the selected originals to the shared timeline. Only after all uploads are acknowledged does Web submit their ordered IDs with any caption. Even when no turn is admitted, uploads already accepted can remain visible to other readers. A live lease authorizes the connector to fetch just that turn’s admitted originals, including their names, types, sizes and actual bytes. Result files and any accompanying text are shared, not a private download for the sender.

For example, the optional [pi-ferry](https://github.com/Xalalau/pi-ferry) live Pi Web extension stages inputs in an owner-only temporary directory for the turn. Eligible images may also be sent to the session’s configured provider as image bytes. If the connector is configured for speech, audio or reply text may reach its speech provider. Ferry itself performs neither transcription nor speech synthesis. The shared session has its usual workspace, tools and previous context: it is not the standalone tool-free worker. `ferry_attach` records files for the current Ferry reply, not future access to the output directory. Temporary paths are removed during turn cleanup; an abrupt process exit can leave files for the host operator to remove. Cleanup does not clear Pi history, tool-created copies, provider logs or files already downloaded.

A text excerpt deliberately quoted in a reply becomes part of a new shared message; recalling its original does not remove that copy. The same applies to the full text of Pi prompt templates a session owner chose to share and a Ferry operator opened for review.

Ferry stores the binding, interaction receipts, ordered references to admitted files, queued input and any active reply choices; public messages expose button labels and opaque IDs, not the hidden follow-up prompts. The connector, not Ferry, decides whether to use earlier inputs as context, where to process a request and what to retain or forward. Choose a connector and backend whose data handling you trust before sharing the token. For example, standalone pi-ferry uses tool-free, in-memory Pi sessions, enforces loopback connections and has no cloud fallback. Even then, a loopback address alone does not establish what the model service logs or forwards.

Disabling AI hides the managed timeline from the list but does not erase its history or change who can read it by ID. Re-enabling shows the same timeline and history. You cannot delete or rename the managed timeline, but you can confirm **Clear history** to remove its Ferry messages. Recall or clearing history cannot erase data already received by a connector or its backend, copies, exports or backups. See [setup and recovery](docs/user-guide.md#ai-compatibility).

With V2 controls, Ferry stores a button’s private command or follow-up payload separately from its visible label. Choosing it records the label in shared history. This does **not** make a control panel private: typed commands and arguments, session or model names printed in replies, and button labels can all be seen by other readers. Use non-sensitive names. Model-generated choices are always prompts, never permission to run commands.

## Network security

Ferry is designed for a trusted private network and uses unencrypted HTTP unless the deployer puts it behind their own TLS reverse proxy. Other people on the same network may be able to observe traffic. See [SECURITY.md](SECURITY.md).

## Children

Ferry is a general-purpose tool and is not directed at children.

## Changes and contact

Changes to this policy are published in this file in the Ferry repository with an updated effective date. For general questions, contact the maintainer of [this fork](https://github.com/Xalalau/ferry). For sensitive reports, follow the [security policy](SECURITY.md); do not post private data publicly.
