# Phone-only Draco and a model picker — design

Status: approved by owner in conversation (2026-12-15), pending this write-up.
Base: `main` at 4f08489.

## Intent

Draco becomes a fully on-device launcher with one brain: the phone brain. Everything that sends a chat
turn off the phone, or depends on Termux, goes. Qwen3 1.7B stays the default model, and the owner keeps a
**model registry**: paste a download link, and it becomes a model to download and use. Any number of
models, switched between to find the best phone brain (Gemma 4 E4B is the first one the owner will try).

Why: a simpler, private, offline launcher, and room to compare models on the real phone instead of
being locked to the one chosen in the speed test.

## Goals

1. **Remove agy completely.** Brain picker, "Cloud agent (agy)" toggle, Agent setup / Termux checklist,
   relay, ACP client, the MCP server agy used, agy permission prompts and their "always allow" list, the
   agy wake-lock, relay health on the brain chip, "Reset
   agent connection", and the `termux/` folder.
2. **Remove the other fallbacks.** Gemini Nano (AICore) and the cloud API backends (Gemini / Claude with
   the user's API key, the "Ask cloud" button, the cloud provider setting and stored keys).
3. **No model → say so.** When no model is ready, a chat turn the local parser can't handle shows
   "Download the phone brain" with a button that opens Settings → Phone brain. The local parser
   (timers, alarms, open app, …) keeps working with no model.
4. **Settings → Phone brain becomes a model registry.**
   - One built-in entry: **Qwen3 1.7B** (default, 977 MB, pinned URL and SHA-256). It can't be removed
     from the registry (its file can be deleted).
   - **Add a model**: paste a download link to a `.litertlm` file; optional display name (default: the
     file name), optional Hugging Face token for gated repos, and a prompt style (Qwen-style or
     Gemma-style) guessed from the link/name ("gemma" → Gemma-style, else Qwen-style) and changeable.
     No limit on how many models are added.
   - Each row: name, size (from the server once known), state (Not downloaded / Downloading n% / Ready /
     Error), actions (Download, Cancel, Retry, Delete file) and **Use** (radio-style; exactly one
     active). Added rows can be removed from the registry (which deletes their file too) and edited
     (name, prompt style, token).
   - A status line for the active model: Not loaded / Loading… / Ready on GPU|CPU / Error.
5. **One model in memory at a time.** Switching unloads the old model (cancelling any reply in progress,
   the same way Delete does today) before the new one loads on the next turn.
6. **Per-family prompt dialect.** Each model has a prompt style that decides how tools are described to
   it, how its tool calls are recognised, how tool results go back, and which hidden "thinking" markup
   is filtered:
   - **Qwen-style**: today's behaviour (`<tool_call>{json}</tool_call>`, `<tool_response>`, `<think>`).
   - **Gemma-style**: Gemma 4's own format from its `chat_template.jinja`
     (`<|tool>declaration:…<tool|>`, calls `<|tool_call>call:name{key:<|"|>value<|"|>}<tool_call|>`,
     results `<|tool_response>…<tool_response|>`, thinking channel stripped).
   The safety rules (Confirm cards, taint, sanitising, step limit) are the same for every model.
7. **Integrity.** The built-in Qwen entry is SHA-256 verified (as today). Added links are not; an added
   model is "Ready" once the file is complete (size matches the server's), and a load failure shows as
   the row's Error. Only `https` links are accepted.

## Non-goals

- No other engines (llama.cpp, MediaPipe `.task`, ONNX). LiteRT-LM `.litertlm` only.
- No pre-listed second model and no importing a file already on the phone: models come in by link.
- No running two models at once, no automatic model choice, no benchmarking screen.
- No model-specific tuning beyond the prompt dialect (context size and reply length stay as today).
- The foreground service (`AgentService`) is **kept**: AgentEngine starts it for every turn, phone-brain
  turns included, so a reply keeps running when Draco goes to the background (e.g. after `open_app` /
  `open_file`, or a slow voice turn). *Designer's call:* rename and re-word it for the phone brain; drop
  only its agy-specific parts.
- Voice is unchanged (it calls the chat the same way; only the brain behind it changes).

## Anti-goals

- A big model must not take the home screen down in the normal case. If a model can't load (not enough
  memory, unsupported), the turn fails with a clear message and the launcher stays usable. (Owner chose
  a pre-load memory check over a separate model process; a crash while a model is already answering is
  an accepted, unlikely risk — Android restarts the launcher.)
- No silent fallback to any network service. Nothing a user types leaves the phone.
- A Hugging Face token is never logged, never shown in full after saving, and only sent to
  `huggingface.co` downloads.

## Constraints

- **Phone:** Galaxy S22 Ultra (SM-S908E, Snapdragon 8 Gen 1 "taro"), 11.5 GB RAM, about 4 GB free in
  normal use. Qwen 1.7B loaded used about 3 GB PSS (2.2 GB of it GPU). **Big models may not fit** — e.g.
  Gemma 4 E4B (3.49 GB on disk, the owner's first try). **Memory check before every load:** the model
  runs inside the launcher process, so running out of native/GPU memory kills the whole app with no Java
  error. Before loading, compare available memory (`ActivityManager.MemoryInfo.availMem`, minus a safety
  margin that keeps the launcher alive) with the model's estimated need (file size × a factor, measured
  on the phone: Qwen 977 MB → ~3 GB PSS); if short, don't load — the turn says "Not enough free memory
  for <model> (needs ~X GB, Y GB free)" with a button to switch back to Qwen, and the Settings status
  shows the same. The builder measures the factor on the phone with Qwen (and Gemma if it loads) and
  keeps it as a named constant. Before a download, warn when the estimated need is more than the
  phone's total memory allows in normal use.
- **Links the owner will use first** (both public, no token):
  `https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm`
  (3,486,040,064 bytes) and, if that's too big,
  `https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm`
  (2,481,831,936 bytes).
- **Downloads:** resumable with Range, free-space check, mobile-data warning — the existing
  ModelManager behaviour, extended to catalog entries that aren't compiled in.
- **Gated repos** (e.g. Gemma 3 1B): need a token; the link + token path covers them.
- Existing installs: the Qwen file already at `files/voice/llm_qwen3_1_7b/` must stay usable without a
  re-download. Stored `brain = AGY` and cloud settings must read cleanly after the removal (ignored).
- **LiteRT-LM version:** the app pins `litertlm = 0.20.1`. *Designer's call:* first check whether it
  loads and templates Gemma 4 `.litertlm`; if not, upgrading the library is allowed, and the Qwen phone
  checks are re-run on the new version before any Gemma work.
- Verify: `./gradlew :app:testDebugUnitTest :app:assembleDebug`, exit code checked directly.

## Approaches considered

**Getting models onto the phone**
- (a) Fixed list only — every new model needs an app update. Rejected: the point is to try any model.
- (b) **A registry of links (with optional token) — chosen by the owner.** Any number of models; Qwen is
  the one built-in entry.
- (c) Links plus importing a file already on the phone — first proposal; the owner chose links only.

**Making Gemma's tools work**
- (a) One prompt for all models — Gemma would ignore or garble Qwen's tool format. Rejected.
- (b) Rely on LiteRT-LM's built-in tool calling in its Conversation API, if the bundled version exposes
  it — less code, but behaviour is opaque and differs by model/version. The builder may use it for a
  family only if it passes the same tool tests on the phone.
- (c) **A small per-family "dialect" in our code — chosen.** We already own the Qwen one; Gemma's format
  is documented in its template. Keeps safety rules and tests in one place.

**What happens without a model**
- Keep Nano / cloud as a fallback — rejected by the owner: phone-only.
- **Say "Download the phone brain" — chosen.**

## Decided by the owner

- agy, Gemini Nano and cloud API backends all removed.
- Qwen3 1.7B is the default and only built-in model; everything else is added by link, any number.
- Added models get a prompt style (guessed from the name, changeable).
- One active model at a time; custom models are not checksum-verified.
- Memory safety: a pre-load memory check (refuse with a clear message), not a separate model process.

## Left to the builder (with the designer's calls marked)

- Where the registry lives: *call:* the built-in Qwen entry stays in code; added entries (id, name,
  link, prompt style, size once known) and the active model id go in a small store (DataStore/JSON);
  the token is kept encrypted (like the API keys were) and never in that JSON; the active id defaults
  to Qwen.
- Folder per model under `files/voice/` (Qwen's existing folder kept as is).
- How the dialect plugs in: *call:* an interface used by PhoneBrain/Prompts (tool block, call parser,
  result wrapper, think filter), with Qwen's current code moved behind it unchanged.
- Gemma-style call parsing must tolerate the same slips Qwen's parser does (missing tags, stray text),
  and unknown tools/params still go through `ToolRegistry.validate`.
- Whether LiteRT-LM applies the model's own chat template to our messages; the builder checks this
  first, because it decides whether we send role-tagged text or plain messages.
- The local parser stays the first step for every turn.
- Removal order and keeping each step green; deleting tests of removed code; migration of stored
  settings (`brain`, `cloud_agent`, cloud provider, API keys, always-allow) — read and ignore or clear.
- The debug trace (`DracoBrain` log tag) stays, and logs the active model id.

## Checks on the phone (after the build)

- Fresh state: no model → typed question shows "Download the phone brain"; "set a timer for 1 minute"
  still works.
- Qwen: the T4 checks (capital of France, battery, Wi-Fi Confirm → Cancel, notes → alarm needs a card,
  "open my latest image").
- Add Gemma 4 E4B by link → download → Use → same checks; record load time, first-token time and RAM;
  if it runs out of memory, the row shows the error and the launcher keeps working.
- Add Gemma 4 E2B by link; switch between three models; remove the active one from the registry.
