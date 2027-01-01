# Ferry history, files and media

> English | [简体中文](features.zh-Hans.md)

This guide describes the current source, not the features of an already installed release. Upgrade the server before the clients. Follow the [README](../README.md) to run the intended source revision and back up the server before upgrading. Presentation switches in Settings apply only to this installation; shared actions affect the server and its connected devices.

## Shared favorites

Choose **Add to favorites** on a message to keep it in the shared **Favorites** view. Any connected device can add or remove a star. The message keeps its original sender, creation time and position; starring does not create another copy.

Removing a star asks for confirmation and keeps the message. **Delete** removes the message and its star for every connected device when they next synchronize. Copies already saved elsewhere remain independent. If a request fails, check the visible result before trying again; an unconfirmed change is not a saved star.

**Settings → Timeline features → Favorites** is on by default. Turning it off hides the controls and view on this device without removing shared stars. It becomes available again when turned back on. Update an older server if the client reports that favorites are unavailable.

## Message menus and selection

On Web, right-click or long-press a message to open its menu; with the message focused, **Shift+F10** provides the keyboard route. Native apps offer the same relevant actions from the message menu. The highlighted message is the target. Available actions follow **Copy → Reply → Forward → Favorite → Tags → Edit → Delete**, omitting actions that do not apply to the current message or view. File and group saving appears before Reply; destructive actions stay last. On Android and iOS, **Select text** stays beside Copy and opens the full text so you can select a substring without changing the posted message. When the Web page is served over HTTPS (or opened on the server computer itself), an image message also offers **Copy image**, which puts the picture on the clipboard as PNG, and the menu of a file group with up to 20 images offers **Copy *n* images** for all of them. Safari pastes them as separate images; Chrome, Edge and Firefox accept one clipboard item, so there the images arrive stacked in one picture. Browsers allow image copying only in such secure contexts, so plain-HTTP LAN pages offer Save file alone. The iPhone and Android apps offer both on any connection and put each image on the clipboard separately; whether one paste brings all of them is up to the app you paste into.

Use **Select messages** (or **Select**) to enter bulk selection. Opening a context menu does not enter selection mode. Select the intended originals, review the count, and confirm Delete once. Cancel changes nothing. After a partial failure, only failed or unsent items remain selected for Retry; successful deletions are not repeated. Entering or leaving selection preserves your reading position. See [Message recall](message-recall.md) for the existing deletion boundaries.

Favorites, Search, tag filters and type filters offer these menus and **Select messages** directly in their current results, including older originals outside the loaded chat. The header's selection action starts selection; a message or file-group menu can preselect its represented members. Copy and Forward use conversation order. Removing favorites, tags or messages reconciles the visible selection. Changing its query, filter, view or session retires decisions. Reply on an individual result explicitly opens the original composer; whole-group Reply remains in the timeline. Web Edit opens its existing editor. See [Selected message actions](message-selection.md#result-contexts) for scope and retry rules.

## Forward to another timeline

When more than one timeline is active, an eligible message's menu or **Select messages** offers **Forward**. Choose another active timeline and confirm **Forward** to copy text, files, photos or a mixed selection in conversation order. The picker shows destination timelines without a message preview. The original, current timeline and unsent drafts stay in place. File copies keep their original bytes, name and MIME type and remain available after the source is deleted. Quoted originals, tags and favorites are not copied. File forwarding requires an updated server with forwarding support; older servers retain text forwarding.

The source timeline is excluded. Default and other ordinary timelines accept all supported message kinds; the enabled Agent destination is offered only for text-only selections. Forwarding to Agent explicitly submits the copied text to the configured connector as a prompt, under the same permission and availability checks as a normal Agent turn. A leading slash remains text; it is not silently interpreted as a command. The dialog identifies Agent as the destination and explains connector processing before sending. If the outcome is uncertain, review the destination or check the Agent receipt instead of automatically sending another copy.

## Share from another app

Open FerryDrop and connect to your server first. On iOS, also open it once after updating so the share extension can use the connection. In the source app, open a receipt or select photos, then choose **Share → FerryDrop**. On iOS, look under **More** if needed.

That is all: FerryDrop starts sending at once with no extra button to tap, shows a brief confirmation over the source app, and closes on its own. The content goes to the timeline you last had open in FerryDrop on this phone. A local FerryDrop password is not asked for, because a share shows nothing that is in FerryDrop.

- You can share files of any type, such as photos, documents or videos. FerryDrop splits a large selection into groups of up to 200 files so each group can be downloaded as a ZIP. For attachments with a caption, only the files are sent.
- You can also share text and web links. Android converts HTML to plain text. If the text exceeds 64 KiB in UTF-8, FerryDrop sends it as `Shared text.txt`. The server's file size limit applies to this file too.
- To share to another timeline, open it in FerryDrop first. After updating from 1.0.16 or earlier, shares go to Default until you have opened FerryDrop once. If the timeline was removed on another device, the share is not sent and FerryDrop says so; open FerryDrop, then share again. The Agent connector is unavailable here. The default message expiry applies, if enabled.
- A very large file, or one that must first be downloaded from a cloud service, takes longer to copy. iPhone shows **Sending…** in a compact floating capsule and Android shows a spinner; both close on their own once the upload is confirmed or handed off to the background. The server's file and image limits apply. Each file keeps the bytes supplied by the source app. Sending does not switch the open conversation or touch its draft.

If the source app does not grant read access to every selected file on Android, FerryDrop says so in a short message and sends nothing. Try sharing the files again from the source app or from a file manager.

Once the menu has closed you can lock the phone or use another app. On Android, going back while copying sends nothing; once handed off, the upload continues in the background. If the server cannot be reached, the phone keeps trying for about an hour (longer for very large files on iPhone).

Both phones wait briefly for the server's confirmation. When the upload finishes right away, they confirm **Sent to `<timeline>`** (or **Sent to FerryDrop** if you use a local password) and close; slower or offline shares say **Sending in background** and continue after the sheet closes. If something was not sent, or a photo arrived as a file, you get a notification when you have allowed them, and FerryDrop shows it when you open it. If the content could not even be read, share it again from the source app. Otherwise **Try again** sends the item again, **Don't send** deletes it from the phone, and **Not now** asks again the next time you open the app. Trying again does not create a second message on a Server from 1.0.16 on; an older Server can store one twice if the connection dropped after it had received everything.

Changing to another server deletes shares that have not been sent. Force-stopping FerryDrop on Android pauses them until you open it again.

## Unsent text drafts

Unsent composer text is saved on this device for each server connection and timeline, including Default and Agent. Reopening Ferry or returning to that timeline restores it without sending. A confirmed send clears only its submitted version; failures, uncertain results and newer typing retain their text. Text-only timeline switches keep the draft without a discard prompt. Attachments and reply context keep their existing checks. See [Persistent text drafts](composer-drafts.md) for identity, local-lock and storage-failure boundaries.

## Files sent together

**Group files sent together** is on by default in Settings. Files queued for the same Send can appear in one expandable group, with a photo mosaic where eligible. A group still consists of separate original messages. Turning grouping off changes this device's layout, without altering files or their shared state.

Open the group header or background menu for a group action; open a file's own menu to act on only that file. The group action applies to the members represented in that view when you open it, including the represented members of a collapsed group. It does not silently add newly arrived files or hidden siblings.

**Save group** downloads one ZIP of those originals, up to 200 files, without a chat transcript. **Favorite group** adds missing stars. **Unfavorite group** and **Delete group** ask once with the affected count. Cancelling changes nothing; removing stars keeps the files. In bulk selection, the group checkbox indicates none, some or all selected, and individual checkboxes let you adjust the set. If an operation is incomplete, review the reported files before retrying.

## Save one file and preview images

Use a file's download/save action to keep its original bytes and filename. On Web, the browser handles the download; on iOS, use the system save flow to choose where the original goes. On iPhone and Android an image also offers **Save to Photos**, in its menu and in the viewer. It adds the original, HEIC included, with its name: to the iPhone photo library, or to **Pictures/Ferry** on Android 10 and later. iPhone asks once for permission to add photos, and Ferry cannot see the rest of the library. **Save to Files** keeps the earlier flow. An image preview and its Save action have different purposes: saving always uses the original, including HEIC/HEIF, rather than the displayed JPEG rendering.

**Inline images** can preview automatically or wait for **Tap to preview**. **Maximum image size** under **Settings → Timeline & sending** decides whether each new photo is sent as an image or as a file: 16 MiB by default, adjustable from 1 to 64 MiB. Photos sent as files never enter previews or the gallery; their original bytes remain downloadable. A later setting change does not reclassify them. Eligible new images can preview up to 64 MiB, while legacy messages without stored presentation keep the 8 MiB bound. Format and decoding limits still apply; the image setting does not increase the server’s maximum file size or avatar limits. The Web app uses a server-rendered JPEG to display HEIC/HEIF, while the uploaded file remains unchanged. Native image support depends on the device. Loading and failure are visible; use Retry or download the original if a preview cannot be shown.

A completed or partial photo batch reports only confirmed photos sent as files, for example **2 photos sent as files**, and points to **Settings → Timeline & sending → Maximum image size**. A retry retains the batch count without recounting files already confirmed. A lost or malformed receipt does not invent a downgrade count. See [Image size](image-size.md) for compatibility and acceptance.

A browser download starting does not prove it reached disk. Check the browser or system download result. Keep the page or app open while a foreground save is being prepared; cancelling or a session change must not turn a partial transfer into a reported success.

## Browse the image gallery

Open an eligible image to browse the images already listed in the current view. The gallery follows their display order. It does not search the full archive, expand a collapsed group or add hidden members just because one image was opened.

Swipe between images on touch devices. Web also has arrows, the left/right arrow keys and a nearby thumbnail strip. Navigation wraps from the last image to the first and back; with only one image, there is no previous or next. The viewer loads the selected image and a bounded set of nearby thumbnails, not every original at once.

In tap-to-preview mode, selecting an image authorizes that image to load, not unseen neighbors. **Save** keeps the current original. On Web, a failed image offers Retry and **Escape** closes the viewer. On iPhone and Android the photo has the whole screen: tap it or swipe down to close and return to the same place, and double-tap or pinch to zoom. Copy, Save to Photos and **More** (Save to Files, Forward, Reply) are at the bottom right, and the position, such as 3 / 5, at the bottom left. Gallery images follow the same stored presentation, size and decoding boundaries as inline previews.

## Search the full history

Open **Search** from the chat's magnifier and enter part of a message, URL or filename. The server searches all current history, including messages older than the loaded chat. Matching is a literal, case-insensitive substring comparison; punctuation such as percent signs is ordinary text. It searches current edited text and filenames, not file contents. Search text is sent to your Ferry server.

Results are newest first and load in pages. **Go to message** opens the exact original, fetching older chat pages when needed. It does not navigate to a merely similar message. Deleted originals become unavailable rather than reappearing from a stale result.

Returning to chat preserves the draft and reading position. Search results can change as peers edit or delete content, so run the search again to refresh them. On a server without search support, upgrade the server instead of treating loaded bubbles as a complete search.

## Read older messages on demand

With a current server, chat opens at the latest 50 messages, with the newest in view even while images are still loading. Scroll upward to load earlier pages while keeping the message you were reading in place. Favorites and Search have their own pages; browsing one does not reset another view's progress.

New messages, edits, deletions and favorite changes arrive independently of older-page loading. If you are reading above the bottom, incoming content and your own sends do not pull you away. Use the down-arrow above the composer to return to the latest message; it does not send the draft.

An older server may only provide the original forward feed. Web then offers **Load next page** to catch up before live updates resume; the native apps use their compatible feed fallback. A missing newer feature is not an empty archive. Upgrade the server and reconnect for paged history.

## Filter by content type

The chat filter searches the whole history. Choose one type: **Media**, **Files**, **Links**, **Music**, **Voice** or **GIFs**; **All** returns to the ordinary chat. Search offers the same choices and can browse a chosen type with an empty search field.

| Type | Included content |
| --- | --- |
| Media | Images and videos, except GIFs |
| Files | Other attachments outside the media and audio categories |
| Links | Text containing an HTTP or HTTPS URL |
| Music | Audio not recognized as a Ferry voice recording |
| Voice | Audio with a matching Ferry recorder filename and compatible type |
| GIFs | GIF attachments |

Ferry classifies from text, names and file types. It does not listen to recordings, inspect attachment contents or visit links to choose a category. A renamed or imported recording may appear under Music.

Filtered results are individual matching messages, newest first. Nonmatching files from the same send are not included. Use **Show more** for older results and **Go to message** for the original. Clearing the filter restores the ordinary chat, its draft and reading place. This version selects one type at a time.

## Export a readable folder

Open **Export** on Web or **Export chat** in the native app menu, then choose the folder/file export option. Pick a parent folder and keep the page or app in the foreground. Ferry writes a `Ferry-<archive_id>` folder containing `conversation.txt` and original attachments under `files/`. The English transcript includes timestamps, sending device names, current text, shared stars and relative file paths.

Reuse the same exporter, destination and browser/app profile to resume an export. Keep its receipts and exported files intact: they let Ferry recognize completed originals without overwriting unrelated files. A changed or missing receipt, changed saved file or filename collision may require a fresh destination. If shared history changes during export, Ferry stops rather than claiming a mixed copy is complete; run it again when the content is stable.

This is a readable copy, **not a restorable server backup**. It excludes device credentials and the server database. Keep using the [backup procedure](../README.md#upgrade-and-back-up) for restoration.

Web folder export needs a secure browser context, a writable directory picker and the required storage/locking APIs. On plain LAN HTTP or an unsupported browser, the destination computer can use the CLI from the same source checkout (Go 1.26.3 or newer and a filesystem that supports hard links):

```sh
go build -o ferry-export ./cmd/ferry-export
./ferry-export -server http://192.168.1.20:42817 -dest ./MyExports
```

The CLI joins as **Ferry Export** and stores its device token in a private user configuration directory, outside the export. If joining needs a password, supply it through `FERRY_ACCESS_PASSWORD`; an existing device token can be supplied through `FERRY_DEVICE_TOKEN` to skip joining and token storage. Keep credentials out of command arguments, URLs and the exported folder. Stop with Ctrl+C and rerun against the same destination to resume verified completed files.

## Download an export as ZIP or individual files

On Web, **Download all (.zip)** starts one standard ZIP containing `conversation.txt` and the matching original files. Native **Export chat → One ZIP** offers the same complete export through the system save flow. This is separate from **Save group**, which includes only the represented group members and has no transcript.

A ZIP is streamed as it is downloaded; Ferry does not keep an archive on the server. Its short-lived download link must start within two minutes. The transfer may then continue within the server's transfer budget. It holds the messages that existed when the download was requested, so messages sent meanwhile from other devices do not stop it; editing, starring or deleting an included message does, and the partial file never opens as a complete ZIP. Each full ZIP is a new complete copy, not an incremental folder update.

Keep the native app in the foreground. If you stop a save, shared history changes, or the connection fails, treat the partial output as incomplete and request a fresh export. A browser handing a download to its download manager cannot tell Ferry whether the file reached disk. Check the browser/system result before relying on the archive.

The Web individual-download list shows 25 attachments per page, with Previous/Next and the transcript listed separately. Paging does not limit a full export. Eligible images show their thumbnails directly, without hover or a Preview button, using the same persistent image cache as the timeline. A cold cache fetches the server thumbnail; missing or failed previews never download the original automatically. Stored MIME metadata identifies renamed images, including supported WebP and HEIC. Saving explicitly still returns the original ([Preview contract](individual-export-previews.md)). The separately prepared browser transcript is limited to 32 MiB. Full ZIP supports up to 100,000 attachments and the server's 40-minute transfer limit; use incremental folder export or the CLI for larger work.

## Optional link previews

**Decided (Xalalau, 2026-12-05)**: a preview title opens its original message URL on Web, Android and iOS. The destination keeps the query and fragment, including YouTube timestamps; provider metadata lookup does not replace the navigation destination. A title click is an explicit browser/app action, while YouTube thumbnail playback remains separate.


Link previews are **one switch for the whole server**, and it starts **off**, in **Address only** mode. The original address remains usable. Any connected device can turn it on under Settings › Timeline & sending, after a disclosure: while it is on, visible links **sent from any device** cause **your Ferry server to contact the linked site**, and every device on the server shows cards. The publisher can see the server's IP address and the requested URL path and query. Opening, sending or searching a message while previews are off does not request a card.

Cards use published titles, descriptions and, where eligible, a small same-site image. Unsupported pages, redirects, unavailable sites or unhelpful metadata can leave only the original address. Ferry does not invent a title to make a failed preview look complete.

YouTube video previews are a separate choice on each device, also off, and available only while the server switch is on. When enabled, the server can fetch public video details and the client can fetch the thumbnail directly from YouTube; the thumbnail request reveals the viewer's IP address and video ID. On Web, **only activating the thumbnail** loads the embedded privacy-enhanced player. That player contacts YouTube and may receive the Ferry origin according to its request/referrer policy. A video that works on YouTube may still refuse embedded playback.

Switching back to Address only stops preview requests and removes the current preview/player. Leaving the view, locking or hiding the client retires its active preview work. These choices belong to this installation, but its previews also fetch links that other devices sent, and a one-time link, such as a sign-in or password-reset link, may be used up by the preview request. See [Privacy](../PRIVACY.md) for the distinction between shared Ferry content and optional requests to publishers.

## Play attached audio and video

**Inline audio and video** is on by default. Listing a file does not start playback. Choose **Play** on a supported attachment to stream it from your Ferry server, then use the player's pause and seek controls. Seeking requests the needed original byte range; the server does not re-encode the file.

Supported containers still depend on the codecs your browser or phone can decode. MP4, WebM and MOV can therefore behave differently between devices. MKV stays download-only. If playback is unsupported or fails, save the original and use a compatible player.

Playback and saving are separate actions. Listening to a complete file is not reported as a completed download. Turning off Inline audio and video stops the player and leaves ordinary file save actions. Native compact media controls are a local presentation preference; they do not change the attachment.

## Keep playback in the play bar

**Play bar** is on by default. After you start an attachment, a blue bar above the main toolbar shows its filename, Play/Pause, seek and elapsed time. You can keep reading, scroll the file off screen or open another in-app view such as Settings or Favorites while playback continues. A video outside the visible message can continue as audio.

**Close** stops playback and removes the bar; the bar also goes away when playback finishes. Starting another file replaces the current player. Locking, disconnecting, leaving the app, hiding the Web page or deleting the playing original ends the session.

Turning Play bar off stops the persistent player. Subsequent inline playback stops when you leave its view; on Android and iOS it also stops when that message leaves the screen. This is a foreground playback feature, not a background media service.

## Return to the playing message

Choose **Go to message** in the play bar to return from the current in-app view to the exact attachment being played. It loads earlier chat pages when necessary and reveals the original without restarting the player. The target is the stored message, not a filename match, so two files with the same name remain distinct.

Navigation keeps the active playback position and does not send or replace your draft. If the original is no longer available, Ferry reports that outcome instead of jumping to another item. Changes of session or a stopped player cancel an outstanding jump.

## Record or capture before sending

Use the microphone to record a voice message and grant access when the system asks. **Stop** finishes the take and places it in the outgoing queue; **Discard** removes it. The built-in recorder stops after ten minutes. Review the queued recording, remove it if unwanted, and press **Send** only when ready. Recording, stopping, permission approval and camera confirmation never send your text or other queued files.

A queued recording can be played before it is sent. Live browser recording requires microphone access, MediaRecorder support and a secure context such as loopback or HTTPS. On an unsupported or plain HTTP LAN origin, the audio picker is used instead; the device may offer a recording option or existing files. Web **Photos** accepts images and videos through the operating system picker, which may offer capture. Ferry does not add a custom Web camera or video recorder.

On Android and iOS, open **+**, choose to take a photo or record a video, and confirm the capture in the system camera. Back in Ferry, it is still an unsent queued file. Cancel or denied permission keeps the text draft and other attachments. iOS video capture is capped at ten minutes. The server's ordinary per-file size limit applies to every capture; record a shorter clip if it is too large.

Capture is foreground-only. Leaving its flow, locking, changing session or moving the app to the background retires the pending capture instead of publishing a late result. Ferry does not add captured files to your photo library; camera output may contain metadata. Existing files chosen for upload retain their original bytes, and the server does not transcribe or convert recordings. See [Privacy](../PRIVACY.md).

## Upload progress and cancellation

Queued photos, videos, recordings and files show as tiles inside the message field, and text can be typed beside them. One **Send** publishes the files in order, then the text as its own message. If only the text fails, it stays in the field and the next Send sends only the text. Text over 64 KiB holds the whole Send back.

While sending, the field and queue are locked and the file in flight shows a progress ring. **Stop**, in Send's place, stops the active upload and leaves that file and the unsent tail queued for another explicit Send, together with the text. Files already acknowledged remain sent and are refreshed immediately. If all bytes left the device before cancellation, the server may already have accepted the file: check the timeline before sending it again. Losing the session also cancels the active request. In the native apps, keep the app in the foreground while sending.

A long queue scrolls sideways inside the field; the text, Send and Stop stay in place. In the native apps, hold a tile to remove all of them.

## Message bubbles and metadata

Chat, Search and Favorites use the same message bubble, with clickable addresses and source-device and edit details. Hover the source icon or time for its full value; assistive technology can read the source name. An edited message keeps its original time and exposes the editor's name. Checkboxes appear only during explicit selection, without reserving an empty checkbox gutter in ordinary browsing.

## Scoped API tokens

Open **Settings → Integrations → Manage API tokens** on any device. It lists every token on the server with the device that issued it and when it was last used. There is no default token. Generate a named **Read only** token for history, search, original files and export manifests, or **Read and write** to also send, edit, favorite and delete messages. Neither scope can manage devices, security settings or timelines, or issue download tickets.

Ferry displays the secret only after creation or regeneration; save it then. Only the issuing device can regenerate a token, and regeneration invalidates the previous secret immediately. Any device can revoke any token; revoking a token or its owning device ends access. Pending uploads and other content changes recheck the exact credential inside their write transaction; revoking or regenerating it before that point rejects the change and discards a staged upload. If a local app password is set, enter it again before creating, regenerating or revoking a token; it is verified locally and never sent to the server. Closing the manager, locking or leaving the tab clears the secret. After an uncertain response, refresh the list rather than replaying the operation.

## Shared timelines

Choose a timeline from the sidebar; the compact sidebar opens the same selector in **Manage timelines**. Add, rename or remove named timelines there. A server supports at most **64 timelines including Default**, and names are limited to **64 UTF-8 bytes**. Default cannot be renamed or removed. Renaming preserves history and rejects a stale previously observed name.

Each browser tab owns the timeline in its URL. Sending, search, favorites, file previews and exports stay in that timeline. Switching waits for active transfers or changes, and asks **Discard and leave** for an unsent draft, editor or queue. A removed or invalid timeline never falls back to Default or silently sends elsewhere. If a peer removes the current timeline, copy the recovered draft or save queued files before deliberately leaving.

**Clear history** reviews the current name and full message count, including unloaded history. Type `Delete all` exactly to clear; type `Delete timeline` exactly to remove a named timeline. The phrases are different, pressing Enter does not confirm, and a changed revision requires a fresh review. Clear retains the timeline and removes its messages, attachments and favorites without affecting other timelines. Copies, downloads and backups outside Ferry remain.

## Devices and forgotten connections

Devices shows the server address, connection information and each other device's last authenticated contact. **Revoke** asks for confirmation before disconnecting that device and invalidating its integration tokens; Cancel leaves it connected. The list retains keyboard focus during ordinary updates.

The server checks for stale connections on startup and at most once per month. It forgets devices whose last contact was more than **183 days** ago, except devices with integration tokens. If no device has contacted the whole server for more than **30 days**, cleanup is skipped so restarting a long-idle server does not disconnect everyone. Forgetting a device does not delete its historical messages.

## Settings by task and scope

Open Settings from the profile avatar or the navigation button. **Profile & appearance** contains the shared profile and this device's appearance choices, with a live text sample. **Timeline & sending** groups content display, feature visibility, deliberate sending, Maximum file size, Maximum image size and Link previews; its local photo/link sample changes immediately with the available controls and makes no network requests. **Access & integrations** contains the local lock, shared access password and API tokens. Smaller, muted scope labels sit beside the section subtitles and shared controls, while task headings stay scope-free. Local profile and Appearance say **This browser** on Web; Timeline content says **This browser · All timelines**; server controls say **Server**, and the local lock retains its own browser scope. The server's link-preview switch stays off by default; the sample cannot turn it on.

## Chat bar navigation

The chat bar keeps content filters on the left and **Favorites**, **Search** and **More options** on the right. More options contains selection and timeline actions; keyboard arrows move through its available entries and Escape closes it. Filtering hides unrelated chat actions and the composer without deleting the draft. Search, Favorites and Export offer **Back to timeline**, returning focus to their initiating control. The compact and expanded layouts retain the same controls and order.

## Expiring messages and auto-cleanup

The composer timer applies a lifetime to the next Send; on a phone it is **Message expiry** in the **+** menu, and the chosen duration shows on **+**. Choose a preset, a custom whole duration from 1 minute to 365 days, or a browser default. A confirmed send resets the timer to that default; a failed send keeps the choice. A queued file tail keeps the expiry selected for its original Send, including a retry. Older servers that acknowledge a send without applying its expiry produce an explicit warning and stop the remaining file queue.

Message metadata shows the remaining lifetime and the exact local expiry on hover. **Auto-cleanup** in More options applies an age limit to the open shared timeline, including favorites. Enabling or shortening the limit first previews the affected count and requires a destructive confirmation. Changes are bound to the value read, so a change on another device must be reviewed again. The server removes due messages in bounded, recoverable batches and releases their files; changing message text does not extend its lifetime. Local visibility switches hide the timer or cleanup control without disabling server cleanup already set.

## Tags

Open **Tags** from the timeline sidebar to add, rename, recolor, share, delete or copy labels. A server holds up to 64 tags; names contain at most 32 Unicode characters. Tags can be shared with every timeline or belong to one timeline. Moving a shared tag to one timeline previews how many assignments will be removed elsewhere; the messages remain. Copying transfers selected local tag names and colors to another timeline, skipping names already there. Catalog writes carry the revision reviewed by the user.

A message or file-group actions menu applies tags atomically to the visible selection. Metadata shows two shortened pills and a count for additional tags, with the full names available to assistive technology. Tags synchronize through a separate cursor, so an older history page cannot undo a newer change or revive a recalled message. Search and the chat bar can narrow results to a tag available in the current timeline. The local Tags switch hides the controls and pills while keeping server assignments intact.

## Multiple tag and type filters

The chat bar accepts several types and several tags at once. Types match **any** selected type, and tags match **any** selected tag; when both menus have choices, a message must match both groups. Results use scoped server history, including messages not loaded in the chat. **Reset filters** clears both menus, restores the reading position and keeps the unsent draft and queued files. Deleted or unavailable tags drop out of the active query. On narrow screens empty filters use a compact icon while preserving a 44-pixel touch target and an accessible name.

## Native cross-screen behavior

Native Tags, search results and the playback bar share the same current timeline and message state. A delayed search result must not restore a tag removed by a newer live update, and disconnecting invalidates a pending assignment. On iOS, Tags can open while a filter is applied, playback can locate its message from the filtered view, and a file-group tag action exposes its pending or failed result. The Settings descriptions distinguish device preferences from changes shared by the server.

## Native navigation menu

The native navigation menu keeps the profile and storage summary at the top, followed by the current shared timeline and its management controls. Its destinations follow the same order: Tags, Export chat, Devices, Settings and Change server. The chat bar owns Clear history and selection actions. While filtering, the header offers Select messages for the current results; Clear history and other whole-timeline controls remain hidden. Favorites and Search use the same result-selection actions in their own headers.

## Native media controls

The local **Compact media controls** preference chooses a circular Play control at the end of a file bar or a separate button below it. Android now saves this choice alongside its other display preferences; iOS exposes the same choice with matching wording. Inline playback and the persistent play bar remain separate controls, so hiding a player stops playback and the display preference does not start media automatically.

## Android saves to Downloads

Android asks before downloading an attachment, file-group ZIP or exported ZIP. On Android 10 and later it saves the completed file in **Downloads/Ferry**, with progress, cancellation and an Open action. An incomplete transfer stays unpublished and is removed when it fails or is canceled. Older Android versions keep the system Save As picker. **Save to Photos** on an image starts at once, without asking first, and publishes the finished picture in **Pictures/Ferry**; older versions use the same system picker. APK downloads open the system Downloads view for the next deliberate action. Local password protection hides file names and server details in download notifications and clears earlier download previews when enabled.

## Reply with a quote

Choose **Reply** in a message's menu, or in a timeline file group's menu to quote the whole send. Filtered results offer Reply on individual messages; a partial group never silently expands the quote to hidden siblings. Web, Android and iOS keep the chosen original above the text composer until you send or cancel it. The preview names the sender's shared profile name when available. Choosing Reply never sends anything, and a quoted text reply is separate from queued attachments.

A sent reply stores a reference in the same timeline. Activate its quote to open the exact original, loading older history if needed; a group quote highlights the represented send. An edited original updates its quote. A deleted original, or a group that can no longer be resolved, becomes unavailable instead of linking to a different message. A group reply gives the connector its first original when used in a compatible Agent timeline.

Changing timelines asks before discarding an unsent reply. Locking or ending the session clears the reply draft. On iOS, a configured local lock applies whenever the app goes into the background and discards the reply draft. Older clients keep their compatible message feed; upgrade the client to see and create structured quotes.

## Sender photos and names

In the chat timeline, consecutive messages from one sender form a run. Its first row shows the current shared profile name above the bubble and the photo beside it, on the left for other devices and on the right for this device. Without a shared name or photo, Ferry uses the device name and the sender’s initial. Attributed connector replies use a robot icon.

Web, Android and iOS recompute runs as history arrives or messages are deleted. Search, Favorites and filtered results keep their own result layout and source metadata. The recorded device name remains available in message details even when a shared name is displayed. Updating a profile changes its presentation; it does not change the stored sender or make the profile an identity-verification mechanism.

## Local notifications

In **Settings → Writing and sending → Notifications**, **Agent replies** starts on, **New messages** starts off, and **Show message preview** starts off. New-message notifications can cover all or selected timelines and either messages and files or files only. These choices belong to this installation. Ferry asks for system/browser permission only after an explicit choice or the first Agent turn, and does not repeatedly ask after refusal.

While **New messages** is enabled, the timeline header menu offers **Mute timeline** or **Unmute timeline** before **Auto-cleanup**, with the corresponding bell icon. This is a per-server, per-timeline preference on the current device. Muting suppresses both new-message and Agent-reply notifications, including background delivery. The action reflects the effective selection; unmuting a timeline also includes it when notifications are limited to selected timelines. Turning New messages off hides the shortcut without discarding saved mute choices.

Ferry does not notify about your own messages, old history, edits, deletions, stars or tag changes, or a timeline you are viewing. Opening a notification follows the normal switch review and preserves unsent work until you choose to discard it. A configured local lock suppresses message previews even if preview display is enabled.

Notifications read new messages from your Ferry server with the stored device credential; they send no messages and download no attachments. There is no cloud push relay. Web requires an open tab, a secure context and browser support. Android schedules a roughly 15-minute background job and can follow this device's pending Agent turn with a foreground service for at most 30 minutes. iOS uses the background refresh time the system grants. Mobile background checks can run without the foreground app, but their timing depends on the operating system; force-stop, unavailable network and restricted background execution can prevent delivery. Cursors and preferences are stored, not message bodies.

## Performance and browser updates

The Web app revalidates its packaged resources with the server so an unchanged resource can reuse its cached bytes and a changed one receives a fresh copy. Reload after a server upgrade. This does not cache private message responses as public assets.

File-group lookups use a dedicated database index. Native timeline rendering avoids redundant row work while keeping the same scroll and own-send behavior. Regression fixtures are bounded; duplicate source-shape checks are removed while interaction, recovery and protocol checks remain.

## Chat commands and menus

A connector-capable timeline can advertise a command menu and reply buttons. **Commands** fills the draft; only **Send** submits that draft. Activating an inline reply button submits its registered one-use choice immediately, without filling the composer. Recognized commands use the negotiated command form. Unknown slash text stays literal, and ordinary timelines always treat slash text as a normal message. Reading history, selecting a command, editing a message and viewing a menu never start a turn.

The server owns command availability, queue state and one-use reply choices. Stale buttons cannot silently act on a replacement item. Queue controls can keep or skip waiting work and adjust its dispatch priority without rewriting the prompt. **/abort** requests interruption of active work; **/stop** also cancels waiting work when advertised. Session changes must settle outstanding work. An uncertain send is checked by its receipt ID, never automatically submitted a second time. Controls stay unavailable until a supported online connector and operator permission are present.

## Set up an AI connector token

AI compatibility starts off. In **Settings → Integrations**, enable **AI compatibility**, then separately choose **Generate AI token**. Enabling alone reserves the managed binding but creates no credential and submits no work. At most one active AI token belongs to that binding. Install a connector that implements Ferry's protocol; pi-ferry is an example, not a required provider.

All devices can list the AI token with its issuing device and last use and can revoke it; only the issuer can regenerate it. A secret is revealed once, with a deliberate copy action. If a local lock is configured, entering its current password is required again for credential actions. An unknown write outcome requires a refreshed list before another decision.

The connector token has a separate restricted scope: it is not a device credential or a general history token. Revoking it stops future authenticated connector access. Connector conversation controls appear only with the server's managed-chat capability; setup never turns ordinary chat into an AI request.

## Chat in the Agent timeline

After AI compatibility is enabled, open the managed **Agent** timeline from the selector or Integrations. Ferry binds it by an immutable ID; an existing user-created timeline named Agent remains ordinary. Turning AI off hides the managed timeline without deleting its history. Re-enabling restores the same binding. Its protected name and identity cannot be reassigned as an ordinary timeline.

Web, Android and iOS submit deliberate text turns, advertised commands and reply choices to the connector. The connector returns attributed replies shared with the server's connected devices. **Shared on Ferry** also means the connector receives submitted turns and may forward them to its chosen service. Ferry does not select the provider or run inference. Trust the connector's processing before sending sensitive content.

An offline connector or stale permission blocks a new turn instead of rerouting it. Uncertain sends use receipt lookup. Disabling compatibility, clearing the managed history or revoking credentials invalidates stale work and buttons. Final replies remain ordinary stored history for search, favorites and export. Link previews use the existing server-wide switch, default off, with the same disclosure as every other timeline.

## Send and receive Agent files

An online connector that advertises media support can receive one ordered file set per **Send**, with an optional literal caption. Picking, dropping or recording only queues local files. Limits are 1–16 files, at most 50 MiB per file and 64 MiB together. Device uploads also obey a lower configured server file limit; connector-returned artifacts use the fixed media limits. The caption is at most 64 KiB. Separate Sends never silently combine.

Uploads are confirmed individually before the turn is submitted. Already uploaded files are shared Ferry messages and remain if turn admission fails. If an upload's outcome is unknown, inspect the timeline and discard or review the draft; Ferry does not resend the uncertain bytes or run only the caption. A rejected turn is not proof that earlier uploads disappeared.

The connector can read only the exact admitted originals for its live lease, not arbitrary history. Returned files and optional final text publish together for that lease, with Agent attribution, and keep their original bytes. Saving a result on another device uses the normal file save flow. Cancelling or deleting cannot undo bytes a connector already received or external work it already performed.

## Markdown messages

Web, Android and iOS render CommonMark and GitHub Flavored Markdown in posted text, including ordinary messages and Agent answers. Headings, emphasis, nested lists and quotes, ordered-list start numbers, code, tables, task lists and links share the same presentation in Chat, Search and Favorites. Soft line breaks stay visible; long code and tables scroll inside the message.

Creating or editing a message shows its literal Markdown source. Copy, Select text, Forward, search and export retain that original text. Raw HTML stays literal; Markdown images offer an explicit safe link instead of downloading automatically. Link previews keep their existing opt-ins and dismissal rules. See [Markdown in displayed messages](message-markdown.md) for the dialect, resource boundaries and acceptance examples.

## Connector status

Integrations shows a green or red dot beside the connector's online/offline text on Web, Android and iOS. It reflects Ferry's current connector observation, not device presence or a promise that a model will complete the next task. Refresh after a connection change; an unavailable or stale descriptor cannot authorize a new turn.

## The empty Agent timeline

An empty managed Agent timeline on Web explains that you can write to the connector or type **/** for its commands, then press **Send**. It does not offer the ordinary device-connection guide. Ordinary empty timelines keep **Connect another device**. The guide follows actual empty history and sends nothing by itself.

## Live Agent activity

A compatible connector can publish transient progress for a claimed turn: thinking text, tool calls with their inputs and outputs, and the answer so far. Web, Android and iOS display it while an authorized operator views the managed timeline. Expand a tool to inspect its details. The connector chooses what to publish, and every operator with access to that timeline can see it.

When the final reply arrives, the client keeps the observed work in a collapsed **Activity** disclosure under that reply. This is presentation for the current view, not permanent chat history. The client can keep up to 32 observed summaries until the view resets or an entry is evicted. Server progress lives only in memory: completed snapshots are available for up to 120 seconds, may be evicted sooner, and expire on the next read or write. A server restart clears that server state. Progress is not searched, exported or backed up. Leaving or locking the view stops active progress reads. Progress never renews a lease, changes job authority or replaces final result publication; a missing progress snapshot is not a failed or completed turn.

## Remove a generated link preview

The text editor can remove an individual generated card while preserving its source URL. Save shares the dismissal with updated clients; Cancel changes nothing. An older client omitting the new field cannot clear a saved dismissal. This changes generated cards, not file attachment bytes ([Editing contract](text-editing.md#remove-a-preview)).
## Read and restore text revisions

The text editor lists retained versions and lets a selected version fill the current draft. Save remains explicit and version checked; the original sender and timeline position remain intact. Deletion and cleanup remove retained revisions, and an upgrade cannot reconstruct text discarded by an older server ([Editing contract](text-editing.md#read-and-restore-edit-history)).
