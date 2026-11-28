# Privacy policy

> English | [简体中文](PRIVACY.zh-Hans.md)

Source policy revision: 2026-11-27 (unreleased)

This document describes the Ferry Server, its Web app, and the FerryDrop iOS and Android apps built from the current source. For the tagged release, see the [v1.0.5 privacy policy](https://github.com/max1874/ferry/blob/v1.0.5/PRIVACY.md) (effective 2026-10-16). The link previews, local profiles, named timelines and conversation exports described below are unreleased changes, not features of v1.0.5.

## The short version

You send messages and files to the Ferry Server that you, or someone you trust, run on your own network. No project-operated service receives a copy, and there is no Ferry account to create. Link cards are on by default in the current source. Displaying a link can contact its public website or YouTube to build a preview. On Web, playing a YouTube thumbnail makes a separate connection from your browser to YouTube’s embedded player. To keep link previews off the network, choose **Address only** for links under **Settings → Timeline content** on each device.

## What the apps store on your device

- **The Server address** you enter, so the app can reconnect. Android also keeps the device name you enter. On iOS the join screen starts with the device name supplied by iOS. You can edit it before joining. The app sends the join name to your Server but does not save it locally.
- **A device token** issued by your Ferry Server when the device joins. iOS keeps it in the Keychain; Android encrypts it with a key held in the Android Keystore. Android excludes app data from system backups. The Web app stores its token in browser storage for that Ferry origin.
- Files you choose to save leave Ferry and go wherever you save them: on iOS, a location you pick in Files; on Android, a location such as Downloads.

The apps do not read your clipboard in the background or include analytics, advertising or crash-reporting SDKs. With link cards enabled, displaying an eligible ordinary link in the active timeline, Favorites or Search asks your Ferry Server to request the public page and, if available, a small same-origin image. The publisher sees the server’s outgoing IP and the page path and query, which may contain private information. The server does not send URL fragments, your browser cookies, Ferry credentials or surrounding chat text to the publisher. Nothing contacts an external preview aggregator or executes the page. No useful metadata means no card, not an invitation to sign in.

For a recognized YouTube video there are three distinct contacts:

- **Details (automatic):** the Ferry Server asks YouTube for the published title and can read the description from the video’s public watch page. YouTube sees the server’s outgoing IP and a canonical video ID, not the sender’s original tracking parameters or the surrounding message.
- **Thumbnail (automatic):** the client independently requests the image from `i.ytimg.com`. Google sees the client’s IP and video ID. The Web request omits cookies and the `Referer` header, but the browser can still identify the Ferry origin in its `Origin` header.
- **Player (Web, only on activation):** activating the thumbnail loads an iframe from `www.youtube-nocookie.com`. Privacy-enhanced mode does not mean anonymous playback: the provider receives the IP and video ID, may receive the Ferry origin (scheme, hostname or LAN IP, and port) as a referrer, and can make further requests as you watch. Ferry does not send its page path, query, chat text or device token to the player. Opening the title or original address instead navigates to the original URL, including any parameters in that link, without a Ferry referrer.

Turn off **Show YouTube video previews** to suppress YouTube details, thumbnails and inline players, or choose **Address only** to turn off all link previews. Neither setting prevents you from opening the original link yourself or takes back a request already made.

The optional profile photo, display alias, appearance, composer preferences and opening-password verifier stay in the local app or browser profile. Choosing a Web profile photo opens a local editor; **Save** stores the crop for this browser and Ferry origin, not the source image. **Cancel** leaves the previous avatar alone. Neither the photo nor the crop is uploaded or shared with other devices. The opening password is not submitted to Ferry and is not disk encryption. If you explicitly choose to prepare a long paste as a `.txt`, it stays in the outgoing queue until you press Send. Multi-file sends may include a batch identifier so other clients can display the files together; each attachment is still separate.

## What the Ferry Server stores

The Server stores what is needed to show the shared timelines:

- timeline names and which timeline each message belongs to. Names and histories are shared with joined devices; creating a timeline in the Web app does not limit who may read or clear it;
- the current text of each message and uploaded files as sent, with each file's name, type and size. The original send time and sender device's name, kind and ID remain on the message. Edited text also records the last editor's device name and an edit sequence for synchronization. Ferry does not offer a revision history; editing cannot change copies or backups made earlier;
- the shared favorite state for marked or previously unmarked messages and its synchronization version. Favorites are visible to all joined devices, not private to the device that set them;
- for each joined device, its name, its kind, when it joined, and a hash of its token;
- a verifier for the optional shared access password.

This data lives in the Server's data directory on the machine that runs it. The Server's log records startup settings and errors; it does not log message contents. Whoever runs the Server controls this data, including backups and deletion. Revoking a device in the Web app invalidates its token.

On Web, **Save group** requests only the original file IDs represented in that group in the current view; **Download all (.zip)** includes the selected timeline’s transcript and live attachments. Neither adds a backup or temporary archive to the server’s disk. Ferry reads the original files and streams the ZIP to the browser; only a short-lived download grant is held in memory. Copies or partial downloads saved by your browser, and any buffering by a separate reverse proxy, are outside Ferry’s control.

## Network security

Ferry is designed for a trusted private network and uses unencrypted HTTP unless the deployer puts it behind their own TLS reverse proxy. Other people on the same network may be able to observe traffic. See [SECURITY.md](SECURITY.md).

## Children

Ferry is a general-purpose tool and is not directed at children.

## Changes and contact

Changes to this policy are published in this file in the Ferry repository with an updated effective date. For general questions, use [GitHub issues](https://github.com/max1874/ferry/issues). For sensitive reports, follow the [security policy](SECURITY.md); do not post private data publicly.
