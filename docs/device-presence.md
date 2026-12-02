# Device last seen

> English | [简体中文](device-presence.zh-Hans.md)

Devices shows how long ago each device last authenticated with this Ferry server. It records a request using that device's token; joining alone does not establish activity, and an invalid token cannot advance it. It does not indicate that the app is currently online or that a message was read.

`GET /api/v1/devices` returns `{ "devices": [...], "server_time": "..." }`, with optional `last_seen_at` on each device. Both timestamps use UTC. Clients calculate the initial age from the server's reference time, then advance it using elapsed time on the device. A difference between the client's clock and the server's clock must not change the displayed age. A missing or invalid timestamp remains unknown, including on older servers that do not provide the reference time.

The latest contact stays in memory; the server writes it at most once per minute per device. A restart can therefore leave the persisted timestamp up to a minute behind. Failed writes are retried on the next contact. Revoking a device removes its contact state with the device.

While Devices is visible and unlocked, clients update relative labels every second and refresh the server list every 10 seconds. Web reads time out after 10 seconds, do not overlap, and are aborted when leaving the page, locking or changing session. Updating the labels preserves existing rows and focused controls. Unlocking back into Devices performs a fresh read. This feature adds no automatic device removal.

## Acceptance

- A request with a device token advances its contact; an anonymous request or Join does not advance another device.
- Devices displays the same relative age even when the client clock is ahead of or behind the server. A missing reference or contact timestamp remains unknown.
- A pending read cannot repaint Devices after leaving or unlocking a different session. Reopening fetches the current list.
- Refreshing contact times does not reset the draft, timeline selection or a focused device control.
