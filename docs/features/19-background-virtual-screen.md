# Feature 19: Background virtual screen (deferred)

Status: deferred (2026-12-16).
Reference: Mika (`wangzan101/Mika`, Apache-2.0 per its README). Read from its README and `docs/dev/architecture.md` on 2026-12-16; **not verified against its source code**, so check the real code before copying anything. Mika is built for large cloud models and Chinese apps; Draco runs a 2B model with a 2,048-token window, so everything here is the lightweight version.

## Summary
Operate apps on a hidden second screen so the user can keep using the phone while a task runs.

## Mika reference
A phone helper started over wireless debugging creates the virtual display; Mika drives apps there and the user can watch or take over.

## Decision (2026-12-16)
**Deferred.** Feature 03 on the visible screen is enough for a first version. The cost of waiting is that the phone is busy while the agent works and the agent can't run while the phone is locked.

## If we ever build it
- Shizuku (already installed on the phone) can host a shell-privilege helper, avoiding the wireless-debugging pairing.
- Unverified on Android 16 (API 36): creating a trusted virtual display, launching an app on it, and reading it by accessibility. Needs a feasibility test on the S22 Ultra before any design.
- Needs the hand-back feature (18) and stuck detection first.
