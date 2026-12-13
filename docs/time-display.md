# Time display

> English | [简体中文](time-display.zh-Hans.md)

**Decided (Xalalau, 2026-12-12)**: Ferry stores and transports timestamps in UTC. A server-wide display default is inherited by updated clients; a browser or native installation can explicitly choose its own display time zone. Neither choice changes a saved instant.

## Settings and scope

Open **Settings → Profile & appearance → Time display**, after Appearance. Reuse the existing grouped Settings surface and native controls; this is not another appearance mode or a separate top-level page.

| Control | Scope and behavior |
| --- | --- |
| **Default timezone** | **Server**. A choice is a draft until **Save** succeeds. Applies to clients following this server. The initial value is **UTC**, including upgraded stores without a saved setting. |
| **Use a custom time zone on this device** | Off by default. A local checkbox on Web/Android and a native switch on iOS. Turning it off immediately follows the latest confirmed server default. |
| **Device time zone** | Revealed when the local override is enabled. Starts from the operating system's supported IANA zone on first use; the selected identifier is then stored locally and does not follow later OS zone changes. It never writes the server setting. |

The shared helper is: **“Times are saved in UTC. These options only change how times are shown.”** Scope appears beside the relevant control, not on the parent task heading. Web identifies the local scope as **This browser**: tabs of the same origin share its preference, while another browser or native installation does not. Local preferences remain usable when the server is older or unavailable.

Choose an IANA identifier, such as `America/Sao_Paulo`, `America/New_York` or `Asia/Tokyo`, or `UTC`. A current UTC offset shown by a picker is descriptive: it is not stored as a fixed-offset substitute. The platform's time-zone rules handle daylight-saving transitions and date boundaries. Platform catalogs can use different supported IANA aliases.

## Display without changing time

The effective display zone is the local choice when enabled, otherwise the current server default. Apply it consistently to existing absolute time labels, dates, tooltips and accessibility descriptions, including timeline and result rows, edit history, device connection dates and token-use metadata. Refresh the existing interface without resetting navigation, drafts, editor focus, message selection or media.

UTC serialization, message order, expiry and retention calculations, relative presence ages and elapsed durations stay unchanged. A zone change neither rewrites historical rows nor adjusts scheduled expiration. File names, exported transcripts, export metadata and attachment bytes retain their existing format and content.

The server adds a separate singleton setting; it does not migrate historical timestamps into a display zone. Its IANA data is bundled with the Go runtime so validation does not depend on a host-installed zoneinfo directory. Clients use their platform's date/time implementation rather than changing process-wide time-zone defaults.

## Shared setting and asynchronous updates

The authenticated Session includes `time_zone`. Joined devices can read `GET /api/v1/settings/time-zone`, which returns `{"time_zone":"UTC"}`. A write to the same path uses PUT with both the new `time_zone` and the exact `expected_time_zone` previously reviewed. If the stored value differs, the server returns HTTP 409 with `time_zone_changed`; read and review the current value before another explicit Save. The existing joined-device trust model applies; this does not introduce administrators or grant integration tokens access to device-only settings.

Updated clients refresh on connection, foreground/resume, opening Settings and after an explicit change, and check the shared default at most once every 15 seconds during normal foreground polling. Background message polling, where otherwise supported, does not create a new timezone poller. A transient refresh failure retains the last confirmed value and exposes the problem in Settings.

One owner coordinates Session and settings reads/writes. Old-session responses and reads predating a successful Save must not restore an earlier default. The live display value and a Settings draft/expected snapshot have different lifetimes: a peer's update can change display while a local unsaved choice remains intact. Leaving and reopening Settings reads a new snapshot. Pausing a still-open visit must not silently rebase an unsaved draft.

A conflict or an interrupted, timed-out or malformed write response does not authorize automatically repeating the PUT. The submitted change may already exist on the server. Read and show the current value for review before another explicit Save, preserving the unsaved choice. On iOS, a time-zone conflict (HTTP 409) can trigger this read automatically; a confirmed read shows the current value in feedback and keeps the draft. If the read cannot be confirmed, **Review current default** lets the user read again. Leaving Settings cannot undo a submitted write; a confirmed write can update its original session's display without reopening a screen.

## Compatibility and failures

A missing Session field or an unavailable route on an older server is explicit: server editing stays unavailable and these clients use UTC unless a local override is enabled. Do not invent a successful read. The interface can discover support after a server upgrade or reconnect.

If this platform cannot resolve a server or saved local IANA identifier, retain the identifier and the local override choice, display in UTC and explain the fallback. An OS update or a catalog alias change must not silently replace a saved local choice with a different zone. A temporary network failure is different from an unsupported setting and must not erase a previously confirmed default.

Older clients do not inherit this new setting: they continue using their existing display behavior. UTC wire values preserve interoperability. Upgrade the server and the clients to use the shared display default.

## Acceptance

- New and reopened stores default to UTC; a saved IANA zone survives restart. Existing and new message, device and edit timestamps remain canonical UTC, including when the server process uses a non-UTC host zone.
- Save on one updated client and observe another foreground client follow it. A local override remains independent; disabling it follows the latest server value. Reload/relaunch preserves the exact local IANA identifier.
- Cover midnight, forward/backward daylight-saving transitions and non-hour offsets. Keep API instants, expiry duration, relative presence and exports unchanged.
- Race saves, delay a poll beyond Save, replace sessions, pause/resume a visit with an unsaved draft, and lose a write response. Require explicit review after a conflict or ambiguous write.
- Test old servers, temporary failures, unsupported IANA values and supported aliases absent from a picker catalog. Preserve the chosen override and make fallback observable.
- Inspect both themes, narrow Web widths, native Settings/pickers and existing timeline metadata. Preserve the editor instance, draft, focus and selection during display updates.

See the [Settings contract](settings.md) and [design system](design-system.md). Pull-request evidence identifies exact source commits, synthetic fixtures and the actual renderer; simulator/component captures are not physical-device acceptance.
