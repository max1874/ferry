# Ferry

[简体中文](README.zh-Hans.md) · [Xalalau/ferry](https://github.com/Xalalau/ferry) · [Setup & backup guide](docs/fork-guide.md)

A chat for your own devices: send text, links and files from your phone and pick them up on your computer. Your server keeps the history on your **trusted LAN**. A browser is enough; Ferry never watches your clipboard.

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

[![Web chat with a group of sent files on the right and a reply from another device on the left](docs/images/fork/overview.png)](docs/images/fork/overview.png)

Messages from **this device** appear on the **right**; messages from **other devices** appear on the **left**. Attachment groups follow the same rule. “Your data stays on this Ferry server.” now appears in smaller type under **Ferry Server** (select its icon in the compact sidebar). It refers to stored chat history; [link previews](PRIVACY.md) can still contact outside sites.

| Action | Compared with [upstream Ferry](https://github.com/max1874/ferry) |
| --- | --- |
| Send | [Drop or pick files](docs/images/fork/queue.png) up to **512 MiB each**. Only **Send** publishes; retry skips acknowledged files. Files sent together share [one expanded bubble](docs/images/fork/batch.png), with a mosaic for photos. [Long pastes](docs/images/fork/paste-options.png) can become a queued `.txt` instead of being cut off. |
| Organize | [Right-click or long-press a message](docs/images/fork/context-menu.png) for actions like [Edit](docs/images/fork/edit.png). Use [the group header or background](docs/images/fork/group-actions.png) to save, favorite, unfavorite or delete the displayed files together; a tile targets just one. In [Select messages](docs/images/fork/recall.png), the group checkbox shows none, some or all selected. Unstarring or deleting a group asks you to confirm the affected count. |
| Find and browse | [Search all history](docs/images/fork/search.png) by text, URL or filename, or open shared [Favorites](docs/images/fork/favorites.png). Group actions here leave nonmatching or unstarred siblings alone. Open a photo and use the side arrows, arrow keys or [thumbnail strip](docs/images/fork/image-gallery.png) to browse eligible attachments in that view. **Save** downloads the displayed original. |
| Save | **Save group** downloads only that group’s displayed original files in a streamed ZIP, without a transcript. [Incremental export](docs/images/fork/export.png) updates a transcript and skips saved attachments. No folder picker? [Download all (.zip)](docs/images/fork/export-browser.png) saves `conversation.txt` and the original attachments in one browser download. Ferry streams the ZIP **without compressing or storing it on the server**. Need just one file? Hover or focus it in the download list to preview it, then choose whether to save it. |
| Personalize | Open [Local profile](docs/images/fork/settings.png) from your avatar. Choose a photo, [pan, zoom or rotate](docs/images/fork/profile-crop.png), then **Save** the crop in this browser or **Cancel** to keep your old avatar. Nothing is uploaded. Preview [appearance](docs/images/fork/appearance-preview.png) and [timeline settings](docs/images/fork/timeline-content.png). The [local and server passwords](docs/images/fork/passwords.png) are separate; neither encrypts files. |
| Preview links | [Link cards](docs/images/fork/card.png) can fetch metadata automatically. For a supported YouTube link, the published title opens the original video; activating the thumbnail loads a privacy-enhanced YouTube player **in the chat**. A description appears below the media when available. **Address only** turns off these previews. |

These controls are described for the **Web app**. The screenshots use example content, not live publisher media. Embedded playback depends on the video, browser and network; the original link remains available.

**Native apps:** [Android App](android/) (8+) and [iOS project](ios/Ferry/Ferry.xcodeproj) (26+). Build the native clients from this checkout; their controls differ from the Web app’s. The iOS port was **source-reviewed only**, not built or tested.

[CLI export & native build instructions](docs/fork-guide.md) · [Security](SECURITY.md) · [Privacy](PRIVACY.md) · [Contributing](CONTRIBUTING.md). Ferry is licensed under the [MIT License](LICENSE).
