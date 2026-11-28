# Web download links

> English | [简体中文](web-download-links.zh-Hans.md)

> **Current source:** v1.0.5 already issued five-minute links to single files. For Save, request the link in the file’s timeline with a joined device’s Bearer token, then open the returned URL. Neither ordinary integration scope (`read` or `read_write`) can issue links or read their status; both can download file bytes directly. The AI token is not a device credential either. The five-minute window is for starting a download. The new `GET /api/v1/downloads/{ticket}/status` endpoint requires the issuing device’s Bearer token. Status is `pending`, `streaming`, `failed` or `sent`. Only a full non-playback GET without a Range header counts as a download attempt. `sent` means the server wrote the complete response and checked that the file and issuer were still live, not that the browser saved it. Full-timeline ZIP snapshots and ZIPs of selected group members use separate export tickets; see the [API](../api/openapi.yaml).
>
> **Play is separate from Save.** Listing an audio or video attachment does not request a playback ticket. On Play, current clients request a single-file link and append `?play=1` for inline playback and range seeks. Playback requests do not count as completed downloads. Codec support depends on the player; Ferry does not transcode. Web, Android and iOS offer MKV/Matroska as an original download only, even though the server recognizes Matroska for playback requests. A `.mkv` filename does not get a player merely because the upload says `video/mp4`.

## Problem

- **Observed (Max, 2026-10-11)**: on an Android phone, Ferry's Web app opened inside an app's built-in browser listed the files, but tapping one only showed the system message "没有应用可执行此操作。" ("No app can perform this action."); nothing was saved.
- **Observed**: the Web app downloaded a file by fetching it with the Bearer header, wrapping the bytes in a `blob:` URL and clicking an `<a download>` for it. A `blob:` URL refers to bytes in the page, not to a file a separate system downloader can request from Ferry. The same flow also held the whole file, up to 64 MiB, in page memory before saving it.
- **Inferred**: the in-app browser in the report is a WebView of this kind; the failure was not reproduced on that phone, only read from the message and the code path.

## Mechanism

The original Default-only single-file mechanism shipped in [v1.0.2](releases/1.0.2.md).

1. In Default the Web app still uses `POST /api/v1/files/{message_id}/link`. In a named timeline it uses `POST /api/v1/timelines/{timeline_id}/files/{message_id}/link`.
2. The Server returns a same-origin path `/api/v1/downloads/{ticket}`: 32 random bytes, kept in memory as a SHA-256 hash alongside the message ID, issuing device and expiry. The current entry also binds the timeline ID; it does not pin a revision of the whole timeline.
3. The Web app navigates to that path with a plain `<a download>`. This lets the browser’s downloader handle it or a WebView hand it to another browser without forwarding device credentials. Handoff and saving still depend on the browser.
4. `GET /api/v1/downloads/{ticket}` needs no Bearer header. A malformed, unknown or expired ticket, or one whose issuing device has been revoked, gets the same `404 not_found`.

Native Save uses a Bearer GET on `/api/v1/files/{message_id}` in Default (Android writes to a document URI; iOS stages the file for export). Current Web image previews read through the authenticated route in the selected timeline, not a playback or download ticket.

## Trade-off

The URL itself is the credential: for five minutes anyone who has it can download that one file from inside the network the Server is reachable from. It does not grant other files, the timeline or any write. The server's ticket table is memory-only. A restart, revocation of the issuing device, recall of that file or removal of its timeline prevents a new download. Ferry sends `Referrer-Policy: no-referrer` on the download response. It can show up in that browser's download history.

## Rejected alternatives

- **Cookie session for downloads**: the original design retained Bearer authentication because cookies are not isolated by port and other services on the same host would receive them (see `docs/lan-auth.md`).
- **A Service Worker that adds the Bearer header to a download navigation**: Service Workers exist only in secure contexts, and Ferry serves plain HTTP on the LAN.
- **A single-use ticket**: a WebView may request the URL and then hand it to the system browser, which requests it again; a ticket spent on the first request breaks exactly the case this change is for.

## Acceptance

- Go test source `TestDownloadLinkGrantsOneFileWithoutBearerUntilExpiryOrRevocation` specifies: issuing needs Bearer; a text message gets 404; the link downloads the bytes as an attachment without Bearer and is reusable within its lifetime; it is 404 at expiry, after the issuing device is revoked, and for malformed or unknown tickets.
- Desktop Chrome (2026-10-13), image built from `8371f22` on loopback: after a 3 MiB random file was sent, clicking its card made one `POST …/link` and saved the file through the browser's downloader with the original SHA-256.
- Not verified: a real download from an Android in-app browser and from the phone's system browser. Max waived that check for the 1.0.2 release (2026-10-13).
