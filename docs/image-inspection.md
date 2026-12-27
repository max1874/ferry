# Image inspection

> English | [简体中文](image-inspection.zh-Hans.md)

## Decision and boundaries

**Decided (Xalalau, 2026-12-10)**: a loaded profile photo in a timeline sender run opens when clicked or activated with the keyboard. Web, Android and iOS inspect the already shared profile raster, including all four corners. This does not recover a larger source photo, change the profile, or insert the avatar into an attachment gallery. A fallback initial or robot is decorative and has no unavailable-photo action.

Image viewers support pinch to zoom on touch screens and bounded panning while enlarged. Web also supports the mouse wheel and has visible Zoom in, Zoom out and Reset controls. **Decided (Max, 2026-12-27)**: iPhone and Android have no zoom buttons; a double tap zooms to the tapped point and back, and VoiceOver and TalkBack keep zoom and pan as actions. Fit is 100%; zoom is bounded to 800%. The source point under the pinch or wheel is retained until an image edge requires clamping. Letterboxed axes remain centered until the enlarged raster fills that axis.

Changing the selected image, closing, or reopening resets the transform and retires its pointer/gesture state. A completed pinch or pan cannot trigger dismissal. Native one-finger swipes act only at fit: across moves to the next or previous image, down closes. On Web, Previous, Next, Close and Escape remain available while zoomed; native viewers close by a tap at any zoom, the system back action or the screen reader's Close action. A shared profile revision change or connection reset retires its expanded photo on the next client synchronization.

The PR #101 image/file presentation policy, admitted-image limits, profile limits and original download route remain authoritative. Zoom transforms an already admitted raster; it does not fetch another original, re-encode it, change its name or authorize neighboring downloads.

## Finite acceptance checklist

1. A loaded timeline avatar opens via tap/click and, on Web, Enter/Space. The expanded photo reuses the shared raster; no attachment Save or gallery strip appears.
2. A missing or failed photo keeps its established fallback. Deleting or replacing the shared photo closes an expanded older revision when observed.
3. Wheel and two-finger pinch zoom the displayed image; a subsequent pan stays within raster bounds and cannot close the viewer.
4. Zoom cannot go below fit or above 800%; Reset (Web) or a second double tap (native) centers the image. Orientation/viewport changes reclamp its position.
5. Next, Previous and reopening start fitted. Image navigation, keyboard dismissal and original-byte downloads still work.
6. Native gesture teardown, profile presentation, VoiceOver/TalkBack labels and lock/background behavior require device or simulator checks in addition to geometry tests.

## Reproducible checks

Build the packaged server from this branch, then run:

```sh
go build -o /tmp/ferry-viewer ./cmd/ferry
FERRY_BIN=/tmp/ferry-viewer node --test --test-concurrency=1 scripts/web-image-viewer.test.cjs scripts/web-sender-runs.test.cjs scripts/web-history-features.test.cjs scripts/web-image-settings.test.cjs
```

The browser fixture uses isolated local data and profiles. Its image-viewer test sends real Chromium touch contacts, exercises wheel/pan and keyboard avatar activation, verifies removal and transform reset, and compares a downloaded file with its original bytes. Optional `FERRY_VIEWER_SCREENSHOT` writes one acceptance screenshot outside the repository. `FERRY_BROWSER_DRIVER` and `FERRY_CHROMIUM` select an installed compatible browser driver and executable.

Android `ImageZoomTest` and iOS `ImageZoomTests` cover letterboxing, extreme panning, anchor preservation, zoom bounds and resizing. Their source is not evidence of a native build or a completed physical-device journey.
