# Time display

> English | [简体中文](time-display.zh-Hans.md)

**Requested (Xalalau, 2026-12-12; scope clarified by Max, 2026-12-13)**: Ferry stores and transports timestamps in UTC. Each client chooses how to display them, following its operating system's time zone unless this browser or native installation explicitly enables a local override. Upgrading without an override preserves the existing displayed times. This behavior becomes Decided when merged; the scope follows [Max's review](https://github.com/max1874/ferry/pull/111#issuecomment-7665543650).

## Settings and scope

Open **Settings → Profile & appearance → Time display**, after Appearance. Reuse the existing grouped Settings surface and native controls; this is not another appearance mode or a separate top-level page.

| Control | Scope and behavior |
| --- | --- |
| **Use a custom time zone on this device** | Off by default. A local checkbox on Web/Android and a native switch on iOS. Turning it off immediately follows the device's current OS time zone. |
| **Device time zone** | Revealed when the local override is enabled. Starts from the operating system's supported IANA zone on first use; the selected identifier is then stored locally and does not follow later OS zone changes. Disabling the override retains that choice for later use. |

The shared helper is: **“Times are saved in UTC. These options only change how times are shown.”** Scope appears beside the relevant control, not on the parent task heading. Web identifies the local scope as **This browser**: tabs of the same origin share its preference, while another browser or native installation does not. The preference takes effect locally without a separate Save or a server connection.

Choose an IANA identifier, such as `America/Sao_Paulo`, `America/New_York` or `Asia/Tokyo`, or `UTC`. A current UTC offset shown by a picker is descriptive: it is not stored as a fixed-offset substitute. The platform's time-zone rules handle daylight-saving transitions and date boundaries. Platform catalogs can use different supported IANA aliases.

## Display without changing time

The effective display zone is the supported local choice when enabled, otherwise the current OS time zone. An installation with no saved override follows later OS zone changes; enabling an override pins the chosen zone until the user changes or disables it. Apply the effective zone consistently to existing absolute time labels, dates, tooltips and accessibility descriptions, including timeline and result rows, edit history, device connection dates and token-use metadata. Refresh the existing interface without resetting navigation, drafts, editor focus, message selection or media.

UTC serialization, message order, expiry and retention calculations, relative presence ages and elapsed durations stay unchanged. A zone change neither rewrites historical rows nor adjusts scheduled expiration. File names, exported transcripts, export metadata and attachment bytes retain their existing format and content. Clients use their platform's date/time implementation rather than changing process-wide time-zone defaults.

There is no server-wide display setting, database singleton, Session display-zone field, settings API or server conflict flow for this preference. Local lifecycle/system notifications refresh visible labels when the OS zone changes; they do not add a timezone network poller. Connecting, changing servers or receiving a Session cannot choose or overwrite the client's display zone.

## Compatibility and failures

The override works with existing servers and while local Settings is available offline. A missing server capability or a temporary network failure does not change the selected display zone. Existing clients continue using their OS time zone, and updated clients do the same until their user explicitly enables an override. UTC wire values preserve interoperability.

If this platform cannot resolve a saved local IANA identifier, retain the identifier and the override choice, display in the current OS time zone and explain that fallback in Settings. A supported alias absent from the picker's usual catalog remains selectable. An OS update or catalog alias change must not silently replace a saved local choice with a different zone. Web and Android report local persistence failures through existing preference feedback; iOS retains native AppStorage/UserDefaults persistence, which provides no separate write acknowledgement.

## Acceptance

- Fresh and upgraded clients with no enabled override show the same instants in their OS time zone, including a non-UTC OS zone. Changing the OS zone updates clients following the system without changing a pinned override.
- Enable an override on one browser or installation and confirm that another device's display is unchanged. Reload/relaunch preserves the exact local IANA identifier; disabling it follows the current OS zone and retains the saved choice. Web tabs of one origin share the local preference.
- Cover midnight, forward/backward daylight-saving transitions and non-hour offsets. Keep API instants, expiry duration, relative presence and exports unchanged; stored message, device and edit timestamps remain canonical UTC across server restarts and non-UTC process zones.
- Opening Settings, reconnecting and returning to the foreground send no timezone settings requests. Session responses have no display-zone field, and the server creates no display-zone setting.
- Test unsupported IANA values, supported aliases absent from the picker catalog and failed local persistence where the platform reports it. Preserve the chosen override and make the OS-zone fallback observable.
- Inspect both themes, narrow Web widths, native Settings/pickers and existing timeline metadata. Preserve the editor instance, draft, focus and selection during display updates.

See the [Settings contract](settings.md) and [design system](design-system.md). Pull-request evidence identifies exact source commits, synthetic fixtures and the actual renderer; simulator/component captures are not physical-device acceptance.
