# Server storage indicator

> English | [简体中文](server-storage.zh-Hans.md)

The storage indicator describes the volume that holds this server's attachments. Its available bytes are the space writable by the server account; its total bytes are the volume's capacity. The reading includes other data and reserved space on that volume. It is not a count of Ferry's messages or attachment bytes, and is not a quota or a promise that an upload will fit.

The Web shows a ring beside the server identity by default. Hover, keyboard focus or a tap opens the available/total reading and percentage used. In the compact ring layout, the server icon is one shared target for storage and the existing privacy notice. Settings offers **Ring**, **Continuous line**, **Segments**, and a **Show server storage indicator** switch. These choices stay in this browser and follow its other tabs; they do not change another device or the server.

Android and iOS show storage in the profile header of their navigation menu, alongside the destinations available in the current porting stage. Selecting the profile opens its settings. Reads require the menu to be visible, the app in the foreground, the local gate unlocked and the indicator enabled. Each connected session allows at most one read every 60 seconds; reopening the menu or changing the style does not reset that interval.

`GET /api/v1/server/storage` requires the existing device token and returns integer `available_bytes` and `total_bytes`. The server probes the attachment volume, including when it is mounted separately from the database. If the volume cannot be inspected, the endpoint responds with `503 storage_unavailable`. It does not substitute another directory's capacity or expose a filesystem path.

The Web checks at most once per minute while connected, visible, unlocked and enabled. A read has a 10-second deadline covering both headers and body, and another poll cannot overlap it. Locking, hiding, changing session or disabling the indicator aborts the current read and removes the sample. New sessions and re-enabling the preference start with a fresh read. Changing style or opening the popover does not bypass the polling interval.

An unsupported endpoint, timeout, failure or invalid sample displays **Storage unavailable** with a neutral patterned meter. Zero available bytes is a valid full volume. The displayed capacity uses decimal units; the wire values remain exact bytes. Values outside JavaScript's exact integer range are unavailable in the Web rather than shown with invented precision.

## Acceptance

- Ring, line and segments show the same capacity and remain usable in the expanded sidebar, compact rail and short viewport.
- Hiding the indicator stops its requests. Changing only style does not trigger another read within the interval.
- An unavailable or timed-out reading cannot retain a colored old sample indefinitely; a full volume is distinguished from unavailable data.
- Locking or changing session during a read prevents its delayed response from changing the next session's meter.
- Storage remains informational: sending and file-limit controls keep their existing behavior.
