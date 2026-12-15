# Adaptive message composer

> English | [简体中文](composer-layout.zh-Hans.md)

**Decided (Xalalau, 2026-12-06)**: Web, Android and iOS may place the message editor between the composer buttons only when a usable writing area remains. Otherwise the editor occupies a full-width row above the buttons.

## Layout boundary

The decision uses the composer's actual available width after its padding, the applicable control groups, their gaps and the editor's own horizontal insets. Measure the complete controls, including Send, before applying compact visibility so hiding that button cannot alternate the composer between narrow and wide layouts. A viewport breakpoint alone cannot account for an expanded sidebar, expiry controls or larger text.

The implementation reserves a usable inline text width of at least the larger of **200 logical units** and **12 times the editor's effective font size**: CSS pixels on Web, density-independent pixels on Android and points on iOS. The font-based part grows with text scaling. This is an inline admission threshold; an exceptionally narrow window still gives a stacked editor all the available width.

The editor moves above both control groups when that threshold does not fit. Buttons keep their existing touch targets. If the control groups cannot share the lower row, they can occupy separate rows below the editor.

## Resting narrow composer

**Decided (Xalalau, 2026-12-12; refined 2026-12-15)**: only a composer that needs the upper writing row folds into a normal single-row bar when its editor is unfocused and its draft is empty after trimming whitespace and line breaks. Activating the same editor reveals the existing writing row above the controls. A nonblank draft keeps that writing row open after focus leaves. Moving focus to Send or activating it must finish before folding can remove that action. A composer with enough inline writing space keeps its existing layout and content-driven height in both focus states.

Tapping the conversation background dismisses the editor's actual focus. Android Back, including dismissal of the software keyboard, also leaves editing; Web Escape dismisses composer focus when no menu, dialog or input-method composition owns the key. Native navigation away retires focus with the view. Dismissal never clears or trims the stored draft: whitespace only determines whether the editor can fold.

**Decided (Xalalau, 2026-12-15)**: use the message composer's space more efficiently. Folding the unused writing row leaves more vertical room for messages. In the collapsed compact bar, hide Send until the user expands the editor or adds any attachment, and return the button's width and gap to the editor. The empty collapsed editor's placeholder is exactly **Message**. Expanded and normal wide editors retain their existing contextual placeholder and visible Send.

Attachment visibility follows the existing outgoing state, regardless of whether the attachment comes from a picker, drop, explicit paste, a text file, recording or capture. Pending preparation and queued/retry items keep the action available with its existing enabled/disabled behavior. Removing the last pending attachment hides Send only if the editor is still collapsed. Ongoing send/cancel controls remain operable; showing Send does not submit anything.

The folded editor shows one text line without changing the draft or its multiline input behavior. Focus restores the existing growth and scroll limits; it does not introduce a two-line text minimum. Colors, borders, corners, insets, control sizes and action behavior stay as they are. Only the inactive preview clips adjacent-line text using the existing line metrics and insets; the complete draft remains in the same editor.

Folding must leave a usable activation target: at least 44 CSS pixels on Web, 48 dp on Android and 44 pt on iOS. These are activation-target minima, not the comfortable writing-space budget. If very narrow space or large text prevents that, keep the existing stacked/wrapped fallback. Apart from the compact Send rule above, do not hide controls to force a single row; never shrink their touch targets or let them overlap the editor.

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
6. At a foldable narrow width, focus the empty editor, then tap the conversation background or dismiss editing through Back/Escape as supported by the platform. Assert actual focus is gone and the composer folds. Repeat with spaces, tabs and line breaks: it folds without changing the stored draft. Repeat with ordinary and multiline nonblank drafts: focus leaves but the writing row remains expanded, with text and selection preserved. The folded bar uses one row, hides Send without reserving its width and uses exactly Message as its placeholder. Activation restores the existing writing area, contextual placeholder and Send. Clearing an unfocused nonblank draft also recomputes the layout. Repeat at a wide width to verify that both focus states retain the original inline layout, placeholder and Send.
7. Admit attachments through each supported entry point without first focusing the editor. Send appears as soon as outgoing attachment state exists, remains available through preparation/retry, and disappears after the last removal only when collapsed. Sending still requires its explicit action.
8. Traverse from the editor to Send by keyboard and activate it by pointer and keyboard. The action completes without disappearing between focus loss and activation. A hidden Send is absent from hit testing and accessibility navigation. Resize around the admission boundary to rule out visibility/layout oscillation.
9. In matching Light and Dark captures, use the same content, viewport and state to compare the identified upstream base with the proposal. Label the saved vertical message area and the horizontal editor width reclaimed from Send; include compact idle, expanded, attachment and normal wide states. Identify renderer and source revision, and label older evidence as historical.
