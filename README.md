<p align="center">
  <img alt="Go 1.26" src="https://img.shields.io/badge/Go-1.26-00ADD8?logo=go&amp;logoColor=white">
  <img alt="iOS 26+" src="https://img.shields.io/badge/iOS-26%2B-111827?logo=apple">
  <img alt="Android 8+" src="https://img.shields.io/badge/Android-8%2B-3DDC84?logo=android&amp;logoColor=white">
  <img alt="MIT License" src="https://img.shields.io/badge/license-MIT-22c55e">
  <img alt="No cloud account" src="https://img.shields.io/badge/cloud%20account-none-06b6d4">
</p>

# Ferry

[简体中文](README.zh-Hans.md) · [Quick start](#quick-start) · [Features](#features) · [Troubleshooting](#troubleshooting)

Ferry is a chat for your own devices on a **trusted private network**. Send a link from your phone and copy it on your computer, or send a photo back at its original quality. One Go process serves the Web app and API and keeps the history and files on your server. A browser is enough: no cloud account, no automatic clipboard monitoring.

[![Ferry on desktop (left) playing a video and on mobile web (right) showing shared photos. The same views appear in light mode above and dark mode below.](docs/images/features/showcase.en.png)](docs/images/features/showcase.en.png)

[Watch the Web demo](docs/demo.en.gif) · [Try the interactive demo](https://max1874.com/ferry/) · [Browse the feature gallery](docs/whats-new.md)

## Features

- **Connect your devices.** Open Ferry’s address in a browser or scan its QR code on the same Wi-Fi. Set an optional shared password for new joins, see which devices have joined, and revoke a device when you no longer use it. The [native apps](#native-apps) are optional.
- **Pass text and links between screens.** Paste a note, URL or command into chat, press Send, then copy it on another device. The conversation stays on the server so you can pick it up later. Edit sent text, recall one or several messages, or queue a long paste as a `.txt` attachment. A message can carry an [expiry](docs/user-guide.md#send-a-message-that-expires), and a timeline can clean up messages past a chosen age; the server then deletes them for every device.
- **Share original files.** Pick or drop photos, videos and documents into the send queue. Review them before sending and retry the remaining items if a transfer stops. Files sent together can appear as one group; each keeps its name and quality and can be downloaded separately. Record a voice note, or use the camera in a native app built from current source. Stop recording or confirm a capture to queue it; nothing is posted until you send. The Web microphone needs HTTPS or localhost; on a plain HTTP LAN address, choose an audio file instead. On Web, play supported audio and video inline or save the original. MKV files are download-only.
- **Browse photos and links.** Preview a photo inline or open the Web gallery to browse and save originals. Link cards can show a site’s title and thumbnail. A YouTube link opens the original page; selecting its thumbnail can play the video in chat. Choose **Address only** if you don’t want external preview requests.
- **Find and organize your history.** Use the funnel above the Web chat to browse **Media, Files, Links, Music, Voice or GIFs** across the whole timeline, several at once, and narrow them by tag with the button beside it. Clearing the filters restores your place and draft; the ↓ above the composer returns to the latest message. To find a particular phrase or filename, use **Search**; to keep an item handy across devices, give it a star, or label messages and file groups with shared [tags](docs/user-guide.md#tag-messages-and-file-groups). Keep separate [timelines](docs/user-guide.md#work-in-a-shared-timeline-web) for different projects. They share the same joined devices; they are not private rooms. Native apps built from current source switch timelines from their menu.
- **Make the chat yours.** Set a nickname for this installation and a photo that the other devices see beside your messages (Web, current source), choose a theme, and adjust text size and spacing. On Web, collapse the sidebar or choose whether Enter sends or starts a new line. The ring around the server icon shows how full the **server’s attachment disk** is; focus or tap it for the numbers. An optional local password locks the chat screen on that device; it doesn’t encrypt files or replace the server’s join password. Optional [notifications](docs/user-guide.md#get-notified) tell you about an Agent reply or new messages. Each client checks your server itself, with no push service, so a browser notifies only while a Ferry tab is open.
- **Keep a copy or restore your server.** [Export a conversation](docs/user-guide.md#export-the-full-conversation) as a readable transcript with its original files, update an export folder incrementally, or download a timeline or file group as a ZIP on Web. The [CLI](cmd/ferry-export/) exports Default; the [HTTP API](api/openapi.yaml) supports other tools. To restore history, files and device access together, use a [server backup](#upgrade-and-back-up), not an export.
- **Connect a tool.** In Web **Settings → Integrations → Manage API tokens**, issue an **API token** for read-only or read-and-write access to shared content. These tokens cannot run an AI connector.
- **Chat with an AI connector.** In **Settings → Integrations**, enable [**AI compatibility**](docs/user-guide.md#ai-compatibility) and choose **Generate AI token**. Give it to a trusted connector, choose **Open Agent**, then send a message directly—no `/ask`. Prompts and replies are shared; the connector decides where to process them. With a media-capable connector, [send selected files with an optional caption and receive file results](docs/user-guide.md#send-files-to-the-connector). Default and other timelines stay ordinary chats. See the [protocol and runnable Python example](docs/ai-connector-protocol.md), or use [pi-ferry](https://github.com/xalalau/pi-ferry) to connect Pi. AI is off by default; turning it off again hides Agent without deleting its history.

The [user guide](docs/user-guide.md) covers controls and platform limits. This overview describes the current source; for features in a published build, see its [release notes](https://github.com/max1874/ferry/releases).

## Quick start

Choose **one** of the Docker installations below. Both run the Server and Web app on a computer that stays on and has Docker with Compose v2. Start in an empty directory for a new install. **Already running Ferry?** [Back up before upgrading or switching to a source build](#upgrade-and-back-up).

### Install the published Docker image

Download the Docker Compose bundle from Ferry’s [latest stable release](https://github.com/max1874/ferry/releases/latest), **not** GitHub’s source archive. No Git, Go or local build is needed. The following commands are for [v1.0.5](docs/releases/1.0.5.md); when a newer release appears, use its bundle and matching image together.

```sh
curl -fLO https://github.com/max1874/ferry/releases/download/v1.0.5/ferry-1.0.5-docker-compose.tar.gz
tar -xzf ferry-1.0.5-docker-compose.tar.gz
cd ferry
cp .env.example .env
docker compose up -d
docker compose logs --tail=50 ferry
```

Keep the extracted layout: `compose.yaml`, `.env.example` and `scripts/ferry-data.sh`. Compose pulls `ghcr.io/max1874/ferry:1.0.5` for `linux/amd64` or `linux/arm64`. This release supports files up to 64 MiB each. For 512 MiB transfers, named timelines, search or conversation export, use a source revision that includes them.

### Build the image from source

To run an unreleased feature, build the revision that contains it. Copy the clone URL from this repository’s **Code** menu and clone it with Git. For a pull request, check out its head revision first. From the root of a fresh checkout:

```sh
cp .env.example .env
docker compose -f compose.yaml -f compose.build.yaml up -d --build
docker compose logs --tail=50 ferry
```

In this source tree the [default Compose file](compose.yaml) already builds locally, so `docker compose up -d --build` is equivalent if you don’t use overrides. If you use a custom override, include it last when passing `-f`. To update a source installation, back up, update the checkout and rebuild; `docker compose pull` does not update source code. You can also [run Ferry directly with Go](docs/user-guide.md#other-ways-to-run).

### Your first transfer between two devices

1. Open **<http://127.0.0.1:42817>** on the server computer for local-only use. To connect a phone, set `FERRY_HOST_IP` in `.env` to the computer’s **private LAN IP** (e.g. `192.168.1.20`) and run the same Compose `up` command again. To find the IP: `hostname -I` on Linux, `ipconfig getifaddr en0` for Wi-Fi on most Macs, or `ipconfig` on Windows.
2. Open the **LAN address** on the computer (e.g. `http://192.168.1.20:42817`), then **Devices → Connect another device**. Scan the QR code from a phone on the same Wi-Fi, or type the LAN URL in its browser. The phone joins directly unless a shared join password is set.
3. Send a line of text from the phone and choose **Copy** on the computer. In the current Web app, right-click or long-press the message to open its menu; in v1.0.5, look beneath the message. Send a photo or file back and open or download it on the phone.

### Deploy with your agent

If you prefer assisted installation, give this prompt to an agent that can run commands on the server computer:

> Install Ferry from the latest stable release at https://github.com/max1874/ferry/releases/latest using its Compose bundle and matching published image. Check Docker, Compose v2, CPU architecture, port availability and existing data first. Ask before installing dependencies or choosing between private networks; back up an existing installation before upgrading. Keep Ferry on my trusted LAN, do not expose it to the Internet or disable the firewall. Verify the container, logs and HTTP response, tell me the version, directory, URL and backup command, then guide me through a real phone-to-computer transfer. Distinguish what you verified from anything I still need to do on my phone.

## Upgrade and back up

Back up **before** changing the image or letting a newer server open the live data. From the existing deployment directory, with its current `.env`, overrides, Compose project name and volume, stop writes and choose a **new**, private backup filename. If you normally pass `-f` overrides, export the equivalent `COMPOSE_FILE` first so the backup helper uses the same configuration:

```sh
docker compose stop ferry
scripts/ferry-data.sh backup ../ferry-before-upgrade.tar.gz
```

- **Updating a published image:** after the backup succeeds, set `FERRY_IMAGE` in the release bundle’s `.env` to the exact image in the new release notes. Run `docker compose pull`, `docker compose up -d` and `docker compose logs --tail=50 ferry`.
- **Switching to or updating a source build:** keep the same data volume. The timeline migration preserves existing history in Default. Follow the [migration and restore guide](docs/user-guide.md#update-and-back-up); **never start an older binary against a migrated database**. Roll back with the matching pre-upgrade backup, not an export or ZIP. Never use `docker compose down -v` when preserving data.

## Troubleshooting

| Symptom | What to check |
| --- | --- |
| The phone can’t connect, or Devices has no QR code | `127.0.0.1` is local to each device. Set `FERRY_HOST_IP` to the server’s private IP, recreate the service, and open the LAN URL on the computer. Check guest Wi-Fi isolation and the LAN firewall rule. |
| Port already allocated | Set another `FERRY_PORT` in `.env`, recreate the service and open the new port. |
| More than one container IP, or proxy returns `421 invalid_host` | Set `FERRY_LISTEN_HOST` for multiple container networks. For a private TLS proxy, set the exact `FERRY_TRUSTED_ORIGIN` and preserve `Host`. See [Docker network and proxy settings](docs/docker-deployment.md#listen-address-options). |
| `docker compose pull` reports no matching manifest | The published image targets 64-bit `amd64` and `arm64`. Check the host architecture; for a source build use the checkout, not the release bundle. |
| A large attachment is visible in the Web app but not on a v1.0.5 client | The legacy Default feed omits files over 64 MiB so older clients can still receive the next messages. Open the current Web app to download the original. |

## Native apps

The Web app needs no installation on the phone. The [FerryDrop App Store release](https://apps.apple.com/us/app/ferrydrop/id6810960820) for iOS 26+ and the [signed Android APK](https://github.com/max1874/ferry/releases/latest) for Android 8+ are published clients. Features added after those releases require a newer build. To try them, see the [native build instructions](docs/user-guide.md#other-ways-to-run) for the [Android App](android/) or [iOS app](ios/Ferry/Ferry.xcodeproj). The unreleased iOS changes were reviewed in source only, not built or tested.

## Development

Read [Contributing](CONTRIBUTING.md) and the [product boundaries](docs/product-core.md) before proposing a change. The [CI workflow](.github/workflows/ci.yml) is started manually, not on every PR. The [release process](docs/release-process.md) explains how a verified candidate becomes a published image and bundle.

## Security

Ferry uses plain HTTP on a **trusted private network**. Don’t expose it to the public Internet. Joined devices are trusted peers: any of them can recall a message or set a timeline to clean up old ones, but recall cannot erase copies already downloaded or backed up. Link cards are on by default in the current source; choose **Settings → Timeline content → Supported links → Address only** to avoid external preview requests. See [Security](SECURITY.md) and [Privacy](PRIVACY.md).

## License

Ferry is licensed under the [MIT License](LICENSE). The Web app also includes [Tabler Icons](internal/webui/assets/tabler-icons-LICENSE.txt) and the [QR Code generator](internal/webui/assets/qrcodegen-LICENSE.txt), both under the MIT License.
