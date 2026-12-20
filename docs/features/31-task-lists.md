Removed 2026-12-20: the normal turn loop handles multi-part requests; see docs/superpowers/plans/2026-12-20-slm-simplify.md

# Feature 31: Task lists for requests with several parts

Status: **design** (2026-12-19). Owner decisions, 2026-12-19: the model decides whether a request needs several tasks and writes the list; code stores it and runs the tasks one by one until all are done. The task instructions are injected only when a request looks like it has several parts, and each task runs with a clean, short context.

> **Changed 2026-12-20 (task messages):** each task runs as a fresh sub-turn and shows as its own reply in the chat (`TurnEvent::TaskStarted`; the chat moves the finished reply to a new id and keeps the turn's id on the new one). A task is ✓ only when its last tool step worked.

> **Changed 2026-12-20 (SLM audit, `docs/superpowers/plans/2026-12-20-slm-audit-fixes.md`):** code now splits the list, not the model. `split_parts()` in `nova-brain/src/prompts.rs` cuts a request at joining words ("and", "then", ", and"…) when each part matches tool trigger words; 2–100 parts of at most 120 chars go straight to `run_task_list` with no model round. "Open X and do Y" stays one request inside that app. `make_tasks` is no longer a tool the model can call; the name lives on only as the one approval card and its `nova-policy` row. Everything below about the card, sub-turns, ✓/✗ and stop rules still holds; the parts about offering `make_tasks` to the model are history.

## Why
"Open YouTube, search lo-fi music, then set volume to 30%" stops after "Opened YouTube" today. If the local parser can't parse every part, the whole request goes to the model; small models make one call, reply, and stop, and nothing tracks the rest. A turn is also capped at `MAX_TOOL_ROUNDS = 3` (`turn.rs:36`).

## Goals
- Every task of a multi-part request is attempted in order until all are done, or one fails or is denied.
- The model makes one planning decision (the list); code does the looping, counting and stopping.
- Clean context: the task instructions are in the prompt only on turns that look multi-part; each task runs with only its own text plus one short line per finished task, never the earlier tasks' full tool output.
- Single-part requests behave exactly as today.

## Non-goals
- Lists that survive the app being closed (saving to `nova-store`). Possible later.
- Tasks that run later or on a schedule (that is feature 09).
- New screens: progress uses the existing status lines in the chat (design 46 "Working").

## Anti-goals
- A task list that gets around ask-first: every action in every task still goes through `nova-policy` and its card, and taint carries across all tasks of the turn.
- A list that keeps going after the user denied a card.
- The task prompt or tool sitting in every turn's context.

## Approaches considered
- **A. `make_tasks` tool + a code loop (chosen).** The model calls `make_tasks(tasks=[...])` once; code runs each task as its own sub-turn.
- **B. A "split tasks" skill text the model follows itself in one long turn.** Smallest change, but relies on the model to remember what's left, which is what fails today. Rejected.
- **C. Like A, but the list saved in `nova-store`.** Survives the app being closed; heavier, and most lists finish in under a minute. Deferred.

## Design

### When the task instructions are injected
A cheap code check in `nova-brain` (`looks_multi_part(text)`) decides whether to offer `make_tasks` and add its prompt lines. True when the message has a joining word between two action phrases: "then", "and then", "after that", "afterwards", "also", ", and", "and" followed by a verb from the tool trigger words, or two or more clauses that each match some tool's triggers. False otherwise: then the turn is exactly today's.

When true, the turn's tools are today's list plus `make_tasks`, and the system prompt gets two lines:
> If the request asks for more than one thing, first call make_tasks with each thing as a short task, in order. Otherwise do it directly.

### `make_tasks`
- Spec: `make_tasks(tasks: list of strings, 2 to 6 items)`. Each item is a short imperative ("open YouTube", "search lo-fi music in YouTube", "set media volume to 30%").
- Policy: `ToolClass::ReadOnly` (it does nothing by itself and doesn't taint).
- Validation: 2–6 non-empty items, each under 120 chars; otherwise it's treated like any invalid call (the model gets the error and may answer directly).
- Only one `make_tasks` per turn; inside a task it is not offered.

### The loop (in `run_turn`)
When the model calls `make_tasks`:
1. Code keeps the list in the turn's state (memory only).
2. For each task in order it runs a **sub-turn**: the same model, the same `config.specs` and policy, input = the task text, tools chosen by `tools_for(task text)` (not offering `make_tasks`), its own `MAX_TOOL_ROUNDS` budget.
3. **A task's context** (owner: "results if needed"): the system prompt without the task lines and without the chat summary, the user's memory facts, the task text, and one line per finished task with its result: `Done: find the nearest pharmacy → <result>` (each result capped at 300 chars). No earlier chat messages and not the full original request, so a task can't redo other parts. Earlier tasks' tool calls are not replayed. Results are always passed because code can't tell reliably when a later task needs them; capped short, they keep the context small.
4. **What counts as done (✓):** at least one tool call in the task succeeded. A task where the model only talks ("Sure, searching now") is ✗. Inside a task the model may retry within its 3-call budget, as today.
5. **What the user sees:** a live status line `Task 2 of 3: search lo-fi music in YouTube` (existing `TurnEvent::Status`), and the reply itself builds up as the checklist, one line per task as it finishes (`✓ open YouTube`, `✗ search lo-fi music in YouTube`), with the model's own text for that task under its line when it has any (an answer). The voice bubble reads the same reply. No new screen and no new event type.
6. **Stop rules:** a task that ends ✗, a denied or expired card, or Stop → the list stops; the remaining tasks get `– not done`. A deny must be told apart from Stop (today both return "User cancelled"; only the cancel flag differs): a denied card stops the list instead of letting the model retry the same action. The turn ends with `Done`, not `Failed`, so there's no Retry that would rerun finished tasks.
7. **Taint is shared:** the turn's `tainted` value (which may start true from history) is reused by every task; once any task reads user data or the web, later actions ask first, and the final reply is remembered as tainted as today.
8. **`make_tasks` must be the first call** of the turn; called later, it's an invalid call ("make_tasks must come first"), so no action runs twice.

### Limits
- At most 100 tasks (`MAX_TASKS`); each task's sub-turn sees only the last 3 finished tasks (`MAX_TASK_HISTORY`); at most `MAX_TOOL_ROUNDS` (3) calls per task; the whole list counts as one turn for cancel and for the screen-on/turn service.
- Phone model context: the sub-turn context above is small by design; if it still doesn't fit, the task fails with `TOO_LONG` and the loop stops.

### Works with
- Local parser: unchanged. "Set a timer for 5 minutes and turn on the flashlight" is still parsed with no model. The task loop is only for what reaches the model.
- Hosted models (feature 28): same loop, same rules.
- Feature 30 kits: tasks like "set media volume to 30%" become one direct kit call.
- A YouTube search task needs a direct action to be reliable (a `search_in_app` Intent row in a later feature-30 kit); until then it uses `use_app` screen control or fails cleanly.

## Constraints
- AGENTS.md: policy only in `nova-policy`; `cargo fmt`, `clippy -D warnings`, `cargo test`; tested on the phone; replies in English.
- Builds on the `feature/30-android-action-kits` branch, after feature 30 is in.

### Builder notes from review
- Today's loop ends the whole turn mid-loop in several places (`direct_reply`/`direct_text` tools in `execute_validated_call`, `use_app` screen tasks, `TOO_MANY_STEPS`, the second invalid call → `COULDNT`). Inside a list these must end the task, not send `TurnEvent::Done`: on Android a `Done` freezes the chat card and later confirm cards never show.

## Later
- **FunctionGemma experiment:** once run records (feature 17) hold real "task text → kit call" pairs, fine-tune FunctionGemma (270M) on them and compare with E2B for running single tasks. Not for splitting: planning stays with the main model. Needs a second model in memory, so only if it's clearly faster at the same accuracy.
- Saving lists in `nova-store` so they survive the app being closed.

## Left to the builder
The exact joining-word regex for `looks_multi_part`, the status wording, how a sub-turn reuses `run_turn`'s internals (a helper extracted from the existing loop is expected), and test names.


## One approval for the whole list (owner decision, 2026-12-19)

Phone test: each ask-first step (`use_app` per task) showed its own card inside NovaAgent while YouTube was in front, so the user had to switch back for every task, and an untapped card stopped the list. Owner: "when user prompts it must complete that request; if it needs approval just ask before going to YouTube", and "Allow, Always allow, Reject".

- **One card, before anything runs.** After `make_tasks` is accepted, `run_task_list` asks once through the existing confirm path: `host.run_step(turn_id, make_tasks call, require_confirm = true)`. The card lists the tasks with Reject, Allow and Always allow. Reject or a timeout ends the turn with every task "– not done". Asked on every list, because which tools a task will need isn't known in advance.
- **Always allow** saves "Approve task lists automatically" (off by default, with a Settings switch to turn it off). It reaches Rust as `TurnConfig.lists_preapproved`, and the card is skipped.
- **An approved list** gives every sub-turn `TurnContext.list_approved = true`. In `nova-policy::decide` that turns AskFirst into Run for Harmless, Web and these Outward tools: `use_app`, `navigate`, `compare_routes`, `toggle`, even when tainted.
- **Still asks every time, approved or not:** `message`, `send_email`, `reply_notification`, `phone_call`, `delete_note`, `delete_files`, `forget`, `schedule_task`, `screen_confirm` (risky screen taps), and MCP tools.
- **Taint is still tracked** and still marks the final reply tainted, so the next turn in the chat asks as before.
- Single requests (no list) are unchanged.
