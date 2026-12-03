# Settings

> English | [简体中文](settings.zh-Hans.md)

**Decided (Xalalau, 2026-12-02)**: give Web, Android and iOS a dedicated Settings screen. The first control is the existing server-wide shared access password. Web moves it out of Devices; native clients can manage the same setting without opening a browser.

Settings keeps the source design's section groups, responsive columns and control styling, exposing only the controls available in each porting stage. Native local preferences are available before connecting; server settings require a connected session.

The shared password gates **new devices joining this server**. Changing or removing it does not disconnect already joined devices, encrypt stored content or create administrator roles. Any connected device remains trusted under Ferry's existing private-network model.

## Save and removal

Use one password field. Saving requires a nonempty value; an empty field does not disable protection. **Remove password** is a separate action with a confirmation explaining that new devices will be able to join directly. Cancel changes nothing.

The screen first reads the server's current setting. Read failure remains visible, and actions stay unavailable until a successful read. A failed or lost write response does not establish whether the server saved the change: the user can read the current state and then choose another action, without automatically replaying the write.

Reads and confirmation prompts belong to the current screen and session. Leaving clears the password draft. An already submitted write may finish on the server, but its response cannot alter another session or a later visit; reopening reads after that write has settled. Chat drafts survive navigation to Settings.

## Acceptance

- Open Settings from an existing chat on all three clients and return with its unsent draft intact.
- Enable a password, verify a new device needs it and an existing device remains connected.
- Leave the field empty, cancel removal, and verify neither changes access; confirm removal and verify new devices can join directly.
- Lose a read or a write response: show an actionable error, never a false success or automatic duplicate write.
- Leave or replace the session during a request or confirmation: the old work must not update the new screen or authorize another session's action.
- On Web, Settings remains reachable with keyboard and the compact sidebar, including a 320 px viewport. Existing Delete/Stop/Retry behavior is unchanged.
