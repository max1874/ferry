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

[![The fork’s Web chat: an edited message, grouped files and two attachments waiting to send](docs/images/fork/overview.png)](docs/images/fork/overview.png)

| Action | Compared with [upstream Ferry](https://github.com/max1874/ferry) |
| --- | --- |
| Send | [Drop or pick files](docs/images/fork/queue.png) up to **512 MiB each**. Only **Send** publishes; retry skips acknowledged files. [Group a single send](docs/images/fork/batch.png) without losing individual actions. [Long pastes](docs/images/fork/paste-options.png) can become a queued `.txt` instead of being cut off. |
| Organize | [Edit text in place](docs/images/fork/edit.png), [recall multiple items](docs/images/fork/recall.png) with one confirmation, [search all history](docs/images/fork/search.png) by text, URL or filename and jump to the original. [Favorites](docs/images/fork/favorites.png) sync across devices. |
| Save | [Incremental export](docs/images/fork/export.png) updates one text transcript and saves only missing attachments as individual files. No ZIP. |
| Personalize | [Settings](docs/images/fork/settings.png) control the local name/photo, appearance, actions and previews. The local opening password is separate from the server’s join password; neither encrypts files. [YouTube/GitHub cards](docs/images/fork/card.png) are built locally; YouTube thumbnails load only on request. |

**Native apps:** [Android App](android/) (8+) and [iOS project](ios/Ferry/Ferry.xcodeproj) (26+). Build from this checkout for the fork’s features. The iOS port was **source-reviewed only**, not built or tested.

[CLI export & native build instructions](docs/fork-guide.md) · [Security](SECURITY.md) · [Privacy](PRIVACY.md) · [Contributing](CONTRIBUTING.md). Ferry is licensed under the [MIT License](LICENSE).
