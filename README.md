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

Messages from **this device** appear on the **right**; messages from **other devices** appear on the **left**. A group of attachments follows the same rule.

| Action | Compared with [upstream Ferry](https://github.com/max1874/ferry) |
| --- | --- |
| Send | [Drop or pick files](docs/images/fork/queue.png) up to **512 MiB each**. Only **Send** publishes; retry skips acknowledged files. Files sent together share [one expanded bubble](docs/images/fork/batch.png), with a mosaic for photos. [Long pastes](docs/images/fork/paste-options.png) can become a queued `.txt` instead of being cut off. |
| Organize | [Right-click or long-press](docs/images/fork/context-menu.png) for actions like [Edit](docs/images/fork/edit.png). For [bulk deletion](docs/images/fork/recall.png), use **Select messages** and confirm. You can [search all history](docs/images/fork/search.png) by text, URL or filename and jump to the original. [Favorites](docs/images/fork/favorites.png) sync across devices. Web asks before removing a star; the context menu highlights the message it acts on. Search and Favorites use the chat’s message layout and preview settings. |
| Save | [Incremental export](docs/images/fork/export.png) updates a transcript and skips saved attachments. No folder picker? [Download all (.zip)](docs/images/fork/export-browser.png) saves `conversation.txt` and the original attachments in one browser download. Ferry streams the ZIP **without compressing or storing it on the server**. Need just one file? Hover or focus it in the download list to preview it, then choose whether to save it. |
| Personalize | Select your profile picture to open [Local profile in Settings](docs/images/fork/settings.png), where you can see it at a larger size, replace it or remove it. Preview [appearance](docs/images/fork/appearance-preview.png) and [timeline settings](docs/images/fork/timeline-content.png) before returning to chat. The [local and server passwords](docs/images/fork/passwords.png) are separate; neither encrypts files. [Link previews](docs/images/fork/card.png) show the available title, description or image automatically; YouTube videos can show their published title and thumbnail. If nothing is available, only the clickable link remains. Choose **Address only** to disable these requests. |

**Native apps:** [Android App](android/) (8+) and [iOS project](ios/Ferry/Ferry.xcodeproj) (26+). Build from this checkout for the fork’s features. The iOS port was **source-reviewed only**, not built or tested.

[CLI export & native build instructions](docs/fork-guide.md) · [Security](SECURITY.md) · [Privacy](PRIVACY.md) · [Contributing](CONTRIBUTING.md). Ferry is licensed under the [MIT License](LICENSE).
