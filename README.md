<p align="center">
  <img alt="Go 1.26" src="https://img.shields.io/badge/Go-1.26-00ADD8?logo=go&amp;logoColor=white">
  <img alt="iOS 26+" src="https://img.shields.io/badge/iOS-26%2B-111827?logo=apple">
  <img alt="Android 8+" src="https://img.shields.io/badge/Android-8%2B-3DDC84?logo=android&amp;logoColor=white">
  <img alt="MIT License" src="https://img.shields.io/badge/license-MIT-22c55e">
  <img alt="No cloud account" src="https://img.shields.io/badge/cloud%20account-none-06b6d4">
</p>

# Ferry

[简体中文](README.zh-Hans.md) · [Quick start](#quick-start) · [Features](#features) · [Troubleshooting](#troubleshooting)

Ferry is a shared chat for your own devices on a **trusted private network**. Send text, links and files through a browser; history and original files stay on your server. No cloud account or automatic clipboard monitoring.

**Send from one screen. Pick it up on another.**

[![Ferry Web demo from light to dark: photos, files, tags, search, editing, forwarding and timeline notifications](docs/demo.en.gif)](docs/demo.en.gif)

Photos, files and shared timelines, shown in light and dark themes.

Recorded from the [integrated fork at c971627](https://github.com/Xalalau/ferry/commit/c97162793159664086475c2bcf2a6167116a7b25). Some demonstrated features are proposed separately and are not part of this presentation update; see the [capture scope](docs/readme-showcase.md).

**[Get started with the Web app](#quick-start)** · [Get the native apps](#native-apps)

<details>
<summary><strong>Explore the desktop, phone layouts and light theme</strong></summary>

[![Ferry on desktop in the dark theme](docs/images/features/showcase-desktop-dark.png)](docs/images/features/showcase-desktop-dark.png)

<p align="center">
  <a href="docs/images/features/showcase-narrow-dark.png"><img src="docs/images/features/showcase-narrow-dark.png" width="280" alt="Ferry on a phone-sized screen in the dark theme"></a>
  <a href="docs/images/features/showcase-narrow-light.png"><img src="docs/images/features/showcase-narrow-light.png" width="280" alt="The same shared timeline on a phone-sized screen in the light theme"></a>
</p>

[![Ferry on desktop in the light theme](docs/images/features/showcase-desktop-light.png)](docs/images/features/showcase-desktop-light.png)

Web captures with sample data; the narrow layouts are also Web. Lake photo: [“Mountains by the lake” by Georgia Dixon](https://commons.wikimedia.org/wiki/File:Mountains_by_the_lake_(Unsplash).jpg), CC0.

</details>

[Watch the Web demo](docs/demo.en.gif) · [Try the interactive demo](https://max1874.com/ferry/) · [Browse the feature gallery](docs/whats-new.md)

## Features

- **Send and pick up.** Share text and links, edit messages, reply or delete in bulk.
- **Move files.** Review photos and files before sending, browse images and play supported media. Downloads preserve the original bytes Ferry receives.
- **Find things again.** Search, favorites, tags, filters and shared timelines keep your history organized.
- **Make it yours.** Shared profiles, local themes, [local display time zones](docs/time-display.md), an optional app lock and notifications.
- **Keep a copy.** Export a timeline or file group with its original attachments.
- **Connect your tools.** Scoped API tokens and an optional Agent timeline for your own connector.

These describe the current source. See the [user guide](docs/user-guide.md) for steps and platform limits, the [feature reference](docs/features.md) for details, and [release notes](https://github.com/max1874/ferry/releases) for each published version.

## Quick start

Choose one Docker option below. You need **Docker with Compose v2** on a computer that stays on. Start in a fresh directory for a new installation; [back up first](#upgrade-and-back-up) when updating an existing one.

### Install the published Docker image

Download a **Compose bundle** from the [release page](https://github.com/max1874/ferry/releases/latest). It includes the deployment and backup files. Example for [v1.0.16](docs/releases/1.0.16.md):

```sh
curl -fLO https://github.com/max1874/ferry/releases/download/v1.0.16/ferry-1.0.16-docker-compose.tar.gz
tar -xzf ferry-1.0.16-docker-compose.tar.gz
cd ferry
cp .env.example .env
docker compose up -d
docker compose logs --tail=50 ferry
```

Keep the extracted directory layout. This release supports 64-bit `amd64` and `arm64` and has a **64 MiB** file limit. Newer source builds have additional features and higher limits.

### Build the image from source

Clone this repository using its **Code** menu, check out the revision you want, then run from its root:

```sh
cp .env.example .env
docker compose -f compose.yaml -f compose.build.yaml up -d --build
docker compose logs --tail=50 ferry
```

Use the same Compose files for later commands and backups. [Build and proxy options](docs/docker-deployment.md) · [Run without Docker](docs/user-guide.md#other-ways-to-run).

### Your first transfer between two devices

1. Open **<http://127.0.0.1:42817>** on the server computer. For a phone, set `FERRY_HOST_IP` in `.env` to the computer's [private LAN IP](docs/setup-notes.md#find-your-lan-address), then rerun the same Compose `up` command.
2. On the computer, open the LAN URL, such as `http://192.168.1.20:42817`. Choose **Devices → Connect another device** and scan with a phone on the same Wi-Fi. Enter the shared join password if one is set.
3. Send text from the phone. On the computer, right-click or long-press the message and choose **Copy**. Then send a photo or file back and download it on the phone.

### Deploy with your agent

Give the [deployment prompt](docs/setup-notes.md#deploy-with-your-agent) to an agent that can run commands on your server computer.

## Upgrade and back up

Before changing versions, stop writes and make a new server backup using the same Compose configuration and data volume. Follow the [backup and rollback guide](docs/user-guide.md#update-and-back-up); a conversation export cannot restore the server. For published images, follow the target version's [release instructions](https://github.com/max1874/ferry/releases).

**Never run an older server on a migrated database or use `docker compose down -v` when keeping data.**

## Troubleshooting

| Symptom | Check |
| --- | --- |
| Phone cannot connect, or no sharing QR code | Set `FERRY_HOST_IP` to the server's private IP, recreate the container and open its LAN URL. Check Wi-Fi isolation and firewall rules. |
| Port already in use | Change `FERRY_PORT` in `.env`, recreate the container and use the new port. |
| Multiple container IPs or `421 invalid_host` behind a proxy | Check `FERRY_LISTEN_HOST` and `FERRY_TRUSTED_ORIGIN` in the [network guide](docs/docker-deployment.md#listen-address-options). |
| No matching image manifest | Published images support 64-bit `amd64` and `arm64`. A source build needs a repository checkout. |
| Old client cannot see a large attachment | Use the current Web app; the v1.0.5 feed omits files over 64 MiB. |

## Native apps

The browser is enough, or install the native iOS App and Android App:

- **iOS 26+:** [App Store](https://apps.apple.com/us/app/ferrydrop/id6810960820).
- **Android 8+:** [Signed Android 1.0.16 (14) APK](https://github.com/max1874/ferry/releases/download/v1.0.16/FerryDrop-1.0.16-14.apk).

New source features may need a newer client. To build [Android](android/) or [iOS](ios/Ferry/Ferry.xcodeproj), see the [build instructions](docs/user-guide.md#other-ways-to-run).

## Development

[Contributing](CONTRIBUTING.md) · [Product boundaries](docs/product-core.md) · [Design system](docs/design-system.md) · [Release process](docs/release-process.md). [CI](.github/workflows/ci.yml) is started manually.

## Security

Use Ferry on a **trusted private network**; it serves plain HTTP. Joined devices share access and can delete shared content. Link previews are **off server-wide by default**; enabling them lets the server contact link publishers, including for one-time links. See [Security](SECURITY.md) and [Privacy](PRIVACY.md).

## License

Ferry is licensed under the [MIT License](LICENSE). The Web app's [Tabler Icons](internal/webui/assets/tabler-icons-LICENSE.txt) and [QR generator](internal/webui/assets/qrcodegen-LICENSE.txt) are also MIT licensed.
