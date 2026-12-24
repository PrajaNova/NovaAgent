# Product

<!-- impeccable:product-schema 1 -->

## Platform

adaptive

One product on mobile and desktop: the Android app (Kotlin/Compose) is built now; the Apple apps (SwiftUI, Mac first in `apps/apple/`) follow on the same shared Rust core. Each follows its own OS conventions.

## Users

Privacy-minded people who want a capable assistant without sending their data away. They talk or type to it during the day to get things done on their phone: set an alarm, find a file, draft or send a message, check what they missed, run a routine on a schedule.

## Product Purpose

NovaAgent is a private AI assistant whose brain runs on the device. It chats, listens and speaks, and it acts on the phone for the user: opens apps, sets alarms and timers, reads files, notes and notifications, drafts messages, operates other apps, and runs scheduled rules. Success is that people trust it with real tasks on their own phone because it is private by default and never acts behind their back.

## Positioning

The language model, speech recognition and speech all run on the device (llama.cpp, Moonshine, Supertonic 3). Nothing leaves the phone unless the user turns on the one optional hosted model with their own key. Every action goes through one safety policy that decides what runs, what asks first and what is refused.

## Operating Context

- Used one-handed on a phone through the day, often by voice. A floating voice bubble sits over every other app whenever NovaAgent is not in front.
- Chat and the voice bubble are one assistant: same turn loop, same history, same tool cards. The bubble is voice only; chat takes text and voice.
- Also used while the phone is in other apps (screen control) and in the background (scheduled rules, notifications).
- Tested on a Galaxy S22 Ultra; small on-device models (default LFM3 1.7B) are slower and weaker than cloud models, so waiting and progress states are part of normal use.

## Capabilities and Constraints

- **Ask first:** sending a message (except WhatsApp send and reply, for now), deleting a note, switching a system toggle, opening directions, and acting in another app all show a confirm card. Once a turn has read files, notes, notifications, the screen, the calendar or the web, every later action in it asks too.
- **Confirm cards** have three choices: ✓✓ always allow, ✓ allow once, ✗ no. A spoken yes or no counts the same as a tap.
- **Runs without asking:** alarm, timer, opening an app, saving a note, flashlight, screen brightness, media and alarm volume.
- **Models:** the user picks the model and whether it runs on the CPU or the GPU; Model settings warns that on some phones the GPU gives worse answers.
- **Language:** English only, for listening, speaking and replies.
- **No location permission,** so no Wi-Fi name or location features.
- **Optional hosted model:** off by default, typed chat only, same tools and same rules.
- **MCP server tools** always ask first.
- Terminology: "NovaAgent" (never the old name "Draco"), "voice bubble", "confirm card", "always allow", "scheduled rules", "skills", "memory".

## Brand Commitments

- Name: NovaAgent. Logo: `designs/logo.jpg`.
- Never show ads, "Upgrade" buttons, or other companies' logos.

## Evidence on Hand

- 98 existing screen designs and a design system (from Stitch, local only in `designs/`, labelled with the old name Draco).
- About 25 screens already built in the old Kotlin/Compose app, now replaced by the Flutter UI in `apps/flutter`.
- No testimonials, user numbers, benchmarks or press: don't make any up.

## Product Principles

1. **Private by default.** On the device unless the user chooses otherwise, and say so plainly.
2. **Never act behind the user's back.** Risky actions ask; what ran is visible afterward.
3. **One assistant everywhere.** Chat, voice and bubble share history, cards and rules.
4. **Honest about a small model.** Show waiting and progress; don't promise more than it can do.
5. **Calm, not busy.** It sits in the user's day and over other apps, so it stays out of the way.

## Accessibility & Inclusion

Touch targets of at least 48 dp; voice and touch are both full ways to use it, including approving or refusing an action.
