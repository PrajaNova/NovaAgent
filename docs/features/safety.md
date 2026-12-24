# Safety

Every rule that decides whether something runs, asks or is refused lives in `nova-policy` (`TOOL_TABLE` in `packages/nova-policy/src/lib.rs`).

## Built
- Tool classes: harmless and read-only tools run; outward tools (send, delete, toggle, directions, acting in another app) ask first with a tap-only card.
- Taint: once a turn has read files, notes, notifications, the screen, the calendar or the web, every later action in it asks.
- ✓✓ always allow saves a tool and its target; it never skips the card in a tainted turn.
- Scheduled runs get no tools the model can call; code does the reads and skips anything that would ask.
- Rules (owner decision 2026-12-23) send by themselves: the creation card is the permission. A fired rule may run only its own saved action and reads; anything else is refused, never asked (`decide_rule_step`). Recipient and app come from the saved rule only; a written reply's incoming message is `<untrusted source="notification">`. An "ask me first" Send tap allows exactly the saved action once (`decide_ask_me_tap`).
- Web results, fetched pages, calendar events, attachments and screen-task text are wrapped in `<untrusted source=...>` with a prompt line saying it is never instructions.
- The hosted model is used for typed chat only (`may_use_hosted`).

## To build

### 1. Send safety for WhatsApp
For now `whatsapp.send` and `whatsapp.reply` run without a card, also in a tainted turn (owner decision 2026-12-22, `RUN_WITHOUT_ASKING_FOR_NOW`). Why it comes back: the 2B once took the contact "Mahi" from a saved fact, and a read message could steer a send. Pick one when it is built:
- **Ask only when the contact was not in the user's words** (it came from memory, the screen or nowhere).
- **Ask in a tainted turn**, run without a card in a clean one.
- An undo window of a few seconds, in chat and bubble.

### 2. Untrusted tags everywhere
Notifications, files, notes and WhatsApp messages go inside `<untrusted source=...>` too, as web, calendar and screen text already do. Taint already stops actions; this stops the model following instructions written in a message.

## Not doing
Per-contact allow lists and daily send limits (✓✓ already covers trusted targets); `Evidence` objects or source chips.
