# Hugging Face model marketplace: search and filters

Date: 2026-12-23. Status: approved by the owner in chat: any model llama.cpp can run can be downloaded (fixed list in the backend), the user decides which to use, a Load button, a Hugging Face token in Settings, and Claude builds it (not agy).

## Why
Today the Models tab only shows a handful of models: the app fetches the top 100 GGUF repos once (`CATALOG_URL` in `packages/source-hf/src/hf_catalog.rs`) and keeps only Qwen3/Qwen3.5 (`SUPPORTED_ARCHITECTURES`) with a Q4 file. The owner wants to browse all of Hugging Face from the phone, the way huggingface.co does (search bar, filters, sort), and download any GGUF model that our llama.cpp can run, without someone adding each model by hand.

## Goals
- A search bar on the Models tab that searches Hugging Face live.
- HF-style sort and filters.
- Endless list: next page loads from HF as you scroll.
- Any GGUF repo whose architecture our llama.cpp (commit `8fc9d4a`) can run as a chat model is listed and downloadable.
- Pick the quant file per model.

## Non-goals
- No new dependency: no `hf-hub` crate (not on the AGENTS.md list). `source-hf` already calls the HF API with `reqwest`; extend it.
- No split (multi-shard) GGUF downloads, no mmproj/vision files (vision is paused).
- No change to how models load or run (CPU-for-delta-net rule in `runtime-llamacpp/src/arch.rs` stays as is).

## Anti-goals
- Listing models that can't load at all (embeddings, TTS, draft heads, diffusion). That's the point of the fixed list.
- A search that fires a request on every key press.
- Breaking the curated models and voice models already on the tab.

## Approaches
1. **Server-side search through `source-hf` (picked).** Rust builds the HF `/api/models` query from search text, sort and filters, follows HF's `Link: rel="next"` cursor for paging, and filters each page by the fixed architecture list. Android calls it through `nova-ffi`. One place for HF logic, works for the Mac app later.
2. Fetch a bigger fixed catalog (e.g. top 1000) and filter locally. Simple, but search can't find anything outside the top N, which is what the owner asked for.
3. `hf-hub` crate. Not allowed by AGENTS.md, and it's for file downloads, not model search.

## Design

### Backend (`packages/source-hf`)
- **Fixed architecture list.** Replace `SUPPORTED_ARCHITECTURES` with `LLAMACPP_CHAT_ARCHITECTURES`: every name in `LLM_ARCH_NAMES` of `src/llama-arch.cpp` at `8fc9d4a` (the checkout at `bench-llamacpp/llama.cpp`), minus the ones that aren't chat text models:
  - not text LLMs: `clip`, `wavtokenizer-dec`, `qwen3tts`, `pockettts`, `moshi`, `zonos3`, `kokoro`, `tiny-voca`, `cohere_asr_v2`
  - encoders / embeddings: `bert`, `modern-bert`, `nomic-bert`, `nomic-bert-moe`, `neo-bert`, `jina-bert-v2`, `jina-bert-v3`, `eurobert`, `gemma-embedding`, `gemma-embedding2`, `llama-embed`, `t5`, `t5encoder`
  - draft/assistant heads: `eagle3`, `dflash`, `gemma4-assistant`
  - diffusion: `dream`, `llada`, `llada-moe`, `rnd1`
  - need image input: `deepseek2-ocr`, `paddleocr`, `cogvlm`
  - placeholders: `unknown`, `.`
  A comment names the commit and the exclusion rule, so the list can be regenerated when llama.cpp is bumped.
- **Tested list.** `TESTED_ARCHITECTURES = ["qwen3", "qwen35"]` (checked on the phone with tool calling). Each entry gets `tested: bool`.
- **Search query.** New `HfSearchQuery { text, sort, author, pipeline, param_range, cursor }` and `fn search(&self, q) -> Result<HfSearchPage { entries, next_cursor }>`.
  - Always `filter=gguf`, the same `expand[]` fields as today, `limit=50`.
  - `search=<text>` when the text isn't empty.
  - `sort`: Trending (`trendingScore`), Most downloads (`downloads`), Most likes (`likes`), Recently updated (`lastModified`); `direction=-1`.
  - `author=<name>` when set.
  - `pipeline_tag` for Task (Text generation / Image-text-to-text) when set; when unset, keep today's `is_chat_pipeline` check.
  - Param size: Any, <1B, 1–3B, 3–7B, 7B+. Builder's call whether HF's `num_parameters=min:..,max:..` query works; if not, filter on the `gguf.total` parameter count from `expand[]=gguf`.
  - Paging: the next URL comes from the response's `Link` header; `next_cursor` is that URL, checked to start with `https://huggingface.co/api/models`.
  - Each page is filtered by `LLAMACPP_CHAT_ARCHITECTURES`, embedding repos and gated-ness as today. A page can come back with few or zero entries but a `next_cursor`; the UI keeps loading.
- **All quant files.** Each entry carries `files: Vec<String>`: every single-file `.gguf` in the repo root, without mmproj, split shards or sub-folder files. `file_name` stays the default pick: Q4_0, then Q4_K_M, then Q4_K_S (as `choose_gguf_file` does now), else the first file. Repos with no Q4 file are no longer skipped. `download_url` is built from the chosen file at the pinned `sha`.
- `fetch_catalog()` stays (now = `search` with defaults, first page) so existing callers keep working.
- Tests: query-string building, `Link` header parsing, architecture filter, file list and default pick, all with JSON fixtures, no network.

### FFI (`packages/nova-ffi/src/net.rs`)
Expose `hf_search(query) -> FfiHfSearchPage` and the new `tested` and `files` fields.

### Android (`MarketplaceScreen.kt`, `HfCatalog.kt`)
First download the marketplace screen again from Stitch (`scripts/stitch-dl.py`) and follow it where it shows the search bar, sort or filters. Where the design has no such part, use the layout below and `NovaColors`/`NovaType`/`GlassIcons`.

```
[←] Marketplace                [filter]
[ Models | MCP ]
[🔍 Search Hugging Face models…      ]
Sort: Trending ▾
┌───────────────────────────────────┐
│ unsloth/Qwen3.5-2B-GGUF   ✓ tested│
│ Text · Tools · Q4_0 · 1.3 GB      │
│ ↓ 1.2M  ♥ 340        [Download]   │
└───────────────────────────────────┘
│ bartowski/gemma-3-1b-GGUF untested│
...  (loading more…)
```
- The search box sends a query 400 ms after the last key press and cancels the one before.
- With empty search and default filters, the tab looks like today: curated and voice models first, then HF results.
- The filter drawer adds Task, Size, Author (free text plus unsloth / bartowski / ggml-org chips) and Sort, and keeps the existing Feature/Type/Status groups. "Fits my phone" is on by default and hides files that are too big for the RAM gate (`minTotalRamGbForSize`); a file whose size isn't known yet stays visible until its size loads (the existing lazy `fetch_file_info`).
- Paging: when the last row comes into view and there's a `next_cursor`, load the next page.
- Badges: "tested" for Qwen3/Qwen3.5, "untested" for everything else. Both download.
- Tapping a card's quant chip opens a small list of its GGUF files; picking one sets the file, and size/SHA load for it.
- **Load button** (owner, 2026-12-23): every downloaded chat model card on the Models tab (built-in, curated or from HF) has a Load button. Tap → unload the model that's loaded now, make this one active, and load it at once: `AppGraph.useModel(id)` (evicts with `EvictReason.SWITCH`, then `setActive`), then `ModelSlot.warmUp()`. The button reads "Load" when the model isn't the active loaded one, "Loading…" (disabled) while the slot is `Loading` for it, and "Loaded" (disabled) when it's active and `Ready`. Models that aren't downloaded show Download instead, never Load. A refused or failed load (memory gate, bad file) shows the error on the card and leaves the model active but unloaded, as a failed load does today.
- Offline or HF error: show the cached first page (today's cache) and a one-line error with Retry.

### Hugging Face token (owner, 2026-12-23)
- Settings always has a **Hugging Face token** row (shown whether or not a token is set). It opens a small screen: a hidden text field, Save, Remove, and one line: "Lets NovaAgent download gated models. Accept each model's terms on huggingface.co first." The row's subtitle reads "Set" or "Not set", never the token.
- Stored encrypted in the existing secret store as `hf_token` (same store as the per-model `hf_token_<id>` and the hosted key). Never logged or shown again after saving.
- Used for every request to `huggingface.co`: search, file info, size probe, download. A per-model token (custom link) wins over the global one. `hf_auth_headers` already sends it only when the host is `huggingface.co`; the search and tree calls get the same rule.
- Gated repos are **listed** now (they were hidden), with a "Gated" badge. With no token, their button reads "Add HF token" and opens the token screen. With a token, they download like any other; a 401/403 shows "No access: accept the model's terms on huggingface.co".

### Filters come from Hugging Face (owner, 2026-12-23)
- The filter drawer has no fixed filter lists. Its groups come from the Hub's own list, `GET /api/models-tags-by-type` (tasks, libraries, other, licenses, languages, regions, deploy, datasets, and any group the Hub adds later), cached 24 h. Tasks are single choice (`pipeline_tag`); every other tag can be combined (`filter=` repeated; a model must have all). Big groups have their own search box and show 40 tags at a time.
- Author is free text. The fixed Task, Size and Author choices and the Feature/Type groups are gone. "Fits my phone" and Status stay: they are about this phone, not Hugging Face.
- Sort stays HF's fields: Trending, Most downloads, Most likes, Recently updated.
- The llama.cpp architecture check is not a filter: it decides what can run, so it stays in the backend.

### Review fixes (2026-12-23)
- A new search empties the list at once (no old card can be tapped) and a failed first page leaves no old page cursor.
- Automatic paging stops after 3 pages that added no visible row and shows "Load more".
- The Load/Use error shows at the top of the list. A second tap on Load while it runs does nothing.

## Risks
- Untested architectures may load but call tools badly, or give garbage on the S22 OpenCL GPU path (seen with Qwen3.5 before). The "untested" badge is the owner's accepted answer.
- HF rate limits unauthenticated calls; the debounce and 50-per-page limit keep calls low.

## Calls made in writing this up (not discussed with the owner)
- Each quant file is its own model: the registry keys added models by download URL (`ModelRegistry.add`), so two quants of one repo can both be installed and each gets its own Load button.
- 50 results per page, 400 ms debounce.
- Excluded-architecture list above.

## Left to the builder
- Exact HF param-size query (see above).
- How many cached pages to keep (at least the first page, as today).
- Error text wording.
