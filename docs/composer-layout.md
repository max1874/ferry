# Adaptive message composer

> English | [简体中文](composer-layout.zh-Hans.md)

**Decided (Xalalau, 2026-12-06)**: Web, Android and iOS may place the message editor between the composer buttons only when a usable writing area remains. Otherwise the editor occupies a full-width row above the buttons.

## Layout boundary

The decision uses the composer's actual available width after its padding, the visible control groups, their gaps and the editor's own horizontal insets. A viewport breakpoint alone cannot account for an expanded sidebar, expiry controls or larger text.

The implementation reserves a usable inline text width of at least the larger of **200 logical units** and **12 times the editor's effective font size**: CSS pixels on Web, density-independent pixels on Android and points on iOS. The font-based part grows with text scaling. This is an inline admission threshold; an exceptionally narrow window still gives a stacked editor all the available width.

The editor moves above both control groups when that threshold does not fit. Buttons keep their existing touch targets. If the control groups cannot share the lower row, they can occupy separate rows below the editor.

## Resting narrow composer

**Decided (Xalalau, 2026-12-12)**: only a composer that needs the upper writing row folds into a normal single-row bar while its editor is unfocused. Activating the same editor reveals the existing writing row above the controls. Losing editor focus folds it again. A composer with enough inline writing space keeps its existing layout and content-driven height in both focus states.

The folded editor shows one text line without changing the draft or its multiline input behavior. Focus restores the existing growth and scroll limits; it does not introduce a two-line text minimum. Colors, borders, corners, insets, control sizes and action behavior stay as they are. Only the inactive preview clips adjacent-line text using the existing line metrics and insets; the complete draft remains in the same editor.

Folding must leave a usable activation target: at least 44 CSS pixels on Web, 48 dp on Android and 44 pt on iOS. These are activation-target minima, not the comfortable writing-space budget. If very narrow space or large text prevents that, keep the existing stacked/wrapped fallback. Do not hide controls, shrink their touch targets or let them overlap the editor to force a single row.

## Editing continuity

Changing available width only changes placement. It must not create a second editor, replace the current native text view, clear the draft, move the selection, dismiss the keyboard or cancel an active input-method composition. The same rule applies while showing or hiding an expiry control and while changing text size.

Composer size changes also preserve the current reading position and follow-newest decision, including a confirmed send still waiting for a fresh timeline read.

The queue, reply context, voice capture and explicit Send retain their existing behavior. Rearranging the composer never submits a draft or reads the clipboard.

## Acceptance

1. With every available composer control shown at a narrow phone width, activating the editor gives ordinary and multiline text the full row above all buttons; no button overlaps the editor.
2. At a wider width, the editor may share the control row only after reserving the complete usable-width threshold, excluding padding and any scrollbar gutter.
3. Enlarging text, changing the expiry controls and expanding a Web sidebar recompute the layout from the current space. Neither text nor control groups overlap.
4. Resize a focused editor across the boundary with a draft, a nonempty selection and active composed text. The editor object, draft, focus, selection and input-method composition survive.
5. Repeat with the queue, reply and disabled-send states. Existing actions, accessible names and send/cancel behavior remain intact.
6. At a foldable narrow width, compare unfocused, focused and unfocused-again states with an empty field and a multiline draft. The folded bar uses one row, activation restores the existing writing area, and text/selection survive. Repeat at a wide width to verify that neither focus state changes the original inline layout or height.
