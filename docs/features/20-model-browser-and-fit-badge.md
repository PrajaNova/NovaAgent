# Feature 20: Model browser with a "fits your phone" badge

Status: idea, copied from AnythingLLM Mobile (2026-12-16). Extends [02](02-model-memory-requirements.md).
Reference: `Mintplex-Labs/anythingllm-mobile`, **GPL-3.0**, so we copy the idea only, never the code. Read from its README, DEVELOPMENT.md and `src/utils/models/memoryFit.ts` on 2026-12-16. The download and browser UI code was not read.

## Summary
Search Hugging Face from inside Settings, pick a `.litertlm` model, and see before downloading whether it fits this phone: **ok**, **tight** or **too big**. Today the owner pastes a link and a warning only appears after the model is added.

## AnythingLLM Mobile reference
`memoryFit.ts`: `budget = totalRAM - 2.5 GB`. File bigger than total RAM is `impossible`, bigger than budget is `tight`, else `ok`. No badge when RAM or size is unknown. Only the weights file is counted. `pickRecommendedModel()` picks the largest `ok` model, or the smallest if none is ok.

## Why for Draco
Gemma 4 E4B may not fit; a model that does not fit takes the launcher down with it. Feature 02 already has `minTotalRamGb`, `measuredPeakBytes` and `MemoryGate.likelyTooBig`, but only two states (warn or not) and no discovery.

## Design
- Three states on the existing `MemoryGate`: `Fit.OK | TIGHT | TOO_BIG`. Order: `measuredPeakBytes` first (real), then `minTotalRamGb`, then `memoryBytes`/file size x 1.5. Do not copy their 2.5 GB reserve: ours is measured (Qwen 1.7B used about 3.0 GB PSS on a 977 MB file, so file size alone under-counts on GPU).
- Badge colours stay text-only to match the launcher look: "fits", "tight", "too big for this phone".
- Browser: Settings, Phone brain, "Find a model". Query the Hugging Face API (`/api/models?search=litertlm`), list name, size, badge. Tap = fills the existing Add-a-model dialog. Optional HF token already exists in the registry.
- "Recommended" label on the largest `OK` model. Never auto-switch.

## Safety
The model list is untrusted text from the internet: show names only, never feed them to the model. Download still needs the owner's tap (no auto download).

## Prerequisites
Feature 02 (done). Network permission is already used for downloads.

## Tests
- Fit states for each source (measured, min RAM, file size) including unknown size = no badge.
- Recommended = largest OK, else smallest.
- Browser result parsing with a fixed HF JSON sample; no network in tests.

## Open questions
- Is a `.litertlm` filter reliable on HF, or do we search a fixed list of known repos?
- Is the browser worth the UI weight, or is a curated list in the app enough?
