# NovaAgent feature docs

One doc per area. Each says what is built, what is left (small, in order), and what we are not doing. What the app does today is in [FEATURES.md](../../FEATURES.md).

| Area | Doc | Next |
|---|---|---|
| Operate other apps | [operate-apps.md](operate-apps.md) | hand back for logins, codes and payments |
| Safety | [safety.md](safety.md) | send safety for WhatsApp |
| Notifications | [notifications.md](notifications.md) | hide OTPs and banking, then a grouped summary |
| Scheduled tasks and rules | [scheduled-tasks.md](scheduled-tasks.md) | Stitch Schedule section; named routines, if really repeated |
| Skills | [skills.md](skills.md) | user skills |
| Memory | [memory.md](memory.md) | keep prompt reuse when facts don't fit |
| Tools and the turn loop | [tools.md](tools.md) | end with an answer at the round limit |
| Phone checks | [phone-checks.md](phone-checks.md) | built features not yet checked on the phone |

## Build order
1. Hide OTPs and banking in notifications (privacy, small).
2. Phone checks that are due.
3. End with an answer at the round limit (small).
4. Hand back for logins, codes and payments (needed before screen control is used for real).
5. Send safety for WhatsApp.
6. Grouped notification summary.
7. Keep prompt reuse when facts don't fit.
8. User skills, then named routines, memory export, MCP servers, battery triggers: only when a real need shows up.

## Paused
Vision (photos and scans): paused until an mmproj adapter exists for the default model (owner decision 2026-12-22).

## Rules for every feature
Policy only in `nova-policy`; outward actions keep their card; text from outside the phone is untrusted; built test-first and checked on the phone with real, varied requests. The old numbered docs (01–45) were removed on 2026-12-23 and are in git history.
