use std::collections::VecDeque;
use std::sync::{Arc, Condvar, Mutex};

use nova_ports::{GenOptions, LoadOptions, ModelRuntime, RuntimeInfo, TokenSink};
use nova_types::{GenStats, LlmError, LlmRequest, Speech};

pub type Gate = Arc<(Mutex<bool>, Condvar)>;

/// Recorded call made to [`FakeRuntime`].
#[derive(Debug, Clone, PartialEq)]
#[allow(clippy::large_enum_variant)]
pub enum FakeCall {
    Load {
        path: String,
        opts: LoadOptions,
    },
    Generate {
        gen_id: u64,
        req: LlmRequest,
        opts: GenOptions,
    },
    Cancel {
        gen_id: u64,
    },
    Unload,
    Speak {
        text: String,
        voice: String,
    },
}

enum ScriptedReply {
    Chunks(Vec<String>, Option<GenStats>),
    Error(LlmError),
}

struct Inner {
    loaded: bool,
    /// Loaded with a projector, so images, audio and speech work.
    media: bool,
    info: Option<RuntimeInfo>,
    configured_info: Option<RuntimeInfo>,
    backend: String,
    panic_on_load: bool,
    load_error: Option<LlmError>,
    replies: VecDeque<ScriptedReply>,
    default_reply: Option<String>,
    calls: Vec<FakeCall>,
    load_count: usize,
    unload_count: usize,
    cancelled_gens: Vec<u64>,
    load_gate: Option<Gate>,
    gen_gate: Option<Gate>,
}

/// Deterministic, scriptable test double for [`ModelRuntime`].
pub struct FakeRuntime {
    inner: Mutex<Inner>,
}

impl Default for FakeRuntime {
    fn default() -> Self {
        Self::new()
    }
}

impl FakeRuntime {
    pub fn new() -> Self {
        Self {
            inner: Mutex::new(Inner {
                loaded: false,
                media: false,
                info: None,
                configured_info: None,
                backend: "fake".to_string(),
                panic_on_load: false,
                load_error: None,
                replies: VecDeque::new(),
                default_reply: None,
                calls: Vec::new(),
                load_count: 0,
                unload_count: 0,
                cancelled_gens: Vec::new(),
                load_gate: None,
                gen_gate: None,
            }),
        }
    }

    pub fn set_backend(&self, backend: impl Into<String>) {
        self.inner.lock().unwrap().backend = backend.into();
    }

    pub fn set_info(&self, info: Option<RuntimeInfo>) {
        let mut inner = self.inner.lock().unwrap();
        inner.configured_info = info.clone();
        inner.info = info;
    }

    pub fn set_panic_on_load(&self, panic_on_load: bool) {
        self.inner.lock().unwrap().panic_on_load = panic_on_load;
    }

    pub fn set_load_error(&self, err: Option<LlmError>) {
        self.inner.lock().unwrap().load_error = err;
    }

    pub fn set_default_reply(&self, reply: Option<String>) {
        self.inner.lock().unwrap().default_reply = reply;
    }

    pub fn push_reply(&self, reply: impl Into<String>) {
        self.inner
            .lock()
            .unwrap()
            .replies
            .push_back(ScriptedReply::Chunks(vec![reply.into()], None));
    }

    pub fn push_reply_with_stats(&self, reply: impl Into<String>, stats: GenStats) {
        self.inner
            .lock()
            .unwrap()
            .replies
            .push_back(ScriptedReply::Chunks(vec![reply.into()], Some(stats)));
    }

    pub fn push_chunks(&self, chunks: Vec<String>) {
        self.inner
            .lock()
            .unwrap()
            .replies
            .push_back(ScriptedReply::Chunks(chunks, None));
    }

    pub fn push_chunks_with_stats(&self, chunks: Vec<String>, stats: GenStats) {
        self.inner
            .lock()
            .unwrap()
            .replies
            .push_back(ScriptedReply::Chunks(chunks, Some(stats)));
    }

    pub fn push_error(&self, err: LlmError) {
        self.inner
            .lock()
            .unwrap()
            .replies
            .push_back(ScriptedReply::Error(err));
    }

    pub fn set_load_gate(&self, gate: Option<Gate>) {
        self.inner.lock().unwrap().load_gate = gate;
    }

    pub fn set_gen_gate(&self, gate: Option<Gate>) {
        self.inner.lock().unwrap().gen_gate = gate;
    }

    pub fn calls(&self) -> Vec<FakeCall> {
        self.inner.lock().unwrap().calls.clone()
    }

    pub fn load_count(&self) -> usize {
        self.inner.lock().unwrap().load_count
    }

    pub fn unload_count(&self) -> usize {
        self.inner.lock().unwrap().unload_count
    }

    pub fn cancelled_gens(&self) -> Vec<u64> {
        self.inner.lock().unwrap().cancelled_gens.clone()
    }

    fn wait_gate(gate: Option<Gate>) {
        if let Some(pair) = gate {
            let mut open = pair.0.lock().unwrap();
            while !*open {
                open = pair.1.wait(open).unwrap();
            }
        }
    }
}

impl ModelRuntime for FakeRuntime {
    fn has_media(&self) -> bool {
        let inner = self.inner.lock().unwrap();
        inner.loaded && inner.media
    }

    fn speak(&self, text: &str, voice: &str) -> Result<Speech, LlmError> {
        let mut inner = self.inner.lock().unwrap();
        inner.calls.push(FakeCall::Speak {
            text: text.to_string(),
            voice: voice.to_string(),
        });
        if !inner.loaded {
            return Err(LlmError::NotDownloaded);
        }
        if !inner.media {
            return Err(LlmError::NoVision);
        }
        Ok(Speech {
            sample_rate: 24000,
            samples: vec![0.0; 2400],
        })
    }

    fn load(&self, path: &str, opts: LoadOptions) -> Result<(), LlmError> {
        let (panic_on_load, load_error, gate) = {
            let mut inner = self.inner.lock().unwrap();
            inner.calls.push(FakeCall::Load {
                path: path.to_string(),
                opts: opts.clone(),
            });
            inner.load_count += 1;
            (
                inner.panic_on_load,
                inner.load_error.clone(),
                inner.load_gate.clone(),
            )
        };
        if panic_on_load {
            panic!("FakeRuntime::load must not be called for {path}");
        }
        Self::wait_gate(gate);
        if let Some(err) = load_error {
            return Err(err);
        }
        let mut inner = self.inner.lock().unwrap();
        let info = inner.configured_info.clone().unwrap_or(RuntimeInfo {
            backend: inner.backend.clone(),
            model_bytes: 0,
            kv_bytes: 0,
            max_context: opts.context_tokens,
        });
        inner.loaded = true;
        inner.media = opts.projector.is_some();
        inner.info = Some(info);
        Ok(())
    }

    fn is_loaded(&self) -> bool {
        self.inner.lock().unwrap().loaded
    }

    fn info(&self) -> Option<RuntimeInfo> {
        self.inner.lock().unwrap().info.clone()
    }

    fn generate(
        &self,
        gen_id: u64,
        req: &LlmRequest,
        opts: GenOptions,
        sink: Arc<dyn TokenSink>,
    ) -> Result<(), LlmError> {
        let (loaded, gate, scripted, default_reply) = {
            let mut inner = self.inner.lock().unwrap();
            inner.calls.push(FakeCall::Generate {
                gen_id,
                req: req.clone(),
                opts,
            });
            let scripted = inner.replies.pop_front();
            (
                inner.loaded,
                inner.gen_gate.clone(),
                scripted,
                inner.default_reply.clone(),
            )
        };
        if !loaded {
            return Err(LlmError::NotDownloaded);
        }
        if (!req.images.is_empty() || !req.audio.is_empty()) && !self.has_media() {
            return Err(LlmError::NoVision);
        }
        Self::wait_gate(gate);
        if self.inner.lock().unwrap().cancelled_gens.contains(&gen_id) {
            return Err(LlmError::GenerationFailed {
                evicted_switch: false,
                evicted_delete: false,
                message: "Cancelled".to_string(),
            });
        }
        match scripted {
            Some(ScriptedReply::Error(err)) => Err(err),
            Some(ScriptedReply::Chunks(chunks, stats)) => {
                for chunk in chunks {
                    sink.on_chunk(chunk);
                }
                if let Some(stats) = stats {
                    sink.on_stats(stats);
                }
                Ok(())
            }
            None => {
                if let Some(reply) = default_reply {
                    sink.on_chunk(reply);
                }
                Ok(())
            }
        }
    }

    fn cancel(&self, gen_id: u64) {
        let gate = {
            let mut inner = self.inner.lock().unwrap();
            inner.calls.push(FakeCall::Cancel { gen_id });
            inner.cancelled_gens.push(gen_id);
            inner.gen_gate.clone()
        };
        if let Some(pair) = gate {
            *pair.0.lock().unwrap() = true;
            pair.1.notify_all();
        }
    }

    fn unload(&self) {
        let mut inner = self.inner.lock().unwrap();
        inner.calls.push(FakeCall::Unload);
        inner.unload_count += 1;
        inner.loaded = false;
        inner.info = None;
    }
}
