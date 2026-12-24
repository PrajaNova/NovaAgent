use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex};

pub use nova_ports::SlotHost;
use nova_ports::{GenOptions, LlmEngine, LoadOptions, ModelRuntime, RuntimeInfo, TokenSink};
use nova_types::{
    EvictReason, LlmError, LlmOptions, LlmRequest, MemoryRefusal, ModelMemorySpec, SlotState,
    Speech,
};

pub const DEFAULT_LOAD_FACTOR: f64 = 1.5;
pub const ESTIMATE_CONTEXT: i32 = 2_048;
pub const RESERVE_BYTES: i64 = 512 * 1024 * 1024;
pub const BYTES_PER_CONTEXT_TOKEN: i64 = 132_000;
pub const Q4_BYTES_PER_PARAM: f64 = 0.6;
pub const MAX_TOTAL_RAM_FRACTION: f64 = 0.5;
pub const RECOMMENDED_RAM_FRACTION: f64 = 0.25;
pub const BACKGROUND_UNLOAD_MS: u64 = 2 * 60 * 1_000;

/// System prompt of the transcript pass (LFM3-Omni model card).
pub const ASR_SYSTEM_PROMPT: &str = "Perform ASR in English.";
/// Longest transcript, in tokens.
pub const TRANSCRIPT_MAX_TOKENS: i32 = 128;
/// File name of a model's projector, next to the model file in its folder.
pub const PROJECTOR_FILE: &str = "mmproj.gguf";

/// The projector next to `model_path` (`mmproj.gguf` in the same folder), if there is one.
pub fn projector_for(model_path: &str) -> Option<String> {
    let p = std::path::Path::new(model_path)
        .parent()?
        .join(PROJECTOR_FILE);
    p.is_file().then(|| p.to_string_lossy().into_owned())
}

fn strip_think(text: &str) -> String {
    let mut out = text.to_string();
    while let Some(start) = out.find("<think>") {
        match out[start..].find("</think>") {
            Some(end) => out.replace_range(start..start + end + "</think>".len(), ""),
            None => out.truncate(start),
        }
    }
    out
}

#[derive(Default)]
struct TextSink(Mutex<String>);

impl TokenSink for TextSink {
    fn on_chunk(&self, chunk: String) {
        self.0
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .push_str(&chunk);
    }
}

/// Builds runtime [`LoadOptions`] from user-facing [`LlmOptions`].
pub fn load_options(opts: &LlmOptions) -> LoadOptions {
    LoadOptions {
        context_tokens: opts.context_tokens.max(1) as u32,
        cpu_only: opts.cpu_only,
        threads: 0,
        projector: None,
    }
}

/// Builds runtime [`GenOptions`] from an [`LlmRequest`].
pub fn gen_options(req: &LlmRequest) -> GenOptions {
    GenOptions {
        max_tokens: req.max_tokens.max(1) as u32,
        temperature: req.temperature as f32,
        top_k: 20,
        top_p: 0.8,
        stop: req.stop.clone(),
    }
}

/// Memory estimate in bytes for loading `model` with `file_bytes` and `context_tokens`.
pub fn memory_need(
    model: &ModelMemorySpec,
    file_bytes: i64,
    context_tokens: i32,
    vision: bool,
) -> i64 {
    let measured = if vision {
        model.measured_vision_peak_bytes
    } else {
        model.measured_peak_bytes
    };
    if let Some(peak) = measured {
        return peak;
    }
    let base = model
        .memory_bytes
        .unwrap_or((file_bytes as f64 * DEFAULT_LOAD_FACTOR) as i64);
    let extra_ctx = (context_tokens - ESTIMATE_CONTEXT).max(0) as i64;
    base + extra_ctx * BYTES_PER_CONTEXT_TOKEN
}

/// Formats the user-facing refusal message for `NotEnoughMemory`.
pub fn not_enough_memory_message(model_name: &str, need_bytes: i64, free_bytes: i64) -> String {
    let need_gb = need_bytes as f64 / 1_000_000_000.0;
    let free_gb = free_bytes as f64 / 1_000_000_000.0;
    format!(
        "Not enough free memory for {model_name} (needs about {need_gb:.1} GB, {free_gb:.1} GB free)"
    )
}

/// Returns `Some(MemoryRefusal)` when `avail_bytes` is below `need + reserve_bytes`.
pub fn memory_check(
    model: &ModelMemorySpec,
    file_bytes: i64,
    context_tokens: i32,
    vision: bool,
    avail_bytes: i64,
    reserve_bytes: i64,
) -> Option<MemoryRefusal> {
    let wanted = memory_need(model, file_bytes, context_tokens, vision) + reserve_bytes;
    if avail_bytes >= wanted {
        None
    } else {
        Some(MemoryRefusal {
            model_name: model.name.clone(),
            need_bytes: wanted,
            free_bytes: avail_bytes,
            message: not_enough_memory_message(&model.name, wanted, avail_bytes),
        })
    }
}

/// True when the device has less marketed RAM than the model's stated minimum.
pub fn below_min_ram(model: &ModelMemorySpec, total_bytes: i64) -> bool {
    let Some(min_gb) = model.min_total_ram_gb else {
        return false;
    };
    (total_bytes as f64 / 1_000_000_000.0).ceil() < min_gb as f64
}

/// Pre-download warning: below minimum RAM, or estimated need exceeds half of total RAM.
pub fn likely_too_big(model: &ModelMemorySpec, size_bytes: i64, total_bytes: i64) -> bool {
    below_min_ram(model, total_bytes)
        || (memory_need(model, size_bytes, ESTIMATE_CONTEXT, false) as f64)
            > (total_bytes as f64 * MAX_TOTAL_RAM_FRACTION)
}

/// Largest parameter count a phone with `total_ram_bytes` can be expected to run with a Q4-class
/// quant at [`ESTIMATE_CONTEXT`], using the same RAM budget as [`likely_too_big`] minus [`RESERVE_BYTES`].
pub fn max_parameters_for_ram(total_ram_bytes: i64) -> i64 {
    if total_ram_bytes <= 0 {
        return 0;
    }
    let usable = total_ram_bytes as f64 * MAX_TOTAL_RAM_FRACTION - RESERVE_BYTES as f64;
    if usable <= 0.0 {
        return 0;
    }
    (usable / (Q4_BYTES_PER_PARAM * DEFAULT_LOAD_FACTOR)).floor() as i64
}

/// Upper bound on parameter count for delta-net (Qwen3.5-family) models running on the CPU.
///
/// Measured on the S22 Ultra CPU: Qwen3.5-2B Q4_0 decodes at ~16-19.5 tok/s (~69 tok/s prefill),
/// while a Qwen3.5-4B Q4_K_M model took 73 s to first token and decoded at 4.8 tok/s. Scaling CPU
/// bandwidth roughly with parameter count, Q4_0 models up to 4.8B stay usable (~7-10 tok/s decode)
/// and keep 2B-4B-class Q4_0 models (including multimodal/embedding weights) in on a 12 GB phone,
/// while rejecting 5B+ CPU-only delta-net models.
/// ponytail: fixed CPU ceiling; replace with per-device benchmark or runtime speed telemetry.
pub const DELTA_NET_CPU_MAX_PARAMS: i64 = 4_800_000_000;

/// Largest parameter count for a delta-net model when it must run on the CPU.
pub fn max_delta_net_parameters_for_ram(total_ram_bytes: i64) -> i64 {
    max_parameters_for_ram(total_ram_bytes).min(DELTA_NET_CPU_MAX_PARAMS)
}

/// Effective bits per parameter for quants eligible for recommendation.
fn recommended_quant_bits(quant: &str) -> Option<f64> {
    match quant {
        "Q4_0" => Some(4.5),
        "Q4_K_M" => Some(4.85),
        "IQ4_NL" => Some(4.5),
        "IQ4_XS" => Some(4.25),
        "Q5_K_M" => Some(5.7),
        _ => None,
    }
}

/// Memory budget for Marketplace recommendations: one quarter of total device RAM.
pub fn recommended_memory_budget(total_ram_bytes: i64) -> i64 {
    if total_ram_bytes <= 0 {
        return 0;
    }
    (total_ram_bytes as f64 * RECOMMENDED_RAM_FRACTION).floor() as i64
}

fn fits_recommended_budget(params: i64, bits: f64, budget: i64) -> bool {
    if params <= 0 || budget <= 0 {
        return false;
    }
    let estimated_file_bytes = (params as f64 * (bits / 8.0)).ceil() as i64;
    let spec = ModelMemorySpec {
        name: String::new(),
        memory_bytes: None,
        measured_peak_bytes: None,
        measured_vision_peak_bytes: None,
        min_total_ram_gb: None,
    };
    memory_need(&spec, estimated_file_bytes, ESTIMATE_CONTEXT, false) <= budget
}

/// Largest parameter count whose Q4_0 file (4.5 bits/weight) fits [`recommended_memory_budget`]
/// through [`memory_need`] at [`ESTIMATE_CONTEXT`].
pub fn max_recommended_parameters_for_ram(total_ram_bytes: i64) -> i64 {
    let budget = recommended_memory_budget(total_ram_bytes);
    if budget <= 0 {
        return 0;
    }
    let Some(bits) = recommended_quant_bits("Q4_0") else {
        return 0;
    };
    let bytes_per_param = (bits / 8.0) * DEFAULT_LOAD_FACTOR;
    let mut p = (budget as f64 / bytes_per_param).floor() as i64;
    while p > 0 && !fits_recommended_budget(p, bits, budget) {
        p -= 1;
    }
    while p < i64::MAX && fits_recommended_budget(p + 1, bits, budget) {
        p += 1;
    }
    p
}

/// Picks the recommended GGUF file for a device, or `None` if the model is not recommended.
///
/// Rules:
/// - `total_ram_bytes > 0`, `parameter_count` known (`> 0`) and `<= max_recommended_parameters_for_ram(total_ram_bytes)`.
/// - `architecture` known and non-empty.
/// - Delta-net architectures when `delta_net_cpu_only` is true (Android CPU path):
///   `parameter_count <= max_recommended_parameters_for_ram(total_ram_bytes).min(DELTA_NET_CPU_MAX_PARAMS)` and a `Q4_0` file must exist.
/// - Other architectures (or delta-net off CPU): pick `Q4_0`, else `Q4_K_M`, else `IQ4_NL`,
///   else `IQ4_XS`, else `Q5_K_M`.
/// - Estimated file size (`parameter_count * bits / 8`) through [`memory_need`] at [`ESTIMATE_CONTEXT`]
///   must be `<= recommended_memory_budget(total_ram_bytes)`.
pub fn recommend_model(
    total_ram_bytes: i64,
    delta_net_cpu_only: bool,
    architecture: Option<&str>,
    parameter_count: Option<i64>,
    file_names: &[String],
) -> Option<String> {
    let budget = recommended_memory_budget(total_ram_bytes);
    if budget <= 0 {
        return None;
    }
    let arch = architecture.map(str::trim).filter(|a| !a.is_empty())?;
    let reported = parameter_count.filter(|&n| n > 0).map(|n| n as u64);
    let name_max = file_names
        .iter()
        .filter_map(|f| nova_types::parse_name_parameter_count(f))
        .max();
    let effective_u64 = match (reported, name_max) {
        (Some(r), Some(n)) => r.max(n),
        (Some(r), None) => r,
        (None, Some(n)) => n,
        (None, None) => return None,
    };
    let params = i64::try_from(effective_u64).ok()?;
    let max_params = max_recommended_parameters_for_ram(total_ram_bytes);
    if params > max_params {
        return None;
    }

    let arch_lower = arch.to_ascii_lowercase();
    let is_delta_net_cpu = delta_net_cpu_only && nova_types::uses_delta_net(&arch_lower);
    if is_delta_net_cpu && params > max_params.min(DELTA_NET_CPU_MAX_PARAMS) {
        return None;
    }

    let preferred: &[&str] = if is_delta_net_cpu {
        &["Q4_0"]
    } else {
        &["Q4_0", "Q4_K_M", "IQ4_NL", "IQ4_XS", "Q5_K_M"]
    };

    let (quant, picked) = preferred.iter().find_map(|&q| {
        file_names
            .iter()
            .find(|f| nova_types::quant_label(f).as_deref() == Some(q))
            .map(|f| (q, f))
    })?;

    let bits = recommended_quant_bits(quant)?;
    if !fits_recommended_budget(params, bits, budget) {
        return None;
    }

    Some(picked.clone())
}

struct GenerationEntry {
    evicted: Option<EvictReason>,
    cancel: Option<Arc<AtomicBool>>,
}

struct Transition {
    result: Mutex<Option<Result<(), LlmError>>>,
    cv: Condvar,
}

impl Transition {
    fn new() -> Arc<Self> {
        Arc::new(Self {
            result: Mutex::new(None),
            cv: Condvar::new(),
        })
    }

    fn complete(&self, res: Result<(), LlmError>) {
        let mut guard = self.result.lock().unwrap_or_else(|e| e.into_inner());
        *guard = Some(res);
        self.cv.notify_all();
    }

    fn notify_waiters(&self) {
        self.cv.notify_all();
    }
}

struct SlotInner {
    foreground: bool,
    bubble_on: bool,
    evicting: u32,
    switching: u32,
    active: u32,
    next_gen_id: u64,
    generations: HashMap<u64, GenerationEntry>,
    transition: Option<Arc<Transition>>,
    timer_token: u64,
    reload_requested: bool,
    load_opts: LoadOptions,
    loaded_file: Option<String>,
    /// The loaded model has a projector (images, audio, speech).
    loaded_vision: bool,
    /// Load the projector even for text turns (the model is the voice engine). Off: text-only load.
    media_wanted: bool,
    /// What the current (or last) load asked for: with the projector or text-only.
    load_media: bool,
    /// `media_wanted` changed since the load; applied at the next lease with no generation running.
    media_change_pending: bool,
    /// The loaded model's folder has a projector; without one, media never changes how it loads.
    loaded_has_projector: bool,
    first_reply_pending: bool,
    state: SlotState,
}

enum LeaseStep {
    Acquired,
    RunLoad(Arc<Transition>),
    RunUnload(Arc<Transition>),
    WaitTransition(Arc<Transition>),
}

/// Manages the lifecycle, leases, eviction, and idle unloading of the active model.
pub struct ModelSlot {
    runtime: Arc<dyn ModelRuntime>,
    host: Arc<dyn SlotHost>,
    background_unload_ms: u64,
    inner: Mutex<SlotInner>,
    cv: Condvar,
}

impl ModelSlot {
    pub fn new(
        runtime: Arc<dyn ModelRuntime>,
        host: Arc<dyn SlotHost>,
        foreground: bool,
        background_unload_ms: u64,
    ) -> Arc<Self> {
        Arc::new(Self {
            runtime,
            host,
            background_unload_ms,
            inner: Mutex::new(SlotInner {
                foreground,
                bubble_on: false,
                evicting: 0,
                switching: 0,
                active: 0,
                next_gen_id: 1,
                generations: HashMap::new(),
                transition: None,
                timer_token: 0,
                reload_requested: false,
                load_opts: load_options(&LlmOptions::default()),
                loaded_file: None,
                loaded_vision: false,
                media_wanted: true,
                load_media: true,
                media_change_pending: false,
                loaded_has_projector: false,
                first_reply_pending: false,
                state: SlotState::Unloaded,
            }),
            cv: Condvar::new(),
        })
    }

    pub fn set_load_options(&self, opts: LoadOptions) {
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        inner.load_opts = opts;
    }

    /// Whether text turns load the projector too. `false` (the voice pack is the voice engine) loads the
    /// model text-only to save memory; a turn with an image or audio still loads the projector. A change
    /// applies at the next lease, never mid-turn.
    pub fn set_media_wanted(&self, wanted: bool) {
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        if inner.media_wanted != wanted {
            inner.media_wanted = wanted;
            inner.media_change_pending = true;
        }
    }

    pub fn info(&self) -> Option<RuntimeInfo> {
        self.runtime.info()
    }

    /// Memory estimate for `model`, including any live KV cache bytes reported by the runtime.
    pub fn memory_need(
        &self,
        model: &ModelMemorySpec,
        file_bytes: i64,
        context_tokens: i32,
        vision: bool,
    ) -> i64 {
        let base = memory_need(model, file_bytes, context_tokens, vision);
        let kv = self.runtime.info().map(|i| i.kv_bytes as i64).unwrap_or(0);
        base + kv
    }

    pub fn state(&self) -> SlotState {
        self.inner
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .state
            .clone()
    }

    pub fn is_ready(&self) -> bool {
        matches!(self.state(), SlotState::Ready { .. })
    }

    pub fn request_reload(&self) {
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        inner.reload_requested = true;
    }

    pub fn on_foreground(&self) {
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        inner.foreground = true;
        inner.timer_token = inner.timer_token.wrapping_add(1);
        drop(inner);
        self.host.cancel_unload();
    }

    pub fn on_background(&self) {
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        inner.foreground = false;
        let sched = self.prepare_schedule_unload_locked(&mut inner);
        drop(inner);
        self.apply_unload_schedule(sched);
    }

    /// Keeps the model loaded while the floating voice bubble is on (feature 42, faster turns).
    pub fn set_bubble_on(&self, on: bool) {
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        inner.bubble_on = on;
        let sched = if on {
            inner.timer_token = inner.timer_token.wrapping_add(1);
            None
        } else {
            self.prepare_schedule_unload_locked(&mut inner)
        };
        drop(inner);
        if on {
            self.host.cancel_unload();
        } else {
            self.apply_unload_schedule(sched);
        }
    }

    pub fn available(&self) -> bool {
        self.runtime.is_loaded() || !matches!(self.host.model_file(), Ok(None))
    }

    pub fn await_switch(&self) {
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        while inner.switching > 0 {
            self.host.set_parked(true);
            inner = self.cv.wait(inner).unwrap_or_else(|e| e.into_inner());
            self.host.set_parked(false);
        }
    }

    pub fn warm_up(&self) -> Result<(), LlmError> {
        self.lease(None, None, false)?;
        self.release();
        Ok(())
    }

    pub fn cancel_by_token(&self, cancel: &Arc<AtomicBool>) {
        cancel.store(true, Ordering::Release);
        let (ids, transition) = {
            let inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            let ids: Vec<u64> = inner
                .generations
                .iter()
                .filter_map(|(&id, entry)| {
                    entry
                        .cancel
                        .as_ref()
                        .filter(|c| Arc::ptr_eq(c, cancel))
                        .map(|_| id)
                })
                .collect();
            (ids, inner.transition.clone())
        };
        if let Some(t) = transition {
            t.notify_waiters();
        }
        for id in ids {
            self.runtime.cancel(id);
        }
    }

    pub fn generate(
        &self,
        req: LlmRequest,
        sink: Arc<dyn TokenSink>,
        cancel: Option<Arc<AtomicBool>>,
    ) -> Result<(), LlmError> {
        let mut retried = false;
        let gen_id = self.register_generation(cancel.clone());

        struct GenGuard<'a> {
            slot: &'a ModelSlot,
            gen_id: u64,
        }
        impl Drop for GenGuard<'_> {
            fn drop(&mut self) {
                self.slot.unregister_generation(self.gen_id);
            }
        }
        let _guard = GenGuard { slot: self, gen_id };

        loop {
            if let Some(ref c) = cancel {
                if c.load(Ordering::Acquire) {
                    return Err(cancelled_error());
                }
            }
            let needs_media = !req.images.is_empty() || !req.audio.is_empty();
            self.lease(Some(gen_id), cancel.as_deref(), needs_media)?;

            let emitted = Arc::new(AtomicBool::new(false));
            let tracking_sink = Arc::new(TrackingSink {
                inner: Arc::clone(&sink),
                emitted: Arc::clone(&emitted),
            });
            let opts = gen_options(&req);
            let gen_res = self.runtime.generate(gen_id, &req, opts, tracking_sink);
            self.release();

            let did_emit = emitted.load(Ordering::Acquire);
            match gen_res {
                Ok(()) => {
                    let first = {
                        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
                        if inner.first_reply_pending {
                            inner.first_reply_pending = false;
                            inner.loaded_file.clone().map(|f| (f, inner.loaded_vision))
                        } else {
                            None
                        }
                    };
                    if let Some((file, vision)) = first {
                        self.host.after_first_reply(file, vision);
                    }
                    return Ok(());
                }
                Err(err) => {
                    if let Some(reason) = self.generation_evicted(gen_id) {
                        return Err(evicted_error(reason));
                    }
                    if let Some(ref c) = cancel {
                        if c.load(Ordering::Acquire) {
                            return Err(cancelled_error());
                        }
                    }
                    match err {
                        LlmError::GenerationFailed {
                            evicted_switch,
                            evicted_delete,
                            message,
                        } => {
                            if evicted_switch || evicted_delete || did_emit || retried {
                                return Err(LlmError::GenerationFailed {
                                    evicted_switch,
                                    evicted_delete,
                                    message,
                                });
                            }
                            self.request_reload();
                            retried = true;
                        }
                        other => return Err(other),
                    }
                }
            }
        }
    }

    /// `true` when the loaded model has a projector (images, audio in, speech out).
    pub fn has_media(&self) -> bool {
        self.runtime.has_media()
    }

    /// Writes down what is said in the WAV at `wav_path` (English), with the loaded model's projector.
    pub fn transcribe(&self, wav_path: &str) -> Result<String, LlmError> {
        let req = LlmRequest {
            system: Some(ASR_SYSTEM_PROMPT.to_string()),
            history: Vec::new(),
            user: String::new(),
            max_tokens: TRANSCRIPT_MAX_TOKENS,
            stop: Vec::new(),
            temperature: 0.0,
            tools: Vec::new(),
            callable_tools: Vec::new(),
            call_only_callable: false,
            require_callable_tool: false,
            keep_prompt: false,
            user_tool: None,
            images: Vec::new(),
            audio: vec![wav_path.to_string()],
            thinking_tokens: 0,
        };
        let sink = Arc::new(TextSink::default());
        self.generate(req, Arc::clone(&sink) as Arc<dyn TokenSink>, None)?;
        let text = sink.0.lock().unwrap_or_else(|e| e.into_inner()).clone();
        Ok(strip_think(&text).trim().to_string())
    }

    /// Speaks `text` in `voice` ("female" or "male") with the loaded model's projector.
    pub fn speak(&self, text: &str, voice: &str) -> Result<Speech, LlmError> {
        self.lease(None, None, true)?;
        let res = self.runtime.speak(text, voice);
        self.release();
        res
    }

    pub fn evict_begin(&self, reason: EvictReason) {
        let (running, switching_now, cancel_timer) = {
            let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            inner.evicting += 1;
            if reason == EvictReason::Switch {
                inner.switching += 1;
            }
            inner.timer_token = inner.timer_token.wrapping_add(1);
            let mut running = Vec::with_capacity(inner.generations.len());
            for (&id, entry) in inner.generations.iter_mut() {
                entry.evicted = Some(reason);
                running.push(id);
            }
            if let Some(ref t) = inner.transition {
                t.notify_waiters();
            }
            (running, inner.switching, true)
        };
        if cancel_timer {
            self.host.cancel_unload();
        }
        if reason == EvictReason::Switch {
            self.host.on_switching_changed(switching_now);
        }
        for id in running {
            self.runtime.cancel(id);
        }

        // Wait until all active leases have released.
        {
            let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            while inner.active > 0 {
                self.host.set_parked(true);
                inner = self.cv.wait(inner).unwrap_or_else(|e| e.into_inner());
                self.host.set_parked(false);
            }
        }

        // Drain any in-flight transition, and unload if still loaded.
        loop {
            let action = {
                let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
                if let Some(t) = inner.transition.clone() {
                    Some(LeaseStep::WaitTransition(t))
                } else if self.runtime.is_loaded() {
                    let t = Transition::new();
                    inner.transition = Some(Arc::clone(&t));
                    Some(LeaseStep::RunUnload(t))
                } else {
                    None
                }
            };
            match action {
                Some(LeaseStep::WaitTransition(t)) => {
                    let _ = self.wait_transition(&t, None, None);
                }
                Some(LeaseStep::RunUnload(t)) => {
                    self.run_unload(&t);
                }
                _ => break,
            }
        }
    }

    pub fn evict_end(&self, reason: EvictReason) {
        let (switching_now, set_unloaded) = {
            let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            inner.evicting = inner.evicting.saturating_sub(1);
            if reason == EvictReason::Switch {
                inner.switching = inner.switching.saturating_sub(1);
            }
            let set_unloaded =
                inner.evicting == 0 && !self.runtime.is_loaded() && inner.transition.is_none();
            if set_unloaded {
                inner.state = SlotState::Unloaded;
            }
            self.cv.notify_all();
            (inner.switching, set_unloaded)
        };
        if reason == EvictReason::Switch {
            self.host.on_switching_changed(switching_now);
        }
        if set_unloaded {
            self.host.on_state_changed(SlotState::Unloaded);
        }
    }

    pub fn evict<T>(&self, reason: EvictReason, block: impl FnOnce() -> T) -> T {
        self.evict_begin(reason);
        struct EvictGuard<'a> {
            slot: &'a ModelSlot,
            reason: EvictReason,
        }
        impl Drop for EvictGuard<'_> {
            fn drop(&mut self) {
                self.slot.evict_end(self.reason);
            }
        }
        let _guard = EvictGuard { slot: self, reason };
        block()
    }

    pub fn on_unload_timer(&self, token: u64) {
        let t = {
            let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            if token != inner.timer_token {
                return;
            }
            if inner.foreground
                || inner.bubble_on
                || inner.active > 0
                || inner.transition.is_some()
                || !self.runtime.is_loaded()
            {
                return;
            }
            let t = Transition::new();
            inner.transition = Some(Arc::clone(&t));
            t
        };
        self.run_unload(&t);
    }

    fn register_generation(&self, cancel: Option<Arc<AtomicBool>>) -> u64 {
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let id = inner.next_gen_id;
        inner.next_gen_id = inner.next_gen_id.wrapping_add(1);
        inner.generations.insert(
            id,
            GenerationEntry {
                evicted: None,
                cancel,
            },
        );
        id
    }

    fn unregister_generation(&self, gen_id: u64) {
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        inner.generations.remove(&gen_id);
    }

    fn generation_evicted(&self, gen_id: u64) -> Option<EvictReason> {
        let inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        inner.generations.get(&gen_id).and_then(|g| g.evicted)
    }

    fn lease(
        &self,
        gen_id: Option<u64>,
        cancel: Option<&AtomicBool>,
        needs_media: bool,
    ) -> Result<(), LlmError> {
        loop {
            let step = {
                let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
                // A media request on a text-only load waits for running generations, then reloads.
                while needs_media
                    && inner.loaded_has_projector
                    && !inner.load_media
                    && inner.active > 0
                    && inner.transition.is_none()
                    && inner.evicting == 0
                    && self.runtime.is_loaded()
                {
                    inner = self.cv.wait(inner).unwrap_or_else(|e| e.into_inner());
                }
                if let Some(id) = gen_id {
                    if let Some(reason) = inner.generations.get(&id).and_then(|g| g.evicted) {
                        return Err(evicted_error(reason));
                    }
                }
                if let Some(c) = cancel {
                    if c.load(Ordering::Acquire) {
                        return Err(cancelled_error());
                    }
                }
                if inner.evicting > 0 {
                    if inner.switching < inner.evicting {
                        return Err(LlmError::NotDownloaded);
                    }
                    return Err(evicted_error(EvictReason::Switch));
                }
                inner.timer_token = inner.timer_token.wrapping_add(1);
                let want_media = inner.media_wanted || needs_media;
                let media_mismatch = inner.loaded_has_projector
                    && inner.load_media != want_media
                    && (needs_media || inner.media_change_pending);
                if let Some(t) = inner.transition.clone() {
                    LeaseStep::WaitTransition(t)
                } else if self.runtime.is_loaded()
                    && (inner.reload_requested || media_mismatch)
                    && inner.active == 0
                {
                    inner.reload_requested = false;
                    let t = Transition::new();
                    inner.transition = Some(Arc::clone(&t));
                    LeaseStep::RunUnload(t)
                } else if self.runtime.is_loaded() {
                    inner.active += 1;
                    LeaseStep::Acquired
                } else {
                    inner.reload_requested = false;
                    inner.load_media = want_media;
                    inner.media_change_pending = false;
                    let t = Transition::new();
                    inner.transition = Some(Arc::clone(&t));
                    LeaseStep::RunLoad(t)
                }
            };
            self.host.cancel_unload();

            match step {
                LeaseStep::Acquired => return Ok(()),
                LeaseStep::RunLoad(t) => {
                    self.run_load(&t)?;
                }
                LeaseStep::RunUnload(t) => {
                    self.run_unload(&t);
                }
                LeaseStep::WaitTransition(t) => {
                    self.wait_transition(&t, gen_id, cancel)?;
                }
            }
        }
    }

    fn wait_transition(
        &self,
        t: &Transition,
        gen_id: Option<u64>,
        cancel: Option<&AtomicBool>,
    ) -> Result<(), LlmError> {
        let mut guard = t.result.lock().unwrap_or_else(|e| e.into_inner());
        loop {
            if let Some(id) = gen_id {
                if let Some(reason) = self.generation_evicted(id) {
                    return Err(evicted_error(reason));
                }
            }
            if let Some(c) = cancel {
                if c.load(Ordering::Acquire) {
                    return Err(cancelled_error());
                }
            }
            if let Some(res) = guard.as_ref() {
                return res.clone();
            }
            self.host.set_parked(true);
            guard = t.cv.wait(guard).unwrap_or_else(|e| e.into_inner());
            self.host.set_parked(false);
        }
    }

    fn release(&self) {
        let sched = {
            let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            inner.active = inner.active.saturating_sub(1);
            if inner.active == 0 {
                self.cv.notify_all();
            }
            self.prepare_schedule_unload_locked(&mut inner)
        };
        self.apply_unload_schedule(sched);
    }

    fn run_load(&self, t: &Transition) -> Result<(), LlmError> {
        self.set_state(SlotState::Loading);
        let (opts, with_media) = {
            let inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            (inner.load_opts.clone(), inner.load_media)
        };
        let res = (|| -> Result<(), LlmError> {
            let file = self.host.model_file()?.ok_or(LlmError::NotDownloaded)?;
            let mut opts = opts;
            let has_projector = projector_for(&file).is_some();
            opts.projector = if with_media {
                projector_for(&file)
            } else {
                None
            };
            let vision = opts.projector.is_some();
            self.host.gate(file.clone(), vision)?;
            self.runtime.load(&file, opts)?;
            {
                let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
                inner.loaded_file = Some(file.clone());
                inner.loaded_vision = vision;
                inner.loaded_has_projector = has_projector;
                inner.first_reply_pending = true;
            }
            self.host.on_loaded(file, vision);
            Ok(())
        })();

        let final_state = match &res {
            Ok(()) => SlotState::Ready {
                backend: self
                    .runtime
                    .info()
                    .map(|i| i.backend)
                    .unwrap_or_else(|| "unknown".into()),
            },
            Err(err) => SlotState::Failed { error: err.clone() },
        };

        let sched = {
            let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            if inner
                .transition
                .as_ref()
                .is_some_and(|cur| std::ptr::eq(Arc::as_ptr(cur), t as *const Transition))
            {
                inner.transition = None;
            }
            inner.state = final_state.clone();
            self.prepare_schedule_unload_locked(&mut inner)
        };
        self.host.on_state_changed(final_state);
        t.complete(res.clone());
        self.apply_unload_schedule(sched);
        res
    }

    fn run_unload(&self, t: &Transition) {
        {
            let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            inner.loaded_file = None;
            inner.first_reply_pending = false;
        }
        self.runtime.unload();
        let sched = {
            let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            if let Some(ref cur) = inner.transition {
                if std::ptr::eq(Arc::as_ptr(cur), t as *const Transition) {
                    inner.transition = None;
                }
            }
            inner.state = SlotState::Unloaded;
            self.prepare_schedule_unload_locked(&mut inner)
        };
        self.host.on_state_changed(SlotState::Unloaded);
        t.complete(Ok(()));
        self.apply_unload_schedule(sched);
    }

    fn set_state(&self, state: SlotState) {
        {
            let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            inner.state = state.clone();
        }
        self.host.on_state_changed(state);
    }

    fn prepare_schedule_unload_locked(&self, inner: &mut SlotInner) -> Option<(u64, u64)> {
        if inner.foreground
            || inner.bubble_on
            || inner.active > 0
            || inner.transition.is_some()
            || !self.runtime.is_loaded()
        {
            return None;
        }
        inner.timer_token = inner.timer_token.wrapping_add(1);
        Some((self.background_unload_ms, inner.timer_token))
    }

    fn apply_unload_schedule(&self, sched: Option<(u64, u64)>) {
        if let Some((delay_ms, token)) = sched {
            self.host.cancel_unload();
            self.host.schedule_unload(delay_ms, token);
        }
    }
}

/// Adapts `Arc<ModelSlot>` + a turn's cancel flag to `nova_brain::turn::LlmEngine`.
pub struct SlotLlmEngine {
    slot: Arc<ModelSlot>,
    cancel: Arc<AtomicBool>,
    load_opts: Option<LoadOptions>,
}

impl SlotLlmEngine {
    pub fn new(slot: Arc<ModelSlot>, cancel: Arc<AtomicBool>) -> Self {
        Self {
            slot,
            cancel,
            load_opts: None,
        }
    }

    pub fn with_load_options(mut self, opts: LoadOptions) -> Self {
        self.load_opts = Some(opts);
        self
    }
}

impl LlmEngine for SlotLlmEngine {
    fn await_switch(&self) {
        self.slot.await_switch();
    }

    fn is_available(&self) -> bool {
        self.slot.available()
    }

    fn is_ready(&self) -> bool {
        self.slot.is_ready()
    }

    fn request_reload(&self) {
        self.slot.request_reload();
    }

    fn generate(&self, req: LlmRequest, sink: Arc<dyn TokenSink>) -> Result<(), LlmError> {
        if let Some(ref opts) = self.load_opts {
            self.slot.set_load_options(opts.clone());
        }
        self.slot
            .generate(req, sink, Some(Arc::clone(&self.cancel)))
    }

    fn cancel(&self) {
        self.slot.cancel_by_token(&self.cancel);
    }
}

struct TrackingSink {
    inner: Arc<dyn TokenSink>,
    emitted: Arc<AtomicBool>,
}

impl TokenSink for TrackingSink {
    fn on_chunk(&self, chunk: String) {
        self.emitted.store(true, Ordering::Release);
        self.inner.on_chunk(chunk);
    }

    fn on_stats(&self, stats: nova_types::GenStats) {
        self.inner.on_stats(stats);
    }
}

fn evicted_error(reason: EvictReason) -> LlmError {
    LlmError::GenerationFailed {
        evicted_switch: reason == EvictReason::Switch,
        evicted_delete: reason == EvictReason::Delete,
        message: if reason == EvictReason::Switch {
            "The phone brain was switched".into()
        } else {
            "The phone brain was removed".into()
        },
    }
}

fn cancelled_error() -> LlmError {
    LlmError::GenerationFailed {
        evicted_switch: false,
        evicted_delete: false,
        message: "Cancelled".into(),
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn qwen35_4b_is_not_too_big_on_a_12gb_phone() {
        // Galaxy S22 Ultra: MemTotal 11,473,784 kB; built-in model, measured 3.5 GB peak.
        let spec = ModelMemorySpec {
            name: "Qwen3.5 4B".into(),
            memory_bytes: Some(3_900_000_000),
            measured_peak_bytes: None,
            measured_vision_peak_bytes: None,
            min_total_ram_gb: Some(8),
        };
        assert!(!likely_too_big(&spec, 2_583_221_408, 11_473_784 * 1024));
    }

    #[test]
    fn max_parameters_for_ram_scales_with_device_memory() {
        let s22_ultra = max_parameters_for_ram(11_473_784 * 1024);
        assert!(
            (4_000_000_000..=6_000_000_000).contains(&s22_ultra),
            "12 GB S22 Ultra got {s22_ultra}"
        );
        let gb12 = max_parameters_for_ram(12_000_000_000);
        assert!(
            (4_000_000_000..=6_100_000_000).contains(&gb12),
            "12 GB got {gb12}"
        );
        let gb8 = max_parameters_for_ram(7_400_000_000);
        assert!(gb8 > 0 && gb8 < s22_ultra, "8 GB got {gb8}");
        let gb4 = max_parameters_for_ram(3_600_000_000);
        assert!(gb4 > 0 && gb4 < gb8, "4 GB got {gb4}");
        assert_eq!(max_parameters_for_ram(0), 0);
        assert_eq!(max_parameters_for_ram(-1), 0);
        assert_eq!(max_parameters_for_ram(1_000_000_000), 0);
    }

    #[test]
    fn recommended_budget_and_max_params_scale_with_ram() {
        let s22_ram = 11_473_784 * 1024;
        let s22_budget = recommended_memory_budget(s22_ram);
        assert_eq!(s22_budget, 2_937_288_704); // ~2.94 GB (1/4 of 11.75 GB)

        let s22_max = max_recommended_parameters_for_ram(s22_ram);
        assert!(
            (3_400_000_000..=3_500_000_000).contains(&s22_max),
            "S22 max recommended params got {s22_max}"
        );
        // Boundary consistency: a Q4_0 pick at s22_max passes, s22_max + 1 fails.
        let q4_0 = vec!["m-Q4_0.gguf".to_string()];
        assert!(recommend_model(s22_ram, true, Some("llama"), Some(s22_max), &q4_0).is_some());
        assert!(recommend_model(s22_ram, true, Some("llama"), Some(s22_max + 1), &q4_0).is_none());

        let gb8_ram = 8_000_000_000;
        let gb16_ram = 16_000_000_000;
        assert_eq!(recommended_memory_budget(gb8_ram), 2_000_000_000);
        assert_eq!(recommended_memory_budget(gb16_ram), 4_000_000_000);
        let gb8_max = max_recommended_parameters_for_ram(gb8_ram);
        let gb16_max = max_recommended_parameters_for_ram(gb16_ram);
        assert!(gb8_max > 0 && gb8_max < s22_max, "8 GB got {gb8_max}");
        assert!(gb16_max > s22_max, "16 GB got {gb16_max}");
        assert!(gb16_max > 4_200_000_000, "16 GB got {gb16_max}");

        assert_eq!(recommended_memory_budget(0), 0);
        assert_eq!(recommended_memory_budget(-1), 0);
        assert_eq!(max_recommended_parameters_for_ram(0), 0);
        assert_eq!(max_recommended_parameters_for_ram(-1), 0);
    }

    #[test]
    fn recommend_model_enforces_arch_quant_cpu_cap_and_memory() {
        let s22_ram = 11_473_784 * 1024;
        let gb8_ram = 8_000_000_000;
        let gb16_ram = 16_000_000_000;
        let gb24_ram = 24_000_000_000;
        let files = |names: &[&str]| names.iter().map(|s| s.to_string()).collect::<Vec<_>>();

        // Qwen3.5-2B (~1.9B-2.3B) with Q4_0 -> Q4_0 pick on S22 Ultra.
        assert_eq!(
            recommend_model(
                s22_ram,
                true,
                Some("qwen35"),
                Some(2_200_000_000),
                &files(&["Qwen3.5-2B-Q4_K_M.gguf", "Qwen3.5-2B-Q4_0.gguf"]),
            )
            .as_deref(),
            Some("Qwen3.5-2B-Q4_0.gguf")
        );

        // Qwen3.5-4B (~4.2B) with Q4_0 -> NOT recommended on S22 Ultra (exceeds RAM/4 = 2.94 GB).
        assert_eq!(
            recommend_model(
                s22_ram,
                true,
                Some("qwen35"),
                Some(4_200_000_000),
                &files(&["Qwen3.5-4B-Q4_0.gguf", "Qwen3.5-4B-Q4_K_M.gguf"]),
            ),
            None
        );

        // Qwen3.5-4B Q4_0 IS recommended on a 16 GB phone (budget 4 GB).
        assert_eq!(
            recommend_model(
                gb16_ram,
                true,
                Some("qwen35"),
                Some(4_200_000_000),
                &files(&["Qwen3.5-4B-Q4_0.gguf", "Qwen3.5-4B-Q4_K_M.gguf"]),
            )
            .as_deref(),
            Some("Qwen3.5-4B-Q4_0.gguf")
        );

        // Qwen3.5-2B with only Q4_K_M -> not recommended on Android (CPU path).
        assert_eq!(
            recommend_model(
                s22_ram,
                true,
                Some("qwen35"),
                Some(2_200_000_000),
                &files(&["Qwen3.5-2B-Q4_K_M.gguf"]),
            ),
            None
        );

        // Off Android (delta_net_cpu_only = false), Qwen3.5 Q4_K_M is eligible if it fits RAM/4.
        assert_eq!(
            recommend_model(
                s22_ram,
                false,
                Some("qwen35"),
                Some(2_200_000_000),
                &files(&["Qwen3.5-2B-Q4_K_M.gguf"]),
            )
            .as_deref(),
            Some("Qwen3.5-2B-Q4_K_M.gguf")
        );
        assert_eq!(
            recommend_model(
                gb16_ram,
                false,
                Some("qwen35"),
                Some(4_200_000_000),
                &files(&["DeepSeek-V4-Pro-Qwen3.5-4B-Q4_K_M.gguf"]),
            )
            .as_deref(),
            Some("DeepSeek-V4-Pro-Qwen3.5-4B-Q4_K_M.gguf")
        );

        // Qwen3.5 5B with Q4_0 exceeds DELTA_NET_CPU_MAX_PARAMS (4.8B) on Android even on 24 GB RAM.
        assert_eq!(
            recommend_model(
                gb24_ram,
                true,
                Some("qwen35"),
                Some(5_000_000_000),
                &files(&["Qwen3.5-5B-Q4_0.gguf"]),
            ),
            None
        );
        assert_eq!(
            recommend_model(
                gb24_ram,
                false,
                Some("qwen35"),
                Some(5_000_000_000),
                &files(&["Qwen3.5-5B-Q4_0.gguf"]),
            )
            .as_deref(),
            Some("Qwen3.5-5B-Q4_0.gguf")
        );

        // Llama 3B (3.2B) Q4_K_M: 3.2e9 * (4.85/8) * 1.5 = 2.91 GB <= 2.94 GB S22 budget.
        assert_eq!(
            recommend_model(
                s22_ram,
                true,
                Some("llama"),
                Some(3_200_000_000),
                &files(&["Llama-3.2-3B-Q4_K_M.gguf", "Llama-3.2-3B-Q8_0.gguf"]),
            )
            .as_deref(),
            Some("Llama-3.2-3B-Q4_K_M.gguf")
        );
        // Same Llama 3B Q4_K_M exceeds 8 GB budget (2.0 GB).
        assert_eq!(
            recommend_model(
                gb8_ram,
                true,
                Some("llama"),
                Some(3_200_000_000),
                &files(&["Llama-3.2-3B-Q4_K_M.gguf"]),
            ),
            None
        );
        // Smaller models on S22 Ultra.
        assert_eq!(
            recommend_model(
                s22_ram,
                true,
                Some("qwen2"),
                Some(1_500_000_000),
                &files(&["Qwen2.5-1.5B-Q4_K_M.gguf"]),
            )
            .as_deref(),
            Some("Qwen2.5-1.5B-Q4_K_M.gguf")
        );
        assert_eq!(
            recommend_model(
                s22_ram,
                true,
                Some("llama"),
                Some(135_000_000),
                &files(&["SmolLM2-135M-Q4_0.gguf"]),
            )
            .as_deref(),
            Some("SmolLM2-135M-Q4_0.gguf")
        );

        // Non-delta-net preference order: Q4_0 > Q4_K_M > IQ4_NL > IQ4_XS > Q5_K_M.
        assert_eq!(
            recommend_model(
                s22_ram,
                true,
                Some("llama"),
                Some(2_000_000_000),
                &files(&["m-Q5_K_M.gguf", "m-IQ4_XS.gguf", "m-IQ4_NL.gguf"]),
            )
            .as_deref(),
            Some("m-IQ4_NL.gguf")
        );
        assert_eq!(
            recommend_model(
                s22_ram,
                true,
                Some("llama"),
                Some(2_000_000_000),
                &files(&["m-Q5_K_M.gguf", "m-IQ4_XS.gguf"]),
            )
            .as_deref(),
            Some("m-IQ4_XS.gguf")
        );
        assert_eq!(
            recommend_model(
                s22_ram,
                true,
                Some("llama"),
                Some(2_000_000_000),
                &files(&["m-Q5_K_M.gguf", "m-Q8_0.gguf"]),
            )
            .as_deref(),
            Some("m-Q5_K_M.gguf")
        );
        assert_eq!(
            recommend_model(
                s22_ram,
                true,
                Some("llama"),
                Some(2_000_000_000),
                &files(&["m-Q8_0.gguf", "m-F16.gguf"]),
            ),
            None
        );

        // 0 or negative RAM -> none.
        assert_eq!(
            recommend_model(
                0,
                true,
                Some("llama"),
                Some(135_000_000),
                &files(&["m-Q4_0.gguf"]),
            ),
            None
        );
        assert_eq!(
            recommend_model(
                -1,
                true,
                Some("llama"),
                Some(135_000_000),
                &files(&["m-Q4_0.gguf"]),
            ),
            None
        );

        // 30B -> not recommended, even if Hub gguf.total is understated.
        assert_eq!(
            recommend_model(
                s22_ram,
                true,
                Some("llama"),
                Some(30_000_000_000),
                &files(&["Big-30B-Q4_0.gguf"]),
            ),
            None
        );
        assert_eq!(
            recommend_model(
                s22_ram,
                true,
                Some("muse-glimmer"),
                Some(100_000_000),
                &files(&["Muse-Glimmer-1.5-30B-abliterated-Q4_K_M.gguf"]),
            ),
            None
        );
        assert_eq!(
            recommend_model(
                s22_ram,
                true,
                Some("qwen35"),
                Some(26_817_024),
                &files(&["Qwen4-35B-A3B-Uncensored-Q4_0.gguf"]),
            ),
            None
        );
        // Missing gguf.total falls back to size from file name.
        assert_eq!(
            recommend_model(
                s22_ram,
                true,
                Some("llama"),
                None,
                &files(&["Muse-Glimmer-1.5-30B-abliterated-Q4_K_M.gguf"]),
            ),
            None
        );

        // Missing arch or missing param count -> not recommended.
        assert_eq!(
            recommend_model(
                s22_ram,
                true,
                None,
                Some(2_000_000_000),
                &files(&["m-Q4_0.gguf"]),
            ),
            None
        );
        assert_eq!(
            recommend_model(
                s22_ram,
                true,
                Some(""),
                Some(2_000_000_000),
                &files(&["m-Q4_0.gguf"]),
            ),
            None
        );
        assert_eq!(
            recommend_model(s22_ram, true, Some("llama"), None, &files(&["m-Q4_0.gguf"])),
            None
        );

        // 3.48B Q5_K_M fits max_recommended_parameters_for_ram (3.481B) but fails the quant-specific memory budget.
        assert_eq!(
            recommend_model(
                s22_ram,
                true,
                Some("llama"),
                Some(3_480_000_000),
                &files(&["m-Q5_K_M.gguf"]),
            ),
            None
        );
    }

    use super::*;
    use runtime_fake::{FakeCall, FakeRuntime};
    use std::sync::atomic::AtomicUsize;

    struct FakeHost {
        file: Mutex<Option<String>>,
        gate_error: Mutex<Option<LlmError>>,
        scheduled: Mutex<Option<(u64, u64)>>,
        states: Mutex<Vec<SlotState>>,
        first_replies: AtomicUsize,
        order: Mutex<Vec<String>>,
    }

    impl FakeHost {
        fn new(file: Option<&str>) -> Arc<Self> {
            Arc::new(Self {
                file: Mutex::new(file.map(str::to_string)),
                gate_error: Mutex::new(None),
                scheduled: Mutex::new(None),
                states: Mutex::new(Vec::new()),
                first_replies: AtomicUsize::new(0),
                order: Mutex::new(Vec::new()),
            })
        }
    }

    impl SlotHost for FakeHost {
        fn model_file(&self) -> Result<Option<String>, LlmError> {
            Ok(self.file.lock().unwrap().clone())
        }
        fn gate(&self, path: String, vision: bool) -> Result<(), LlmError> {
            self.order
                .lock()
                .unwrap()
                .push(format!("gate:{path}:{vision}"));
            if let Some(err) = self.gate_error.lock().unwrap().clone() {
                return Err(err);
            }
            Ok(())
        }
        fn on_loaded(&self, _path: String, _vision: bool) {}
        fn after_first_reply(&self, _path: String, _vision: bool) {
            self.first_replies.fetch_add(1, Ordering::AcqRel);
        }
        fn on_state_changed(&self, state: SlotState) {
            self.states.lock().unwrap().push(state);
        }
        fn on_switching_changed(&self, _switching: u32) {}
        fn schedule_unload(&self, delay_ms: u64, token: u64) {
            *self.scheduled.lock().unwrap() = Some((delay_ms, token));
        }
        fn cancel_unload(&self) {
            *self.scheduled.lock().unwrap() = None;
        }
    }

    use crate::turn::CollectSink;

    fn req(images: Vec<&str>) -> LlmRequest {
        LlmRequest {
            system: None,
            history: Vec::new(),
            user: "hi".into(),
            max_tokens: 32,
            stop: Vec::new(),
            temperature: 0.7,
            tools: Vec::new(),
            callable_tools: Vec::new(),
            call_only_callable: false,
            require_callable_tool: false,
            keep_prompt: false,
            user_tool: None,
            images: images.into_iter().map(str::to_string).collect(),
            audio: Vec::new(),
            thinking_tokens: 0,
        }
    }

    #[test]
    fn memory_gate_prefers_measured_then_pinned_then_file_size() {
        let m = ModelMemorySpec {
            name: "Gemma".into(),
            memory_bytes: None,
            measured_peak_bytes: None,
            measured_vision_peak_bytes: None,
            min_total_ram_gb: Some(8),
        };
        assert_eq!(memory_need(&m, 1_000, ESTIMATE_CONTEXT, false), 1_500);
        let pinned = ModelMemorySpec {
            memory_bytes: Some(3_000_000_000),
            ..m.clone()
        };
        assert_eq!(
            memory_need(&pinned, 1_000, ESTIMATE_CONTEXT, false),
            3_000_000_000
        );
        let measured = ModelMemorySpec {
            measured_peak_bytes: Some(2_000_000_000),
            ..pinned.clone()
        };
        assert_eq!(memory_need(&measured, 1_000, 8_192, false), 2_000_000_000);
        assert_eq!(
            memory_need(&measured, 1_000, ESTIMATE_CONTEXT, true),
            3_000_000_000
        );
        assert!(below_min_ram(&m, 5_400_000_000));
        assert!(!below_min_ram(&m, 7_400_000_000));
    }

    #[test]
    fn gate_runs_before_load() {
        let runtime = Arc::new(FakeRuntime::new());
        runtime.set_panic_on_load(true);
        let host = FakeHost::new(Some("/m.gguf"));
        *host.gate_error.lock().unwrap() = Some(LlmError::OutOfMemory);
        let slot = ModelSlot::new(
            Arc::clone(&runtime) as Arc<dyn ModelRuntime>,
            Arc::clone(&host) as Arc<dyn SlotHost>,
            true,
            BACKGROUND_UNLOAD_MS,
        );
        let err = slot.warm_up().unwrap_err();
        assert_eq!(err, LlmError::OutOfMemory);
        assert_eq!(runtime.load_count(), 0);
        assert!(matches!(
            slot.state(),
            SlotState::Failed {
                error: LlmError::OutOfMemory
            }
        ));
    }

    #[test]
    fn slot_calls_runtime_unload_on_evict() {
        let runtime = Arc::new(FakeRuntime::new());
        runtime.set_default_reply(Some("Hi".into()));
        let host = FakeHost::new(Some("/m.gguf"));
        let slot = ModelSlot::new(
            Arc::clone(&runtime) as Arc<dyn ModelRuntime>,
            Arc::clone(&host) as Arc<dyn SlotHost>,
            true,
            BACKGROUND_UNLOAD_MS,
        );
        slot.warm_up().unwrap();
        assert!(runtime.is_loaded());
        slot.evict(EvictReason::Switch, || {
            assert!(!runtime.is_loaded());
        });
        assert_eq!(runtime.unload_count(), 1);
        assert!(runtime
            .calls()
            .iter()
            .any(|c| matches!(c, FakeCall::Unload)));
        assert_eq!(slot.state(), SlotState::Unloaded);
    }

    #[test]
    fn info_feeds_the_memory_estimate() {
        let runtime = Arc::new(FakeRuntime::new());
        let model = ModelMemorySpec {
            name: "Qwen3.5".into(),
            memory_bytes: Some(3_000_000_000),
            measured_peak_bytes: None,
            measured_vision_peak_bytes: None,
            min_total_ram_gb: Some(8),
        };
        let host = FakeHost::new(Some("/m.gguf"));
        let slot = ModelSlot::new(
            Arc::clone(&runtime) as Arc<dyn ModelRuntime>,
            Arc::clone(&host) as Arc<dyn SlotHost>,
            true,
            BACKGROUND_UNLOAD_MS,
        );
        let before = slot.memory_need(&model, 2_500_000_000, ESTIMATE_CONTEXT, false);
        runtime.set_info(Some(RuntimeInfo {
            backend: "GPU".into(),
            model_bytes: 2_500_000_000,
            kv_bytes: 400_000_000,
            max_context: 8_192,
        }));
        let after = slot.memory_need(&model, 2_500_000_000, ESTIMATE_CONTEXT, false);
        assert_eq!(after, before + 400_000_000);
    }

    #[test]
    fn concurrent_lease_while_loading_shares_one_load() {
        let runtime = Arc::new(FakeRuntime::new());
        let gate = Arc::new((Mutex::new(false), Condvar::new()));
        runtime.set_load_gate(Some(Arc::clone(&gate)));
        runtime.set_default_reply(Some("Hi".into()));
        let host = FakeHost::new(Some("/m.gguf"));
        let slot = ModelSlot::new(
            Arc::clone(&runtime) as Arc<dyn ModelRuntime>,
            Arc::clone(&host) as Arc<dyn SlotHost>,
            true,
            BACKGROUND_UNLOAD_MS,
        );

        let s1 = Arc::clone(&slot);
        let t1 = std::thread::spawn(move || {
            let sink = Arc::new(CollectSink::default());
            s1.generate(req(vec![]), sink, None)
        });
        while runtime.load_count() == 0 {
            std::thread::yield_now();
        }
        assert_eq!(slot.state(), SlotState::Loading);

        let s2 = Arc::clone(&slot);
        let t2 = std::thread::spawn(move || {
            let sink = Arc::new(CollectSink::default());
            s2.generate(req(vec![]), sink, None)
        });
        std::thread::sleep(std::time::Duration::from_millis(20));

        *gate.0.lock().unwrap() = true;
        gate.1.notify_all();
        t1.join().unwrap().unwrap();
        t2.join().unwrap().unwrap();
        assert_eq!(runtime.load_count(), 1);
        assert_eq!(host.first_replies.load(Ordering::Acquire), 1);
    }

    #[test]
    fn evict_during_generation_cancels_and_unloads() {
        let runtime = Arc::new(FakeRuntime::new());
        let gate = Arc::new((Mutex::new(false), Condvar::new()));
        runtime.set_gen_gate(Some(Arc::clone(&gate)));
        let host = FakeHost::new(Some("/m.gguf"));
        let slot = ModelSlot::new(
            Arc::clone(&runtime) as Arc<dyn ModelRuntime>,
            Arc::clone(&host) as Arc<dyn SlotHost>,
            true,
            BACKGROUND_UNLOAD_MS,
        );

        let s1 = Arc::clone(&slot);
        let t1 = std::thread::spawn(move || {
            let sink = Arc::new(CollectSink::default());
            s1.generate(req(vec![]), sink, None)
        });
        while !runtime.is_loaded() {
            std::thread::yield_now();
        }
        std::thread::sleep(std::time::Duration::from_millis(20));

        slot.evict(EvictReason::Delete, || {
            assert!(!runtime.is_loaded());
        });
        let err = t1.join().unwrap().unwrap_err();
        assert!(matches!(
            err,
            LlmError::GenerationFailed {
                evicted_delete: true,
                ..
            }
        ));
        assert_eq!(slot.state(), SlotState::Unloaded);
    }

    #[test]
    fn idle_unload_fires_only_with_matching_token() {
        let runtime = Arc::new(FakeRuntime::new());
        runtime.set_default_reply(Some("Hi".into()));
        let host = FakeHost::new(Some("/m.gguf"));
        let slot = ModelSlot::new(
            Arc::clone(&runtime) as Arc<dyn ModelRuntime>,
            Arc::clone(&host) as Arc<dyn SlotHost>,
            false,
            BACKGROUND_UNLOAD_MS,
        );
        let sink = Arc::new(CollectSink::default());
        slot.generate(req(vec![]), sink, None).unwrap();
        let (_, token) = host.scheduled.lock().unwrap().unwrap();
        slot.on_unload_timer(token + 1);
        assert!(runtime.is_loaded());
        slot.on_unload_timer(token);
        assert!(!runtime.is_loaded());
        assert_eq!(slot.state(), SlotState::Unloaded);
    }

    #[test]
    fn wedged_generation_reloads_and_retries_once() {
        let runtime = Arc::new(FakeRuntime::new());
        runtime.push_error(LlmError::GenerationFailed {
            evicted_switch: false,
            evicted_delete: false,
            message: "wedged".into(),
        });
        runtime.push_reply("Hi");
        let host = FakeHost::new(Some("/m.gguf"));
        let slot = ModelSlot::new(
            Arc::clone(&runtime) as Arc<dyn ModelRuntime>,
            Arc::clone(&host) as Arc<dyn SlotHost>,
            true,
            BACKGROUND_UNLOAD_MS,
        );
        let sink = Arc::new(CollectSink::default());
        slot.generate(req(vec![]), sink.clone(), None).unwrap();
        assert_eq!(sink.contents(), "Hi");
        assert_eq!(runtime.unload_count(), 1);
        assert_eq!(runtime.load_count(), 2);
    }

    #[test]
    fn memory_refusal_sets_failed_state_without_loading() {
        let runtime = Arc::new(FakeRuntime::new());
        let host = FakeHost::new(Some("/m.gguf"));
        *host.gate_error.lock().unwrap() = Some(LlmError::NotEnoughMemory {
            message: Some("too big".into()),
        });
        let slot = ModelSlot::new(
            Arc::clone(&runtime) as Arc<dyn ModelRuntime>,
            Arc::clone(&host) as Arc<dyn SlotHost>,
            true,
            BACKGROUND_UNLOAD_MS,
        );
        let err = slot.warm_up().unwrap_err();
        assert!(matches!(err, LlmError::NotEnoughMemory { .. }));
        assert_eq!(runtime.load_count(), 0);
        assert!(matches!(slot.state(), SlotState::Failed { .. }));
    }

    mod tempdir {
        use std::path::{Path, PathBuf};
        use std::sync::atomic::{AtomicUsize, Ordering};

        static NEXT: AtomicUsize = AtomicUsize::new(0);

        /// A fresh directory under the system temp dir, removed on drop.
        pub(super) struct Dir(PathBuf);

        impl Dir {
            pub(super) fn new() -> Self {
                let n = NEXT.fetch_add(1, Ordering::SeqCst);
                let p = std::env::temp_dir().join(format!("nova-brain-{}-{n}", std::process::id()));
                std::fs::create_dir_all(&p).unwrap();
                Self(p)
            }

            pub(super) fn path(&self) -> &Path {
                &self.0
            }
        }

        impl Drop for Dir {
            fn drop(&mut self) {
                let _ = std::fs::remove_dir_all(&self.0);
            }
        }
    }

    fn slot_with(runtime: &Arc<FakeRuntime>, file: &str) -> Arc<ModelSlot> {
        let host = FakeHost::new(Some(file));
        ModelSlot::new(
            Arc::clone(runtime) as Arc<dyn ModelRuntime>,
            host as Arc<dyn SlotHost>,
            true,
            BACKGROUND_UNLOAD_MS,
        )
    }

    fn model_dir(with_projector: bool) -> (tempdir::Dir, String) {
        let dir = tempdir::Dir::new();
        let model = dir.path().join("model.gguf");
        std::fs::write(&model, b"gguf").unwrap();
        if with_projector {
            std::fs::write(dir.path().join("mmproj.gguf"), b"gguf").unwrap();
        }
        let path = model.to_string_lossy().into_owned();
        (dir, path)
    }

    #[test]
    fn images_refused_without_projector() {
        let (_dir, file) = model_dir(false);
        let runtime = Arc::new(FakeRuntime::new());
        let slot = slot_with(&runtime, &file);
        let sink = Arc::new(CollectSink::default());
        let err = slot.generate(req(vec!["/a.jpg"]), sink, None).unwrap_err();
        assert_eq!(err, LlmError::NoVision);
        assert!(!slot.has_media());
    }

    #[test]
    fn images_pass_with_projector() {
        let (_dir, file) = model_dir(true);
        let runtime = Arc::new(FakeRuntime::new());
        runtime.push_reply("a cat");
        let slot = slot_with(&runtime, &file);
        let sink = Arc::new(CollectSink::default());
        slot.generate(req(vec!["/a.jpg"]), sink, None).unwrap();
        assert!(slot.has_media());
        assert!(runtime.calls().iter().any(|c| matches!(
            c,
            FakeCall::Load { opts, .. } if opts.projector.as_deref().is_some_and(|p| p.ends_with("mmproj.gguf"))
        )));
    }

    #[test]
    fn transcribe_uses_asr_prompt() {
        let (_dir, file) = model_dir(true);
        let runtime = Arc::new(FakeRuntime::new());
        runtime.push_reply("<think></think> Set a timer for 10 minutes. ");
        let slot = slot_with(&runtime, &file);
        let text = slot.transcribe("x.wav").unwrap();
        assert_eq!(text, "Set a timer for 10 minutes.");
        let r = runtime
            .calls()
            .into_iter()
            .find_map(|c| match c {
                FakeCall::Generate { req, .. } => Some(req),
                _ => None,
            })
            .unwrap();
        assert_eq!(r.system.as_deref(), Some("Perform ASR in English."));
        assert_eq!(r.audio, vec!["x.wav".to_string()]);
        assert!(r.tools.is_empty());
        assert_eq!(r.max_tokens, 128);
        assert_eq!(r.thinking_tokens, 0);
    }

    #[test]
    fn speak_goes_to_runtime() {
        let (_dir, file) = model_dir(true);
        let runtime = Arc::new(FakeRuntime::new());
        let slot = slot_with(&runtime, &file);
        let speech = slot.speak("Done.", "male").unwrap();
        assert_eq!(speech.sample_rate, 24000);
        assert!(runtime.calls().iter().any(|c| matches!(
            c,
            FakeCall::Speak { text, voice } if text == "Done." && voice == "male"
        )));
    }

    fn loads(runtime: &FakeRuntime) -> Vec<Option<String>> {
        runtime
            .calls()
            .into_iter()
            .filter_map(|c| match c {
                FakeCall::Load { opts, .. } => Some(opts.projector),
                _ => None,
            })
            .collect()
    }

    #[test]
    fn pack_route_loads_text_only() {
        let (_dir, file) = model_dir(true);
        let runtime = Arc::new(FakeRuntime::new());
        runtime.push_reply("hi");
        let slot = slot_with(&runtime, &file);
        slot.set_media_wanted(false);
        slot.generate(req(vec![]), Arc::new(CollectSink::default()), None)
            .unwrap();
        assert_eq!(loads(&runtime), vec![None]);
        assert!(!slot.has_media());
    }

    #[test]
    fn image_on_text_only_load_reloads_with_projector() {
        let (_dir, file) = model_dir(true);
        let runtime = Arc::new(FakeRuntime::new());
        runtime.push_reply("hi");
        runtime.push_reply("a cat");
        runtime.push_reply("ok");
        let slot = slot_with(&runtime, &file);
        slot.set_media_wanted(false);
        slot.generate(req(vec![]), Arc::new(CollectSink::default()), None)
            .unwrap();
        slot.generate(req(vec!["/a.jpg"]), Arc::new(CollectSink::default()), None)
            .unwrap();
        assert!(slot.has_media());
        // A later text turn keeps the projector: no reload per turn.
        slot.generate(req(vec![]), Arc::new(CollectSink::default()), None)
            .unwrap();
        let l = loads(&runtime);
        assert_eq!(l.len(), 2);
        assert_eq!(l[0], None);
        assert!(l[1].as_deref().is_some_and(|p| p.ends_with("mmproj.gguf")));
    }

    #[test]
    fn media_wanted_change_applies_at_next_lease() {
        let (_dir, file) = model_dir(true);
        let runtime = Arc::new(FakeRuntime::new());
        runtime.push_reply("one");
        runtime.push_reply("two");
        runtime.push_reply("three");
        let slot = slot_with(&runtime, &file);
        slot.generate(req(vec![]), Arc::new(CollectSink::default()), None)
            .unwrap();
        assert!(slot.has_media());
        slot.set_media_wanted(false);
        assert_eq!(loads(&runtime).len(), 1, "no reload until the next lease");
        slot.generate(req(vec![]), Arc::new(CollectSink::default()), None)
            .unwrap();
        assert!(!slot.has_media());
        // Setting the same value again reloads nothing.
        slot.set_media_wanted(false);
        slot.generate(req(vec![]), Arc::new(CollectSink::default()), None)
            .unwrap();
        let l = loads(&runtime);
        assert_eq!(l.len(), 2);
        assert!(l[0].is_some());
        assert_eq!(l[1], None);
    }

    #[test]
    fn model_without_projector_never_reloads_for_media() {
        let (_dir, file) = model_dir(false);
        let runtime = Arc::new(FakeRuntime::new());
        runtime.push_reply("hi");
        runtime.push_reply("ok");
        let slot = slot_with(&runtime, &file);
        slot.set_media_wanted(false);
        slot.generate(req(vec![]), Arc::new(CollectSink::default()), None)
            .unwrap();
        let err = slot
            .generate(req(vec!["/a.jpg"]), Arc::new(CollectSink::default()), None)
            .unwrap_err();
        assert_eq!(err, LlmError::NoVision);
        slot.set_media_wanted(true);
        slot.generate(req(vec![]), Arc::new(CollectSink::default()), None)
            .unwrap();
        assert_eq!(
            loads(&runtime).len(),
            1,
            "the same text model is never reloaded"
        );
    }

    #[test]
    fn projector_found_next_to_model() {
        let (_dir, file) = model_dir(true);
        assert!(projector_for(&file).unwrap().ends_with("mmproj.gguf"));
        let (_dir2, plain) = model_dir(false);
        assert_eq!(projector_for(&plain), None);
    }

    #[test]
    fn slot_passes_request_to_runtime() {
        let runtime = Arc::new(FakeRuntime::new());
        runtime.push_reply("ok");
        let host = FakeHost::new(Some("/m.gguf"));
        let slot = ModelSlot::new(
            Arc::clone(&runtime) as Arc<dyn ModelRuntime>,
            Arc::clone(&host) as Arc<dyn SlotHost>,
            true,
            BACKGROUND_UNLOAD_MS,
        );
        let sink = Arc::new(CollectSink::default());
        slot.generate(req(vec![]), sink, None).unwrap();

        assert!(runtime.calls().iter().any(|c| matches!(
            c,
            FakeCall::Generate { req, .. } if req.user == "hi"
        )));
    }

    #[test]
    fn no_unload_while_bubble_on() {
        let runtime = Arc::new(FakeRuntime::new());
        runtime.set_default_reply(Some("Hi".into()));
        let host = FakeHost::new(Some("/m.gguf"));
        let slot = ModelSlot::new(
            Arc::clone(&runtime) as Arc<dyn ModelRuntime>,
            Arc::clone(&host) as Arc<dyn SlotHost>,
            true,
            BACKGROUND_UNLOAD_MS,
        );
        slot.generate(req(vec![]), Arc::new(CollectSink::default()), None)
            .unwrap();
        assert!(runtime.is_loaded());

        slot.set_bubble_on(true);
        slot.on_background();
        assert!(
            host.scheduled.lock().unwrap().is_none(),
            "unload timer must not start while bubble is on"
        );
        assert!(runtime.is_loaded());
    }

    #[test]
    fn unload_after_bubble_closed() {
        let runtime = Arc::new(FakeRuntime::new());
        runtime.set_default_reply(Some("Hi".into()));
        let host = FakeHost::new(Some("/m.gguf"));
        let slot = ModelSlot::new(
            Arc::clone(&runtime) as Arc<dyn ModelRuntime>,
            Arc::clone(&host) as Arc<dyn SlotHost>,
            true,
            BACKGROUND_UNLOAD_MS,
        );
        slot.generate(req(vec![]), Arc::new(CollectSink::default()), None)
            .unwrap();
        slot.set_bubble_on(true);
        slot.on_background();
        assert!(host.scheduled.lock().unwrap().is_none());

        slot.set_bubble_on(false);
        let (delay, token) = host
            .scheduled
            .lock()
            .unwrap()
            .expect("unload timer must start after bubble closes in background");
        assert_eq!(delay, BACKGROUND_UNLOAD_MS);
        slot.on_unload_timer(token);
        assert!(!runtime.is_loaded());
        assert_eq!(slot.state(), SlotState::Unloaded);
    }
}

#[cfg(test)]
mod cpu_only_tests {
    use super::*;

    #[test]
    fn cpu_setting_reaches_the_loader() {
        let gpu = load_options(&LlmOptions::default());
        assert!(!gpu.cpu_only);
        let cpu = load_options(&LlmOptions {
            cpu_only: true,
            ..LlmOptions::default()
        });
        assert!(cpu.cpu_only);
    }
}
