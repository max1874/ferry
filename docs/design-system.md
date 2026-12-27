# Ferry Design System

> English | [简体中文](design-system.zh-Hans.md)

**Decided (Max, 2026-12-12)**: this is the canonical reference for Ferry's visual hierarchy, palette and component construction across Web, Android and iOS. Read it before changing UI. It complements the [product core](product-core.md), [Settings contract](settings.md), [contribution guide](../CONTRIBUTING.md) and [repository rules](../AGENTS.md).

The shared goal is a legible LAN sharing workspace: navigation, content, cards, editing and transient actions should be distinguishable without introducing a new layout or identity. Light uses a soft canvas and brighter panels. Dark uses several charcoal levels. Common semantic roles connect the clients; native controls, text scaling and platform behavior remain native.

**Decided (Max, 2026-12-12)**: retain this hierarchy with a darker, more neutral charcoal palette, restrained cool accents and quieter borders in both appearances. Microsoft Teams informs the balance between surfaces and emphasis; Ferry keeps its own colors, layout and identity. Selected navigation uses a clearly filled row without a colored leading strip. A composer has one outer surface and focus boundary, never a second framed text box inside it. iOS keeps the system grouped backgrounds (a black canvas in Dark) and the system colors of switches and menu-picker values; the accent marks actions, links and selection.

## Source of truth

Color values live in the production definitions below. The tables in this document and its Chinese sibling are generated from those files, rather than maintained as independent color lists. UI consumers should use the semantic roles instead of copying their hexadecimal values. A necessary platform exception has a named role and a documented reason.

| Platform | Definition and consumers | Ownership |
| --- | --- | --- |
| Web | [theme.css](../internal/webui/assets/theme.css), [theme-boot.js](../internal/webui/assets/theme-boot.js), [app.css](../internal/webui/assets/app.css), [Settings styling](../internal/webui/assets/settings.css) | The palette owns app surfaces and states; component styles consume it. Boot resolves local appearance before app code. |
| Android | [FerryTheme.kt](../android/app/src/main/java/com/max1874/ferry/FerryTheme.kt), [FerryApp.kt](../android/app/src/main/java/com/max1874/ferry/FerryApp.kt), [message presentation](../android/app/src/main/java/com/max1874/ferry/MessagePresentation.kt) | One production provider exposes Material3 roles and Ferry-specific surfaces. Preview and test rendering use that provider too. |
| iOS | [FerryTheme.swift](../ios/Ferry/Ferry/FerryTheme.swift), [AccentColor](../ios/Ferry/Ferry/Assets.xcassets/AccentColor.colorset/Contents.json), [message presentation](../ios/Ferry/Ferry/MessagePresentation.swift) | Adaptive UIKit colors bridge to SwiftUI. Local container modifiers preserve native Forms, Lists, controls and Liquid Glass. |

Web deliberately retains an explicit CSS system-dark fallback for a missing boot script; it does not require `light-dark()` support. The checker compares that fallback with the explicit Dark palette. The small boot-script and initial metadata color pair must mirror the canvas, because they run before CSS can be read; the checker verifies those values too.

## Palette and role correspondence

The shared rows describe opaque app-owned surfaces. iOS native menus and hover behavior do not receive fabricated app colors; its canvas, panels, inset panels and fields are the system grouped backgrounds rather than these values, and its cyan accent is a deliberate platform variant. Most iOS body labels retain native `primary` styling; `primaryText` is the explicit role for app-owned text that needs it.

<!-- theme-palette:start -->

This region is generated from production definitions. Update it with the command below; do not copy color values by hand.

| Role | Use | Light | Dark | Web | Android | iOS |
| --- | --- | --- | --- | --- | --- | --- |
| Main canvas | Page content behind cards | `#F5F5F7` | `#18191C` | `--base` | `canvas` | Native / see below |
| Navigation | Sidebar, app chrome | `#EBECEF` | `#131416` | `--navigation` | `navigation` | Native / see below |
| Panel | Cards and incoming messages | `#FFFFFF` | `#222428` | `--raised` | `panel` | Native / see below |
| Inset panel | Nested content and code/quote blocks | `#F8F8FA` | `#1D1F23` | `--soft` | `inset` | Native / see below |
| Input | App-owned text fields | `#FFFFFF` | `#151619` | `--field` | `input` | Native / see below |
| Overlay | Web menus; Android elevated surfaces | `#FFFFFF` | `#2B2D32` | `--menu` | `elevated` | Native / see below |
| Hover | Pointer hover and highest Android surface | `#E2E4E9` | `#34363C` | `--hover` | `hover` | Native / see below |
| Selected | Selection with a separate state indicator | `#CDD7E8` | `#363B49` | `--selected` | `selected` | `selected` |
| Outgoing message | Current-device message bubble | `#E9EDF5` | `#292E39` | `--outgoing` | `outgoing` | `outgoing` |
| Divider | Decorative separation | `#DFE1E5` | `#36383D` | `--border` | `divider` | `divider` |
| Control outline | Essential boundaries, field outline | `#7B8089` | `#7B7F89` | `--control-border` | `outline` | `outline` |
| Primary text | App-owned foreground | `#22252B` | `#F1F2F4` | `--text` | `text` | `primaryText` |
| Secondary text | Metadata, hints and placeholders | `#535B67` | `#B8BDC7` | `--muted` | `secondaryText` | `secondaryUIColor` |
| Blue accent / focus | Web focus/links and Android primary | `#0057AD` | `#9DBBEA` | `--focus` | `accent` | Native / see below |
| Error | Error text and icons | `#B42318` | `#FFB4AB` | `--error` | `error` | `errorText` |
| Warning | Warning and offline text | `#805000` | `#FFD083` | `--warning` | `warning` | `warningText` |

### Web-specific roles and aliases

| Token | Use | Light | Dark |
| --- | --- | --- | --- |
| `--contrast` | Primary filled action | `#0a0a0a` | `#f3f3f3` |
| `--on-contrast` | Label on the primary action | `#ffffff` | `#080808` |
| `--danger-fill` | Destructive filled action | `#a3342d` | `#a3342d` |
| `--on-danger` | Label on the destructive action | `#ffffff` | `#ffffff` |
| `--success` | Positive status | `#187745` | `#6fcf97` |
| `--tag-ground` | Opaque backing of a tag chip | `var(--raised)` | `var(--navigation)` |
| `--tag-tint` | Semantic tag color mixed into its backing | `16%` | `30%` |
| `--storage-track` | Storage indicator track | `#e2e3e7` | `#3b3e45` |
| `--composer-shadow` | Composer elevation shadow | `rgb(0 0 0 / .08)` | `rgb(0 0 0 / .35)` |
| `--faint` | Alias for secondary text | `var(--muted)` | `var(--muted)` |
| `--focus-border` | Alias for control outline | `var(--control-border)` | `var(--control-border)` |
| `--link` | Alias for focus/accent | `var(--focus)` | `var(--focus)` |

### Native accent and accessibility variants

| Role | Definition | Light | Dark |
| --- | --- | --- | --- |
| Android label on blue action | `onAccent` | `#FFFFFF` | `#072D55` |
| iOS cyan accent | `AccentColor asset` | `#006F91` | `#70D8FA` |
| iOS label on filled cyan action | `onAccent` | `#FFFFFF` | `#043544` |
| iOS Increase Contrast: secondary text | `secondaryUIColor` | `#394455` | `#E0E7F1` |
| iOS Increase Contrast: control outline | `outline` | `#4B5B70` | `#B8C7DB` |

### Android derived colors

| Role | Production expression |
| --- | --- |
| `queue` | `text.copy(alpha = .06f).compositeOver(elevated)` |
| `queueOutline` | `divider` |

### Android Material3 role mapping

| Material3 role | Production expression |
| --- | --- |
| `primary` | `accent` |
| `onPrimary` | `onAccent` |
| `primaryContainer` | `selected` |
| `onPrimaryContainer` | `text` |
| `inversePrimary` | `inverse.accent` |
| `secondary` | `secondaryText` |
| `onSecondary` | `input` |
| `secondaryContainer` | `selected` |
| `onSecondaryContainer` | `text` |
| `tertiary` | `accent` |
| `onTertiary` | `onAccent` |
| `tertiaryContainer` | `outgoing` |
| `onTertiaryContainer` | `text` |
| `background` | `canvas` |
| `onBackground` | `text` |
| `surface` | `panel` |
| `onSurface` | `text` |
| `surfaceVariant` | `inset` |
| `onSurfaceVariant` | `secondaryText` |
| `surfaceTint` | `panel` |
| `inverseSurface` | `inverse.panel` |
| `inverseOnSurface` | `inverse.text` |
| `error` | `error` |
| `onError` | `input` |
| `errorContainer` | `error.copy(alpha = .12f).compositeOver(panel)` |
| `onErrorContainer` | `error` |
| `outline` | `outline` |
| `outlineVariant` | `divider` |
| `scrim` | `Color.Black` |
| `surfaceBright` | `elevated` |
| `surfaceDim` | `navigation` |
| `surfaceContainer` | `elevated` |
| `surfaceContainerHigh` | `elevated` |
| `surfaceContainerHighest` | `hover` |
| `surfaceContainerLow` | `inset` |
| `surfaceContainerLowest` | `input` |
| `primaryFixed` | `lightColors.outgoing` |
| `primaryFixedDim` | `lightColors.selected` |
| `onPrimaryFixed` | `lightColors.text` |
| `onPrimaryFixedVariant` | `lightColors.secondaryText` |
| `secondaryFixed` | `lightColors.inset` |
| `secondaryFixedDim` | `lightColors.hover` |
| `onSecondaryFixed` | `lightColors.text` |
| `onSecondaryFixedVariant` | `lightColors.secondaryText` |
| `tertiaryFixed` | `lightColors.outgoing` |
| `tertiaryFixedDim` | `lightColors.selected` |
| `onTertiaryFixed` | `lightColors.text` |
| `onTertiaryFixedVariant` | `lightColors.secondaryText` |

<!-- theme-palette:end -->

## Hierarchy and state rules

Use canvas for the page, navigation for the rail or app chrome, panel for content cards, inset for subordinate content, field for editing, and overlay for transient app-owned surfaces. Outgoing messages have their own tint; message ownership continues to be expressed through placement and sender metadata. A bright or dark color alone is not permission to use a role with a different purpose.

Selection, hover and focus are different states. Selection uses a full-row fill plus a checkmark, emphasized label or equivalent native indicator and the correct accessibility state. Do not add a colored leading rail or inset stripe. The Light selection must remain distinguishable from its navigation surface and from hover. Hover and keyboard focus retain a selected row's fill; focus adds its own indicator. Keyboard focus uses a visible high-contrast indicator and must remain visible in menus, fields, dialogs and compact layouts. Disabled controls keep native availability and accessibility semantics; lowering opacity is not a substitute for disabling the action.

Use the divider role for decorative boundaries and the stronger control outline when a boundary identifies a field or other essential control. Avoid adding a heavy outline to every card just to increase separation: the surface levels carry most of that work. Avoid arbitrary alpha overlays on text-bearing surfaces; when an alpha fill is useful, compute contrast against the resulting composite.

The same border responsibilities apply in Light and Dark:

| Responsibility | Shared treatment |
| --- | --- |
| Cards, menus, grouped lists, message surfaces and status/queue containers | Use the subtle divider role. Surface levels and existing spacing establish the hierarchy; the frame is decorative. |
| Secondary actions already identified by text or an icon | Use a quiet frame where the component has one, preserving the label, native hit target and focus treatment. Do not borrow a text field's essential outline for every button. |
| Standalone editable fields and essential control boundaries | Use the neutral control-outline role. Keep text, placeholders and the visible boundary readable against their actual surroundings. |
| Focus | Use the accent or native accessible focus treatment. Add focus to the existing boundary without shifting layout; never substitute a decorative divider for focus. |
| Composer | One message field that also holds **+** and its action, without an outline: `elevated` fill with a soft shadow, and in Dark light on its top and bottom edges. The wide Web bar is one external surface. The inner editor is transparent and unframed, and its instance, selection and input behavior remain intact. The caret shows focus in the field; the wide bar also shows it at its outer edge. Queued tiles lie on the same fill, above the text, with no panel or frame around the row. |

Border widths, corner shapes and insets remain owned by each existing component. A quieter border is a change of semantic role or color, not permission to shrink a hit target or replace a native control. Keep any error border and accompanying explanation distinct from focus.

Android's queue fill and error containers are derived from the palette, not independent constants. Queued tiles that hold no picture use that fill with a decorative divider hairline. Material3 fixed roles intentionally retain their documented light pair; inverse roles use the opposite palette. Elevation uses explicit neutral surface levels. On iOS, secondary text and essential outlines strengthen under Increase Contrast. Filled actions (`ferryProminentAction`) and the idle microphone control tint themselves with `FerryTheme.accent`, which loads the named `AccentColor` asset explicitly, so the accent reaches full-screen presentations too. No container tint is set, so switches and menu-picker values keep their system colors. Cyan filled actions use the explicit on-accent foreground; ordinary native buttons keep native label rendering. Verify the rendered controls in both appearances: a contrast test of the asset alone cannot establish tint propagation or glass compositing.

## Components and reuse

A shared visual system does not mean one radius, font size or height everywhere. A message bubble, an icon action, a text field and a modal have different purposes. Keep those distinctions consistent within each role and preserve platform units: CSS pixels on Web, density-independent and scalable units on Android, and points with Dynamic Type on iOS.

Before adding a component, look for the existing primitive and its semantic class or modifier. Reuse the implementation, including labels, focus behavior, disabled state and callbacks. A new component must explain the user-facing difference that prevents reuse. Do not copy a complete style block and then compensate with later overrides.

| Element | Web entry point | Android entry point | iOS entry point |
| --- | --- | --- | --- |
| Buttons and fields | [app.css](../internal/webui/assets/app.css): existing primary, secondary, field and icon controls | [FerryTheme](../android/app/src/main/java/com/max1874/ferry/FerryTheme.kt) with Material3 controls | Native button/text-field styles; [ferryInput and ferryProminentAction](../ios/Ferry/Ferry/FerryTheme.swift) for app-owned editing and filled actions |
| Navigation and selection | [sidebar and filter styling](../internal/webui/assets/app.css) | [NavigationMenu.kt](../android/app/src/main/java/com/max1874/ferry/NavigationMenu.kt) | [NavigationMenu.swift](../ios/Ferry/Ferry/NavigationMenu.swift), `FerryNavigationList` |
| Messages, cards and metadata | Shared message classes in [app.css](../internal/webui/assets/app.css) | [MessagePresentation.kt](../android/app/src/main/java/com/max1874/ferry/MessagePresentation.kt) | [MessagePresentation.swift](../ios/Ferry/Ferry/MessagePresentation.swift) |
| Settings and grouped lists | [settings-layout.css](../internal/webui/assets/settings-layout.css), [settings.css](../internal/webui/assets/settings.css) | [FerryComponents.kt](../android/app/src/main/java/com/max1874/ferry/FerryComponents.kt), [DeviceSettings.kt](../android/app/src/main/java/com/max1874/ferry/DeviceSettings.kt) | [SettingsView.swift](../ios/Ferry/Ferry/SettingsView.swift), `FerryForm` and `ferryRows` |
| Menus and confirmations | Existing message/navigation menu classes; [confirmation contract](web-dialogs.md) | Native Material3 menu/dialog components with Ferry roles | Native menus/alerts; app-owned Forms use shared container modifiers |
| Composer and outgoing queue | [composer-layout.js](../internal/webui/assets/composer-layout.js) and shared CSS roles | [FerryApp.kt](../android/app/src/main/java/com/max1874/ferry/FerryApp.kt), stable native editor | [TimelineView.swift](../ios/Ferry/Ferry/TimelineView.swift), [MessageInput.swift](../ios/Ferry/Ferry/MessageInput.swift) |
| Tags and status badges | [tags.js](../internal/webui/assets/tags.js) and semantic tag CSS | [Tags.kt](../android/app/src/main/java/com/max1874/ferry/Tags.kt) | [TagsView.swift](../ios/Ferry/Ferry/TagsView.swift) |

App-owned typography distinguishes body content, headings and metadata through the existing platform text styles. Preserve font scaling, wrapping and the current message text-size preference. On iOS, text follows the system size up to the second accessibility step, about twice the default (`ferryTextLimit`); larger system sizes show that step. Do not fix heights that clip translated labels or large text, reduce touch targets to match an icon's painted bounds, or replace native selectors with custom lists merely to match pixels between platforms.

On iPhone, on Android and on a narrow Web composer the row is one field: **+**, the text, then the microphone or Send. No control moves when the keyboard opens. An ordinary empty field shows no hint, in the wide Web bar too; a reply, the Agent timeline and a caption do ([composer layout](composer-layout.md#the-row)). A set expiry shows as a short duration in secondary text right after **+**. Send is a circle in the contrast color. Background taps and editing dismissal remove actual focus without changing the draft. The wide Web bar retains its controls and visible Send.

Use the existing [composer contract](composer-layout.md): changes to width or text size preserve the same editor, draft, focus and selection. Theme changes recompose or repaint the existing view; they do not recreate an input, reset an IME composition or replace navigation state. Menus and dialogs preserve their existing action order, cancel/default focus, keyboard behavior and screen-reader names.

### Time display controls

Place **Time display** after Appearance inside Profile & appearance, retaining the existing grouped surface. The local checkbox/switch reveals **Device time zone** only when enabled; otherwise display follows the current OS time zone. Identify the browser or installation scope beside the control. Web uses the existing Settings selects and checkbox row, Android uses its shared checkbox and native dialog/list, and iOS uses native Form rows, Toggle and a searchable selection view. Preserve the standard focus, selected, disabled, error, text-wrapping and touch-target behavior in both themes.

Do not introduce timezone-specific palette values, borders or typography. Existing timestamp metadata keeps its role; changing the display zone updates its text and accessible description without replacing editors or rows. The short UTC helper and local scope/fallback rules are defined in [Time display](time-display.md).

### Result actions and selection

Favorites, Search and tag/type results reuse existing message menus and selection controls, including their semantic colors, dimensions, context gestures and accessibility labels. Preserve Copy/Reply/Forward/Favorite/Tags/Edit order, put Select messages before Delete, and keep destructive actions last. The result view owns its row identities and selection; sharing a component does not share action scope with hidden chat rows.

Web's [message-results.js](../internal/webui/assets/message-results.js) reuses the chat action builder and [selection-actions.js](../internal/webui/assets/selection-actions.js). One toolbar follows the active page header and feedback remains visible when the composer is hidden. Android uses [SelectionActions.kt](../android/app/src/main/java/com/max1874/ferry/SelectionActions.kt) and its message components; iOS uses [MessageSelection.swift](../ios/Ferry/Ferry/MessageSelection.swift) and [SelectionActionsMenu.swift](../ios/Ferry/Ferry/SelectionActionsMenu.swift). Preserve the ownership and changing-result rules in [Selected message actions](message-selection.md#result-contexts). Validate menus and selection at narrow widths in both themes, retaining the approved surface roles.

### Mobile navigation identity

**Decided (Max, 2026-12-12)**: in the native apps, the name **FerryDrop** belongs inside the opened navigation menu rather than the timeline header. Android uses the localized app-name resource as an accessible drawer heading; its timeline toolbar keeps its existing actions. iOS retains the menu title and removes the repeated timeline title at every width, so rotating a phone or opening a wider window does not bring it back. Contextual titles such as Settings, Search and editors, and first-run branding, remain meaningful and visible.

Web keeps its existing **Ferry** identity in the expanded sidebar. The compact rail hides the brand until the navigation drawer is opened; do not add a second brand to the conversation toolbar or rename the Web app to match native store names. Keep the menu toggle's accessible name and expanded state, and preserve drafts, focus, selection and the desktop sidebar preference when opening or closing the mobile drawer.

### iPhone Duo

**Recommended (Claude, 2026-12-24)**: screens resize with the window; nothing is laid out per device. [Fold.swift](../ios/Ferry/Ferry/Fold.swift) owns the two parts the system leaves to the app:

- Where the system stands the bars on a side, chat actions carry a symbol as well as a title, because a title alone stays in a horizontal bar and takes height from the messages. Horizontal bars keep their words.
- While the device is partly open, received messages stay before an upright fold and outgoing messages, the composer, forms and centered content after it. Scrolling text may cross a level fold.

The iOS 27.1 interfaces are behind a compiler check, so Xcode 26 still builds the app without them.

### Role-specific component contracts

The definitions below own the current measurements; use their named tokens or primitives for matching components. A change to a contract also updates this section in both languages.

| Web family | Contract in [app.css](../internal/webui/assets/app.css) |
| --- | --- |
| Toolbar and secondary controls | `--control-height` is 38 px, `--control-radius` is 999 px; timeline and Manage use `--control-size` (40 px). Primary actions retain separate 48 px height and 24 px corners. |
| Menu panels | Message actions, Filters, More and Expiry share panel roles, `--menu-radius` (12 px), `--menu-padding` (5 px), border and shadow. Lists that need a gap use `--menu-gap` (2 px). |
| Menu rows and states | Semantic selector groups own layout, `--menu-item-height` (36 px), radius (7 px), block/inline padding (6/10 px), `--control-text-size` (14 px), hover and focus. Filters retain an 8 px leading mark inset. Tags reuse the row treatment. |
| Touch and unavailable states | Coarse layouts use `--touch-target-size` (44 px) for control/menu minimums. `--disabled-opacity` (.55) accompanies real disabled semantics. Selection actions retain their 44 px target. |
| Purposeful shapes and type | Connect/Access cards use 22 px corners, Settings groups 16 px, dialogs 18 px and photo editing 20 px. The two-line attachment menu keeps its own 18 px shape. Message size preferences remain 13/15/19 px; Comfortable/Compact spacing stays with message presentation. |

Extend the existing menu selector group for a matching action instead of copying its full rule into another stylesheet. The attachment menu and command grid retain their distinct composition. Navigation uses the existing sidebar and Settings anchors; there is no additional tab primitive.

| Android primitive | Contract in [FerryComponents.kt](../android/app/src/main/java/com/max1874/ferry/FerryComponents.kt) |
| --- | --- |
| `CheckOption` / `RadioOption` | At least 48 dp tall, 12 dp between control and label; one selectable/toggleable row owns the action and accessibility role. The nested control does not add a second callback. |
| `FerryOutlinedButton` | Native `OutlinedButton` shape, sizing, text, ripple and availability; the shared 1 dp frame uses divider at rest and accent for keyboard focus. Theme changes preserve the interaction source. |
| `FerryChoiceMenuItem` | Native menu item with a full-row selected fill, one checkmark and selected semantics. Labels and optional leading icons stay with the caller; the decorative checkmark adds no duplicate spoken label. |
| `SettingsChoice` | Full-width row with a weighted label, `FerryOutlinedButton` and native `DropdownMenu` containing shared choice items. The caller supplies values, labels, availability and one selection callback. |
| `SectionCard` | Full-width native `OutlinedCard`, 16 dp content insets and 10 dp vertical spacing. Compact content examples keep their separate scale. |
| `ManagementRow` | Device/tag rows share a 56 dp minimum, 12 dp spacing and centered alignment; labels, actions and semantics stay with the caller. |
| `FerryDialogSurface` | Native large shape and elevated surface with on-surface content. Each editor owns width, padding and dismissal behavior. Standard confirmations remain `AlertDialog`. |
| `FerryPageDialog` | A full page over the timeline (Settings, Devices, Tags, Search history, Change server). The canvas color fills the window behind the system bars, whose icons follow the app's appearance; content stays inside the safe area. |
| `FerryViewerDialog` | Full-screen images: a black canvas behind the system bars and the dark palette for the controls, in either appearance. |

`FerryTheme` explicitly supplies Material3 typography and shape roles. Menus and dialogs use mapped elevated container roles. Appearance examples reuse real message bubble shapes and colors, retaining their intentionally smaller content insets.

| iOS family | Shared contract |
| --- | --- |
| Filled actions | `ferryProminentAction()` owns native `glassProminent` plus on-accent foreground. Connect keeps the large control; Unlock keeps its native size. The composer's Send is described below. Other contexts retain native glass, borderless or bordered buttons. |
| App-owned editing | Standalone editors use `ferryInput()` for the 12 pt corner and 1 pt essential outline. The composer does not nest that framed surface: its transparent `UITextView` keeps a 4 pt horizontal and 13.5 pt vertical text inset, and up to five lines, inside the glass field. Native Form fields remain native. |
| Composer field | The field is `.regular` glass with 24 pt corners, 48 pt high for one line, with **+** in a 48 pt slot at its start. `ComposerActionStyle` gives the microphone and Send the same 48 pt slot at its end; Send draws a 36 pt circle in it, in the label color with a system-background arrow. Fixed `UIColor` roles keep the circle solid: a hierarchical `.primary` turns gray on glass. |
| Queued tiles | `QueuedFileTile` is a 132 pt square with 20 pt corners that grows with text to 200 pt. Its remove button draws a 24 pt disc in a 44 pt target; over a picture, the disc, the length and the progress ring stand on a dark shade so they read on any photo. |
| Forms, lists and navigation | `FerryForm`, `FerryNavigationList`, `ferryRows` and `ferryScreen` own app surfaces; native sections, row sizing, Picker/Toggle behavior and toolbar materials remain in control. |
| Messages and composition | `MessageBubble` retains 20 pt corners with a 6 pt sender-side corner, 14 × 9 pt content insets and 44 pt opposite-side inset. Timeline/history retain a 760 pt readable maximum and 18 pt side insets. The composer keeps 16 pt side margins. |
| Type, nested cards and targets | Native subheadline/body/title3 serve message sizes; caption and footnote serve metadata/support. Tags use caption2. File/link/code/reply cards retain respective 18/12/8/10 pt corners. Profile/storage hit regions remain at least 44 pt. |

These context-specific iOS measurements belong to [message presentation](../ios/Ferry/Ferry/MessagePresentation.swift), [the composer](../ios/Ferry/Ferry/TimelineView.swift) and the component source linked above. Preserve Dynamic Type and native minimums; do not extract a universal radius or button height from this table.

The field's glass is `.regular`, never `.interactive()`: it is a surface, not a control, and the attachment menu opens over it. With interactive glass the menu item lying over the composer often ignored its first tap after launch, so `+` → Photos took several taps (Observed 2026-12-19, iOS 26 Simulator: 5 of 10 first taps lost, 0 of 10 with `.regular`). [Apple's Liquid Glass guidance](https://developer.apple.com/documentation/swiftui/applying-liquid-glass-to-custom-views) places appearance modifiers before the glass effect because it captures their content for its container. Inspect the whole composer subtree after a theme change: glass field, transparent editor text, Send circle and the keyboard when focused, including the queued/disabled state. Validate those descendants as well as the canvas and token contrast. Keep appearance ownership in the shared composition so its editor, actions and keyboard adapt together.

### Construction examples

Web styles consume named roles within the existing component rule, rather than declaring another palette:

```css
/* Within an existing app-owned input class. */
background: var(--field);
color: var(--text);
border-color: var(--control-border);
```

Android content uses the production theme and its Material3 components; app-specific surfaces come from `LocalFerryColors`:

```kotlin
FerryTheme(darkTheme = dark) {
    Surface(color = LocalFerryColors.current.panel) {
        Text("Example", color = MaterialTheme.colorScheme.onSurface)
    }
}
```

iOS forms keep native rows and section behavior through the shared container; app-owned inputs reuse their surface treatment:

```swift
FerryForm {
    Section("Example") {
        TextField("Name", text: $name)
    }
}
TextEditor(text: $draft)
    .scrollContentBackground(.hidden)
    .ferryInput()
Button("Save", action: save)
    .ferryProminentAction()
    .disabled(isSaving)
```

These are construction examples, not additional component definitions or alternate values. Reuse the existing message bubble instead of rebuilding it from a generic panel when presenting an actual message.

## Intentional exceptions

Image viewers keep their dark media canvas in either theme; image pixels are never recolored. Their buttons are circles. **Decided (Max, 2026-12-27)**: iPhone uses the system's glass (`.buttonStyle(.glass)` with a circle border shape) at 44 points; Android, which has no system glass, uses solid 40 dp circles in a 48 dp touch area, `viewerControl` and `viewerControlPressed` in its theme file. A note over a photo keeps that same solid gray on both (`viewerNote` on iOS), so its text holds over any image. QR codes retain an opaque white backing. The playback bar keeps its established blue/white treatment. Tag hues retain their meaning and native catalogs; Web and Android chips mix those hues into a stable opaque backing so parent surfaces do not silently alter their contrast. iOS tag pills keep native primary labels over their hue tint. Server storage and connector/recording statuses preserve their distinct meanings.

Native menus, permission prompts, system pickers, keyboard and accessibility materials remain owned by the platform. Do not add process-wide UIKit appearance changes or replace native controls to flatten these differences. Inspect glass and other translucent surfaces over actual content; an opaque palette table cannot prove their composited appearance.

## Contrast and validation

Use the [WCAG 2.2 text contrast criteria](https://www.w3.org/WAI/WCAG22/Understanding/contrast-minimum.html) and [non-text contrast criteria](https://www.w3.org/WAI/WCAG22/Understanding/non-text-contrast.html) as review targets for authored UI. Normal enabled text, including metadata and placeholders, needs at least **4.5:1** against its actual background; qualifying large text uses **3:1**. Essential control boundaries, state markers and authored focus indicators need **3:1** against the adjacent colors. Decorative separators and inactive controls have different requirements; do not confuse them with essential boundaries.

Compare unrounded values. A result below a threshold does not pass after rounding. Resolve inherited colors, opacity, background layers and states before measuring. A source-level ratio does not certify all text, native materials or accessibility behavior.

For a visual change, check Light and Dark, manual appearance against the opposite system setting, System following the OS, startup/relaunch, preference persistence and Web tab synchronization. Include representative focus, hover, selected, disabled and error states, narrow/coarse layouts and large text. Preserve draft, selection, queue and editor lifetime. Add or run behavioral tests when a shared primitive or layout mechanism changes.

Browser color probes must wait for the effective palette and paint, not just a changed `data-theme` attribute. Bring the target tab forward and assert the expected surface colors before sampling text, hover, focus or alpha composites.

For a pull-request Before/After gallery, compare an explicitly identified commit from the base repository with the proposed implementation using matching synthetic content, theme, viewport and state. An intermediate revision of the proposal is not the upstream baseline; label any internal refinement comparison separately. Include selected navigation, a selected menu under hover/focus, decorative card boundaries, and the focused and unfocused composer. Reuse older evidence only when its source tree or unaffected behavior is identified; never relabel an earlier run as a test of a later commit.

Use real synthetic captures from the relevant implementation. Identify browser, Android test renderer, simulator or physical device accurately. Static palettes, Robolectric captures and simulator runs do not establish acceptance on physical hardware. Public screenshots must contain no personal reference images, credentials or user data.

## Updating this reference

1. Update the owning production tokens or component primitive. Reuse a semantic role; add one only for a distinct responsibility.
2. Run `node scripts/check-theme-palette.cjs --write` to refresh the generated tables in both languages. This checks shared-role correspondence, the Web CSS fallback, startup colors, native variants and Material3 mappings.
3. Review the generated diff and update the prose, component conventions and both translations for any intentional semantic or platform difference. The checker reads a deliberately small source format; if that format changes, update the reader rather than weakening its checks.
4. Run `node scripts/check-theme-palette.cjs` and `node --test scripts/theme-palette.test.cjs`. The latter is included by the existing Web CI test glob. Run the affected platform gates and inspect the relevant before/after states.
5. Keep the [README](../README.md), [contribution guide](../CONTRIBUTING.md), [AGENTS](../AGENTS.md) and source-definition references connected to this document. Do not maintain a competing palette in another document.

The generated check verifies source/document consistency, not visual quality. Final evidence belongs in the change's validation record and PR, with its exact source and remaining device-only limits.
