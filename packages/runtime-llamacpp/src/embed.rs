use std::ffi::CString;
use std::path::Path;
use std::slice;
use std::sync::Mutex;

use nova_ports::Embedder;
use nova_types::LlmError;

use crate::ffi;
use crate::real::{ensure_backend_init, tokenize_vocab};

const EMBED_THREADS: i32 = 4;
const MAX_BATCH_SEQS: u32 = 64;

fn embed_err(message: impl Into<String>) -> LlmError {
    LlmError::GenerationFailed {
        evicted_switch: false,
        evicted_delete: false,
        message: message.into(),
    }
}

fn l2_normalize(v: &mut [f32]) {
    let norm = v.iter().map(|x| x * x).sum::<f32>().sqrt();
    if norm > 0.0 && norm.is_finite() {
        for x in v {
            *x /= norm;
        }
    }
}

struct Inner {
    model: *mut ffi::llama_model,
    ctx: *mut ffi::llama_context,
    vocab: *const ffi::llama_vocab,
    n_embd: usize,
    n_batch: usize,
    n_seq_max: usize,
    pooling: ffi::llama_pooling_type,
    use_encode: bool,
}

// Safety: llama.cpp pointers are only accessed while holding `LlamaEmbedder`'s Mutex.
unsafe impl Send for Inner {}

impl Drop for Inner {
    fn drop(&mut self) {
        unsafe {
            if !self.ctx.is_null() {
                ffi::llama_free(self.ctx);
            }
            if !self.model.is_null() {
                ffi::llama_model_free(self.model);
            }
        }
    }
}

impl Inner {
    fn embed_batch(
        &mut self,
        seqs: &[(usize, Vec<ffi::llama_token>)],
        out: &mut [Vec<f32>],
    ) -> Result<(), LlmError> {
        let total_tokens: usize = seqs.iter().map(|(_, toks)| toks.len()).sum();
        if total_tokens == 0 {
            return Ok(());
        }

        unsafe {
            let mem = ffi::llama_get_memory(self.ctx);
            if !mem.is_null() {
                ffi::llama_memory_clear(mem, true);
            }

            let mut batch = ffi::llama_batch_init(total_tokens as i32, 0, 1);
            let mut idx = 0usize;
            let mut token_ranges: Vec<(usize, ffi::llama_seq_id, usize, usize)> =
                Vec::with_capacity(seqs.len());
            for (seq_idx, (orig_idx, toks)) in seqs.iter().enumerate() {
                let seq_id = seq_idx as ffi::llama_seq_id;
                let start = idx;
                for (pos, &tok) in toks.iter().enumerate() {
                    *batch.token.add(idx) = tok;
                    *batch.pos.add(idx) = pos as ffi::llama_pos;
                    *batch.n_seq_id.add(idx) = 1;
                    *(*batch.seq_id.add(idx)) = seq_id;
                    *batch.logits.add(idx) = 1;
                    idx += 1;
                }
                token_ranges.push((*orig_idx, seq_id, start, idx));
            }
            batch.n_tokens = idx as i32;

            let rc = if self.use_encode {
                ffi::llama_encode(self.ctx, batch)
            } else {
                ffi::llama_decode(self.ctx, batch)
            };
            ffi::llama_batch_free(batch);
            if rc != 0 {
                return Err(embed_err(format!(
                    "embedding forward pass failed with code {rc}"
                )));
            }

            if self.pooling == ffi::llama_pooling_type_LLAMA_POOLING_TYPE_NONE {
                for (orig_idx, _, start, end) in token_ranges {
                    let count = (end - start) as f32;
                    let mut sum = vec![0.0_f32; self.n_embd];
                    for tok_i in start..end {
                        let ptr = ffi::llama_get_embeddings_ith(self.ctx, tok_i as i32);
                        if ptr.is_null() {
                            return Err(embed_err("llama_get_embeddings_ith returned null"));
                        }
                        let row = slice::from_raw_parts(ptr, self.n_embd);
                        for (dst, &src) in sum.iter_mut().zip(row) {
                            *dst += src;
                        }
                    }
                    if count > 0.0 {
                        for x in &mut sum {
                            *x /= count;
                        }
                    }
                    l2_normalize(&mut sum);
                    out[orig_idx] = sum;
                }
            } else {
                for (orig_idx, seq_id, _, _) in token_ranges {
                    let ptr = ffi::llama_get_embeddings_seq(self.ctx, seq_id);
                    if ptr.is_null() {
                        return Err(embed_err(format!(
                            "llama_get_embeddings_seq({seq_id}) returned null"
                        )));
                    }
                    let mut vec = slice::from_raw_parts(ptr, self.n_embd).to_vec();
                    l2_normalize(&mut vec);
                    out[orig_idx] = vec;
                }
            }
        }
        Ok(())
    }
}

/// CPU-only llama.cpp embedding runtime using a small dedicated context with embeddings enabled.
pub struct LlamaEmbedder {
    model_id: String,
    inner: Mutex<Inner>,
}

impl LlamaEmbedder {
    /// Loads an embedding GGUF model from `path` with the model's own pooling and 4 CPU threads.
    pub fn load(path: &str) -> Result<Self, LlmError> {
        ensure_backend_init();

        if !Path::new(path).is_file() {
            return Err(LlmError::LoadFailed {
                message: format!("{path}: embedding model file not found"),
            });
        }
        let c_path = CString::new(path).map_err(|_| LlmError::LoadFailed {
            message: format!("{path}: embedding model path contains a NUL byte"),
        })?;

        unsafe {
            let mut model_params = ffi::llama_model_default_params();
            model_params.n_gpu_layers = 0;
            let model = ffi::llama_model_load_from_file(c_path.as_ptr(), model_params);
            if model.is_null() {
                return Err(LlmError::LoadFailed {
                    message: format!("{path}: failed to load embedding GGUF model"),
                });
            }

            let train_ctx = ffi::llama_model_n_ctx_train(model).max(0) as u32;
            let n_ctx = if train_ctx > 0 {
                train_ctx.min(2048)
            } else {
                512
            };
            let n_seq_max = MAX_BATCH_SEQS.min(n_ctx.max(1));

            let mut ctx_params = ffi::llama_context_default_params();
            ctx_params.n_ctx = n_ctx;
            ctx_params.n_batch = n_ctx;
            ctx_params.n_ubatch = n_ctx;
            ctx_params.n_seq_max = n_seq_max;
            ctx_params.n_threads = EMBED_THREADS;
            ctx_params.n_threads_batch = EMBED_THREADS;
            ctx_params.embeddings = true;
            ctx_params.pooling_type = ffi::llama_pooling_type_LLAMA_POOLING_TYPE_UNSPECIFIED;

            let ctx = ffi::llama_init_from_model(model, ctx_params);
            if ctx.is_null() {
                ffi::llama_model_free(model);
                return Err(LlmError::LoadFailed {
                    message: format!("{path}: failed to create embedding llama context"),
                });
            }

            let n_embd = ffi::llama_model_n_embd(model);
            if n_embd <= 0 {
                ffi::llama_free(ctx);
                ffi::llama_model_free(model);
                return Err(LlmError::LoadFailed {
                    message: format!("{path}: invalid embedding dimension {n_embd}"),
                });
            }

            let vocab = ffi::llama_model_get_vocab(model);
            let pooling = ffi::llama_pooling_type(ctx);
            let use_encode =
                ffi::llama_model_has_encoder(model) && !ffi::llama_model_has_decoder(model);
            let model_id = Path::new(path)
                .file_name()
                .and_then(|s| s.to_str())
                .unwrap_or(path)
                .to_string();

            Ok(Self {
                model_id,
                inner: Mutex::new(Inner {
                    model,
                    ctx,
                    vocab,
                    n_embd: n_embd as usize,
                    n_batch: n_ctx as usize,
                    n_seq_max: n_seq_max as usize,
                    pooling,
                    use_encode,
                }),
            })
        }
    }
}

impl Embedder for LlamaEmbedder {
    fn embed(&self, texts: &[String]) -> Result<Vec<Vec<f32>>, LlmError> {
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let mut out = vec![vec![0.0_f32; inner.n_embd]; texts.len()];
        let mut batch: Vec<(usize, Vec<ffi::llama_token>)> = Vec::new();
        let mut batch_tokens = 0usize;

        for (i, text) in texts.iter().enumerate() {
            let mut toks = tokenize_vocab(inner.vocab, text)?;
            if toks.is_empty() {
                continue;
            }
            if toks.len() > inner.n_batch {
                toks.truncate(inner.n_batch);
            }
            if !batch.is_empty()
                && (batch_tokens + toks.len() > inner.n_batch || batch.len() >= inner.n_seq_max)
            {
                inner.embed_batch(&batch, &mut out)?;
                batch.clear();
                batch_tokens = 0;
            }
            batch_tokens += toks.len();
            batch.push((i, toks));
        }
        if !batch.is_empty() {
            inner.embed_batch(&batch, &mut out)?;
        }
        Ok(out)
    }

    fn model_id(&self) -> String {
        self.model_id.clone()
    }
}
