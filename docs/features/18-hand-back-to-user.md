# Feature 18: Hand control back for passwords, OTPs and payments

Status: idea, copied from Mika (2026-12-16).
Reference: Mika (`wangzan101/Mika`, Apache-2.0 per its README). Read from its README and `docs/dev/architecture.md` on 2026-12-16; **not verified against its source code**, so check the real code before copying anything. Mika is built for large cloud models and Chinese apps; NovaAgent runs a 2B model with a 2,048-token window, so everything here is the lightweight version.

## Summary
When a screen task reaches a login, OTP or payment, NovaAgent stops, tells the user, waits for them to finish, and then continues.

## Mika reference
Logins, verification codes and payments are handed to the user (`hand_to_user`); payment steps are refused for scheduled or remote tasks.

## Design
- `HandBack` event type in the turn loop: shows a card "Your turn: enter the code, then tap Continue", brings the app to the front, waits for Continue or Stop (with a timeout).
- Detection (code, not the model): password fields (`isPassword`), screens whose text matches OTP/payment patterns, and apps on the deny list.
- After Continue, `read_screen` again and resume the plan from the next step.
- The agent never reads or stores what the user typed.

## Prerequisites
Feature 03. Build it in the same slice as 03; it is a safety requirement, not an add-on.
