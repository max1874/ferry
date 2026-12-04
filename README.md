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

| Desktop | Narrow screen |
| --- | --- |
| [![Desktop, light theme](docs/images/features/showcase-desktop-light.png)](docs/images/features/showcase-desktop-light.png) | [![Narrow screen, light theme](docs/images/features/showcase-narrow-light.png)](docs/images/features/showcase-narrow-light.png) |
| [![Desktop, dark theme](docs/images/features/showcase-desktop-dark.png)](docs/images/features/showcase-desktop-dark.png) | [![Narrow screen, dark theme](docs/images/features/showcase-narrow-dark.png)](docs/images/features/showcase-narrow-dark.png) |

[Watch the Web demo](docs/demo.en.gif) · [Try the interactive demo](https://max1874.com/ferry/) · [Browse the feature gallery](docs/whats-new.md)

## Features

- **Connect your devices.** Open Ferry’s address in a browser or scan its QR code on the same Wi-Fi. Set an optional shared password for new joins, see which devices have joined, and revoke a device when you no longer use it. The [native apps](#native-apps) are optional.
- **Pass text and links between screens.** Paste a note, URL or command into chat, press Send, then copy it on another device. The conversation stays on the server so you can pick it up later. Edit sent text, delete one or [several messages](docs/message-recall.md#recalling-several-messages-current-source), or queue a long paste as a `.txt` attachment. A message can carry an [expiry](docs/user-guide.md#send-a-message-that-expires), and a timeline can clean up messages past a chosen age; the server then deletes them for every device.
- **Share original files.** Pick or drop photos, videos and documents into the send queue. Review them before sending and retry the remaining items if a transfer stops. Files sent together can appear as one group; each keeps its name and quality and can be downloaded separately. iOS Photos supplies the system picker’s current representation, which can be re-encoded; Ferry preserves the bytes it receives. The maximum file size is a server setting, 512 MiB by default and up to 56 GiB, that any joined device can change in Settings. Record a voice note, or use the camera in a native app built from current source. Stop recording or confirm a capture to queue it; nothing is posted until you send. The Web microphone needs HTTPS or localhost; on a plain HTTP LAN address, choose an audio file instead. On Web, play supported audio and video inline or save the original. MKV files are download-only.
- **Browse photos and links.** Preview a photo inline or open the Web gallery to browse and save originals. HEIC and HEIF photos use a server-rendered JPEG preview; saving or downloading still gives the original file. Link cards can show a site’s title and thumbnail. A YouTube link opens the original page; selecting its thumbnail can play the video in chat. Previews start off for the whole server; enable them in **Settings → This server** only after reviewing the publisher notice. The switch applies to every connected device.
- **Find and organize your history.** Use the funnel above the Web chat to browse **Media, Files, Links, Music, Voice or GIFs** across the whole timeline, several at once, and narrow them by tag with the button beside it. **Reset filters** clears both at once, and clearing the filters restores your place and draft. While you read older messages, new ones don’t move the page, your own sends included; the ↓ above the composer returns to the latest message. To find a particular phrase or filename, use **Search**; to keep an item handy across devices, give it a star, or label messages and file groups with shared [tags](docs/user-guide.md#tag-messages-and-file-groups). Keep separate [timelines](docs/user-guide.md#work-in-a-shared-timeline-web) for different projects. They share the same joined devices; they are not private rooms. Native apps built from current source switch timelines from their menu.
- **Make the chat yours.** Set a name and a photo that the other devices see beside your messages (Web, Android and iOS, current source), choose a theme, and adjust text size and spacing. On Web, collapse the sidebar or choose whether Enter sends or starts a new line. The ring around the server icon shows how full the **server’s attachment disk** is; focus or tap it for the numbers. An optional local password locks the chat screen on that device; it doesn’t encrypt files or replace the server’s join password. Optional [notifications](docs/user-guide.md#get-notified) tell you about new messages. Each client checks your server itself, with no push service, so a browser notifies only while a Ferry tab is open.
- **Keep a copy or restore your server.** [Export a conversation](docs/user-guide.md#export-the-full-conversation) as a readable transcript with its original files, update an export folder incrementally, or download a timeline or file group as a ZIP on Web, Android and iOS. The [CLI](cmd/ferry-export/) exports Default; the [HTTP API](api/openapi.yaml) supports other tools. To restore history, files and device access together, use a [server backup](#upgrade-and-back-up), not an export.
- **Connect a tool.** In Web **Settings → Integrations → Manage API tokens**, issue an **API token** for read-only or read-and-write access to shared content. Every connected device can list and revoke them; only the issuing device can regenerate a token.
- **Talk to your own connector.** Enable optional [AI compatibility](docs/user-guide.md#use-the-agent-timeline), issue a dedicated AI token and connect a trusted worker to the shared Agent timeline. Ferry supplies the conversation and delivery protocol; you choose and run the processor. Ordinary history is not automatically sent to it.

The [user guide](docs/user-guide.md) covers controls and platform limits; the [history, files and media guide](docs/features.md) describes the integrated upstream workflows. This overview describes the current source; for features in a published build, see its [release notes](https://github.com/max1874/ferry/releases).

## Quick start

Choose **one** of the Docker installations below. Both run the Server and Web app on a computer that stays on and has Docker with Compose v2. Start in an empty directory for a new install. **Already running Ferry?** [Back up before upgrading or switching to a source build](#upgrade-and-back-up).

### Install the published Docker image

Download the Docker Compose bundle from Ferry’s [latest stable release](https://github.com/max1874/ferry/releases/latest), **not** GitHub’s source archive. No Git, Go or local build is needed. The following commands are for [v1.0.6](docs/releases/1.0.6.md); when a newer release appears, use its bundle and matching image together.

```sh
curl -fLO https://github.com/max1874/ferry/releases/download/v1.0.6/ferry-1.0.6-docker-compose.tar.gz
tar -xzf ferry-1.0.6-docker-compose.tar.gz
cd ferry
cp .env.example .env
docker compose up -d
docker compose logs --tail=50 ferry
```

Keep the extracted layout: `compose.yaml`, `.env.example` and `scripts/ferry-data.sh`. Compose pulls `ghcr.io/max1874/ferry:1.0.6` for `linux/amd64` or `linux/arm64`. This release supports files up to 64 MiB each. For larger files (512 MiB by default, configurable up to 56 GiB), named timelines, search or conversation export, use a source revision that includes them.

### Build the image from source

To run an unreleased feature, build the revision that contains it. Copy the clone URL from this repository’s **Code** menu and clone it with Git. For a pull request, check out its head revision first. From the root of a fresh checkout:

```sh
cp .env.example .env
docker compose -f compose.yaml -f compose.build.yaml up -d --build
docker compose logs --tail=50 ferry
```

The [build override](compose.build.yaml) builds this checkout as `ferry:local` and never pulls an application image, even if `FERRY_IMAGE` is set. The default `compose.yaml` remains the published-image deployment used by the release bundle. Include your own override last when passing `-f`; use the same file selection for startup and backups. To update a source installation, back up, update the checkout and rebuild. You can also [run Ferry directly with Go](docs/user-guide.md#other-ways-to-run).

### Your first transfer between two devices

1. Open **<http://127.0.0.1:42817>** on the server computer for local-only use. To connect a phone, set `FERRY_HOST_IP` in `.env` to the computer’s **private LAN IP** (e.g. `192.168.1.20`) and run the same Compose `up` command again. To find the IP: `hostname -I` on Linux, `ipconfig getifaddr en0` for Wi-Fi on most Macs, or `ipconfig` on Windows.
2. Open the **LAN address** on the computer (e.g. `http://192.168.1.20:42817`), then **Devices → Connect another device**. Scan the QR code from a phone on the same Wi-Fi, or type the LAN URL in its browser. The phone joins directly unless a shared join password is set.
3. Send a line of text from the phone and choose **Copy** on the computer. In the current Web app, right-click or long-press the message to open its menu; in v1.0.5, look beneath the message. Send a photo or file back and open or download it on the phone.

To delete several messages at once, choose **Select messages** in the chat’s **More options (⋮)** menu, pick the messages and confirm once. Any that fail stay selected, ready to retry; the others are gone. Batch deletion shipped in Web v1.0.6 and Android 1.0.2 (4); the current source uses the menu described here. See [Message recall](docs/message-recall.md#recalling-several-messages-current-source).

Scrolled up to read older messages? The ↓ above the composer takes you back to the newest one without sending your draft. Until you go back, nothing pulls you away: neither a message from another device nor your own send. The v1.0.6 [release record](docs/releases/1.0.6.md) describes the published Web and Android behavior and the separately distributed iOS app.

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

The Web app needs no installation on the phone. The [FerryDrop App Store release](https://apps.apple.com/us/app/ferrydrop/id6810960820) for iOS 26+ and the [signed Android 1.0.2 (4) APK](https://github.com/max1874/ferry/releases/download/v1.0.6/FerryDrop-1.0.2-4.apk) for Android 8+ are published clients. Features added after those releases require a newer build. To try them, see the [native build instructions](docs/user-guide.md#other-ways-to-run) for the [Android App](android/) or [iOS app](ios/Ferry/Ferry.xcodeproj). Runtime and build evidence for unreleased features belongs to the corresponding pull requests; a source feature is not a claim about an installed release.

## Development

Read [Contributing](CONTRIBUTING.md) and the [product boundaries](docs/product-core.md) before proposing a change. The [CI workflow](.github/workflows/ci.yml) is started manually, not on every PR. The [release process](docs/release-process.md) explains how a verified candidate becomes a published image and bundle.

## Security

Ferry uses plain HTTP on a **trusted private network**. Don’t expose it to the public Internet. Joined devices are trusted peers: any of them can delete a message or set a timeline to clean up old ones, but deleting cannot erase copies already downloaded or backed up. Link previews are off by default for the whole server. Turning them on can contact publishers for links sent by any device, including one-time sign-in links. See [Security](SECURITY.md) and [Privacy](PRIVACY.md).

## License

Ferry is licensed under the [MIT License](LICENSE). The Web app also includes [Tabler Icons](internal/webui/assets/tabler-icons-LICENSE.txt) and the [QR Code generator](internal/webui/assets/qrcodegen-LICENSE.txt), both under the MIT License.
