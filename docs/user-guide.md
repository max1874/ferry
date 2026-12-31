# Ferry user guide

> English | [简体中文](user-guide.zh-Hans.md)

This guide describes the current source. The published [1.0.17 release](releases/1.0.17.md) and separately distributed native apps have their own feature sets. Use a matching source server and client for newer features. [Quick start](../README.md#quick-start) · [Visual guide](whats-new.md) · [Feature contracts](features.md).

## Update and back up

Record the installed image or source revision. Keep the same Compose project name, data volume, environment and overrides. Before a newer server opens the data, stop writes and make a new private backup:

```sh
docker compose stop ferry
scripts/ferry-data.sh backup ../ferry-before-upgrade.tar.gz
```

If you use `-f` overrides, export the equivalent `COMPOSE_FILE` first so the backup helper uses the same deployment. A transcript, folder export or ZIP cannot restore the database, devices or credentials.

For an unreleased feature, check out its revision and use the source override for every command:

```sh
export COMPOSE_FILE=compose.yaml:compose.build.yaml
docker compose config
docker compose up -d --build
docker compose logs --tail=50 ferry
```

On Windows, the Compose file separator is `;`. The override builds `ferry:local` from this checkout and never pulls an application image; `FERRY_IMAGE` still selects the published image when using the default Compose file alone. Include custom overrides last. Switching directories requires preserving the original project name and data volume.

Timeline migrations keep old history in **Default**. Allow time for indexes to be built on a large archive. **Never start an older server on a migrated database.** To roll back, stop the newer server, restore the matching pre-upgrade backup with a separate safety backup of the current data, then start the matching older version. Never use `docker compose down -v` when retaining data. Without Compose, stop Ferry and back up the whole data directory, including database sidecars and attachments.

## Network and access

For a phone, publish Ferry on the server's private LAN IP using `FERRY_HOST_IP`, then open that LAN address on the computer and choose **Devices → Connect another device**. The QR code contains the current origin, not a password or token. A loopback address is local to each device and has no useful sharing QR code. See [network and proxy settings](docker-deployment.md#listen-address-options).

The **shared access password** gates new joins. Leaving its field empty changes nothing; removing it is a separate confirmation. Joined devices remain connected until revoked. A **local app lock** only gates this installation: it does not encrypt files, downloads or backups. Native apps lock on entering the background; while configured, previews stay private and Android blocks screenshots. Locking also discards an unsent quoted-reply draft. Web site-data removal resets the browser's local settings.

## Connect an integration

Open **Settings → Integrations → Manage API tokens** on a joined device. Name a token and choose its scope:

| Scope | Allowed content operations |
| --- | --- |
| Read only | Read timelines, history, search, tags and exports; download original files. |
| Read and write | Read operations plus send, edit, delete, favorite and tag messages. |

These tokens cannot administer devices, settings, tokens or timelines. Their sends are attributed to the issuing device. **Every connected device can list and revoke all tokens; only the issuing device can regenerate one.** The list identifies the issuer and last use. The full secret appears only at creation or regeneration; local-lock authentication protects sensitive actions. Regeneration invalidates the old secret, and device revocation invalidates its tokens. Store tokens privately and send them in an Authorization header, never in a URL. See the [API contract](../api/openapi.yaml).

## Navigate and personalize

The profile opens **Settings**, grouped into **Profile & appearance**, **Timeline & sending**, and **Access & integrations**. Theme, text size, spacing and feature visibility are local choices. Profile names and photos are explicitly shared on the server and appear beside runs of messages. Changing a profile never changes the original sender recorded on a message.

The chat bar keeps type/tag filters on the left and Favorites, Search and More options on the right. Filter selections are combined across type and tag groups; reset restores the ordinary view. On native apps, the navigation menu contains timelines, Tags, Export chat, Devices, Settings and Change server. Changing server keeps the existing session until the replacement is confirmed.

## Work in a shared timeline (Web)

Open the timeline selector to add, switch, rename or remove a timeline. Names have a 64 UTF-8-byte limit and the server has a 64-timeline limit including Default, shown in the creation form. **Default** cannot be renamed or removed. Named timelines share devices and are not private rooms. Clearing history or removing a timeline requires its displayed typed confirmation.

History, search, favorites, downloads and exports stay in the selected timeline. Review unsent work before switching. Released clients that do not support named timelines still use Default. For the exact lifecycle and limits, see [shared timelines](features.md#shared-timelines).

## Chat and export

Choose files, paste an image or drop files to stage them; nothing is sent before **Send**. Files travel in order, then any text beside them as its own message; confirmed files are not retried. **Stop** keeps the remaining queue and the text; an ambiguous upload is not called successful. The server's file limit is configurable from 1 byte to 56 GiB, default 512 MiB. Android keyboard images retain a separate 16 MiB limit.

Use a message's context menu to copy its text or image, edit, reply, favorite, tag or delete it. Selection is a separate mode. **Stop** finishes the request already sent and starts no further deletion; **Retry** handles only failed or unsent items. New messages preserve your reading position when away from the bottom, including your own sends. The down-arrow returns to the latest message without sending a draft.

### Reply to a message

Reply to a message or displayed file group from its menu, review the quote above the composer, and press Send. The quote names the shared sender profile when available. It references the source message rather than creating a new attachment copy. Open the quote to return to the original. An edited original updates the quote; deleted originals or unavailable file groups are reported explicitly. A reply stays in the original timeline. From Web Search or Favorites, use **Go to message** first, then choose Reply in the chat.

### Send a message that expires

Choose a duration with the composer timer before sending; on a phone, open **+** and choose **Message expiry**. A timeline's **Auto-cleanup** is separate: enabling it or shortening its interval previews the affected message count and asks for confirmation. Both can remove favorites too. Hiding their controls locally does not stop a policy already set on the server.

### Tag messages and file groups

Tags have named colors and are global or local to one timeline. The server allows 64 tags, with names up to 32 characters. A file-group action applies to the members displayed when the action opens. Hiding tags is a local preference and closes their managers/filters; it does not delete shared tags. Multiple selected types match any type, multiple selected tags match any tag, and both groups must match when both are active.

### Get notified

Notification controls and permissions belong to each installation. New-message notifications and message previews start off. Enabling a preference does not grant OS permission: use the permission control and review the browser or system prompt. Browser permission availability depends on its security requirements.

Web checks while a Ferry tab is open; closing every tab stops notifications. Android uses scheduled network jobs, which can be delayed by the system. iOS requests background refresh time, which the system may decline. These are local checks of your Ferry server, not a push delivery service. Do not expect immediate delivery while an app is closed or force-stopped. A configured local lock suppresses content previews. Opening a notification must preserve unsent work or ask before changing context.

### Browse images and recordings

Open an image to browse originals in the current view. HEIC/HEIF may use a server-rendered JPEG for display; downloads retain the original bytes. On iPhone and Android, **Save to Photos** puts the original in your photo library (Pictures/Ferry on Android 10+). iOS Photos supplies the system picker's current representation, and Ferry preserves what it receives. Native photo/video capture and voice recording stage the result for review before Send. Web microphone access needs a permitted secure context; on plain HTTP LAN addresses, an audio file can be selected instead.

Supported audio/video can play inline and continue in the play bar while moving within the app. The bar can return to its original message. MKV remains download-only. Android asks before saving and publishes completed files in Downloads/Ferry on Android 10+; older Android uses its system save picker.

### Follow a video link or play it here (Web)

Link previews are **off for the whole server by default**. Any connected device can enable the shared switch under **Settings → This server** after reviewing the notice: the server may contact publishers for links sent by any device. Keeping it off leaves addresses only. YouTube players can make separate browser requests when opened; closing the view or disabling previews ends them. See [Privacy](../PRIVACY.md).

### Export the full conversation

Export the selected timeline as a readable transcript and original files, as individual downloads, or as a streamed ZIP. The folder exporter resumes using its receipts. The CLI supports Default; current native apps offer export for their selected timeline. A group export contains the displayed members. An export is a readable copy, not a server backup, and deletion cannot recall copies already saved elsewhere.

## Use the Agent timeline

AI compatibility is optional and off by default. It connects Ferry to a trusted process that implements the [connector protocol](ai-connector-protocol.md); Ferry does not bundle a model or choose an external processor for you. The protocol guide includes a runnable Python text checker for a first local transfer without a model.

1. On a joined device, open **Settings → Integrations**, enable **AI compatibility**, and choose **Generate AI token**. Confirm the local app lock if prompted. Enabling the setting alone submits no work.
2. Copy the secret shown once to your trusted connector's private configuration. Use the dedicated AI token, not an ordinary API or device token. Configure the Ferry address on that connector; never put the token in a URL, screenshot or chat.
3. Start the connector, open the managed **Agent** timeline, type a message and press **Send**. The managed timeline is identified by the server, not its name: an ordinary timeline named Agent remains ordinary, and the managed one may be called Agent (2).
4. Read the reply in the shared timeline. Other joined devices can see prompts and replies. Reading history, editing a message or sending in another timeline does not start an Agent turn.

The command picker prepares a draft for review and Send. Buttons attached to an Agent reply submit a one-shot action when explicitly clicked; another device may already have used or invalidated that menu. Quoting a shared message sends your explicit reply with a bounded reference to the quoted text or file metadata; it does not grant the connector general history access.

If a submission loses its acknowledgement, use **Check receipt** before deciding what to do. An uncertain result is not permission to replay work. A stop request asks the connector to interrupt its own work; Ferry cannot force the processor to stop.

Disabling compatibility hides the managed timeline without deleting its history; re-enabling restores the same timeline. Stopping the connector, disabling compatibility and revoking its token are separate actions. All joined devices can list and revoke AI tokens, including while disabled; only the issuing device can regenerate one while its binding is enabled. Rotation invalidates the previous secret and stale work grants. Give the replacement secret to the connector before restarting it.

For a connector on the Docker host while phones use a private LAN address, follow the [loopback deployment instructions](ai-connector-protocol.md#host-loopback-with-a-lan-deployment). The optional three-file Compose setup changes port mappings only; it does not start a connector or enable compatibility.

### Send files to Agent

When the connected worker supports media, select up to 16 files, add an optional caption, review the queue and press **Send**. Agent media has its own limits: at most 50 MiB per file and 64 MiB in total. Files uploaded by your device are also subject to the server's configurable upload limit; connector-returned artifacts use the fixed Agent media limits. A text-only connector cannot process the selected files. Queuing or uploading a file alone does not start work; Ferry submits the complete selected set as one turn after uploads are acknowledged.

If an upload stops or its acknowledgement is lost, some files may already be shared in the timeline. Check the shown state and receipt before retrying; do not assume the connector received a partial set or resend confirmed files. Returned files stay downloadable as originals. The connector receives only the admitted files for its turn, not a general file-browsing credential.

### Read formatted Agent replies (Web)

Agent replies can display headings, lists, tables, links and fenced code. Formatting is presentation; it does not execute HTML or confer authority on a button. **Copy** keeps the original reply text, including its Markdown. Follow an original link or download a returned file only when you choose to do so.

### Follow Agent status and activity

The connector indicator reports recent contact with Ferry; it does not prove that a model is available or that a turn completed. A capable connector can show activity summaries, text and tool status while a turn is running. Every joined device can see those updates. Expand **Activity** on a completed reply when it is still available.

Activity is transient, not message history. Ferry serves completed snapshots for up to 120 seconds and may evict them sooner when its bounded capacity is full. A client can retain a bounded summary in its current view until reset or eviction. Restarting the server drops its live state. Activity is excluded from search, exports and backups. The final reply and interaction receipt determine the result. An absent or interrupted activity view does not authorize replaying the turn.

## Other ways to run

Run the Server/Web app from a checkout with the Go version pinned by `go.mod`:

```sh
go run ./cmd/ferry -listen 127.0.0.1:42817
go run ./cmd/ferry -lan -listen 192.168.1.20:42817
```

For Android, use JDK 17+ and SDK 37, then run `./gradlew :app:assembleDebug` from `android/`. For iOS, open `ios/Ferry/Ferry.xcodeproj` in the required Xcode version and select the Ferry scheme. Signing and store release are separate maintainer-authorized steps. Use [Contributing](../CONTRIBUTING.md) and the [release process](release-process.md) for development gates.
