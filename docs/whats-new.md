# What’s new in Ferry: a visual guide

[简体中文](whats-new.zh-Hans.md) · [README](../README.md) · [Setup and backup](user-guide.md)

These eleven sections show what’s in the current Ferry source beyond the published [v1.0.5 release](releases/1.0.5.md). Select an image to see it at full size. The screenshots use fictional messages and files in the English Web app; the Docker and API illustrations are reference guides, not installation screenshots.

## 1. Send files

Ordinary file sends allow **512 MiB per file**, up from 64 MiB in v1.0.5. Pick or drop multiple files, remove any you do not want, then press **Send**. If there’s already a text draft and no files queued, use **+** instead of dropping the first file. In the example below the first file reached the other browser before a simulated interruption. Retrying sent only the files still in the queue. While files upload on Web, a bar shows the progress of the whole queue and **Cancel** stops the send: confirmed files stay sent and the rest stay queued.

[![Interrupted send with the remaining files still queued](images/features/retry-queue.png)](images/features/retry-queue.png)

[Queue before sending](images/features/queue.png). In an ordinary Web timeline, sending queued files leaves the text draft in the composer. The microphone also prepares a file: **Stop** keeps a take, **Send** shares it. On plain LAN HTTP the browser offers an audio picker instead of live recording.

[![Recording timer, Stop and Discard in the Web composer](images/features/voice-recording.png)](images/features/voice-recording.png)

This is the real Web recorder with a synthetic microphone input, not a recording of a person.

In the native apps, the camera beside the microphone lets you take a photo or video for the queue of the open timeline. Confirming in the camera is not sending. Android can cancel preparation or stop the queue after the current upload; the iOS source also supports multi-select from Photos and cancellation of an individual download. These are not native device captures.

## 2. Write and edit messages

Two devices can correct the same text. If someone saved first, you can compare their version with your unsaved draft before choosing what to keep. The original sender, time and position do not change.

[![An unsaved correction alongside a newer posted version](images/features/edit-conflict.png)](images/features/edit-conflict.png)

[Edit a posted message](images/features/edit.png) · [Set the long-paste and physical-keyboard behavior](images/features/paste-options.png). Pasting a long message as a `.txt` queues it; it does not send it.

On Web, **Reply** in a message’s menu quotes it above your answer; click the quote to jump to the original.

## 3. Organize messages and files

Right-click or long-press the group to act on its files together. The outline shows the target. Opening a file tile’s menu acts only on that original. In Search or Favorites, a group action excludes siblings not represented there. Use **Select messages** to pick a different set: a dash in the group checkbox means only some members are selected. The Ferry delete dialog names the scope and defaults to **Cancel**; confirming recalls the originals for everyone, not external copies.

[![The outlined file group and its actions](images/features/group-actions.png)](images/features/group-actions.png)

[Photo grid and attached document](images/features/batch.png) · [Single-message actions](images/features/context-menu.png) · [Bulk selection](images/features/recall.png)

## 4. Search history and save favorites

In sidebar **Search**, choose **Images** and leave the query blank to find the two photos from a three-file send, without the document. To look for words instead, enter part of the text, URL or filename (up to 256 UTF-8 bytes). Ferry searches the current timeline, not file contents, and returns up to 50 matches per page.

[![Image-only search with two results and an empty query](images/features/search-by-type.png)](images/features/search-by-type.png)

[Search by filename](images/features/search.png) · [See stars from another browser](images/features/favorites.png). Removing a shared star keeps the message.

To browse without a query, use the **funnel in the timeline itself**. It lists individual matches from the whole timeline, including items older than the loaded chat. Check several types, and narrow by one or more tags with the tag button beside it. **Go to message** opens that original; clearing the filters restores your place and draft. There is no selection or clear-history action in the filtered view. Back in chat, the down-arrow above the composer returns to the latest message without sending anything.

[![Timeline filter in the Web chat toolbar for browsing messages by type](images/features/timeline-filter.png)](images/features/timeline-filter.png)

## 5. Browse photos

Open an eligible image in chat, the filtered timeline, Search or Favorites. Use the arrows or choose a thumbnail; the current image stays centered in the strip. **Save** downloads the original file, not the thumbnail. Images over **8 MiB** are download-only.

[![Image gallery with navigation, thumbnail strip and Save](images/features/image-gallery.png)](images/features/image-gallery.png)

## 6. Preview links and watch videos

Open a video’s **title** to visit YouTube, or its **thumbnail** to play it here if embedding is permitted. The published description, when available, takes up to two lines. The example uses controlled preview metadata and artwork, not a live publisher account.

[![A video preview and a website preview in one message](images/features/card.png)](images/features/card.png)

[Preview settings](images/features/timeline-content.png): turn off YouTube previews separately, or choose **Address only** to skip link-preview requests. Links in the managed Agent timeline are always address-only in the current Web app.

An **attached video** is different: **Play** streams the file from your Ferry server; the file heading downloads the original. Supported audio also plays on request. Codec support varies, and MKV is download-only on Web, Android and iOS; Ferry does not transcode it.

## 7. Export conversations and download files

Download one original, just `conversation.txt`, or the entire timeline as one ZIP. **Save group** in a file group’s menu downloads only its represented files (up to 200) and omits the transcript. Neither ZIP is stored temporarily on the server.

[![Full ZIP and separate downloads in the Web export view](images/features/export-browser.png)](images/features/export-browser.png)

In **Individual downloads**, page through 25 attachments at a time; `conversation.txt` is separate. Each row shows a type label based on the filename and the stored size. Move the pointer over a PNG or JPEG up to 8 MiB to request the original for a thumbnail (matching extension and header, up to 4096 pixels per side). Keyboard focus alone does not fetch it. Choose a file to download the original.

[Incremental folder export](images/features/export.png) · [Two CLI runs against the same folder](images/features/cli-incremental-export.png). The CLI example shows which files were verified and reused; the CLI reads **Default** only.

## 8. Personalize the chat

In **Settings**, the shortcuts **Profile**, **Timeline** and **Access** jump within one page. Under **Profile & appearance**, give this browser a name and picture without changing its device name or the sender recorded in its messages. The dimmed area is outside the crop. Only **Save** replaces the old picture. The name and picture are shared with the other devices on this server. In the chat, each run of messages from one sender starts with its shared name (or else its device name) and picture, outside the bubbles.

[![Local profile photo editor with crop, zoom and rotation controls](images/features/profile-crop.png)](images/features/profile-crop.png)

[Local profile](images/features/settings.png) · [Dark theme, size and spacing preview](images/features/appearance-preview.png) · [Sidebar and bottom composer](screenshot-web.png) · [Notice shown on Local](images/features/server-notice.png)

The default ring around the server icon fills as the server’s attachment volume fills; it isn’t your device’s disk or the size of this timeline. Blue through 50%, amber around 70% and yellow-to-red from 80–95% signal increasing use. Hover, focus or tap for free space, total capacity and percent used. **Appearance** can hide the meter or change its style just for this installation.

[![Example server volume at 70% used: the amber ring and tooltip show 300 GB free of 1 TB](images/features/server-storage.png)](images/features/server-storage.png)

## 9. Protect access

The **local app lock** controls opening Ferry in this browser. The **shared access password** controls new devices joining the server. Neither encrypts the files. A blank password field does not turn protection off.

[![The separate Local app lock and Shared access password controls](images/features/passwords.png)](images/features/passwords.png)

## 10. Build from source and connect other tools

Use the clone URL from this repository’s **Code** menu and check out the revision you want to run. Follow [Build the image from source](../README.md#build-the-image-from-source): `docker compose up -d --build` builds the server and embedded Web app together. The published v1.0.5 Compose bundle defaults to `ghcr.io/max1874/ferry:1.0.5` instead. [Back up the stopped data volume](user-guide.md#update-and-back-up) before switching versions.

[![From the source checkout to a local Docker image and persistent volume](images/features/checkout-compose.png)](images/features/checkout-compose.png)

[API field guide](images/features/api-field-guide.png) · [OpenAPI specification](../api/openapi.yaml). For an individual download, `sent` means the server wrote the response; it does **not** certify that the browser saved it.

**Two ways to connect tools:** In **Settings → Integrations**, use **Manage API tokens** for read-only or read-and-write tools. To let a trusted connector claim work from the shared AI timeline, check [**AI compatibility**](user-guide.md#ai-compatibility) (off by default) and choose **Generate AI token**. Enabling AI alone neither issues the restricted token nor sends history. A [compatible connector](ai-connector-protocol.md) (for example pi-ferry) receives explicit submissions and may forward them to its backend. Prompts, replies and returned files are shared with other readers. Turning AI off hides the managed timeline; it does not erase its history. Manage or revoke the token on the issuing device.

[![A media turn and a connector’s returned file in the managed Agent timeline on Web](images/features/agent-media.png)](images/features/agent-media.png)

In the managed timeline with a media-capable connector online, one **Send** submits the selected originals and optional caption as one turn. A local demonstration connector returned the result file; it is not output from a real model.

**Managing history:** [switch timelines in the sidebar](images/features/timeline-picker.png). In unfiltered chat, [review the timeline name and full count](images/features/clear-history.png) and type `Delete all` to clear its history. To remove an ordinary named timeline itself, choose **Remove timeline** in the manager and type `Delete timeline` instead. Default and the managed AI timeline can be cleared, but not removed or renamed.

## 11. Expire, clean up, tag and get notified

These four additions have no screenshots yet; the [user guide](user-guide.md#send-a-message-that-expires) has the details for Web, Android and iOS.

- **Expiring messages:** the timer beside **+** gives your next send an expiry, from 1 minute to 365 days. When the time is up, the server deletes the message, with its file, for every device.
- **Auto-cleanup:** in a timeline’s ⋮ menu, choose an age and confirm the count shown. The server then deletes every message in that timeline that reaches the age, for all devices, including starred and tagged ones.
- **Tags:** label messages and file groups from their menus, then find them through the filter or Search. A tag is shared with all timelines or belongs to one; **Copy tags…** carries names and colors to another timeline. Deleting a tag keeps the messages.
- **Notifications:** off except **Agent replies**, and silent until you grant permission. There is no push service: a browser notifies only while a Ferry tab is open, and the phones check in the background only as often as Android and iOS allow. Message previews are off by default.
