# Privacy policy

> English | [简体中文](PRIVACY.zh-Hans.md)

Effective date for this source version: 2026-11-27

This policy covers the Ferry Server, the Web app it serves, the Ferry iOS App (listed as FerryDrop) and the Ferry Android App.

## The short version

The Ferry project does not run a server, operate an account system or collect any data. Messages and files go to the Ferry Server that you, or someone you trust, run on your own network. One default preview does leave your LAN: displaying a YouTube video card requests its thumbnail from Google. You can turn this off in Settings.

## What the apps store on your device

- **The Server address** you enter, so the app can reconnect. Android also keeps the device name you enter. iOS does not store a device name: the join screen fills in the name of your iPhone as set in iOS Settings, you can edit it there, and it is sent to your Server when the device joins.
- **A device token** issued by your Ferry Server when the device joins. iOS keeps it in the Keychain; Android encrypts it with a key held in the Android Keystore. Android excludes app data from system backups.
- Files you choose to save leave Ferry and go wherever you save them: on iOS, a location you pick in Files; on Android, a location such as Downloads.

The apps do not read your clipboard in the background or include analytics, advertising or crash-reporting SDKs. Receiving an ordinary website link does not contact that site. If you choose **Load preview**, your Ferry Server requests that public page and, when available, a small image from the same origin. The site sees your server’s outgoing IP and the page path and query, which can contain private information. No external preview service receives the link. The image and text are returned through Ferry; the browser does not execute the page. YouTube videos and GitHub repositories have specialized cards. When a YouTube video card is shown, your client requests its thumbnail from Google's `i.ytimg.com` by default. Google sees the video ID and your network IP; browsers may also send the Ferry page's origin. The request does not include the surrounding message, passwords or device tokens. Turn off **Load YouTube thumbnails automatically** for tap-to-load, or choose **Address only** for links without preview requests. Opening the link itself takes you to the site in your own browser.

The optional profile photo, display alias, appearance, composer preferences and opening-password verifier stay in the local app or browser profile. The opening password is not submitted to Ferry and is not disk encryption. If you explicitly choose to prepare a long paste as a `.txt`, it stays in the outgoing queue until you press Send. Multi-file sends may include a batch identifier so other clients can display the files together; each attachment is still separate.

## What the Ferry Server stores

The Server stores what is needed to show the shared timeline:

- the current text of each message and uploaded files as sent, with each file's name, type and size. The original send time and sender device's name, kind and ID remain on the message. Edited text also records the last editor's device name and an edit sequence for synchronization. Ferry does not offer a revision history; editing cannot change copies or backups made earlier;
- the shared favorite state for marked or previously unmarked messages and its synchronization version. Favorites are visible to all joined devices, not private to the device that set them;
- for each joined device, its name, its kind, when it joined, and a hash of its token;
- a verifier for the optional shared access password.

This data lives in the Server's data directory on the machine that runs it. The Server's log records startup settings and errors; it does not log message contents. Whoever runs the Server controls this data, including backups and deletion. Revoking a device in the Web app invalidates its token.

## Network security

Ferry is designed for a trusted private network and uses unencrypted HTTP unless the deployer puts it behind their own TLS reverse proxy. Other people on the same network may be able to observe traffic. See [SECURITY.md](SECURITY.md).

## Children

Ferry is a general-purpose tool and is not directed at children.

## Changes and contact

Changes are published in this file in [the fork](https://github.com/Xalalau/ferry) with an updated effective date. For sensitive reports see [Security](SECURITY.md); do not post private data publicly.
