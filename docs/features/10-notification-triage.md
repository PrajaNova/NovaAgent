# Feature 10: Notification digest and triage

Status: idea, copied from Mika (2026-12-16).
Reference: Mika (`wangzan101/Mika`, Apache-2.0 per its README). Read from its README and `docs/dev/architecture.md` on 2026-12-16; **not verified against its source code**, so check the real code before copying anything. Mika is built for large cloud models and Chinese apps; Draco runs a 2B model with a 2,048-token window, so everything here is the lightweight version.

## Summary
"What did I miss?": group and summarize recent notifications, flag the urgent ones, ignore noise. Later: learn which apps and senders matter.

## Mika reference
`NoticeFilter` (package allow-list first, then traits) then `NoticeTriage` (an LLM classifies ignore / note / notify); proactive notification learning under `proactive/`.

## Design
- `NotificationListenerService` (a new special permission the owner grants in Settings; off by default).
- Store only title, text, package and time in memory for 24 h (encrypted Room), never to disk logs.
- `missed_notifications` tool: filter by app/time, then a model pass (Gemma) groups them into <= 5 lines.
- Triage pass (Qwen-sized classification) only on demand at first; background triage later.
- Notification text is untrusted: it taints the turn like file contents.

## Safety
Excluded apps (banking, OTP, password managers) are never stored; OTP-looking text is dropped.

## Prerequisites
None technical; the permission is the cost. Feeds the morning briefing.
