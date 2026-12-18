use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex};

use nova_types::{EvictReason, LlmError, LlmRequest, MemoryRefusal, ModelMemorySpec, SlotState};

use crate::turn::{LlmEngine, TokenSink};

pub const DEFAULT_LOAD_FACTOR: f64 = 1.5;
pub const ESTIMATE_CONTEXT: i32 = 2_048;
pub const RESERVE_BYTES: i64 = 512 * 1024 * 1024;
pub const BYTES_PER_CONTEXT_TOKEN: i64 = 132_000;
pub const BACKGROUND_UNLOAD_MS: u64 = 2 * 60 * 1_000;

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
            > (total_bytes as f64 * 0.5)
}

/// Host engine operations (implemented by `LiteRtLlm` on Android).
pub trait ModelEngine: Send + Sync {
    fn is_loaded(&self) -> bool;
    fn backend(&self) -> String;
    fn needs_reload(&self) -> bool;
    fn load(&self, path: String, vision: bool) -> Result<(), LlmError>;
    fn generate(
        &self,
        gen_id: u64,
        req: LlmRequest,
        sink: Arc<dyn TokenSink>,
    ) -> Result<(), LlmError>;
    fn cancel_generation(&self, gen_id: u64);
    fn unload(&self);
    fn await_closed(&self);
}

/// Host callbacks for file lookup, memory gate, lifecycle hooks, and timer scheduling.
pub trait SlotHost: Send + Sync {
    fn model_file(&self) -> Result<Option<String>, LlmError>;
    fn gate(&self, path: String, vision: bool) -> Result<(), LlmError>;
    fn on_loaded(&self, path: String, vision: bool);
    fn after_first_reply(&self, path: String, vision: bool);
    fn on_state_changed(&self, state: SlotState);
    fn on_switching_changed(&self, switching: u32);
    fn schedule_unload(&self, delay_ms: u64, token: u64);
    fn cancel_unload(&self);
    fn set_parked(&self, _parked: bool) {}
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
    evicting: u32,
    switching: u32,
    active: u32,
    next_gen_id: u64,
    generations: HashMap<u64, GenerationEntry>,
    transition: Option<Arc<Transition>>,
    timer_token: u64,
    reload_requested: bool,
    loaded_file: Option<String>,
    loaded_vision: bool,
    first_reply_pending: bool,
    state: SlotState,
}

enum LeaseStep {
    Acquired,
    RunLoad(Arc<Transition>, bool),
    RunUnload(Arc<Transition>),
    WaitTransition(Arc<Transition>),
}

/// Manages the lifecycle, leases, eviction, vision reloads, and idle unloading of the active model.
pub struct ModelSlot {
    engine: Arc<dyn ModelEngine>,
    host: Arc<dyn SlotHost>,
    background_unload_ms: u64,
    inner: Mutex<SlotInner>,
    cv: Condvar,
}

impl ModelSlot {
    pub fn new(
        engine: Arc<dyn ModelEngine>,
        host: Arc<dyn SlotHost>,
        foreground: bool,
        background_unload_ms: u64,
    ) -> Arc<Self> {
        Arc::new(Self {
            engine,
            host,
            background_unload_ms,
            inner: Mutex::new(SlotInner {
                foreground,
                evicting: 0,
                switching: 0,
                active: 0,
                next_gen_id: 1,
                generations: HashMap::new(),
                transition: None,
                timer_token: 0,
                reload_requested: false,
                loaded_file: None,
                loaded_vision: false,
                first_reply_pending: false,
                state: SlotState::Unloaded,
            }),
            cv: Condvar::new(),
        })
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

    pub fn available(&self) -> bool {
        self.engine.is_loaded() || !matches!(self.host.model_file(), Ok(None))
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
        self.lease(false, None, None)?;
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
            self.engine.cancel_generation(id);
        }
    }

    pub fn generate(
        &self,
        req: LlmRequest,
        sink: Arc<dyn TokenSink>,
        cancel: Option<Arc<AtomicBool>>,
    ) -> Result<(), LlmError> {
        let mut retried = false;
        let mut vision_retried = false;
        let need_vision = !req.images.is_empty();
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
            self.lease(need_vision, Some(gen_id), cancel.as_deref())?;

            let emitted = Arc::new(AtomicBool::new(false));
            let tracking_sink = Arc::new(TrackingSink {
                inner: Arc::clone(&sink),
                emitted: Arc::clone(&emitted),
            });
            let gen_res = self.engine.generate(gen_id, req.clone(), tracking_sink);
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
                    match err {
                        LlmError::GenerationFailed {
                            evicted_switch,
                            evicted_delete,
                            message,
                        } => {
                            if evicted_switch || evicted_delete {
                                return Err(LlmError::GenerationFailed {
                                    evicted_switch,
                                    evicted_delete,
                                    message,
                                });
                            }
                            if did_emit || retried || !self.engine.needs_reload() {
                                return Err(LlmError::GenerationFailed {
                                    evicted_switch,
                                    evicted_delete,
                                    message,
                                });
                            }
                            retried = true;
                        }
                        LlmError::NoVision => {
                            let already_vision = self
                                .inner
                                .lock()
                                .unwrap_or_else(|e| e.into_inner())
                                .loaded_vision;
                            if did_emit || vision_retried || !need_vision || already_vision {
                                return Err(LlmError::NoVision);
                            }
                            vision_retried = true;
                        }
                        other => return Err(other),
                    }
                }
            }
        }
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
            self.engine.cancel_generation(id);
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
                } else if self.engine.is_loaded() {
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
                inner.evicting == 0 && !self.engine.is_loaded() && inner.transition.is_none();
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
                || inner.active > 0
                || inner.transition.is_some()
                || !self.engine.is_loaded()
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
        need_vision: bool,
        gen_id: Option<u64>,
        cancel: Option<&AtomicBool>,
    ) -> Result<(), LlmError> {
        loop {
            let step = {
                let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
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
                if let Some(t) = inner.transition.clone() {
                    LeaseStep::WaitTransition(t)
                } else if self.engine.is_loaded()
                    && (self.engine.needs_reload()
                        || inner.reload_requested
                        || (need_vision && !inner.loaded_vision))
                    && inner.active == 0
                {
                    inner.reload_requested = false;
                    let t = Transition::new();
                    inner.transition = Some(Arc::clone(&t));
                    LeaseStep::RunUnload(t)
                } else if self.engine.is_loaded() {
                    inner.active += 1;
                    LeaseStep::Acquired
                } else {
                    inner.reload_requested = false;
                    let t = Transition::new();
                    inner.transition = Some(Arc::clone(&t));
                    LeaseStep::RunLoad(t, need_vision)
                }
            };
            self.host.cancel_unload();

            match step {
                LeaseStep::Acquired => return Ok(()),
                LeaseStep::RunLoad(t, vision) => {
                    self.run_load(&t, vision)?;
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

    fn run_load(&self, t: &Transition, vision: bool) -> Result<(), LlmError> {
        self.set_state(SlotState::Loading);
        let res = (|| -> Result<(), LlmError> {
            let file = self.host.model_file()?.ok_or(LlmError::NotDownloaded)?;
            self.engine.await_closed();
            self.host.gate(file.clone(), vision)?;
            self.engine.load(file.clone(), vision)?;
            {
                let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
                inner.loaded_file = Some(file.clone());
                inner.loaded_vision = vision;
                inner.first_reply_pending = true;
            }
            self.host.on_loaded(file, vision);
            Ok(())
        })();

        let final_state = match &res {
            Ok(()) => SlotState::Ready {
                backend: self.engine.backend(),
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
            inner.loaded_vision = false;
            inner.first_reply_pending = false;
        }
        self.engine.unload();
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
            || inner.active > 0
            || inner.transition.is_some()
            || !self.engine.is_loaded()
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
}

impl SlotLlmEngine {
    pub fn new(slot: Arc<ModelSlot>, cancel: Arc<AtomicBool>) -> Self {
        Self { slot, cancel }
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
    use super::*;
    use std::sync::atomic::AtomicUsize;

    type Gate = Arc<(Mutex<bool>, Condvar)>;

    struct FakeEngine {
        loaded: AtomicBool,
        sees: AtomicBool,
        needs_reload: AtomicBool,
        loads: AtomicUsize,
        unloads: AtomicUsize,
        await_closed_calls: AtomicUsize,
        supports_vision: bool,
        load_gate: Mutex<Option<Gate>>,
        gen_gate: Mutex<Option<Gate>>,
        close_gate: Mutex<Option<Gate>>,
        gen_fail_once: AtomicBool,
        cancelled_gens: Mutex<Vec<u64>>,
        order: Mutex<Vec<String>>,
    }

    impl FakeEngine {
        fn new(supports_vision: bool) -> Arc<Self> {
            Arc::new(Self {
                loaded: AtomicBool::new(false),
                sees: AtomicBool::new(false),
                needs_reload: AtomicBool::new(false),
                loads: AtomicUsize::new(0),
                unloads: AtomicUsize::new(0),
                await_closed_calls: AtomicUsize::new(0),
                supports_vision,
                load_gate: Mutex::new(None),
                gen_gate: Mutex::new(None),
                close_gate: Mutex::new(None),
                gen_fail_once: AtomicBool::new(false),
                cancelled_gens: Mutex::new(Vec::new()),
                order: Mutex::new(Vec::new()),
            })
        }

        fn wait_gate(gate: &Mutex<Option<Gate>>) {
            let g = gate.lock().unwrap().clone();
            if let Some(pair) = g {
                let mut open = pair.0.lock().unwrap();
                while !*open {
                    open = pair.1.wait(open).unwrap();
                }
            }
        }
    }

    impl ModelEngine for FakeEngine {
        fn is_loaded(&self) -> bool {
            self.loaded.load(Ordering::Acquire)
        }
        fn backend(&self) -> String {
            if self.is_loaded() {
                "GPU".into()
            } else {
                "none".into()
            }
        }
        fn needs_reload(&self) -> bool {
            self.needs_reload.load(Ordering::Acquire)
        }
        fn load(&self, path: String, vision: bool) -> Result<(), LlmError> {
            self.order
                .lock()
                .unwrap()
                .push(format!("load:{path}:{vision}"));
            self.loads.fetch_add(1, Ordering::AcqRel);
            Self::wait_gate(&self.load_gate);
            self.sees
                .store(vision && self.supports_vision, Ordering::Release);
            self.loaded.store(true, Ordering::Release);
            Ok(())
        }
        fn generate(
            &self,
            gen_id: u64,
            req: LlmRequest,
            sink: Arc<dyn TokenSink>,
        ) -> Result<(), LlmError> {
            if !req.images.is_empty() && !self.sees.load(Ordering::Acquire) {
                return Err(LlmError::NoVision);
            }
            if self.gen_fail_once.swap(false, Ordering::AcqRel) {
                self.needs_reload.store(true, Ordering::Release);
                return Err(LlmError::GenerationFailed {
                    evicted_switch: false,
                    evicted_delete: false,
                    message: "wedged".into(),
                });
            }
            Self::wait_gate(&self.gen_gate);
            if self.cancelled_gens.lock().unwrap().contains(&gen_id) {
                return Err(cancelled_error());
            }
            sink.on_chunk("Hi".into());
            Ok(())
        }
        fn cancel_generation(&self, gen_id: u64) {
            self.cancelled_gens.lock().unwrap().push(gen_id);
            if let Some(pair) = self.gen_gate.lock().unwrap().clone() {
                *pair.0.lock().unwrap() = true;
                pair.1.notify_all();
            }
        }
        fn unload(&self) {
            self.order.lock().unwrap().push("unload".into());
            self.unloads.fetch_add(1, Ordering::AcqRel);
            self.loaded.store(false, Ordering::Release);
            self.sees.store(false, Ordering::Release);
            self.needs_reload.store(false, Ordering::Release);
        }
        fn await_closed(&self) {
            self.await_closed_calls.fetch_add(1, Ordering::AcqRel);
            Self::wait_gate(&self.close_gate);
            self.order.lock().unwrap().push("await_closed".into());
        }
    }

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

    struct CollectSink(Mutex<String>);
    impl TokenSink for CollectSink {
        fn on_chunk(&self, chunk: String) {
            self.0.lock().unwrap().push_str(&chunk);
        }
    }

    fn req(images: Vec<&str>) -> LlmRequest {
        LlmRequest {
            system: None,
            history: Vec::new(),
            user: "hi".into(),
            max_tokens: 32,
            stop: Vec::new(),
            temperature: 0.7,
            tools: Vec::new(),
            user_tool: None,
            images: images.into_iter().map(str::to_string).collect(),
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
    fn concurrent_lease_while_loading_shares_one_load() {
        let engine = FakeEngine::new(true);
        let gate = Arc::new((Mutex::new(false), Condvar::new()));
        *engine.load_gate.lock().unwrap() = Some(Arc::clone(&gate));
        let host = FakeHost::new(Some("/m.litertlm"));
        let slot = ModelSlot::new(
            Arc::clone(&engine) as Arc<dyn ModelEngine>,
            Arc::clone(&host) as Arc<dyn SlotHost>,
            true,
            BACKGROUND_UNLOAD_MS,
        );

        let s1 = Arc::clone(&slot);
        let t1 = std::thread::spawn(move || {
            let sink = Arc::new(CollectSink(Mutex::new(String::new())));
            s1.generate(req(vec![]), sink, None)
        });
        // Wait until load is in progress.
        while engine.loads.load(Ordering::Acquire) == 0 {
            std::thread::yield_now();
        }
        assert_eq!(slot.state(), SlotState::Loading);

        let s2 = Arc::clone(&slot);
        let t2 = std::thread::spawn(move || {
            let sink = Arc::new(CollectSink(Mutex::new(String::new())));
            s2.generate(req(vec![]), sink, None)
        });
        std::thread::sleep(std::time::Duration::from_millis(20));

        *gate.0.lock().unwrap() = true;
        gate.1.notify_all();
        t1.join().unwrap().unwrap();
        t2.join().unwrap().unwrap();
        assert_eq!(engine.loads.load(Ordering::Acquire), 1);
        assert_eq!(host.first_replies.load(Ordering::Acquire), 1);
    }

    #[test]
    fn evict_during_generation_cancels_and_unloads() {
        let engine = FakeEngine::new(true);
        let gate = Arc::new((Mutex::new(false), Condvar::new()));
        *engine.gen_gate.lock().unwrap() = Some(Arc::clone(&gate));
        let host = FakeHost::new(Some("/m.litertlm"));
        let slot = ModelSlot::new(
            Arc::clone(&engine) as Arc<dyn ModelEngine>,
            Arc::clone(&host) as Arc<dyn SlotHost>,
            true,
            BACKGROUND_UNLOAD_MS,
        );

        let s1 = Arc::clone(&slot);
        let t1 = std::thread::spawn(move || {
            let sink = Arc::new(CollectSink(Mutex::new(String::new())));
            s1.generate(req(vec![]), sink, None)
        });
        while !engine.is_loaded() {
            std::thread::yield_now();
        }
        std::thread::sleep(std::time::Duration::from_millis(20));

        slot.evict(EvictReason::Delete, || {
            assert!(!engine.is_loaded());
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
        let engine = FakeEngine::new(true);
        let host = FakeHost::new(Some("/m.litertlm"));
        let slot = ModelSlot::new(
            Arc::clone(&engine) as Arc<dyn ModelEngine>,
            Arc::clone(&host) as Arc<dyn SlotHost>,
            false,
            BACKGROUND_UNLOAD_MS,
        );
        let sink = Arc::new(CollectSink(Mutex::new(String::new())));
        slot.generate(req(vec![]), sink, None).unwrap();
        let (_, token) = host.scheduled.lock().unwrap().unwrap();
        slot.on_unload_timer(token + 1);
        assert!(engine.is_loaded());
        slot.on_unload_timer(token);
        assert!(!engine.is_loaded());
        assert_eq!(slot.state(), SlotState::Unloaded);
    }

    #[test]
    fn text_to_vision_reload_waits_for_close_before_gate() {
        let engine = FakeEngine::new(true);
        let host = FakeHost::new(Some("/m.litertlm"));
        let slot = ModelSlot::new(
            Arc::clone(&engine) as Arc<dyn ModelEngine>,
            Arc::clone(&host) as Arc<dyn SlotHost>,
            true,
            BACKGROUND_UNLOAD_MS,
        );
        let sink = Arc::new(CollectSink(Mutex::new(String::new())));
        slot.generate(req(vec![]), sink.clone(), None).unwrap();
        slot.generate(req(vec!["/a.jpg"]), sink, None).unwrap();
        assert_eq!(engine.unloads.load(Ordering::Acquire), 1);
        assert_eq!(engine.loads.load(Ordering::Acquire), 2);
        assert_eq!(engine.await_closed_calls.load(Ordering::Acquire), 2);
        let order = engine.order.lock().unwrap();
        let unload_pos = order.iter().position(|s| s == "unload").unwrap();
        let close_pos = order.iter().rposition(|s| s == "await_closed").unwrap();
        assert!(unload_pos < close_pos);
    }

    #[test]
    fn wedged_generation_reloads_and_retries_once() {
        let engine = FakeEngine::new(true);
        engine.gen_fail_once.store(true, Ordering::Release);
        let host = FakeHost::new(Some("/m.litertlm"));
        let slot = ModelSlot::new(
            Arc::clone(&engine) as Arc<dyn ModelEngine>,
            Arc::clone(&host) as Arc<dyn SlotHost>,
            true,
            BACKGROUND_UNLOAD_MS,
        );
        let sink = Arc::new(CollectSink(Mutex::new(String::new())));
        slot.generate(req(vec![]), sink.clone(), None).unwrap();
        assert_eq!(*sink.0.lock().unwrap(), "Hi");
        assert_eq!(engine.unloads.load(Ordering::Acquire), 1);
        assert_eq!(engine.loads.load(Ordering::Acquire), 2);
    }

    #[test]
    fn memory_refusal_sets_failed_state_without_loading() {
        let engine = FakeEngine::new(true);
        let host = FakeHost::new(Some("/m.litertlm"));
        *host.gate_error.lock().unwrap() = Some(LlmError::NotEnoughMemory {
            message: Some("too big".into()),
        });
        let slot = ModelSlot::new(
            Arc::clone(&engine) as Arc<dyn ModelEngine>,
            Arc::clone(&host) as Arc<dyn SlotHost>,
            true,
            BACKGROUND_UNLOAD_MS,
        );
        let err = slot.warm_up().unwrap_err();
        assert!(matches!(err, LlmError::NotEnoughMemory { .. }));
        assert_eq!(engine.loads.load(Ordering::Acquire), 0);
        assert!(matches!(slot.state(), SlotState::Failed { .. }));
    }
}
