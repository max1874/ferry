# iOS notification validation

> English | [简体中文](ios-notification-validation.zh-Hans.md)

These checks are pending on an Apple toolchain and an iOS Simulator or device. The notification implementation has been reviewed statically; the Linux porting environment cannot compile Swift against the Apple SDK or exercise UserNotifications and background refresh. Android regression results do not establish iOS runtime behavior.

## Setup

Use a controlled Ferry server or a test service that can hold a response until the test releases it. Join the iOS client, allow notifications, enable **New messages** and **Show message preview**, and create a second timeline named Work. Visit Work once so its notification cursor is seeded, then view another timeline. Send the test messages from another device.

Use a fresh installation state for a **cold** check: no in-memory session, with the saved origin and Keychain credential available. A **warm** check uses the already joined session. Keep the server, Keychain and model identity changes observable in the test harness; do not log credential values or private message bodies.

## Delivery after a state change

1. Hold an arrivals response containing a new message. Enable the local app lock, then release the response. Any notice that remains must use the generic title and an empty body. Notices delivered before the lock was enabled must be withdrawn.
2. Repeat while turning **Show message preview** off. Repeat with **New messages** off, a different selected-timeline set, and **Files only** on. The final delivery must follow the current selection; an excluded message must not notify.
3. Hold an arrivals or head response, then sign out or replace the server/device credential. Release the old response. It must neither notify nor write cursors for the replacement session.
4. Exercise the UserNotifications acceptance boundary in an instrumented test adapter: hold the completion of `add`, configure the local lock or replace the session/preferences, then complete the old request. The invalidated request must not remain pending or delivered. This also checks cleanup after an acceptance that finishes after the initial `clear()`.
5. With the local lock enabled from launch, background checks must never include message text, sender names or file names in previews. An unavailable Keychain credential must suppress delivery until it can be read again.

## A late 401 must belong to the current session

1. **Warm session:** hold a notification catalog/arrivals request from session A, connect session B, and then release A's response as unauthorized. B must remain joined and its background refresh schedule must remain active. The old result must not revoke B's credential, clear B's cursors or cancel B's refresh request.
2. **Cold session before device discovery:** begin a cold notification check and hold its `currentDevice` response. Replace the saved origin or credential and establish session B before releasing the old response as unauthorized. This stale cold result must be skipped, rather than treated as a sign-out of B.
3. **Cold session after device discovery:** repeat with the delayed 401 from catalog/arrivals. It must have the same result as the warm case.
4. **Control:** repeat without replacing the session. A 401 for the identity that is still current must retain the normal revoked-device/sign-out behavior and stop scheduling checks for that identity.

Record the app commit, Xcode/SDK and device versions, the scenario exercised, and the observed result. Successful compilation alone does not complete these runtime checks.
