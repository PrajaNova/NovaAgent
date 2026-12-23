# Hugging Face marketplace search Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Search all of Hugging Face from the Models tab, with HF-style sort/filters and paging, list every GGUF model our llama.cpp can run, let the user pick the quant, and add a Load button that switches to a downloaded model at once.

**Architecture:** `packages/source-hf` builds the HF `/api/models` query, follows the `Link` cursor and filters by a fixed llama.cpp architecture list; `nova-ffi` exposes one `hf_search` call; Android's `HfCatalogRepository` holds the query and pages, `MarketplaceScreen` gets the search bar, sort, new filters, quant picker and Load button.

**Tech Stack:** Rust (reqwest blocking, serde, regex: all already deps of `source-hf`), UniFFI, Kotlin/Compose.

**Spec:** `docs/superpowers/specs/2026-12-23-hf-marketplace-search-design.md`

## Global Constraints
- No new dependencies (AGENTS.md). `reqwest` blocking response headers give the `Link` header.
- Rust: from the repo root, `cargo fmt`, `cargo clippy --workspace --all-targets -- -D warnings`, `cargo test -p source-hf -p nova-ffi` pass before each commit that touches Rust.
- Architecture list = `LLM_ARCH_NAMES` at llama.cpp `8fc9d4a` minus the spec's exclusions; `TESTED_ARCHITECTURES = ["qwen3", "qwen35"]`.
- Page size 50; search debounce 400 ms; next-page URLs must start with `https://huggingface.co/api/models`.
- UI uses `NovaColors`, `NovaType`, `NovaGlow`, `GlassIcons`; the app name is "NovaAgent".
- Kotlin unit tests: only keep existing ones compiling (AGENTS.md: unit tests later, when the owner asks). Test on the phone.
- Phone rules: one agent; tell the owner before and after; never tap Allow/Always/"Do it"; night 22:00–08:00 silent requests only.
- Claude writes the code for this feature (owner, 2026-12-23), not agy.
- The HF token is a secret: never log, print, commit or show it; only send it to `huggingface.co`.

## Review Focus
1. Search text with spaces, `&`, `#` or non-ASCII must be URL-encoded, not break the query → test `query_url_encodes_search_text`.
2. A page where every repo is filtered out but `Link` has a next page must still return `next_cursor`, so the list keeps loading instead of looking empty → test `empty_filtered_page_keeps_cursor`; UI auto-loads next page when the filtered result is short.
3. A `Link` header pointing off huggingface.co (or `http://`) must be ignored → test `rejects_foreign_next_link`.
4. Typing fast must not show stale results from an older query → `HfCatalogRepository.search` cancels the previous job and drops results whose query isn't the current one (phone check: type "qwen", then "gemma" quickly).
5. Tapping Load on a model while another reply is generating must wait for the switch (`useModel` evicts with SWITCH) and not crash; Load while memory is short shows the memory-gate error on the notice line (phone check).

---

### Task 1: Fixed llama.cpp architecture list, all GGUF files, tested flag

**Files:**
- Modify: `packages/source-hf/src/hf_catalog.rs`
- Modify: `packages/source-hf/tests/testdata/hf_catalog_sample.json` (add a `gemma3` repo with only `Q8_0` and `Q4_K_M` files, and a `bert` repo)
- Modify: `packages/source-hf/examples/list_catalog.rs` if it stops compiling

**Interfaces:**
- Produces: `pub const LLAMACPP_CHAT_ARCHITECTURES: &[&str]`, `pub const TESTED_ARCHITECTURES: &[&str]`; `HfCatalogEntry` gains `pub tested: bool`, `pub files: Vec<String>`; `pub fn quant_label(file_name: &str) -> Option<String>` (e.g. `"Q4_K_M"` from `model-Q4_K_M.gguf`, upper-cased, matches `(?i)(IQ\d_\w+|Q\d(_[0-9KMSL]+)*|BF16|F16|F32)`); `pub fn download_url(repo_id: &str, sha: &str, file_name: &str) -> String`.
- `SUPPORTED_ARCHITECTURES` is removed (only used in this file).

- [ ] **Step 1: Write failing tests** in the `tests` module:
  - `keeps_llamacpp_arch_without_q4_0`: the gemma3 repo is in the result with `tested == false`, `file_name` ending `Q4_K_M.gguf`, `files.len() == 2`, `features.quantization == Some("Q4_K_M")`.
  - `drops_non_chat_arch`: no entry has architecture `bert`.
  - `qwen_is_tested`: every `qwen3`/`qwen35` entry has `tested == true`.
  - `falls_back_to_first_file_without_q4`: a repo with only `x-Q8_0.gguf` → `file_name == "x-Q8_0.gguf"`, quantization `Some("Q8_0")`.
  - `quant_label_cases`: `quant_label("a-IQ4_XS.gguf") == Some("IQ4_XS")`, `quant_label("a.Q5_K_M.gguf") == Some("Q5_K_M")`, `quant_label("a-bf16.gguf") == Some("BF16")`, `quant_label("readme.gguf") == None`.
  - Update `skips_split_only_unsupported_arch_and_missing_q4_quants`: repos with no Q4 are now kept; rename it to `skips_split_only_and_unsupported_arch`.
- [ ] **Step 2:** `cargo test -p source-hf` → new tests fail.
- [ ] **Step 3: Implement.** Write the list as the spec says: regenerate from `~/bench-llamacpp/llama.cpp/src/llama-arch.cpp` (`awk '/LLM_ARCH_NAMES/,/^};/' … | grep -o '"[a-z0-9_.-]*"'`), drop the spec's exclusions, and paste the result as the const with a comment naming commit `8fc9d4a` and the exclusion groups. `choose_gguf_file` → `gguf_files(siblings) -> Vec<String>` (same skip rules) plus `default_file(&[String]) -> Option<&String>` (Q4_0 > Q4_K_M > Q4_K_S > first). Quantization comes from `quant_label(file_name)`.
- [ ] **Step 4:** `cargo test -p source-hf` passes; fmt + clippy clean.
- [ ] **Step 5: Commit** `source-hf: list every llama.cpp chat architecture and all GGUF files`.

### Task 2: HF search query and paging in `source-hf`

**Files:**
- Modify: `packages/source-hf/src/hf_catalog.rs`

**Interfaces:**
- Consumes: Task 1 `parse_catalog_json`.
- Produces:
```rust
pub enum HfSort { Trending, Downloads, Likes, Updated }          // trendingScore, downloads, likes, lastModified
pub enum HfTask { Any, TextGeneration, ImageTextToText }          // pipeline_tag
pub enum HfParamRange { Any, Under1B, B1To3, B3To7, Over7B }
pub struct HfSearchQuery { pub text: String, pub sort: HfSort, pub author: Option<String>, pub task: HfTask, pub params: HfParamRange }
pub struct HfSearchPage { pub entries: Vec<HfCatalogEntry>, pub next_cursor: Option<String> }
pub fn search_url(q: &HfSearchQuery) -> String
pub fn parse_next_link(link_header: Option<&str>) -> Option<String>
impl HfCatalogClient {
    pub fn search(&self, q: &HfSearchQuery, cursor: Option<&str>) -> Result<HfSearchPage, HfCatalogError>
}
```
`fetch_catalog()` becomes `search(&HfSearchQuery::default(), None).map(|p| p.entries)`; `CATALOG_URL` goes. `Default` = empty text, Trending, no author, Any, Any.

- [ ] **Step 1: Write failing tests:**
  - `default_query_url`: starts with `https://huggingface.co/api/models?filter=gguf`, contains `sort=trendingScore`, `direction=-1`, `limit=50`, every `expand[]` field the old `CATALOG_URL` had, and no `search=`.
  - `query_url_encodes_search_text`: text `"qwen 3 & co#"` → contains `search=qwen+3+%26+co%23` (or `%20` for space; assert with `url::form_urlencoded` decoding back to the text).
  - `query_url_author_and_task`: author `unsloth`, task TextGeneration → contains `author=unsloth` and `pipeline_tag=text-generation`.
  - `parses_next_link`: `<https://huggingface.co/api/models?cursor=abc&limit=50>; rel="next"` → that URL.
  - `rejects_foreign_next_link`: `<https://evil.example/api/models?x>; rel="next"` and an `http://huggingface.co/...` link → `None`.
  - `empty_filtered_page_keeps_cursor`: a helper `page_from(body, link)` over a JSON page of only `bert` repos with a next link → `entries.is_empty()` and `next_cursor.is_some()`.
  - `param_range_filters_by_gguf_total`: entries with `gguf.total` 0.5e9 and 2e9 under `B1To3` → only the 2e9 one (if the builder finds that HF's `num_parameters` query works, use that and assert the URL instead; the test then checks `num_parameters=min:1B,max:3B`).
- [ ] **Step 2:** `cargo test -p source-hf` → fail.
- [ ] **Step 3: Implement.** Build the query with `url::Url::query_pairs_mut` (`url` is already a dep). `search` GETs the cursor URL if given (checked by the same prefix rule), else `search_url(q)`; reads the `link` header before `.text()`; `page_from(body, link_header)` does parse + next link + param filter. Add `total: Option<u64>` to `RawGguf` for the param filter.
- [ ] **Step 4:** tests pass; fmt + clippy clean; `cargo run -p source-hf --example list_catalog` prints a list (network).
- [ ] **Step 5: Commit** `source-hf: HF search with sort, filters and cursor paging`.

### Task 3: FFI

**Files:**
- Modify: `packages/nova-ffi/src/net.rs`

**Interfaces:**
- Consumes: Task 2 types.
- Produces (UniFFI, Kotlin sees camelCase): `FfiHfSort`, `FfiHfTask`, `FfiHfParamRange` enums (same variants); `FfiHfSearchQuery { text, sort, author: Option<String>, task, params }`; `FfiHfSearchPage { entries: Vec<FfiHfCatalogEntry>, next_cursor: Option<String> }`; `FfiHfCatalogEntry` gains `tested: bool`, `files: Vec<String>`; `NetClient::hf_search(&self, query: FfiHfSearchQuery, cursor: Option<String>) -> Result<FfiHfSearchPage, FfiCatalogError>`; `NetClient::hf_download_url(repo_id, sha, file_name) -> String`; `NetClient::hf_quant_label(file_name) -> Option<String>` (so the quant rule lives only in Rust). `fetch_hf_catalog` stays.

- [ ] **Step 1:** Add the types and `From` impls; add `hf_search`.
- [ ] **Step 2:** `cargo test -p nova-ffi` and clippy pass.
- [ ] **Step 3: Commit** `nova-ffi: expose hf_search`.

### Task 4: Repository: query, pages, quant choice

**Files:**
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/core/HfCatalog.kt`
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/app/AppGraph.kt` (cache file name → `hf_catalog_v4.json`)
- Modify (compile only): `apps/android/app/src/test/java/com/prajanova/agent/core/HfCatalogTest.kt`

**Interfaces:**
- Consumes: Task 3 `NetClient.hfSearch`, `hfDownloadUrl`, `hfQuantLabel`.
- Produces:
  - `HfCatalogEntry` gains `tested: Boolean = false`, `files: List<String> = emptyList()`.
  - `data class HfQuery(val text: String = "", val sort: HfSort = HfSort.Trending, val author: String? = null, val task: HfTask = HfTask.Any, val params: HfParamRange = HfParamRange.Any)` with Kotlin enums mirroring Ffi ones; `val isDefault: Boolean`.
  - `HfCatalogState` gains `query: HfQuery = HfQuery()`, `nextCursor: String? = null`, `loadingMore: Boolean = false`.
  - `fun search(query: HfQuery)`: cancels the running search job, waits 400 ms, fetches page 1, replaces `entries`; results for a query that is no longer `state.query` are dropped. Only the default query's first page is written to the cache.
  - `fun loadMore()`: no-op if `nextCursor == null` or already loading; appends, skipping ids already present.
  - `fun chooseFile(id: String, fileName: String)`: sets `fileName`, `downloadUrl = net.hfDownloadUrl(id, sha, fileName)`, `quantization = net.hfQuantLabel(fileName)`, clears `sizeBytes`/`sha256` so `fetchFileInfo` reloads them.
  - `ensureLoaded()` and `refresh()` keep working for the default query.

- [ ] **Step 1:** Implement; fix `HfCatalogTest` to compile (new fields have defaults).
- [ ] **Step 2:** `./gradlew :app:testDebugUnitTest --tests '*HfCatalogTest*'` passes (cargo must be on PATH: `export PATH="$HOME/.cargo/bin:$PATH"`).
- [ ] **Step 3: Commit** `Android: HF catalog search query, paging and quant choice`.

### Task 5: Load button

**Files:**
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/core/PhoneBrainSettings.kt`
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/app/AppGraph.kt`
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/ui/models/MarketplaceScreen.kt`
- Modify (compile only): `apps/android/app/src/test/java/com/prajanova/agent/core/PhoneBrainSettingsTest.kt`

**Interfaces:**
- Produces: `PhoneBrainSettings(... warmUp: suspend () -> Unit ...)` constructor param (AppGraph passes `modelSlot::warmUp`); `val slot: StateFlow<SlotState>` (from `slotState`, `stateIn(scope, Eagerly, SlotState.Unloaded)`); `fun onLoad(id: String)` = `launchAction(id, asRowError = false) { if active != id: useModel(id); warmUp() }` (a thrown `LlmError` ends up in `notice` like other actions).
- `MarketplaceRowItem` gains `loadState: LoadState?` where `enum class LoadState { Load, Loading, Loaded }`, set only for chat rows with `row.row == ModelRow.Ready`: `Loaded` if `row.active && slot is Ready`, `Loading` if `row.active && slot is Loading`, else `Load`.

- [ ] **Step 1:** Implement. In `MarketplaceItemCard`, a downloaded chat card shows a `NovaPillButton` "Load" (Primary) / "Loading…" / "Loaded" (both disabled) next to the existing delete action; tap → `phoneBrain.onLoad(row.model.id)`. Not-downloaded cards keep Download only.
- [ ] **Step 2:** `./gradlew :app:compileDebugKotlin` and `:app:testDebugUnitTest --tests '*PhoneBrainSettingsTest*'` pass.
- [ ] **Step 3: Commit** `Marketplace: Load button switches and loads a downloaded model`.

### Task 5b: Hugging Face token in Settings, gated models

**Files:**
- Modify: `packages/source-hf/src/hf_catalog.rs` (`HfCatalogClient::search`, `fetch_file_info` take `token: Option<&str>`; send `Authorization: Bearer` only when the URL host is `huggingface.co`, reuse `models::hf_auth_headers`)
- Modify: `packages/nova-ffi/src/net.rs` (`hf_search(query, cursor, hf_token: Option<String>)`, `fetch_hf_file_info(..., hf_token: Option<String>)`)
- Create: `apps/android/app/src/main/java/com/prajanova/agent/ui/settings/HfTokenScreen.kt`
- Modify: `ui/settings/SettingsScreen.kt` (always-shown row "Hugging Face token", subtitle "Set"/"Not set"), the nav graph that opens settings screens
- Modify: `core/LlmModels.kt` (`hfToken(model)` = per-model token ?: global `hf_token`), `core/HfCatalog.kt` (pass the global token), `app/AppGraph.kt` (wire the secret store), `ui/models/MarketplaceScreen.kt`

**Interfaces:**
- Produces: `object HfToken { const val SECRET = "hf_token" }`; `class HfTokenStore(secretStore) { suspend fun get(): String?; suspend fun set(value: String?); val isSet: StateFlow<Boolean> }` in `core/HfToken.kt` (Create), exposed as `AppGraph.hfToken`.
- Rust tests: `search_sends_token_only_to_hf` (header map for an HF URL has `Authorization`, for a foreign URL it doesn't).

- [ ] **Step 1:** Rust: add the token parameter and the test; `cargo test -p source-hf -p nova-ffi`, fmt, clippy.
- [ ] **Step 2:** Android: `HfTokenStore`, `HfTokenScreen` (hidden field, Save, Remove, the spec's help line), Settings row. Saving trims spaces; empty = Remove.
- [ ] **Step 3:** Marketplace: stop skipping `needsSignIn` entries; badge "Gated"; button "Add HF token" (opens the token screen) when no token is set, else the normal download. A 401/403 download error shows "No access: accept the model's terms on huggingface.co".
- [ ] **Step 4:** `./gradlew :app:assembleDebug` succeeds.
- [ ] **Step 5: Commit** `Settings: Hugging Face token for gated models`.
- Phone check (Task 7): set a token, see "Set"; download a gated model whose terms the owner accepted (ask the owner which one; never type the token in an automated test: the owner types it).

### Task 6: Search bar, sort, filters, paging, badges, quant picker

**Files:**
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/ui/models/MarketplaceScreen.kt`

**Interfaces:**
- Consumes: Task 4 `HfCatalogRepository.search/loadMore/chooseFile`, `HfQuery`, `entry.tested`, `entry.files`; Task 5 card layout.

- [ ] **Step 1:** Download the design: `python3 scripts/stitch-dl.py` (all screens; find the marketplace/models screen in `designs/`, read it and `designs/design.md`). Follow it for the search bar, sort and filter drawer where it shows them; otherwise use the spec's sketch.
- [ ] **Step 2:** Implement:
  - Search field under the tabs (Models tab only), placeholder "Search Hugging Face models…", clear ✕; on change → `hfCatalog.search(query.copy(text = it))`.
  - "Sort: Trending ▾" row → menu of Trending / Most downloads / Most likes / Recently updated.
  - Filter drawer: new `FilterGroup`s Task (Any / Text / Image + text), Size (Any / <1B / 1–3B / 3–7B / 7B+), Author (chips unsloth, bartowski, ggml-org + free text), "Fits my phone" toggle (default on; hides HF rows with `tooBig`); existing Feature/Type/Status groups stay. Server-side ones call `search`, local ones filter as today.
  - When the query isn't default, hide curated and voice rows and show only HF results; chat rows the user has stay on top only when their name matches the text.
  - Paging: `LaunchedEffect` on `listState.layoutInfo` → when the last visible index ≥ items − 5, `hfCatalog.loadMore()`; footer row "Loading more…" while `loadingMore`; if the visible HF list is shorter than 10 and `nextCursor != null`, call `loadMore()` too (Review Focus 2).
  - Badge on HF cards: "Tested" (`NovaColors` accent) or "Untested" (muted).
  - Quant chip on HF cards with `files.size > 1` is tappable → small list of files with their quant labels; pick → `hfCatalog.chooseFile(id, file)`, then the existing lazy size fetch runs.
  - Error with entries on screen: one-line error + Retry under the list.
- [ ] **Step 3:** `./gradlew :app:assembleDebug` succeeds.
- [ ] **Step 4: Commit** `Marketplace: HF search bar, sort, filters, paging, badges and quant picker`.

### Task 7: Phone test

- [ ] **Step 1:** Tell the owner the phone test is starting. `adb install -r apps/android/app/build/outputs/apk/debug/app-debug.apk`; open NovaAgent → Models; check NovaAgent is in front before each tap.
- [ ] **Step 2:** Check: default list loads; type "gemma" → gemma results with "Untested"; type fast "qwen" then "gemma" → gemma results only; sort by Most likes changes order; Author unsloth; Size 1–3B; scroll to the bottom → more load; quant picker on a multi-file repo changes size line; download a small untested model (<1 GB), tap Load → "Loading…" then "Loaded"; tap Load on the default Qwen3.5-2B → it switches back; send "hi" in chat to confirm it answers. Airplane-mode: error + Retry. Silent requests only at night.
- [ ] **Step 3:** Screenshot each state; tell the owner the test is done and what failed, if anything.
