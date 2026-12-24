# Voice bubble restyle (native Compose)

The voice bubble stays native Compose on Android (SPEC.md, "Shape"). This is the spec for restyling it to the canvas boards **BubbleIdle, BubbleListening, BubbleWorking, Bubble (approval) and BubbleResult** (canvas "NovaAgent redesign", page 3). The Flutter reference is `nova_ui/lib/src/screens/flow3/bubble_preview.dart`: run `ROUTES=BubbleIdle,BubbleListening,BubbleWorking,Bubble,BubbleResult flutter test test/shots` in `nova_ui` and compare with `build/shots/*.png`.

Files (under `apps/android/app/src/main/java/com/prajanova/agent/`):

| File | What changes |
|---|---|
| `ui/bubble/BubbleOverlay.kt` | Every look (`IdleBubble` … `ApprovalCapsule`), the new card above the bubble, the close target. |
| `platform/bubble/BubbleController.kt` | A `card` flow for the card's content, `approveAlways()`, a longer result hold, `undo()`. |
| `ui/design/NovaDesign.kt` | New tokens for the bubble (the existing `NovaColors` are the old dark teal and stay for screens not moved yet). |
| `ui/design/GlassComponents.kt` | `GlassIcons.Waveform` and `Check` are reused; add `Spinner` (or draw it), `Close` is reused. |
| `app/flutter/ChatDiff.kt`, `HostCodec.kt` | Read only: `StepTracker.steps(turnId)` and `HostCodec.confirmLabel(call)` give the bubble the same steps, verb, target and danger as the Flutter chat. |

Sizes are dp; text sizes are sp (they follow the system font size).

## Tokens (add to `ui/design/NovaDesign.kt`, e.g. `object BubbleTokens`)

| Token | Value | Use |
|---|---|---|
| `indigo` | `#3E63DD` | Listening / speaking / approval bubble, filled button, spinner, logo |
| `indigoDeep` | `#3358D4` | Pressed indigo |
| `indigoText` | `#3A5BC7` | Text buttons, tonal text |
| `indigoTint` | `rgba(62,99,221,0.10)` = `#1A3E63DD` | Tonal Always allow fill |
| `ink` | `#0F172A` | Text, the "Tap to talk" tip |
| `muted` | `#4A5572` | Card header line, explanations, done steps |
| `faint` | `#6F7B9C` | The not-yet-settled tail of the transcript only (the canvas uses it at 18sp there; nowhere else under 24sp) |
| `success` | `#18794E` | Done-step check |
| `danger` | `#CE2C31` | Delete button; the close target while the bubble is over it (replaces `CLOSE_RED #D93025`) |
| `cardFill` | `rgba(255,255,255,0.94)` | Listening, working and result cards |
| `cardEdge` | `rgba(255,255,255,0.80)` | 1dp card border |
| `outlineEdge` | `#D5DCEE` | The No button border |
| `stepRing` | `#C5CDE3` | A step not started yet (2dp ring) |
| `scrim` | `rgba(15,23,42,0.18)` | Over the other app while a confirm card is up |
| `shadowNeutral` | `0 8 24 rgba(15,23,42,0.18)` | White bubble |
| `shadowIndigo` | `0 8 24 rgba(62,99,221,0.40)` | Indigo bubble |
| `shadowFloat` | `0 12 40 rgba(15,23,42,0.18)` | Cards |

Font: Plus Jakarta Sans (the variable TTF that `nova_ui/assets/fonts` already ships; add it as `res/font/plus_jakarta_sans.ttf`, a resource, not a dependency). Weights 400/500/600.

Compose has no CSS blur shadow: draw the shadows with `Modifier.drawBehind` and a `Paint` with `BlurMaskFilter(radius = blur / 2)` through `drawIntoCanvas` (the overlay is hardware accelerated), offset by `y`, or approximate with `shadow(elevation = 12.dp, shape, ambientColor = spotColor = <colour>)`. The colours above matter more than the exact blur.

## Layout

- **Bubble:** 64dp circle. Default spot: 20dp from the right edge, 32dp above the bottom edge (today `resetPosition` uses 8dp and 62% of the height with a 56dp bubble; change to the new size, keep it draggable and keep the drop-on-✕ close).
- **Card:** rises above the bubble, in the same overlay window as the bubble (one `WRAP_CONTENT` window, so dragging moves both) or in a second window anchored to it. Width `min(screenWidth − 32dp, 380dp)`. Its right edge is 4dp right of the bubble's right edge (card 16dp from the screen edge, bubble 20dp); its bottom is 20dp above the bubble's top (116dp from the screen bottom in the default spot). When the bubble is dragged to the left half, mirror it (left edges, 4dp left of the bubble). Keep it on screen: clamp to 16dp from every edge, and if there is no room above the bubble, put it below.
- **Card body:** 24dp corners, 18dp padding, children 12dp apart, `cardFill` with a 1dp `cardEdge` border and `shadowFloat`. The canvas also blurs what is behind it (24px); an overlay window can't read the other app, so use `cardFill` alone (or `FLAG_BLUR_BEHIND` with `blurBehindRadius = 24` on API 31+, which is optional).
- **Card header:** the 20dp logo (indigo) and 10dp gap, then one line in 13sp/18 `muted`.
- **Scrim (approval only):** a full-screen `TYPE_ACCESSIBILITY_OVERLAY` window behind the card, `scrim` colour, `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE` (it dims; it must not swallow taps or block the app's own UI), added with the card and removed with it.

## Looks

The look still comes from `BubbleController.look` (`Idle, Listening, Working, Speaking, Approval, Done, Failed`). The card comes from a new `BubbleController.card: StateFlow<BubbleCard?>`, built from the same `chat.state` and `VoiceController` flows.

| Look | Bubble | Card | Bubble semantics (contentDescription) | Bubble tap |
|---|---|---|---|---|
| Idle | white, `shadowNeutral`, logo 30dp | none; the "Tap to talk" tip to its left (below) | "NovaAgent voice bubble" | `startConversation()` (unchanged) |
| Listening | `indigo`, `shadowIndigo`, `GlassIcons.Waveform` 26dp, white, stroke 2dp | **Listening card** | "Listening, tap to stop" | `tapMic()` (unchanged) |
| Working | white, `shadowNeutral`, indigo spinner 26dp (arc `M21 12a9 9 0 1 1-6.2-8.6`, stroke 2.4, 0.9 s a turn). No stop glyph, no grey track ring | **Working card** | "Working" (add the custom action "Stop") | `stop()` (unchanged) |
| Approval | `indigo`, `shadowIndigo`, Waveform icon (the bubble keeps listening for a spoken yes or no) | **Confirm card** + scrim | "NovaAgent is listening" | none (unchanged) |
| Speaking | `indigo`, `shadowIndigo`, three white bars 4dp wide, 10/20/14dp tall, 2dp corners, 4dp apart, heights following `VoiceController.outputLevel` | **Result card** when the turn is done, otherwise none | "Speaking, tap to stop" | `tapMic()` (unchanged) |
| Done | as Idle | **Result card** | "NovaAgent voice bubble" | `startConversation()` |
| Failed | as Idle | **Result card**, failure variant | "NovaAgent voice bubble" | `startConversation()` |

Changes from today: no 88dp halo behind Listening, no 96/84dp rings and sine wave for Speaking, no Done ring and check, no dashed Failed ring and "?", and the Approval capsule (✓ over ✗) is replaced by the confirm card. All looks are the same 64dp size, so the bubble no longer jumps when it changes look.

Listening bars: the canvas shows the static Waveform icon in the bubble (the moving bars are on the Talk screen). If you keep them level-driven, they must stop under Reduce Motion (`Settings.Global.ANIMATOR_DURATION_SCALE == 0`); the spinner and speaking bars must stop too (spinner: show the arc still).

State changes: cross-fade the bubble content and fade/slide the card 8dp up, 150–250ms ease-out; none under Reduce Motion.

### "Tap to talk" tip (Idle)
Ink pill, 14dp corners, padding 6×12dp, white 12sp/16 weight 500, its right edge 12dp left of the bubble, centred on the bubble (`bottom: 50` on the canvas). Show it the first time the bubble appears in a process and hide it after the first tap or after 5 s. Not announced (the bubble's own label says it).

### Listening card
- Header: "Listening…".
- Transcript: `VoiceController.partial`, 18sp/26 weight 500 `ink`; the part the recogniser has not settled yet in `faint` ("Reply to this comment and say **thanks for**"). If Moonshine gives no stable/unstable split, show it all in ink. Empty: "Go ahead, I'm listening." in `faint`.
- `liveRegion = Polite` on the card.

### Working card
- Header: `You said: “<input>”` (the stream's `input`, curly quotes).
- Steps from `StepTracker.steps(turnId)` (the same list Flutter gets), one row each, 10dp apart, 14sp/20:
  - done: check 16dp, `success`, stroke 2.4; text `muted` 400.
  - running: indigo spinner 16dp; text `ink` 500.
  - todo: 16dp circle, 2dp `stepRing` border; text `muted` 400.
  - Semantics per row: "Done: Torch on", "Now: Setting a 5 minute timer", "Next: …".
- No steps yet: one running row "Working on it".

### Confirm card (Approval)
- Solid white (`#FFFFFF`, no border), `shadowFloat`, over the scrim.
- Header: `You said: “<input>”`.
- Title: the card's `title` ("Tap Post in this app?"), 17sp/24 weight 600 `ink`.
- Each of `lines` ("Posting is public, so I check first."), 14sp/20 `muted`.
- Row, 8dp gap, each half the width, 48dp tall pills:
  - **No**: white, 1dp `outlineEdge` border, `ink` 14sp 600 → `cancel()`.
  - **`<verb> once`** (verb from `HostCodec.confirmLabel(card.call)`, "Allow" without a single call): `indigo`, white text → `approve()`.
- **`alwaysLabel`** ("Always allow Post in this app"), full width, 48dp pill, `indigoTint`, `indigoText` 13sp 600 → new `approveAlways()`. Show it only when `card.alwaysLabel != null` (nova-policy decides; never for deletes, never in a tainted turn).
- Deleting (`confirmLabel(...).danger`): **Keep it** (outlined) and **`<verb>`** (`danger` fill, white), and no Always allow.
- Tap arm: ignore taps on once/always for `PERMISSION_ARM_MS` (600ms) after the card shows or `shownAtMs` changes, as the chat does.
- `approveAlways()`: what `ChatBridge.confirm` does for `choice = "always"`: `card.call?.let { allow().add(it) }`, then `chat.onConfirm(turnId)`.
- Semantics: the card is a container labelled "Confirm card"; the spoken yes/no path (`onBubbleCardShown`) is unchanged.

### Result card (Done, Failed, and Speaking after the turn ends)
- Header: "Done" (failure: "Could not finish").
- Text: the reply text as plain text (Markdown stripped), 16sp/24 `ink`; failure: `failed.message`.
- Row, 8dp gap:
  - **Open chat**: outlined pill (white 80%, 1dp `rgba(15,23,42,0.14)` border), `ink` 14sp 600, flex 1 → open `MainActivity` on the chat (the same intent the notification uses), then `chat.open(chatId)`.
  - **Undo …** ("Undo torch"): text pill, `indigoText` 14sp 600, flex 1, only when the turn's last action can be undone (new, see below).
- Hold: today `OUTCOME_HOLD_MS` is 1.5 s, too short to read or tap. Keep the result card while speaking and for 4 s after (or until the bubble is tapped or dragged); then back to Idle.

### Close target
56dp circle (72dp while the bubble is over it), white with `shadowNeutral`, `GlassIcons.Close` 28dp in `ink`; while over: `danger` fill, white ✕. 140dp above the bottom edge, as today.

## Not in the app yet (needed by these boards)

| What | Shape | Notes |
|---|---|---|
| Always allow from the bubble | `BubbleController.approveAlways()` | As `ChatBridge.confirm` "always". |
| Undo the last action | `AgentCard.Stream.undo: UndoAction(label)` + `BubbleController.undo()`; for Flutter `chat.undo {turnId}` and a stream card field `undo: {label}` | Faked in `FakeHost` (`chat.undo`). Only for actions that have an inverse (torch, brightness, volume, alarm/timer). |
| Settled part of the transcript | `VoiceController.partialStableChars: StateFlow<Int?>`; for Flutter `voice.state.stableChars` | Optional; without it everything is ink. |
| Spoken part of the reply | `VoiceController.spokenChars: StateFlow<Int?>`; for Flutter `voice.state.spokenChars` | Used by the Talk screen's faint tail. |
| Mute in talk mode | `voice.setMuted {muted}`, `voice.state.muted` | Used by Talk's Mute button. Faked in `FakeHost`. |
