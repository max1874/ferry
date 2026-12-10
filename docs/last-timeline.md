# Last selected timeline

> English | [简体中文](last-timeline.zh-Hans.md)

## Behavior

Ferry remembers the last selected timeline locally on Web, Android and iOS. The preference belongs to one server origin and authenticated device identity; it contains only a timeline ID. It is neither shared server state nor a send destination for a running view.

On a cold start, authentication identifies the owner before the preference is used. A fresh catalog must still list a remembered named timeline before Ferry opens its content or restores its text draft. If the timeline was removed or the server no longer supports named timelines, Ferry opens Default. Network errors preserve the preference and use the existing connection retry or error controls, rather than guessing that a room was deleted. A new device identity cannot inherit an older identity's choice.

Explicit Web timeline URLs take precedence, including an explicit Default URL. A missing or malformed explicit link retains the existing unavailable screen and asks for a new destination; it never substitutes another room. Saving a preference in one tab does not change an already-open tab. Local storage restrictions leave navigation usable.

Native notification navigation and typing before authentication retain their existing ownership rules, including input or notification taps received while the startup catalog is loading. Restoration does not send anything, transfer queued files or move a saved draft between timelines. Ordinary switching still waits for busy work and asks before discarding transient work.

## Acceptance

1. Select a named timeline, restart, and verify the first admitted content and restored draft belong to that timeline.
2. Remove the remembered timeline while the client is closed; restart into Default without moving its saved draft.
3. Restart against an older server; retain Default behavior.
4. Change the authenticated device or server; do not reuse another scope's preference.
5. Open an explicit Web link and keep another tab open; the preference does not reroute either document.
6. Cancel or fail catalog/authentication reads; stale replies cannot select a room and transport errors cannot erase a valid remembered choice.
7. Keep switching, busy-work guards, confirmations and unsent draft recovery working.
8. Delay the native startup catalog, then type or open a notification. The late catalog must not move that draft or first open the remembered room.
9. Launch a closed native client from a notification for its saved server. That explicit destination survives the initial session reset and takes precedence over the remembered room.
