# Privacy policy

> English | [简体中文](PRIVACY.zh-Hans.md)

Effective date: 2026-12-04

This policy covers the Ferry Server, the Web app it serves, the Ferry iOS App (listed as FerryDrop) and the Ferry Android App.

## The short version

Ferry does not require a cloud account or collect your shared messages and files for the project. Those messages and files are stored on the Ferry Server that you, or someone you trust, run. Optional link previews start off. Enabling them can send the linked URL to its publisher as described below.

## What the apps store on your device

- **The Server address** you enter, so the app can reconnect. Android also keeps the device name you enter. iOS does not store a device name: the join screen fills in the name of your iPhone as set in iOS Settings, you can edit it there, and it is sent to your Server when the device joins.
- **A device token** issued by your Ferry Server when the device joins. iOS keeps it in the Keychain; Android encrypts it with a key held in the Android Keystore. Android excludes app data from system backups.
- Files you choose to save leave Ferry and go wherever you save them: on iOS, a location you pick in Files; on Android, a location such as Downloads.

Ordinary message and file transfers use the Server address you enter. Ferry does not read your clipboard in the background and does not contain analytics, advertising or crash-reporting SDKs. Optional publisher requests are described separately below.

## Sharing from other apps

When you choose FerryDrop in the system share menu, it uses your saved connection and a list of timeline names kept on the phone; without that list it asks your server for it. It copies the selected content into private storage. If Default is the only ordinary timeline, it then uploads the content there. If there are several, nothing is uploaded until you choose one and tap **Send**. The source app cannot choose a server or timeline. No share is submitted to the Agent connector.

The upload continues in the background after the share screen closes. The copy is deleted from the phone when your server has it. If it could not be sent, the copy stays on the phone, outside backups, until you try again, choose not to send it, or change to another server. A notification about it never names what you shared.

On Android, another installed app can also open this share screen directly with its own content. It cannot read your timelines, and a local password blocks it until you unlock.

On Android, FerryDrop uses the temporary read access the source app grants for the files you select. Sharing does not require access to your entire photo library or device storage.

On iOS the app and its share extension share a protected cache containing the server address, device ID, timeline names, file size limit, default expiry and, if enabled, a salted local password verifier. The extension reads the existing device token from the Keychain. The cache contains neither the password nor the token. iOS itself carries out the upload, so it holds the request, including the token, until the upload ends.

## Voice and camera capture

Microphone or camera permission is requested only after you start a capture. A completed take stays in the local outgoing queue until you press Send. Discarding it does not upload it. Capture runs in the foreground and pending results are bound to the current capture and session. Ferry does not automatically add captures to the photo library. It adds a photo only when you tap Save to Photos; on iPhone it asks for permission to add photos and cannot read your library. Camera files may contain metadata.

On the Web, an unsupported or insecure recording environment uses the system audio picker instead; the photo/video picker may also offer capture. The operating system controls what those pickers provide. Ferry's server does not transcribe recordings, and uploads remain subject to the ordinary file-size limit.


## What the Ferry Server stores

The Server stores what is needed to show the shared timeline:

- messages and uploaded files, exactly as sent, with each file's name, type and size, and for every message the time it was sent and the name, kind (for example iPhone or Android) and ID of the device that sent it;
- for each joined device, its name, its kind, when it joined, and a hash of its token;
- shared favorite state for current messages;
- a verifier for the optional shared access password.

This data lives in the Server's data directory on the machine that runs it. The Server's log records startup settings and errors; it does not log message contents. Whoever runs the Server controls this data, including backups and deletion. Revoking a device in the Web app invalidates its token.

## Optional link previews

Link previews are one switch for the whole Ferry Server and default to **off / Address only**. Any connected device can turn it on for every device; then the Ferry Server can request metadata for links in visible messages, whichever device sent them. The publisher can see the server's IP address and the requested URL path and query. Ferry sends no device token, shared password, browser cookies or message text with that request. It does not follow redirects or keep a preview cache. Only the exact link already in the current text can be requested.

YouTube video previews also default off. When enabled, Ferry can fetch public title/description data using the video's ID, and the client can request a thumbnail directly from YouTube. The thumbnail service sees the viewer's IP address and video ID. In the Web app, activating the thumbnail loads a player from youtube-nocookie.com; the player then contacts YouTube and may receive the Ferry origin under its request/referrer policy. A title or original address opens the publisher in the browser when selected.

Turning previews off stops preview requests and removes their current cards/player. The switch applies to every device on the server: while it is on, the server fetches links that any device sent when a device shows them, and a one-time link, such as a sign-in or password-reset link, may be used up by that request. Opening an original link or saving to an external destination remains your own action. See the [feature guide](docs/features.md#optional-link-previews).


## Profiles, organization and notifications

Shared profile names and photos, timeline and tag metadata, expiry/cleanup settings, edits and favorites are server data. A quote references its source message rather than storing another copy of its attachment. Integration-token records contain a hash, scope, issuer and last-use metadata; the full secret is returned only when created or regenerated.

Display preferences, notification preferences and local-lock verification data stay on each installation. The lock gates the interface; it does not encrypt exports, downloads or the server's files. When a local lock is configured, notification content previews are suppressed.

Notifications query your Ferry server using the existing connection. A Web tab must remain open; Android scheduled work and iOS background refresh depend on operating-system scheduling and permission. There is no project-operated push service. Optional previews can place message text or a filename in the operating system's notification interface; they start off and are suppressed while a local lock is configured.

## Optional Agent connector

AI compatibility is off by default. If an operator enables it and supplies its dedicated token to a connector, explicitly submitted Agent turns and bounded quoted references can be delivered to that connector. The operator chooses the processing service and its data practices; Ferry neither selects a model provider nor sends ordinary history to one automatically. Prompts and replies remain shared server history visible to joined devices.

The dedicated connector token can claim admitted work and return its results, but cannot browse arbitrary history or administer Ferry. Disabling compatibility hides the managed timeline without erasing messages or revoking the token. Revoke the token separately to withdraw access; copies already received by the connector or its processor remain outside Ferry's control. See the [user guide](docs/user-guide.md#use-the-agent-timeline) and [protocol](docs/ai-connector-protocol.md).

Files explicitly included in an Agent turn are also delivered to its connector when media support is negotiated. The connector may pass them to its authorized processor. Files returned by the connector become shared attachments on the Ferry server.

Optional live Agent activity is visible to all joined devices, including any summaries and tool inputs or outputs the connector chooses to share. Connectors must remove secrets and private processor data before sending it. Ferry stores this activity only in memory and serves completed snapshots for up to 120 seconds, possibly less under capacity pressure. Clients can retain bounded summaries in their current view until reset or eviction. Server restart drops its live state; activity is not included in history, search, exports or backups.

## Network security

Ferry is designed for a trusted private network and uses unencrypted HTTP unless the deployer puts it behind their own TLS reverse proxy. Other people on the same network may be able to observe traffic. See [SECURITY.md](SECURITY.md).

## Children

Ferry is a general-purpose tool and is not directed at children.

## Changes and contact

Changes to this policy are published in this file in the Ferry repository with an updated effective date. Questions can be raised through [GitHub issues](https://github.com/max1874/ferry/issues).
