# Feature 5: App knowledge files (how to use each app)

Status: done (2026-12-16), built as option C (one skill per app) instead of the `knowledge/apps/APP.md` design below. Skills: youtube, maps, gmail, whatsapp, each with an `apps:` front-matter key. When the message names one of those apps, the skill starts by itself (its steps go into the prompt and its tools are offered) because the 2B model never picked it from the index. New tool `open_link` opens https links on an allow-list of hosts (YouTube, WhatsApp, Google Maps). Phone-tested 2026-12-16: YouTube search opens in the app, Gmail reads new-mail notifications, Maps calls `navigate` (its confirm card was not approved). **Not verified:** WhatsApp (not installed on the test phone; the model called `open_app` instead of `open_link`). Amazon dropped from the first list. The design below is the original idea.
Reference: Mika (`wangzan101/Mika`, Apache-2.0 per its README). Read from its README and `docs/dev/architecture.md` on 2026-12-16; **not verified against its source code**, so check the real code before copying anything. Mika is built for large cloud models and Chinese apps; NovaAgent runs a 2B model with a 2,048-token window, so everything here is the lightweight version.

## Summary
One text file per app describing how to do its common tasks: where search is, how a chat opens, which deep link to use. Used by direct shortcuts (intents) first and by screen control (feature 03) as a fallback.

## Mika reference
`knowledge/apps/<id>/APP.md` and `knowledge/sites/<domain>/SITE.md`, picked per task by `GuideRecommender` (up to 3 entries matched against the task text). About 50 apps are covered, mostly Chinese apps, written in Chinese.

## Why for NovaAgent
Feature 03 alone makes the model explore screens, which is slow and error-prone on a small model. With knowledge, a task like "search YouTube for lofi" is a known 4-step flow.

## Design
- `assets/knowledge/apps/<package-or-id>/APP.md`: `name`, `package`, `deep_links` (templates such as `https://wa.me/<number>?text=<text>`), `flows` (named step lists: `search`, `compose`, `play`), `screens` (what to look for), `avoid` (things never to tap).
- Matching: when the user names an installed app (we already have `AppSearch`), load at most 1-2 files, capped at ~400 tokens.
- Two layers per app: **shortcut tools** (intents and deep links, instant, no accessibility) and **flows** (steps for the screen agent).
- Source: write our own for the apps the owner uses (YouTube, Maps, Gmail, WhatsApp, Amazon first); translate Mika's where useful and credit it in `NOTICE`.

## Prerequisites
Skills as files (04). Feature 03 only for the flow layer.

## Open questions
Which 5 apps matter most? Where do deep links change between app versions (a self-check task per app)?
