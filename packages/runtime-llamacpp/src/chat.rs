use std::ffi::{c_char, CStr, CString};
use std::ptr;

use crate::backend::{ParsedMsg, SamplerConfig, TokenId, TurnStart};
use crate::ffi;
use crate::grammar_enums;

fn take_c_string(ptr: *mut c_char) -> Option<String> {
    if ptr.is_null() {
        return None;
    }
    unsafe {
        let s = CStr::from_ptr(ptr).to_string_lossy().into_owned();
        ffi::nova_free_string(ptr);
        Some(s)
    }
}

pub(crate) fn take_err(err: *mut c_char, fallback: &str) -> String {
    take_c_string(err).unwrap_or_else(|| fallback.to_string())
}

pub(crate) struct NativeChat {
    ptr: *mut ffi::nova_chat,
}

// Safety: accessed only under LlamaRuntime's Mutex.
unsafe impl Send for NativeChat {}

impl NativeChat {
    pub(crate) fn new(model: *const ffi::llama_model) -> Result<Self, String> {
        let mut err: *mut c_char = ptr::null_mut();
        let ptr = unsafe { ffi::nova_chat_init(model, &mut err) };
        if ptr.is_null() {
            return Err(take_err(err, "nova_chat_init failed"));
        }
        Ok(Self { ptr })
    }
}

impl Drop for NativeChat {
    fn drop(&mut self) {
        if !self.ptr.is_null() {
            unsafe {
                ffi::nova_chat_free(self.ptr);
            }
            self.ptr = ptr::null_mut();
        }
    }
}

pub(crate) struct NativeTurn {
    ptr: *mut ffi::nova_turn,
}

// Safety: accessed only under LlamaRuntime's Mutex.
unsafe impl Send for NativeTurn {}

thread_local! {
    static SEED_OVERRIDE: std::cell::Cell<Option<u32>> = const { std::cell::Cell::new(None) };
}

pub(crate) fn set_seed_override(seed: Option<u32>) {
    SEED_OVERRIDE.with(|c| c.set(seed));
}

impl NativeTurn {
    pub(crate) fn begin(
        chat: &NativeChat,
        model: *const ffi::llama_model,
        request_json: &str,
        s: &SamplerConfig,
    ) -> Result<(Self, TurnStart), String> {
        let c_req = CString::new(request_json).map_err(|_| "request JSON contains NUL byte")?;
        let sampling = ffi::nova_sampling {
            temperature: s.temperature,
            top_k: s.top_k as i32,
            top_p: s.top_p,
            seed: SEED_OVERRIDE
                .with(std::cell::Cell::get)
                .unwrap_or(ffi::LLAMA_DEFAULT_SEED),
        };
        let mut err: *mut c_char = ptr::null_mut();
        let ptr =
            unsafe { ffi::nova_turn_begin(chat.ptr, model, c_req.as_ptr(), sampling, &mut err) };
        if ptr.is_null() {
            return Err(take_err(err, "nova_turn_begin failed"));
        }
        let mut turn = Self { ptr };
        if let Err(e) = turn.enforce_enums(model, request_json) {
            // The turn keeps llama.cpp's own grammar: values are then not limited to the enum.
            crate::log::warn(&format!("enum grammar not applied: {e}"));
        }
        let raw_prompt = take_c_string(unsafe { ffi::nova_turn_prompt(turn.ptr) })
            .ok_or_else(|| "nova_turn_prompt returned null".to_string())?;
        let val: serde_json::Value = serde_json::from_str(&raw_prompt)
            .map_err(|e| format!("invalid prompt json from nova_turn_prompt: {e}"))?;
        let prompt = val
            .get("prompt")
            .and_then(|v| v.as_str())
            .ok_or_else(|| "prompt json missing prompt string".to_string())?
            .to_string();
        let stops = val
            .get("stops")
            .and_then(|v| v.as_array())
            .map(|arr| {
                arr.iter()
                    .filter_map(|v| v.as_str().map(str::to_string))
                    .collect()
            })
            .unwrap_or_default();
        Ok((turn, TurnStart { prompt, stops }))
    }

    /// The GBNF grammar the sampler constrains tool calls with (empty when none).
    pub(crate) fn grammar(&self) -> String {
        take_c_string(unsafe { ffi::nova_turn_grammar(self.ptr) }).unwrap_or_default()
    }

    /// llama.cpp leaves string `enum`s out of the grammar for XML-style and Gemma calls; puts
    /// them back so the model can only write a listed value (see `grammar_enums`).
    fn enforce_enums(
        &mut self,
        model: *const ffi::llama_model,
        request_json: &str,
    ) -> Result<(), String> {
        let req: serde_json::Value =
            serde_json::from_str(request_json).map_err(|e| format!("invalid request json: {e}"))?;
        let enums = grammar_enums::enums_from_request(&req);
        if enums.is_empty() {
            return Ok(());
        }
        let rewrite = grammar_enums::enforce_enums(&self.grammar(), &enums);
        if !rewrite.missed.is_empty() {
            crate::log::warn(&format!(
                "enum grammar not applied: {} of {} enum params ({})",
                rewrite.missed.len(),
                enums.len(),
                rewrite.missed.join(", ")
            ));
        }
        let Some(grammar) = rewrite.grammar else {
            return Ok(());
        };
        let c_grammar = CString::new(grammar).map_err(|_| "grammar contains NUL byte")?;
        let mut err: *mut c_char = ptr::null_mut();
        let rc =
            unsafe { ffi::nova_turn_set_grammar(self.ptr, model, c_grammar.as_ptr(), &mut err) };
        if rc != 0 {
            return Err(take_err(err, "nova_turn_set_grammar failed"));
        }
        Ok(())
    }

    pub(crate) fn sample(&mut self, ctx: *mut ffi::llama_context) -> Result<TokenId, String> {
        let mut err: *mut c_char = ptr::null_mut();
        let tok = unsafe { ffi::nova_turn_sample(self.ptr, ctx, &mut err) };
        if tok < 0 {
            return Err(take_err(err, "nova_turn_sample failed"));
        }
        Ok(tok)
    }

    pub(crate) fn feed(&mut self, text: &str) -> Result<ParsedMsg, String> {
        let c_text = CString::new(text).map_err(|_| "feed text contains NUL byte")?;
        let mut err: *mut c_char = ptr::null_mut();
        let ptr = unsafe { ffi::nova_turn_feed(self.ptr, c_text.as_ptr(), &mut err) };
        let raw = take_c_string(ptr).ok_or_else(|| take_err(err, "nova_turn_feed failed"))?;
        ParsedMsg::from_json(&raw)
    }

    pub(crate) fn finish(&mut self) -> Result<ParsedMsg, String> {
        let mut err: *mut c_char = ptr::null_mut();
        let ptr = unsafe { ffi::nova_turn_finish(self.ptr, &mut err) };
        let raw = take_c_string(ptr).ok_or_else(|| take_err(err, "nova_turn_finish failed"))?;
        ParsedMsg::from_json(&raw)
    }

    pub(crate) fn message_starts(
        &self,
        tokens: &[TokenId],
    ) -> Result<Vec<(String, usize)>, String> {
        let mut err: *mut c_char = ptr::null_mut();
        let ptr = unsafe {
            ffi::nova_turn_message_starts(self.ptr, tokens.as_ptr(), tokens.len(), &mut err)
        };
        let raw =
            take_c_string(ptr).ok_or_else(|| take_err(err, "nova_turn_message_starts failed"))?;
        let arr: Vec<serde_json::Value> =
            serde_json::from_str(&raw).map_err(|e| format!("invalid message_starts json: {e}"))?;
        let mut out = Vec::with_capacity(arr.len());
        for item in arr {
            let role = item
                .get("role")
                .and_then(|v| v.as_str())
                .ok_or_else(|| "message_starts entry missing role".to_string())?
                .to_string();
            let pos = item
                .get("pos")
                .and_then(|v| v.as_u64())
                .ok_or_else(|| "message_starts entry missing pos".to_string())?
                as usize;
            out.push((role, pos));
        }
        Ok(out)
    }
}

impl Drop for NativeTurn {
    fn drop(&mut self) {
        if !self.ptr.is_null() {
            unsafe {
                ffi::nova_turn_free(self.ptr);
            }
            self.ptr = ptr::null_mut();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::request_json::{tests::set_timer_spec, to_chat_json};
    use nova_types::LlmRequest;
    use serde_json::Value;

    struct TestModel(*mut ffi::llama_model);

    impl TestModel {
        fn load_from_env() -> Self {
            let path = std::env::var("NOVA_TEST_GGUF")
                .expect("set NOVA_TEST_GGUF to a local .gguf model path");
            let c_path = CString::new(path).expect("valid model path");
            unsafe {
                ffi::llama_backend_init();
                let mut params = ffi::llama_model_default_params();
                params.n_gpu_layers = 0;
                let model = ffi::llama_model_load_from_file(c_path.as_ptr(), params);
                assert!(!model.is_null(), "failed to load test model");
                Self(model)
            }
        }
    }

    impl Drop for TestModel {
        fn drop(&mut self) {
            unsafe {
                ffi::llama_model_free(self.0);
            }
        }
    }

    fn hi_timer_req_json() -> String {
        to_chat_json(&hi_timer_req()).to_string()
    }

    fn hi_timer_req() -> LlmRequest {
        LlmRequest {
            system: None,
            history: vec![],
            user: "hi".into(),
            max_tokens: 128,
            stop: vec![],
            temperature: 0.0,
            tools: vec![set_timer_spec()],
            callable_tools: vec![],
            call_only_callable: false,
            require_callable_tool: false,
            keep_prompt: false,
            user_tool: None,
            images: vec![],
            audio: Vec::new(),
            thinking_tokens: 0,
        }
    }

    fn greedy_sampler() -> SamplerConfig {
        SamplerConfig {
            temperature: 0.0,
            top_k: 40,
            top_p: 0.95,
        }
    }

    #[test]
    #[ignore = "requires NOVA_TEST_GGUF"]
    fn native_prompt_uses_gguf_template_and_tools() {
        let model = TestModel::load_from_env();
        let chat = NativeChat::new(model.0).expect("init chat");
        let (_turn, start) =
            NativeTurn::begin(&chat, model.0, &hi_timer_req_json(), &greedy_sampler())
                .expect("begin turn");
        assert!(
            start.prompt.contains("<|im_start|>system"),
            "{}",
            start.prompt
        );
        assert!(start.prompt.contains("set_timer"), "{}", start.prompt);
        assert!(
            start.prompt.contains("<|im_start|>user\nhi"),
            "{}",
            start.prompt
        );
        let idx = start
            .prompt
            .rfind("<|im_start|>assistant\n")
            .expect("prompt should contain assistant turn header");
        assert!(idx + "<|im_start|>assistant\n".len() <= start.prompt.len());
    }

    #[test]
    #[ignore = "requires NOVA_TEST_GGUF"]
    fn native_parses_qwen_xml_tool_call() {
        let model = TestModel::load_from_env();
        let chat = NativeChat::new(model.0).expect("init chat");
        let (mut turn, _start) =
            NativeTurn::begin(&chat, model.0, &hi_timer_req_json(), &greedy_sampler())
                .expect("begin turn");
        let xml = "<tool_call>\n<function=set_timer>\n<parameter=seconds>\n60\n</parameter>\n</function>\n</tool_call>";
        turn.feed(xml).expect("feed xml");
        let msg = turn.finish().expect("finish xml");
        assert_eq!(msg.tool_calls.len(), 1, "msg={msg:?}");
        assert_eq!(msg.tool_calls[0].name, "set_timer");
        let args: Value =
            serde_json::from_str(&msg.tool_calls[0].arguments).expect("arguments json");
        let secs = args.get("seconds").expect("seconds key");
        assert!(
            secs.as_i64() == Some(60) || secs.as_str() == Some("60"),
            "unexpected seconds value: {secs:?}"
        );
    }

    #[test]
    #[ignore = "requires NOVA_TEST_GGUF"]
    fn native_plain_text_has_no_tool_calls() {
        let model = TestModel::load_from_env();
        let chat = NativeChat::new(model.0).expect("init chat");
        let (mut turn, _start) =
            NativeTurn::begin(&chat, model.0, &hi_timer_req_json(), &greedy_sampler())
                .expect("begin turn");
        turn.feed("Hello!").expect("feed text");
        let msg = turn.finish().expect("finish text");
        assert_eq!(msg.content, "Hello!");
        assert!(msg.tool_calls.is_empty());
    }

    #[test]
    #[ignore = "requires NOVA_TEST_GGUF"]
    fn native_grammar_lists_enum_values_in_every_mode() {
        let model = TestModel::load_from_env();
        let chat = NativeChat::new(model.0).expect("init chat");
        // set_timer's `unit` is an enum of "s" and "m"; `label` is a free string.
        let shown = hi_timer_req();
        let mut lazy = hi_timer_req();
        lazy.callable_tools = vec![set_timer_spec()];
        lazy.call_only_callable = true;
        let mut required = lazy.clone();
        required.require_callable_tool = true;
        for (mode, req) in [("shown", shown), ("lazy", lazy), ("required", required)] {
            let (turn, _start) = NativeTurn::begin(
                &chat,
                model.0,
                &to_chat_json(&req).to_string(),
                &greedy_sampler(),
            )
            .expect("begin turn");
            let grammar = turn.grammar();
            assert!(
                grammar.contains(r#"("s" | "m")"#),
                "{mode}: unit must be limited to its enum:\n{grammar}"
            );
        }
    }

    #[test]
    #[ignore = "requires NOVA_TEST_GGUF"]
    fn native_bad_request_json_is_an_error() {
        let model = TestModel::load_from_env();
        let chat = NativeChat::new(model.0).expect("init chat");
        let res = NativeTurn::begin(&chat, model.0, "not json", &greedy_sampler());
        assert!(res.is_err());
    }

    #[test]
    #[ignore = "requires NOVA_TEST_GGUF"]
    fn native_message_starts_find_last_user() {
        let model = TestModel::load_from_env();
        let vocab = unsafe { ffi::llama_model_get_vocab(model.0) };
        assert!(!vocab.is_null());

        let req = LlmRequest {
            system: Some("S".into()),
            history: vec![],
            user: "hi".into(),
            max_tokens: 128,
            stop: vec![],
            temperature: 0.0,
            tools: vec![set_timer_spec()],
            callable_tools: vec![],
            call_only_callable: false,
            require_callable_tool: false,
            keep_prompt: false,
            user_tool: None,
            images: vec![],
            audio: Vec::new(),
            thinking_tokens: 0,
        };
        let chat = NativeChat::new(model.0).expect("init chat");
        let (turn, start) = NativeTurn::begin(
            &chat,
            model.0,
            &to_chat_json(&req).to_string(),
            &greedy_sampler(),
        )
        .expect("begin turn");

        let n_max = start.prompt.len() as i32 + 32;
        let mut tokens = vec![0 as ffi::llama_token; n_max as usize];
        let n = unsafe {
            ffi::llama_tokenize(
                vocab,
                start.prompt.as_ptr().cast(),
                start.prompt.len() as i32,
                tokens.as_mut_ptr(),
                n_max,
                true,
                true,
            )
        };
        assert!(n > 0, "tokenize returned {n}");
        tokens.truncate(n as usize);

        let starts = turn.message_starts(&tokens).expect("message_starts");
        let user_pos = starts
            .iter()
            .rev()
            .find(|(role, _)| role == "user")
            .map(|(_, pos)| *pos)
            .unwrap_or_else(|| panic!("no user entry in message_starts: {starts:?}"));
        assert!(
            user_pos > 0 && user_pos < tokens.len(),
            "user_pos={user_pos} out of bounds for len={}",
            tokens.len()
        );

        let mut detok = Vec::new();
        for &tok in &tokens[user_pos..] {
            let mut buf = [0u8; 64];
            let m = unsafe {
                ffi::llama_token_to_piece(
                    vocab,
                    tok,
                    buf.as_mut_ptr().cast(),
                    buf.len() as i32,
                    0,
                    true,
                )
            };
            if m > 0 {
                detok.extend_from_slice(&buf[..m as usize]);
            }
            if detok.len() >= "<|im_start|>user".len() {
                break;
            }
        }
        let text = String::from_utf8_lossy(&detok);
        assert!(
            text.starts_with("<|im_start|>user"),
            "detokenized tokens[{user_pos}..] started with {text:?}"
        );
    }
}
