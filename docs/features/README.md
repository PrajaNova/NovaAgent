# Draco feature docs

Each file is one feature: why, how Mika (or another reference) does it, our design, safety, prerequisites. We build them one at a time, in the order below. Mika's documents were read, not its code; verify before copying. AnythingLLM Mobile (features 20 to 23) is GPL-3.0: copy ideas only, never code.

| # | Feature | Status | Why this position |
|---|---|---|---|
| 01 | [LiteRT-LM native tool calling](01-litertlm-native-tool-calling.md) | **done** | one tool path for every model |
| 02 | [Model memory requirements](02-model-memory-requirements.md) | done | model registry |
| 03 | [Accessibility screen control](03-accessibility-screen-control.md) | **done** | operate any app on the visible screen |
| 04 | [Skills as text files](04-skills-as-text-files.md) | **first** | unlocks 05, 08 and the morning briefing |
| 05 | [App knowledge files](05-app-knowledge-files.md) | with 04 | shortcuts and flows per app |
| 18 | [Hand back to the user](18-hand-back-to-user.md) | with 03 | safety for logins, OTPs, payments |
| 14 | [Evidence and sources](14-answer-evidence-sources.md) | small | extends `directReply` |
| 11 | [Risk gate and untrusted tags](11-risk-gate-and-untrusted-tags.md) | before 03/09/10 | one place for safety rules |
| 07 | [Memory from the user's words](07-memory-from-user-words.md) | medium | "remember my parking spot" |
| 08 | [Route replay and macros](08-route-replay-macros.md) | medium | instant repeat tasks |
| 17 | [Run records](17-run-records-and-replay-viewer.md) | small | feeds 08 and evals |
| 09 | [Scheduled and triggered tasks](09-scheduled-and-triggered-tasks.md) | medium | briefing every morning |
| 10 | [Notification digest](10-notification-triage.md) | medium | needs a new permission |
| 06 | [Capability groups](06-capability-groups.md) | when tools > 25 | prompt budget |
| 12 | [Steer a running task](12-steer-a-running-task.md) | after 03 | long tasks only |
| 13 | [Front desk and workers](13-front-desk-and-task-workers.md) | after 12 | long tasks only |
| 15 | [Mini apps](15-mini-apps.md) | low | notes-plus |
| 16 | [Plugins and MCP](16-plugins-and-mcp.md) | later | skill packs first |
| 19 | [Background virtual screen](19-background-virtual-screen.md) | deferred | not needed for v1 |
| 20 | [Model browser and fit badge](20-model-browser-and-fit-badge.md) | small | extends 02, from AnythingLLM Mobile |
| 21 | [Tool-loop limits](21-tool-loop-limits.md) | small, check first | mostly built |
| 22 | [Create files](22-create-files.md) | **done** | txt, md, pdf via `create_file` |
| 23 | [Tool review vs AnythingLLM Mobile](23-tool-review-vs-anythingllm-mobile.md) | **done** | web_search results, read_calendar, create_file, fetch_page all built |

Rules for every feature: tools stay one file each (`agent/tools/`), outward actions keep their confirm card, text from outside the phone is untrusted, and each change is built test-first and checked on the phone with real, variable requests (not fixed prompts).
