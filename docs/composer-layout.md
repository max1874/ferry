# Message composer

> English | [简体中文](composer-layout.zh-Hans.md)

**Decided (Max, 2026-12-25)**: on iPhone, on Android and wherever the Web composer is narrow, the composer is one row. It replaces the narrow composer that moved its editor above the buttons while typing and folded into a bar at rest (Xalalau, 2026-12-06, 2026-12-12 and 2026-12-15): five controls inside one outlined surface changed places whenever the keyboard opened. The wide Web composer keeps its layout.

**Decided (Max, 2026-12-26)**, replacing the round **+** beside an outlined field of the day before: the row is one field that holds everything, in the manner of the ChatGPT iOS app: **+** at its start, the text, and the microphone or Send at its end. It has no outline and no line of small print around it.

## The row

- **+** opens Photos, Files, the camera choices where the platform has them, and **Message expiry**. It stays at the field's lower left as the field grows.
- **Decided (Max, 2026-12-27)**, replacing the **Message** hint and, in the wide Web bar, "Send to other devices": an empty field shows no text of its own; screen readers still call it Message. Replies, the Agent timeline and captions keep their hints: in the middle at rest, beside the caret while editing, and where the text starts while files are queued.
- The field's trailing end holds one action: the microphone, or Send once the draft has something other than whitespace or any attachment is queued or being prepared. Both take the same room, so changing one for the other never rewraps the text.
- Opening the keyboard moves the row up and the hint to the caret, and changes nothing else. The caret shows the focus; the field has no focus outline.
- The field grows upward to five lines, then scrolls.
- The field is lifted from the page by its own fill: white with a soft shadow in Light; in Dark a step lighter than the page, with light on its top and bottom edges. Android's row stands on the page color, without a band or a caption of its own.
- Send is a filled circle, black in Light and white in Dark.
- A set expiry shows as a short duration, such as **1h**, in secondary text right after **+**, and is part of that button's accessible description. A reply takes no files, but **+** still opens for its expiry. The Agent timeline has no expiry, so nothing about it shows there.

Two costs are accepted: choosing an expiry takes one more tap than a separate timer button, and recording starts only from an empty field.

Touch targets are at least 44 CSS pixels on Web, 48 dp on Android and 44 pt on iOS, at every text size.

## Queued photos and files

**Decided (Max, 2026-12-27)**, replacing the framed queue panel above the field, in the manner of the ChatGPT iOS app, on Web, Android and iOS: what is queued sits inside the field, above the text, as a row of square tiles that scrolls sideways.

- A photo or a video fills its tile; a video also shows its length. A recording shows its length and plays in place. Anything else, including a picture this device cannot decode, shows its kind, name and size.
- Each tile has its own remove button. On iOS and Android a long press also offers **Remove all**. There is no heading, count or Clear button.
- Text can be typed beside the queue. One Send publishes the files in order, then the text as its own message; see the [product core](product-core.md#product-principles).
- While sending, the file in flight carries a progress ring, the row starts at that file, the text and the queue are locked, and **Stop** stands in Send's place. A confirmed file leaves the row.
- The wide Web bar holds the same tiles.

## Wide Web composer

The wide bar keeps **+**, the timer, the editor, the microphone and Send side by side. Web chooses between the two arrangements from the composer's own width, not the viewport's, so an expanded sidebar counts: the wide bar needs room for its controls plus the larger of 200 px and 12 times the editor's font size. The rule does not depend on which controls are showing, so choosing an expiry or typing never switches the arrangement.

## Editing continuity

- Changing the width, the text size or the arrangement never creates a second editor, clears the draft, moves the selection, dismisses the keyboard or cancels an active input-method composition.
- Tapping the conversation, Android Back (including dismissing the keyboard) and Web Escape remove the editor's actual focus without changing the draft. On Web, a menu, dialog or input-method composition takes Escape first.
- A change in the composer's height keeps the reading position and the decision to follow the newest message, including a confirmed send still waiting for a fresh timeline read.
- Rearranging the composer never submits a draft or reads the clipboard. Showing Send does not submit anything.

## Acceptance

1. At a phone width, compare the row at rest, with the keyboard open, with one line and with more than five lines of text. Only the field's height and its action change.
2. Type, delete, and type only spaces and line breaks: Send appears only for a draft with other characters, and the text never rewraps when the action changes.
3. Queue a file from each entry point, and remove the last one: Send is there while something is queued, being prepared or waiting for a retry; the microphone returns after it.
4. Choose an expiry from **+**: the duration appears beside it, the next send carries it, and a confirmed send returns to the default. Repeat while replying. With expiring messages off in Settings, **+** has no expiry entry.
5. Resize a focused Web composer across the boundary with a draft, a selection and active composed text: the editor, draft, focus, selection and composition survive.
6. Reach **+**, the editor and the action by keyboard, and send from there. The action that is not showing is absent from hit testing and accessibility navigation.
7. Queue one photo, several photos, and a video, a recording and a document together, then type beside them and send: the files arrive in order, then the text. Stop during a file, and separately make the text fail after its files: everything unsent stays, and the next Send repeats nothing the server confirmed.
8. Review Light and Dark at rest, with a draft, with a queue and with a set expiry, and at a large text size.
