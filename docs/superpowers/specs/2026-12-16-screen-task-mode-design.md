# Screen task mode: design

Approved by the owner in chat, 2026-12-16. Feature [03](../../features/03-accessibility-screen-control.md), step 3.

**Why:** NovaAgent should operate any app on the phone. Trials with Gemma 4 E2B failed because the confirm card was hidden behind the app, other tools crowded out the screen tools, and the model claimed a tap that hadn't worked.

## Approved behaviour
- One approval at the start, naming the app and the task. Then taps, typing and scrolling run without cards, only in that app.
- The model gets only the tools it needs: tap, type, scroll, back, finish. Code opens the app and rereads the screen after every action.
- Code, not the model, decides whether a step worked, and the reply lists the steps that really happened.
- At most 15 steps; stops after 3 actions in a row that change nothing. The existing notification has Stop.
- Send, pay, delete, install, post and similar, plus buttons with no label, bring NovaAgent to the front for a tap.
- Passwords and codes: stop and hand over to the user.

## Approaches
1. **A separate loop with its own short prompt (picked):** no chat history, so the screen gets most of the 2,048 tokens.
2. More rounds in `PhoneBrain`'s chat loop: smaller change, but the chat prompt and other tools leave too little room.
3. One scripted skill per app: reliable, but only covers apps we write for. Still planned for the most-used apps.

## My calls
- New tool `use_app(app, task)`; its card is tap-only. The four `screen_*` chat tools are removed; `read_screen` stays.
- Labels that aren't in Latin script also ask, because the risky-word list is English.
- Payment apps stay blocked; packages containing bank, wallet or authenticator are now blocked too.
- If another app comes to the front, the task stops.
- Not included: pressing Enter on the keyboard (it can send a message), tasks across two apps.

## Known limit
A risky button with a harmless-looking label isn't caught.
