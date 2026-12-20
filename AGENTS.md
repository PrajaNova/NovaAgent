# Rules for agents working on NovaAgent

NovaAgent is an Android (Kotlin/Compose) and later Apple (SwiftUI) app on a shared Rust core in `core/`. The design is Stitch project `5691860027293433438`.

The app was called Draco before. The designs still say "Draco": always write "NovaAgent" in the app. The logo is `designs/logo.jpg` (Stitch file `node_16665601965545526378`; the download script doesn't fetch it).

## Building a screen
1. **Always download the screen again right before building it.** The owner keeps changing the design, so never build from an older copy:
   `python3 scripts/stitch-dl.py 5` (screen number such as `5` or `7e`; no number downloads all). Files go to the `designs/` folder, which is local only (git ignores it; never commit it), with the design system in `designs/design.md`. Read designs only from there, and never edit them by hand: change them in Stitch and download again.
2. If the new copy changes a screen that is already built, update that screen too.
3. Work on one screen at a time. Worktrees only for the migration branch, one at a time.
4. `agy` writes the code. Claude writes the brief, reviews, builds, and tests on the phone.
5. Test on the phone first. Unit tests come later, when the owner asks.

## Code
- Use `NovaColors`, `NovaType` and `NovaGlow` from `ui/theme/NovaDesign.kt`, and icons from `GlassIcons`. No new dependencies, except the ones listed in `docs/migration/rust-core.md` section 8 (UniFFI, JNA, rusqlite, reqwest, tokio, serde, sha2, tar).
- Any rule that decides whether something runs, asks or is refused lives in `nova-policy` and nowhere else.
- Rust code: `cargo fmt`, `cargo clippy -D warnings` and `cargo test` must pass before review.
- Never print or commit `.env`, keys, model files, `*.aar` or `.avm.json`.

## On the phone
- Check that NovaAgent is the app on screen before every tap.
- Never tap Allow, Always or "Do it" in automated tests. Tap Deny or Cancel only.
- Don't change the default home app or device settings, uninstall apps, or type credentials.
- Only one agent uses the phone (Galaxy S22 Ultra) at a time. Tell the owner before and after.

## Owner decisions
- **The brain runs on the phone.** One exception (2026-12-19, `docs/features/28-hosted-models.md`): one hosted model (Claude with the user's own key, or an OpenAI-compatible server), off by default, typed chat only. It runs the same tool loop under the same `nova-policy` rules; never an outside agent runner.
- **MCP server tools** (2026-12-19, `docs/features/29-mcp-servers.md`) always ask first and taint the turn.
- **Replies are in English only:** small on-device models are too weak in other languages.
- **Hindi speech** uses Android's built-in voice, offline only.
- **No location permission,** so no Wi-Fi name either.
- **Always ask first** before sending a message, deleting a note, switching a system toggle, opening directions or acting in another app. Once a turn has read files, notes, notifications, the screen, the calendar or the web, every later action in it asks first too. The list is `TOOL_TABLE` in `core/crates/nova-policy/src/lib.rs`.
- **In the voice bubble** (2026-12-17) the spoken command is the permission for ordinary taps, typing and scrolling. Send, pay, post, delete and other risky taps still need a tap on the tick; a spoken yes never counts.
- **A task list is approved once** (2026-12-19, `docs/features/31-task-lists.md`): the request is the permission. Before the first task runs, one card lists the tasks with Reject, Allow and Always allow. Allow lets every task in that list run without asking again, even after a read taints the turn. Always allow does the same for every future list (a Settings switch turns it off). Sending a message or email, replying, calling, deleting, forgetting, scheduling and risky screen taps (pay, post, send…) still ask each time.
- **Harmless actions run without asking:** alarm, timer, open an app, save a note, flashlight, and (2026-12-19, `docs/features/30-android-action-kits.md`) screen brightness and media/alarm volume.
