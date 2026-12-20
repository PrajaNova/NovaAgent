# Feature 27: Voice bubble over other apps

Status: **in progress** (2026-12-17). Builds on [03](03-accessibility-screen-control.md). Designs: Stitch screens 63 (idle) to 69 (result).

## Summary
Whenever NovaAgent is not in front, a small bubble stays on top. The user taps it, says what to do in any app ("scroll down", "tap Subscribe", "type hello", "search lofi"), and NovaAgent does it. Voice only: the bubble never shows text.

## Approaches
- **A. Code only:** instant, but fails on "open the second video".
- **B. Gemma decides everything:** flexible, but slow for "scroll down" and it picks wrong items.
- **C. Code first, Gemma for the rest: chosen by the owner, 2026-12-17.**

## Behaviour
| Said | Done by |
|---|---|
| scroll up/down, go back, go home | code |
| tap X | code finds the label; several matches get outlines and a spoken "which one?"; no match is spoken |
| open the second video, tap the last result | code: counts the wide items on screen, top to bottom |
| what is 12 plus 7, 45 x 6 | code, when a calculator keypad is on screen: clear, the keys, equals; then speaks the display |
| type X | code, into the selected or only text box |
| search X | code: search box, or the search button and then the box; then submit; says so when there is no search box |
| open X | an exact label on screen, else the app with that name |
| anything else | a skill match goes through the shared turn loop (`AgentEngine.run`, `fromVoice = true`), speaking the final reply; anything else runs `ScreenTask` in the app in front |

- Tap the bubble: talk. Tap while working: stop. Tap while speaking: interrupt. Drag: move. Close only by dragging it onto the ✕ that appears at the bottom while dragging (owner, 2026-12-18); it stays closed until the user next leaves NovaAgent. Voice ("bye") and long press never close it. Screen readers get a "Close bubble" action instead.
- Simple commands that worked show a tick and stay silent. Questions, answers and failures are spoken.
- For "which one?", the user says "the second one" or taps the real button.
- Hidden inside NovaAgent and in denied apps (payments, banking, permission and system screens).

## Safety
- **Rule change (owner, 2026-12-17):** a command to the bubble is permission for ordinary taps, typing and scrolling. The chat's `use_app` card is unchanged.
- Risky taps (`ScreenTask.needsApproval`) are spoken and need a tap on the tick. A spoken "yes" never approves; "no" cancels; no tap within 25 s means no.
- After approval the screen is read again: the same item and the same typed text must still be there.
- Passwords, codes and denied apps are never read or typed into.
- The microphone is open only after a tap on the bubble, or to hear the answer to a question.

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
