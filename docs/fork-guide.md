# Ferry fork guide

[简体中文](fork-guide.zh-Hans.md) · [Quick start](../README.md)

## Update and back up

Run these commands **in the existing fork checkout**. Keep its `.env`, Compose project name, overrides and `ferry-data` volume. The backup briefly stops Ferry to copy its database and attachments together. Use a new archive name each time and keep it private.

```sh
scripts/ferry-data.sh backup ../ferry-before-upgrade.tar.gz
git remote -v                     # origin: https://github.com/Xalalau/ferry
git pull --ff-only
docker compose up -d --build
docker compose logs --tail=50 ferry
```

- **Coming from an upstream release bundle?** Back up in the old directory first. Stop and remove its container with `docker compose down` (**never `-v`**). Clone the fork, set `COMPOSE_PROJECT_NAME` to the original project name and reuse its volume and LAN settings. Don’t copy an upstream image override. Upgrade the server before the apps; for rollback, restore the matching backup, not just an older binary.
- **Restore only when needed:** `scripts/ferry-data.sh restore ../ferry-before-upgrade.tar.gz ../safety-before-restore.tar.gz` validates the archive, backs up the current volume, then replaces its contents. For ordinary stops use `docker compose stop ferry` / `docker compose start ferry`.
- **Missing features?** The remote should be `Xalalau/ferry` and `docker compose config --images` should print `xalalau/ferry:local`. Rebuild from this checkout. `docker compose pull` does not update the fork source. An empty timeline after a move usually means a different volume: inspect the project name before writing anything.

## Network and access

- Loopback (`127.0.0.1`) is local to each device. For a phone, set `FERRY_HOST_IP` in `.env` to the server’s private IP, then recreate the service. If the LAN URL won’t open, check Wi-Fi isolation, firewall and `FERRY_PORT` (default `42817`).
- If the container has several networks, set `FERRY_LISTEN_HOST=0.0.0.0` **inside** it; keep host publication private. For a private TLS proxy, set `FERRY_TRUSTED_ORIGIN`, preserve `Host` and allow **512 MiB plus multipart overhead**. [Network options](docker-deployment.md#listen-address-options).
- **Settings → Shared access password** gates new devices; existing ones stay joined until revoked under **Devices**. The **local app lock** gates one installation, not its files or exports. On the Web it belongs to the browser profile and origin; clearing site data removes it. Joined devices can edit, star or recall shared items, not copies already saved elsewhere.

## Chat and export

Grouping is on by default; only files from one Send share a group. Above **65,536 UTF-8 bytes**, paste asks before queuing a `.txt`; choose direct queuing or disable the offer in Settings. Paste never sends. Search indexes message text and attachment **names**, not file contents. Images above **8 MiB** stay downloads. On Web choose Enter or Ctrl/⌘+Enter to send.

For **Export**, select a parent folder. Reuse the same exporter, folder and browser profile to update `Ferry-<archive_id>/conversation.txt` and `files/`. The transcript lists senders, timestamps, current messages, relative paths and shared stars (`[★]`). Keep the receipts and files intact. **This is a readable copy, not a backup you can restore.**

Android has a folder picker. On Web, verified folder updates need writable-folder support. If the picker is unavailable or denied, use browser downloads: save `conversation.txt` and choose attachments individually. Ferry cannot verify the browser's saves or skip them on the next download. If the transcript exceeds the browser-download limit of 32 MiB, attachments remain available; use folder export or the CLI for the full transcript. For an incremental export on plain LAN HTTP, use the CLI on the destination computer (Go 1.26.3+, filesystem with hard links):

```sh
go build -o ferry-export ./cmd/ferry-export
./ferry-export -server http://192.168.1.20:42817 -dest ./MyExports
```

It joins as **Ferry Export** and stores its token in your user config directory. If needed, supply the join password via `FERRY_ACCESS_PASSWORD`, not a command-line argument.

## Other ways to run

| Platform | From this checkout |
| --- | --- |
| Server without Docker | With Go 1.26.3+, `go run ./cmd/ferry -listen 127.0.0.1:42817`; for LAN, add `-lan` and use your private IP. Data defaults to `./ferry-data`; stop before copying it. The Compose backup script is for Docker volumes only. |
| Android 8+ | JDK 17, SDK 37, Build Tools 37.0.0: `cd android && ./gradlew :app:assembleDebug`. Output: `app/build/outputs/apk/debug/app-debug.apk`. A differently signed APK cannot replace an existing installation in place. |
| iOS 26+ | Open [Ferry.xcodeproj](../ios/Ferry/Ferry.xcodeproj) in Xcode; choose the `Ferry` scheme and your team for a device. Source review only; upstream App Store/TestFlight builds are not builds of this port. |

[Product behavior](product-core.md) · [API](../api/openapi.yaml) · [Tabler Icons](../internal/webui/assets/tabler-icons-LICENSE.txt) · [QR Code generator](../internal/webui/assets/qrcodegen-LICENSE.txt)
