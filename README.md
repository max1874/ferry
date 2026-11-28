# Ferry

[简体中文](README.zh-Hans.md) · [Xalalau/ferry](https://github.com/Xalalau/ferry) · [Setup & backup guide](docs/fork-guide.md)

A chat for your own devices: send text, links and files from your phone and pick them up on your computer. Your server keeps the history on your **trusted LAN**. A browser is enough; Ferry never watches your clipboard.

[![Ferry Web sharing example files between a desktop and a phone browser](docs/images/fork/showcase.en.png)](docs/demo.en.gif)

[Watch the Web demo](docs/demo.en.gif) · [Browse the feature gallery](docs/whats-new.md)

## Run with Docker

New install (Git + Docker Compose v2):

```sh
git clone https://github.com/Xalalau/ferry.git
cd ferry
docker compose up -d --build
```

Open **<http://127.0.0.1:42817>**. The [Compose file](compose.yaml) builds the server and Web app **from this fork**, not an upstream release image. Already running Ferry? [Back up before updating](docs/fork-guide.md#update-and-back-up).

**Connect a phone:** copy [`.env.example`](.env.example) to `.env`, set `FERRY_HOST_IP` to the computer’s **private LAN IP** and rerun the last command. Open that address on the computer (e.g. `http://192.168.1.20:42817`); scan **Devices → Connect another device** from the same Wi-Fi. Don’t expose Ferry to the Internet.

## What this fork adds

Compared with [upstream Ferry](https://github.com/max1874/ferry) at `b19c349`. LAN chat, QR joining, sending original files, viewing a single photo, recalling one message, and backing up the server were already there. The screenshots below show the **Web** (browser) app using example content. Native controls differ; the iOS port was source-reviewed only.

[Full-size chat screenshot](docs/images/fork/overview.png) · [What’s new in pictures: ten feature groups](docs/whats-new.md)

### Use the Web sidebar

- To collapse the sidebar, use the toggle to the right of your profile name. When the sidebar is compact, the toggle replaces your avatar; use it to expand again. On desktop, Ferry remembers your choice in this browser. At 640 px wide or less, expanding the sidebar opens a temporary overlay without changing your desktop preference.
- **Settings** stays with the navigation, with a gap before the server status below it. Hover over **Local**, focus it with the keyboard, or tap it to see the [server notice](docs/images/fork/server-notice.png): “Your data stays on this Ferry server.” In compact mode, use the server icon instead. The notice is hidden otherwise.

### Choose a shared timeline (Web)

- In the expanded sidebar, use the dropdown below your avatar. The compact sidebar instead has a **Choose timeline** icon just below the toggle. It opens a dialog with the same dropdown and buttons. These controls stay out of the chat header. Selecting a name switches this tab only.
- On browsers that support a customizable select, the [open timeline list](docs/images/fork/timeline-picker.png) follows Ferry’s theme. A long name may end in an ellipsis when closed, but wraps in the open list. Other browsers use their usual system picker.
- Two small buttons are stacked beside the name. The upper **+** lets you name and open a new timeline. The lower **−** asks you to confirm removal of the selected timeline. On **Default**, **−** stays visible but is disabled.
- **Timeline**, **Search**, **Favorites** and **Export** use the timeline you opened. **Devices** and the shared join password apply to the whole server. Your profile and display preferences stay the same across timelines on this installation.
- Timelines are not private rooms: anyone joined to this server can open any of them in the Web app. Use **Default** to share with older clients and the native apps; the CLI exporter reads only Default too.

### Send files

- Send a file up to **512 MiB** instead of 64 MiB.
- [Pick several photos, videos or documents](docs/images/fork/queue.png) at once, or drag files into the chat.
- Review the queue and remove individual files before pressing **Send**.
- If a transfer fails, [retry the remaining files](docs/images/fork/retry-queue.png) without resending those already confirmed.
- On Android, cancel preparation or stop after the current file. The iOS source includes those controls, multi-select from Photos and a cancel button for file downloads.

### Write and edit

- Above the 64 KiB text-message limit, Ferry can ask before queuing the pasted text as a `.txt` file, queue it directly, or leave it as text. Pasting never sends.
- **Web:** open [Settings → Writing and sending](docs/images/fork/paste-options.png). Under **Physical keyboard**, Enter sends and Shift+Enter adds a line by default. Choose Ctrl/⌘+Enter to send if you want Enter to add a line instead.
- [Correct a text message after sending it](docs/images/fork/edit.png), even from another joined device. It stays in its original place, with the original sender and time.
- See who last edited a message. If two devices edit at once, [compare your draft with the newer text](docs/images/fork/edit-conflict.png) before saving.

### Organize messages and files

- [See files sent together in one group](docs/images/fork/batch.png). Collapse or expand it, or turn grouping off. Photos appear in a grid; each file remains separate.
- [Open actions on a message](docs/images/fork/context-menu.png) by right-clicking or holding it. On Web you can also use the keyboard; the outline shows exactly what you’re acting on.
- [Recall several messages at once](docs/images/fork/recall.png). Select them without shifting the chat, check the count and confirm. If only some fail, retry just those.
- **Web:** [star, unstar or delete a whole group](docs/images/fork/group-actions.png). Opening a file’s menu still acts on that file alone.
- **Web:** select or clear a group with one checkbox, even when collapsed. A dash means only some files are selected.

### Empty one timeline (Web)

- To start fresh but keep the timeline, choose **Clear history** beside **Select messages**. This recalls **all** its messages, attachments and stars for everyone, not just what you can see. To remove a named timeline as well as its contents, use **−** beside its name instead. Default can be cleared but not removed.
- For either action, [check the timeline name and message count](docs/images/fork/clear-history.png). Type `Delete all` exactly, then confirm. If the contents changed, close the dialog and review the timeline again. Other timelines and copies already downloaded or backed up are unaffected.

### Find things again

- [Search the selected timeline’s entire history](docs/images/fork/search.png) for text, a link or a filename, not just the messages already on screen. Ferry doesn’t search inside attachments.
- Filter by text, links, images or other files. You can [browse one type without entering a search term](docs/images/fork/search-by-type.png).
- Jump from a search result directly to the original message, however old it is.
- [Star messages and files](docs/images/fork/favorites.png) to find them in that timeline’s Favorites on another device. Unstarring keeps the message; on Web, Ferry asks first.
- See photos, link previews and file groups directly in Search and Favorites. If only two files from a group match, only those two appear or take part in a group action.

### Browse photos

- Choose whether images preview in the chat automatically or only when tapped. Images over **8 MiB** are download-only.
- **Web:** [browse the photos in the current chat, search or favorites view](docs/images/fork/image-gallery.png) with the side arrows or keyboard. The arrows wrap from the last photo to the first.
- **Web:** pick a photo from the bottom thumbnail strip. The current photo stays centered, even at either end.
- **Web:** save the photo you’re currently viewing with its original filename and quality, or save one attachment straight from its message menu.

### Preview links and play videos

- Open links directly inside a text message; copying the message still gives you the original text.
- [See a website’s title, description and image](docs/images/fork/card.png) when available, including for GitHub repositories. If there’s nothing useful to show, only the link appears.
- See a YouTube video’s published title and thumbnail for regular links, Shorts and `youtu.be` links. Turn off video previews separately, or choose **Address only** to turn off all link previews.
- **Web:** click a video title to open its original YouTube page, or click its thumbnail to play it inside the chat. Nothing plays before you choose. Some videos don’t allow embedding.
- **Web:** read up to two lines of the video’s published description below the thumbnail or player. [Privacy](PRIVACY.md) explains when a preview contacts an outside site.

### Export and download

- Export a readable `conversation.txt` with dates, senders, current text, last editors, stars and links to the original attachments in `files/`.
- [Update an existing export folder](docs/images/fork/export.png). Even after reopening Ferry, it skips verified copies, keeps unrelated files and preserves earlier `conversa.txt` exports. Use a browser with writable folder access or the Android folder picker. The iOS source also includes a folder exporter.
- **Web:** download just the conversation text, without attachments.
- **Web:** choose an original by filename in the download list; the icon shows the file type. File sizes appear immediately. Hover over a supported image to preview it.
- **Web:** [download the entire conversation as one ZIP](docs/images/fork/export-browser.png), even without a folder picker. It includes the transcript and all remaining attachments.
- **Web:** download just one group as a ZIP: up to 200 original files shown in that view, without the transcript or other files.
- Neither ZIP is compressed or left on the server, even temporarily. These are readable copies, not backups for restoring Ferry.
- Use the [command-line exporter](cmd/ferry-export/) to update an export folder without opening a browser, including on a plain HTTP LAN connection. It exports Default; use Web Export for a named timeline.

### Personalize your chat

- Give this installation a [local nickname and photo](docs/images/fork/settings.png). They don’t rename the device in other people’s chat. On Web, expand the sidebar and select your avatar, or go straight to **Settings → Local profile**.
- **Web:** enlarge your saved avatar. For a replacement, [move, zoom or rotate the photo](docs/images/fork/profile-crop.png) while seeing the dimmed area outside the frame. Only **Save** changes the avatar; nothing is uploaded.
- Choose a light or dark theme instead of following the system.
- Change message text size and choose compact or comfortable spacing independently.
- Preview [appearance](docs/images/fork/appearance-preview.png) and [timeline settings](docs/images/fork/timeline-content.png) on sample messages without touching your chat.
- **Web:** the composer sits near the bottom. Sender and editor details remain available beside the timestamp.

### Protect access

- Set a [local opening password](docs/images/fork/passwords.png) so someone opening Ferry on this installation can’t immediately read the chat. It is separate from the shared password for joining the server; neither encrypts files.
- In the Android app, enabling the local lock hides the chat from the recent-apps preview.
- Manage the shared join password in Android or Web Settings. An empty field no longer removes protection by accident: removing the shared password asks for confirmation; changing or removing the local one requires the current password.

### Run the fork or connect another tool

- The default Docker setup builds **your checkout**, not the original project’s release. The [migration guide](docs/fork-guide.md#update-and-back-up) shows how to keep an existing chat when switching.
- For integrations, the [API](api/openapi.yaml) lets a client search history, follow edits and stars, request previews and export a consistent copy. A device can also check the transfer status of its individual download links; that doesn’t prove the browser saved the file.

**Native apps:** [Android App](android/) (8+) and [iOS project](ios/Ferry/Ferry.xcodeproj) (26+). Build the native clients from this checkout; their controls differ from the Web app’s. The iOS port was **source-reviewed only**, not built or tested.

[CLI export & native build instructions](docs/fork-guide.md) · [Security](SECURITY.md) · [Privacy](PRIVACY.md) · [Contributing](CONTRIBUTING.md). Ferry is licensed under the [MIT License](LICENSE).
