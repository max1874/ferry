# Settings

> English | [简体中文](settings.zh-Hans.md)

**Decided (Max, 2026-11-30)**: give Web, Android and iOS a dedicated Settings screen. The first control is the existing server-wide shared access password. Web moves it out of Devices; native clients can manage the same setting without opening a browser.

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

## Local preferences and shared profile

**Decided (Max, 2026-11-30)**: theme, text size, spacing and automatic/tap-to-preview image choices belong to the current browser or native installation. Web also chooses Enter or Ctrl/Command+Enter to send; Shift+Enter inserts a line. Changing these values never changes another device or sends preferences to the server. Web tabs in the same browser follow their shared local preference keys. Failed persistence is visible.

Profile name and photo are saved locally and explicitly shared as the current device's identity when the server supports it. A blank shared display name restores the device name. The original device name and stored message sender remain intact. The server resolves a sender's name and photo when it reads a message, so an open timeline updates a sender's earlier rows to the profile of the latest row it reads from them; a renamed sender who has not posted since keeps the old name there until the next message or a reload. Photos are resized before sharing; removing a profile photo returns to the device icon. A new installation must not erase an existing server profile without a user action. On an unsupported server, Web and native clients keep local profile editing available and state that the name and photo are not being shared.

The Web name field saves locally as the user types, without a separate Save name button. Saving a photo crop also stores the result locally; the sidebar name/photo and profile preview update immediately. A failed sync keeps that local choice and offers an explicit retry. A delayed response must not replace a newer edit or update another session.

Links remain address-only by default. Previews are one server-wide switch in Timeline & sending, turned on after a clear notice that the Ferry server contacts the sites that links from any device point to. YouTube thumbnails are a separate opt-in on each device and disclose direct publisher requests from the client. Turning previews off cancels their work and keeps original addresses usable. See [Link previews](features.md#optional-link-previews). Sender-run grouping is a separate feature; profile display continues to use message metadata.

Acceptance: change presentation preferences on one client and confirm another is unchanged; reload and confirm persistence. Change a profile and read a message on another modern client; its display name/photo must be shared while the original legacy feed fields stay unchanged. In Web, type a name, save a photo and verify the sidebar and reload retain both; failed or unsupported sync must leave local editing usable with an explicit notice. Switch image preference without clearing the draft, selection or timeline. Remove a name/photo and verify the fallback. Failed or stale profile writes must not show a successful sync or overwrite a newer edit or another session.

## Time display

**Requested (Xalalau, 2026-12-12; scope clarified by Max, 2026-12-13)**: add **Time display** after Appearance in **Profile & appearance**. **Use a custom time zone on this device** enables a local **Device time zone** picker; otherwise the interface follows the current OS time zone, preserving the existing default on upgrade. Display the brief helper: “Times are saved in UTC. These options only change how times are shown.”

Identify the local scope within the existing group. Reuse native selectors and the current theme/components. UTC instants, expiry, exports, drafts and selection remain unchanged. The [time display contract](time-display.md) defines local persistence, OS changes, unsupported-zone fallback and acceptance. This preference adds no server setting or network requests and becomes Decided when merged.

## Image size and task groups

**Decided (Xalalau, 2026-12-07)**: **Timeline & sending** contains Maximum file size, Maximum image size and Link previews. Profile & appearance and Access & integrations retain their tasks. Scope belongs beside a section subtitle or shared control in smaller, muted text, instead of the top-level heading: Local profile and Appearance identify this browser, Timeline content identifies this browser and all timelines, and shared authentication and server controls identify the server. The local app lock keeps its separate browser scope.

Maximum image size defaults to **16 MiB**, with a **1–64 MiB** slider in **1 MiB** steps. Moving it does not save; Save applies the change to new photos from every device. The local example contains 2 MiB and 24 MiB photos and follows the slider draft before Save, without sending or fetching content. Photos above the limit are sent as files with unchanged bytes, name and MIME type. Other photos in the same batch remain images. The shared maximum file size continues to apply independently. Stored presentation, legacy preview bounds and avatar limits do not change when this setting changes.

A save compares the exact value last read, including a byte value set by another client that is not a whole MiB. A conflict reads the new value for review. A failed or lost write requires an explicit read, never an automatic replay. Leaving Settings cannot undo a submitted change, but its response must not update a different session or a later visit. Unsupported servers explain the required upgrade and keep the control unavailable. See [Image size](image-size.md) for the client/server compatibility boundary.

Acceptance: save from one client and read the same value from another; race two saves and require review of the conflict. Lose a write response and verify Retry only reads. Keep unsent chat text while visiting Settings. Send a mixed-size photo batch, confirm only the oversized photos are files, preserve original downloads and count confirmed downgrades once across partial failure and retry. Inspect the groups and slider at desktop and 320 px widths in both themes.

## Balanced light and dark surfaces

The palette, role correspondence and component reuse rules live in the canonical [design system](design-system.md); this section defines the preference and behavior boundary.

**Decided (Max, 2026-12-12)**: Web, Android and iOS distinguish navigation, the main canvas, panels, fields and overlays through a common tonal hierarchy. Light uses a soft neutral canvas with brighter content surfaces; Dark uses charcoal levels with visible panels and controls. iOS uses the system grouped backgrounds for these surfaces instead, with a black canvas in Dark. This is a presentation change across the app, including Settings, history views, export, editors and management sheets, rather than a separate appearance mode.

Native controls retain their platform conventions and materials. Ferry keeps its existing action identity, intentional dark image viewers, white QR backing and semantic tag, playback and status colors. Text, interactive outlines and focus indicators must remain readable on the actual composite background, including hover and selected states. Color is not a replacement for a control's label or state indicator. The palette does not recolor attachment pixels.

System, Light and Dark retain their existing local keys, values and persistence. Switching theme does not change the current timeline, send or discard a draft, clear a selection, fetch an attachment, or change another device. Native OS-owned pickers and menus remain native; this change does not add a global system appearance override.

Acceptance: inspect both themes on the timeline and navigation, composer and queue, Settings, Search/Favorites, export, editors and management menus/dialogs. Include keyboard focus, hover, selection, disabled and error states; check actual text/background and essential non-text contrast without rounding a failing value into a pass. Verify manual Light/Dark against the opposite system appearance, System following the OS, persistence after relaunch/reload, and Web synchronization between tabs. Include large text and native accessibility appearance settings where the validation environment supports them. Record which views were rendered in a browser, Android test renderer or iOS simulator; none proves physical-device acceptance. Public screenshots use synthetic data only.

## Web theme at startup

**Decided (Xalalau, 2026-12-05; palette revised 2026-12-10)**: resolve the browser's saved light/dark choice, or its system preference, before the application scripts load. A dark session starts with a dark application background; a light session starts with its light canvas. Browser chrome is hinted through the same color metadata. Unreadable or invalid local preferences fall back to the system, and Settings continues to own subsequent changes.

Acceptance: delay the main application script and inspect the background in system light/dark modes, including saved preferences that disagree with the system. Theme initialization must stay on this origin and work with the existing script security policy.

## Long text pasted as a file

**Decided (Max, 2026-11-30)**: an explicit paste over 64 KiB of UTF-8 text can offer a .txt attachment. The local preference asks first by default, can queue directly, or can disable the offer to retain ordinary paste. Asking offers **Queue .txt file** or **Keep as text**; it never sends. Choosing a file preserves the existing text draft. Keeping text inserts it at the original selection. A changed draft, session, view or setting invalidates a pending decision. Clipboard contents are taken only from that Paste event. Android keyboard images keep their existing attachment path.

Acceptance: short text pastes normally; long text queues with exact UTF-8 bytes only after the chosen action; the queue reaches the server only after Send. Keeping text preserves insertion position and newlines. Switching views or replacing the draft while a choice is open must not insert stale data. Image paste still queues an image.

## Local app lock

**Decided (Max, 2026-11-30)**: an optional local password gates this browser or native installation when opening Ferry. It is separate from the server's shared join password. Each screen uses one local password field; changing or removing an existing lock first proves the current password. Native apps lock in background; Ferry's own system pickers (photos, files, a save location) do not count as leaving, but on Android a return after more than five minutes in one asks for the password. Web keeps the current session and ongoing sends when switching tabs, with or without a local password; background polling pauses and password-setting drafts clear. Leaving the document closes the Web gate, and returning requires the configured password again. The Android locked screen is protected from screenshots/app-switcher capture. Local password fields do not use Android autofill; the shared join password retains it.

This is a local interface gate, not content encryption. It neither revokes device/API tokens nor removes notification previews already delivered by the operating system. Web retains unsent drafts and attachments behind the gate; an interrupted transfer requires checking the timeline before retrying because a lost response cannot undo a server save. Native apps keep the text draft and queued files behind the lock; on Android a send in flight when the app leaves the foreground stops and reports "Send interrupted", so check the timeline before retrying. Old unlock results, requests and prompts cannot open or repaint a later locked session. A forgotten local password is recovered by clearing Ferry's data (on iOS, deleting and reinstalling the app); that also removes the saved device connection, so connecting again needs the server's shared password. On iOS the connection lives in the Keychain, which survives an uninstall, so the first launch of a new installation discards it.

Acceptance: set a password, reopen Ferry, reject a wrong password and unlock with the right one. Change/remove only after current-password verification. Repeat with Web over LAN HTTP, where the worker must derive the same verifier as WebCrypto. Switching Web tabs must retain the session without a password and with one configured, and an ongoing batch must continue. Leaving the document still closes the gate: make delayed Session, message, preview and upload responses finish while locked and verify they cannot reveal data; unlocking starts a fresh read.

The lock notice also records the contract for later token and notification features: creating or revoking API tokens must request the local password again, and notification previews must remain hidden while a local password is set. Those controls are not introduced by this feature.

## Profile photo framing

Before sharing a new photo, the editor can move its crop, zoom and rotate it. Before Save, Cancel discards the edit without changing the current profile. A submitted Save belongs to its session; closing a view cannot undo a change already accepted by the server. Save publishes only a small raster result; it does not keep or upload the full source. The Web crop also supports arrow keys (Shift for larger moves), resets and arbitrary angles. Selection, decode and Save belong to the current session and Settings visit; locking, backgrounding or leaving discards the editor. Source dimensions are checked before decoding and decoded dimensions are checked again.

Acceptance: a nonsquare photo can be positioned, zoomed, rotated and reset without exposing blank corners; Cancel preserves the previous server photo, Save shares the chosen crop, and a delayed decode cannot reopen an editor after a session/view change.

## Server storage display

The storage indicator is enabled locally with the ring style by default. Settings offers a continuous line or segments, and a switch to hide it. Hiding also stops this browser's storage requests; choosing a style does not change the server or accelerate polling. It describes the capacity writable by the server on its attachment volume, including other data on that volume. An unavailable reading stays visibly unknown. See [Server storage indicator](server-storage.md).

[Changing server](change-server.md)
