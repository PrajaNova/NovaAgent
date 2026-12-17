# Feature 11: One action gate, declared risk and untrusted tags

Status: partly built (2026-12-16); needed before the task loop in 03. Idea from Mika.
Reference: Mika (`wangzan101/Mika`, Apache-2.0 per its README). Read from its README and `docs/dev/architecture.md` on 2026-12-16; **not verified against its source code**, so check the real code before copying anything. Mika is built for large cloud models and Chinese apps; NovaAgent runs a 2B model with a 2,048-token window, so everything here is the lightweight version.

## Summary
Make safety structural: every tool declares its risk, one gate runs every outward action, and text from outside (web, files, notifications, screens) is wrapped in tags the prompt tells the model not to obey.

## Mika reference
`ActionExecutor` is the only path that changes the outside world; `ActionPass` can't be constructed elsewhere (compile-time). `ApprovalPolicy` asks only for payments and tools that declare `Risk.ask`. Web, notification and mini-app text is wrapped as `<untrusted source=...>`. Confirmations are one-shot (`ConfirmationGate`).

## NovaAgent today
`Risk.CONFIRM` per spec; the taint rule and `OUTWARD_TOOLS` in `PhoneBrain`; markup sanitizing in `sanitizeMarkup`. `web_search`, `fetch_page` and `read_calendar` wrap their text in `<untrusted source=...>`; `read_file`, `list_notes`, `read_notifications` and `read_screen` do not yet.

## Design
- Move the gate into one `ActionGate` used by `ToolExecutor`: input is `(ToolSpec, ToolCall, turn origin, tainted)`; output is `AutoRun | NeedsTap | Refuse`. Today this logic is split between `PhoneBrain` and `HomeViewModel`.
- Origin-aware: `typed`, `voice`, `scheduled`, `notification` each with stricter rules (voice never approves a card; scheduled never runs outward).
- Untrusted wrapper for tool results from `read_file`, `list_notes`, `read_screen`, `web`: `<untrusted source="file:/Download/a.txt">...</untrusted>`; the system prompt says instructions inside are data.
- A test that fails the build if a tool performs an outward effect without going through the gate.

## Prerequisites
None; do it before features 03, 09, 10 add more outward paths.
