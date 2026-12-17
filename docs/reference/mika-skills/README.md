# Mika's built-in skills (reference copy, unmodified)

Copied 2026-12-16 from `wangzan101/Mika` at commit `63f9853b4378e69a764088d16f0f0ae0c708ac7e`, path `core/src/main/resources/skills/`. Apache-2.0: see `LICENSE` and `NOTICE` here. These files are **not shipped in the app** and are not edited; they are the source for NovaAgent's own English, short ports in `app/src/main/assets/skills/`.

They are Chinese, 2 to 17 KB each, and call Mika's tools (`web_read_page`, `run_bundled_script`, `phone_system_command`, ...). NovaAgent's window is 2,048 tokens, so a ported skill body is 100-300 tokens.

| Mika skill | NovaAgent |
|---|---|
| messaging | ported (`messaging`): message, send_email, read_screen, read_notifications |
| info-research | ported (`research`): web_search, navigate, compare_routes |
| documents | ported (`documents`): find_files, read_file, open_file (no Python scripts on the phone) |
| content-transcribe | ported (`summarize_content`): read_file on a transcript or saved text; no web page reader or audio transcription yet |
| app-functions | parked: needs a shell (`cmd app_function`), which NovaAgent does not have |
| configure-mika | parked: NovaAgent has no settings-edit tool |
| miniapp-authoring | dropped with feature 15 (mini apps), 2026-12-16 |
| skill-authoring | parked: belongs to the user-added-skills step of feature 04 |
