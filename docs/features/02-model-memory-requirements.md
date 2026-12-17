# Feature 2: Memory requirements per model

Status: done (2026-12-16), see "Done" at the end. Source of the idea: PokeClaw `LocalModelManager.kt` (`minRamGb` per model,
`recommendedModel(context)`), Apache-2.0.

## Summary

Each model in the registry carries how much memory it needs, so NovaAgent can tell the owner before a 3.5 GB
download whether a model can run on this phone, and the pre-load memory check (plan Task 8, `MemoryGate`)
uses a measured number instead of a guess.

## Why

- The phone is a Galaxy S22 Ultra: 11.5 GB RAM, about 4 GB free in normal use. Qwen3 1.7B (977 MB file) used
  about 3.0 GB PSS when loaded.
- A model that doesn't fit gets killed by Android together with the launcher. The plan's `MemoryGate` refuses
  a load when free memory is short, but it estimates need as file size × one global factor, which is wrong
  for models whose memory doesn't scale with file size (Gemma 4 "E" models use per-layer embeddings).
- PokeClaw ships a minimum RAM per model (Gemma 4 E2B: 8 GB total, E4B: 10 GB total) and picks a default by
  device RAM.

## Design

### Data

`LlmModel` (plan Task 5) gains two optional fields:

| Field | Meaning | Source |
|---|---|---|
| `minTotalRamGb: Int?` | Phone RAM below this → "Not supported on this phone" | built-in list; for added models, owner can enter it; else unknown |
| `measuredPeakBytes: Long?` | Peak PSS seen when this model was loaded on this phone | recorded automatically after the first successful load |

### Estimating need (replaces the single factor)

1. `measuredPeakBytes` if known (most accurate: measured here).
2. Else a family estimate: file size × `LOAD_FACTOR` (from plan Task 1 measurements).
3. Plus `RESERVE_BYTES` for the launcher itself.

### Where it shows

- Settings → Phone brain row: size plus "Needs about X GB free" (1 decimal). After a first load: "Used X GB
  last time".
- Before a download: if `minTotalRamGb` > phone total RAM → warning `This model may not fit in this phone's
  memory` with Download still allowed (the owner decides).
- Before a load: `MemoryGate` uses the estimate above; refusal text stays
  `Not enough free memory for <name> (needs about <X> GB, <Y> GB free)` with `Use Qwen3 1.7B`.

### Recording the measurement

After a load reaches `SlotState.Ready` and the first reply finishes, read the app's PSS
(`Debug.getPss()` or `ActivityManager.getProcessMemoryInfo`) and store the max of old and new in the
registry for that model. Debug builds log it under `NovaBrain`.

## Values to start with

| Model | File | Min total RAM | Notes |
|---|---|---|---|
| Qwen3 1.7B | 977 MB | 6 GB | measured ~3.0 GB PSS on the S22 Ultra |
| Gemma 4 E2B | 2.48 GB | 8 GB | PokeClaw's figure; Google lists 676 MB CPU peak on GPU |
| Gemma 4 E4B | 3.49 GB | 10 GB | PokeClaw's figure; to be measured in plan Task 1 |

Gemma 4 E2B (the default) and Qwen3 1.7B are built in; the other rows are suggestions.

## Plan impact

- Task 5: add the two fields to `LlmModel` (serialised, both nullable).
- Task 8: `MemoryGate.need(model)` uses the order above; add `recordPeak(modelId, bytes)`.
- Task 9: row text and the pre-download check.

## Tests

- `need` prefers measured over estimate; estimate used when nothing measured.
- `minTotalRamGb` above total → warning shown, download still possible.
- A second load with a lower peak keeps the higher stored value.

## Open question

- Is PSS the right number on this phone? Qwen's 3.0 GB was mostly `GL mtrack` (GPU). Check in Task 1 that
  PSS tracks what actually causes the low-memory killer to act.

## Done (2026-12-16)

Most of this was already built with the phone-brain work; the rest was finished now.

Already in the app:
- `LlmModel.memoryBytes` (pinned estimate; Qwen 3.3 GB) and `measuredPeakBytes`.
- `MemoryGate.need`: measured peak, else pinned estimate, else file size x 1.5; load needs that plus a 512 MB reserve.
- `ModelRegistry.recordPeak` keeps the higher of old and new PSS, recorded after a load (`AppGraph`).
- Settings row: "Needs about X GB free", "Used X GB last time", and the "may not fit" warning with Download still allowed.

Added now:
- `LlmModel.minTotalRamGb: Int?` (Qwen = 6).
- `MemoryGate.belowMinRam`: total RAM is rounded up to marketed GB (an 8 GB phone reports about 7.4), so it isn't wrongly flagged. `likelyTooBig` is now true when below the minimum or when need is over half of RAM, so a small-file model like Gemma gets the warning.
- "Min phone RAM in GB (optional)" in the Add a model dialog (`ModelRegistry.add(..., minRamGb)`; 0 or empty means unknown).
- The row's warning names the minimum: "made for phones with N GB RAM or more".
- Tests: `MemoryGateTest.belowMinRamWarnsEvenWhenSmall`, `ModelRegistryTest.addKeepsMinRamOnlyWhenPositive`.

Not done:
- Open question: whether PSS tracks what the low-memory killer acts on (Qwen's 3.0 GB was mostly GPU memory). Needs a measurement on the phone.
- No Gemma built-in entry; add it by link with the minimums above.

## Update (2026-12-16): ideas from AnythingLLM Mobile
Their `memoryFit.ts` shows three states (ok, tight, impossible) against `total RAM - 2.5 GB` and recommends the largest model that is ok. Ours has two states and no recommendation. The follow-up (a model browser with a fit badge) was dropped on 2026-12-16: the plan is Gemma 4 E2B, and adding a model by link works. We keep our measured-peak numbers instead of their fixed reserve.

## Update (2026-12-16): context length and model settings
The window was 2,048 tokens, an old choice made for Qwen. It is now 8,192 by default and the owner can change it in Settings → Model settings, with GPU/CPU, thinking and temperature (`LlmOptions`).

Gemma 4 E2B on the S22 Ultra, GPU, one run each:

| Context | App memory (PSS) | Free RAM left | First token, ~5,000 characters |
|---|---|---|---|
| 2k | 2.9 GB | 4.8 GB | 1.5 s |
| 4k | 3.2 GB | 4.6 GB | 1.6 s |
| 8k | 3.6 GB | 4.2 GB | 1.9 s |
| 16k | 4.8 GB | 3.3 GB | 2.6 s |
| 32k | 6.7 GB | 1.9 GB | 3.9 s |

- 32k runs but isn't offered: `MemoryGate` wants more free memory than the phone usually has.
- Built-in Qwen is capped at 4k (its model card). LiteRT-LM reports 4,096 for Gemma too, though it runs at 32k, so its figure isn't used.
- Memory need grows by about 132 KB per token. Changing the context moves the stored peaks by that much; changing GPU/CPU forgets them.
- CPU at 8k: 2.3 GB instead of 3.8 GB, but a tool question took 18 s.
- Thinking (chat only): 256 tokens fixed a word problem the model got wrong, for about 9 s more. In app tasks it added 10 s per step and did not tap better.
- Tool results grow with the window: 2,400 characters at 8k (was 600); files, pages and screens 8,000 (was 2,000).
- LiteRT-LM has no setting to split one model between GPU and CPU.
