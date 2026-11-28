# Clipboard: why there is no automatic synchronisation

> English | [简体中文](clipboard-sync.zh-Hans.md)

## In three sentences

Automatic cross-device clipboard synchronisation was implemented once on 2026-09-08 across Web, iOS and Android, then withdrawn in full together with the LAN TLS introduced for it. The implementation did not reliably put content on the clipboard while the user worked in another app. That limitation of Ferry's experiment, rather than a universal rule about every OS clipboard API, was the reason to remove it. Ferry does not import or replace clipboard contents automatically: pasting into the composer is a user action, as is choosing Copy from a text message’s menu. Neither action enables synchronization.

This document exists so the next proposal does not have to rerun the same measurements.

## Problem and evidence

1. **Decided (Max, 2026-09-08)**: bring automatic cross-device clipboard synchronisation into scope, with automatic writes of received content and one-tap sending from the clipboard, off by default.

2. **Observed (measured 2026-09-08, Chrome 152)**: on a LAN HTTP page, `navigator.clipboard` does not exist.

   ```
   {"origin":"http://192.168.110.45:8099","isSecureContext":false,
    "hasClipboardObj":"undefined","hasWrite":"undefined","hasClipboardItem":"undefined"}
   ```

   A plain HTTP origin is not a secure context merely because its IP address is private; loopback is a different case. To unlock the Web app, a self-signed local CA and `-tls` were introduced at the time.

3. **Observed (measured 2026-09-08)**: after switching to self-signed HTTPS, `isSecureContext` became `true`, a clipboard write without a user gesture succeeded, and the macOS system clipboard really received the PNG the browser generated. The technical path worked.

4. **Observed (measured 2026-09-08, 4 attempts)**: when the browser window is not the operating system's frontmost window, `navigator.clipboard.writeText` neither resolves nor rejects; Chromium suspends the write until the window regains focus. `document.hasFocus()` returning `true` is not enough to tell. The mitigation at the time was a timeout on every write.

   ```
   {"status":"Ferry could not reach this clipboard: the clipboard did not respond",
    "messages":2,"hasFocus":true}
   ```

5. **Source at the time**: the iOS implementation (`ae70ef5`) gated sync on the active session and could write text or an image. Android (`7fc65e4`) gated on the foreground session and wrote text only; sending clipboard text to the server required a tap. A browser focus measurement is not a background read/write test of either phone OS.

6. **Observed (measured 2026-09-09, Chrome 152)**: on a **plain HTTP** LAN page, `document.execCommand('copy')` with a user gesture works, returns `true`, and the content really lands in the macOS system clipboard.

   ```
   page http://192.168.1.20:42817   isSecureContext: false   navigator.clipboard: undefined
   after click navigator.userActivation.isActive: true
   document.execCommand('copy') -> true
   pbpaste -> FERRY-EXECCOMMAND-GESTURE-TEST-20260909
   ```

   The synchronous `execCommand` is not deferred the way the asynchronous Clipboard API is, so the failure mode in evidence 4 does not exist on this path.

## Decisions

- `4610ce6` and `ace60f8` removed the automation and built-in LAN TLS/CA on September 8 (commit dates, +08:00). The replacement Copy control landed September 9 in `b49614f`. A deployer’s private TLS reverse proxy is a separate, later option; it does not enable sync.

  Reasoning at withdrawal: in the implemented flow the user still had to bring Ferry forward. The user needs something in the clipboard in order to paste it into **another** app, so the flow is necessarily "bring Ferry to the front → switch to the target app → paste". Compared with a copy button on each message — "bring to the front → tap Copy → switch away → paste" — automation saves one tap. The cost is a state machine on each platform (loopback guard, home-screen guard, generation gate, write timeout), an unfixable and invisible failure mode, and a Web-side coupling to "must be HTTPS", because the Web implementation used the asynchronous Clipboard API.

- **Recorded in `ace60f8`**: give up Ferry-managed cross-device clipboard interoperability; each device handles only its own clipboard. This explicitly gives up the "copy an image in a Mac browser, paste it straight into a Windows browser" scenario; writing an image into the browser clipboard requires `ClipboardItem`, which exists only in a secure context. After weighing "install a CA certificate once on every device", the user chose to give that scenario up.

- **Decided**: the copy control uses `execCommand('copy')` (evidence 6), not `navigator.clipboard`. That makes the Web app work over plain HTTP, with no secure context, no permission and no write timeout.

- **Decided**: the copy control appears only on text messages. Ferry's textarea-based copy implementation copies text, not file bytes.

In v1.0.5 Copy was an icon beneath the text. Current Web, Android and iOS timeline rows offer it in the message menu.

## Data and I/O guarantees

| Rule | Mechanism | Counterexample and check |
| --- | --- | --- |
| Ferry does not read the clipboard without a user action | The composer reads pasted content in response to the user’s Paste command | Native paste handlers can read text or an image; opening a conversation does not import clipboard contents. See [native image paste](native-image-paste.md) |
| Ferry does not write the clipboard without a user action | Writes happen only inside the copy control's click handler | Receiving a new message leaves the clipboard unchanged |
| No pending asynchronous Web clipboard write | `execCommand` returns synchronously during the copy action | If Web copy fails, Ferry selects the text and prompts the user to use the platform’s copy shortcut |
| No secure context needed | `navigator.clipboard` is not used | The Web text-copy path can run on plain LAN HTTP; browser refusal still takes the manual path |

## Known boundaries

- **File messages have no Copy action.** Outside message menus, Devices can copy the server address, and Integrations can copy a newly issued token. Neither writes unless the user chooses Copy.
- **`execCommand('copy')` is marked deprecated.** The recorded Chrome result does not establish support in every browser. If it is ever removed, Web copying either moves to `navigator.clipboard.writeText` (secure context required) or falls back to the user selecting text and pressing Ctrl/Cmd+C.
- **Android Copy** writes text with the platform clipboard API; Ferry does not need to read it back. Any clipboard overlay or notice is system UI and can differ by Android version.

## Acceptance criteria (not a cross-device test report)

1. On a plain HTTP LAN page, choosing Copy on a text message puts its exact text on the system clipboard.
2. Receiving a new message leaves the clipboard unchanged.
3. On iOS and Android, after tapping Copy, the same text can be pasted in another app.
4. File messages have no Copy control.
