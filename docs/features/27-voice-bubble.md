# Feature 27: Voice bubble over other apps

Status: **in progress** (2026-12-17). Builds on [03](03-accessibility-screen-control.md). Designs: Stitch screens 63 (idle) to 69 (result).

## Summary
Whenever NovaAgent is not in front, a small bubble stays on top. The user taps it, says what to do in any app ("scroll down", "tap Subscribe", "type hello", "search lofi"), and NovaAgent does it. Voice only: the bubble never shows text.

## Approaches
- **A. Code only:** instant, but fails on "open the second video".
- **B. Gemma decides everything:** flexible, but slow for "scroll down" and it picks wrong items.
- **C. Code first, Gemma for the rest:** chosen 2026-12-17, replaced 2026-12-20.
- **D. One assistant (`TurnEngine` via `ChatViewModel`):** chosen by the owner, 2026-12-20. The bubble and the chat share one turn loop, one history, one `nova-policy` table, and one chat history on disk.

## Behaviour
- Every spoken bubble command submits through `ChatViewModel.submitFromVoice` with `TurnSource.BUBBLE` into the open chat (or starts a new chat if none is open) and speaks its reply aloud.
- The model receives `"The app in front is <label>."` in its known context for bubble turns, and screen work in the app in front runs through `use_app` (`ScreenTask` with `inPlace = true` when the target app is already in front, without relaunching it).
- Tap the bubble: talk. Tap while working: stop. Tap while speaking: interrupt. Drag: move. Close only by dragging it onto the ✕ that appears at the bottom while dragging (owner, 2026-12-18); it stays closed until the user next leaves NovaAgent (resetting to its default position). Voice ("bye") and long press never close it. Screen readers get a "Close bubble" action instead.
- Hidden inside NovaAgent and in denied apps (payments, banking, permission and system screens).

## Safety
- **Rule (owner, 2026-12-17 & 2026-12-20):** in `nova-policy`, `decide("use_app", ctx)` with `TurnSource.Bubble` and an untainted turn returns `Run`, because the spoken bubble command is permission for ordinary taps, typing and scrolling in the app in front. Every other source and every tainted turn still ask.
- Risky taps (`screen_confirm`) and other outward tools show a confirm card on the bubble (tick / cross), backed by `ChatViewModel.onConfirm` / `ChatViewModel.onCancelCard`.
- After approval the screen is read again: the same item and the same typed text must still be there.
- Passwords, codes and denied apps are never read or typed into.
- The microphone is open only after a tap on the bubble.

## Not included
Screenshots for apps without labels, a wake word, typed commands, and the bubble during a chat `use_app` task.

## Phone checks (S22 Ultra, 2026-12-17)
- Works: the bubble appears when NovaAgent opens an app, moves, hid on long press (now removed), hides in NovaAgent and the notification shade, and comes back.
- Works: the microphone is not silenced over another app, so no microphone foreground service is needed. Speech to text took 0.3 s; one Gemma step took 3.8 s.
- The checks below sent the command text through the debug hook (`BubbleSayReceiver`), not through speech.
- Calculator, works: 12+7, 45×6, 100÷8, 3.5×4−2, 1,250−375, 5−9 ("minus 4"), 15% of 200, 1250×4, and single keys by name. About 1 to 1.4 s a sum. 7÷0 says there is no answer.
- YouTube, works: open, search, scroll, open the first or second video, go back. "Tap subscribe" asks for the tick; with no such button it says so.
- Settings, works: open, scroll, tap Display, go back, search battery.
- Fixed: the app crashed inside LiteRT-LM on a YouTube title in fancy letters. Likely cause: the title was cut in the middle of a character. Such halves are now replaced before any text reaches the model, and the same title no longer crashes it.
- Fails: "which channels are shown here" (Gemma said it couldn't see them, 3 of 3).
- By voice (2026-12-18, Mac speaker into the phone's microphone): open YouTube, search lofi music, scroll, open the second video, go back, open Calculator, 12+7, 45×6, 100÷8, open Settings, tap Display, search battery. Speech to text took 0.2 to 0.4 s. Misses: "Open YouTube" was heard as "Open you two" once, and "tap display" missed twice and then worked.
- Not tried: pressing the tick or the cross, "which one?", typing into a message, and Gemma after the model unloads (2 min in the background).

Known limits: "type" replaces what is already in the box; the approval buttons can't be dragged. Search needs a page with a search box or button, so on a YouTube video say "go back" first. Single taps that match no label are not sent to Gemma, because it tapped something else and said it worked.
