#include "nova_chat.h"

#include "chat.h"
#include "common.h"
#include "json.h"
#include "sampling.h"
#include "mtmd.h"
#include "mtmd-helper.h"

#include <algorithm>
#include <cstdlib>
#include <functional>
#include <cstring>
#include <exception>
#include <memory>
#include <string>
#include <vector>

struct nova_chat {
    common_chat_templates_ptr tmpls;
};

struct nova_turn {
    common_chat_session       session;
    const llama_vocab *       vocab    = nullptr;
    common_chat_parser_params parse_params;
    std::string               prompt_text;
    std::vector<std::string>  stops;
    common_chat_msg_delimiters prompt_delimiters;
    bool                      use_prompt_override = false;
    std::string               raw_text;
    common_chat_msg           last_msg;
    common_sampler *          sampler  = nullptr;
    bool                      finished = false;
    std::string               grammar_text;
    common_params_sampling    sampling_params;

    nova_turn(const common_chat_templates *        tmpls,
              const llama_vocab *                  vocab_,
              const common_chat_templates_inputs & inputs)
        : session(tmpls, vocab_, inputs), vocab(vocab_) {
        last_msg.role                  = "assistant";
        parse_params.format            = session.format();
        parse_params.parser            = session.parser();
        parse_params.generation_prompt = common_chat_input_tokenize(vocab, session.generation_prompt());
    }

    ~nova_turn() {
        if (sampler) {
            common_sampler_free(sampler);
            sampler = nullptr;
        }
    }
};

static char * dup_cstr(const std::string & s) {
    char * out = static_cast<char *>(std::malloc(s.size() + 1));
    if (!out) {
        return nullptr;
    }
    std::memcpy(out, s.c_str(), s.size() + 1);
    return out;
}

static void set_err(char ** err, const std::string & msg) {
    if (err) {
        *err = dup_cstr(msg);
    }
}

static std::string msg_to_json(const common_chat_msg & msg) {
    common_json calls = common_json::array();
    for (const auto & tc : msg.tool_calls) {
        common_json item = common_json::object();
        item["name"]      = tc.name;
        item["arguments"] = tc.arguments;
        calls.push_back(std::move(item));
    }
    common_json out = common_json::object();
    out["content"]    = msg.content;
    out["reasoning"]  = msg.reasoning_content;
    out["tool_calls"] = std::move(calls);
    return out.dump_safe();
}

extern "C" {

nova_chat * nova_chat_init(const struct llama_model * model, char ** err) {
    try {
        if (!model) {
            set_err(err, "model is null");
            return nullptr;
        }
        auto chat = std::make_unique<nova_chat>();
        chat->tmpls = common_chat_templates_init(model, "");
        if (!chat->tmpls) {
            set_err(err, "common_chat_templates_init returned null");
            return nullptr;
        }
        return chat.release();
    } catch (const std::exception & e) {
        set_err(err, e.what());
        return nullptr;
    } catch (...) {
        set_err(err, "unknown C++ exception in nova_chat_init");
        return nullptr;
    }
}

void nova_chat_free(nova_chat * chat) {
    try {
        delete chat;
    } catch (...) {
    }
}

nova_turn * nova_turn_begin(const nova_chat * chat, const struct llama_model * model,
                            const char * request_json, nova_sampling sampling, char ** err) {
    try {
        if (!chat || !chat->tmpls || !model || !request_json) {
            set_err(err, "invalid argument to nova_turn_begin");
            return nullptr;
        }

        common_json j = common_json::parse(std::string(request_json));
        if (!j.is_object()) {
            set_err(err, "request_json must be a JSON object");
            return nullptr;
        }

        common_chat_templates_inputs inputs;
        inputs.messages = common_chat_msgs_parse_oaicompat(j.at("messages"));
        std::vector<common_chat_tool> visible_tools;
        if (j.contains("tools")) {
            visible_tools = common_chat_tools_parse_oaicompat(j.at("tools"));
        }
        std::vector<common_chat_tool> callable_tools;
        if (j.contains("callable_tools") && j.at("callable_tools").is_array()) {
            callable_tools = common_chat_tools_parse_oaicompat(j.at("callable_tools"));
        }
        bool call_only_callable = j.value("call_only_callable", false);
        std::string tool_choice_str = j.value("tool_choice", "auto");
        if (call_only_callable && !callable_tools.empty()) {
            inputs.tools       = callable_tools;
            inputs.tool_choice = (tool_choice_str == "required")
                ? COMMON_CHAT_TOOL_CHOICE_REQUIRED
                : COMMON_CHAT_TOOL_CHOICE_AUTO;
        } else {
            inputs.tools = visible_tools;
            for (const auto & tool : callable_tools) {
                inputs.tools.push_back(tool);
            }
            inputs.tool_choice = COMMON_CHAT_TOOL_CHOICE_AUTO;
        }
        inputs.enable_thinking       = j.value("enable_thinking", false);
        inputs.reasoning_format      = COMMON_REASONING_FORMAT_AUTO;
        inputs.parallel_tool_calls   = false;
        inputs.add_generation_prompt = true;

        const llama_vocab * vocab = llama_model_get_vocab(model);
        if (!vocab) {
            set_err(err, "llama_model_get_vocab returned null");
            return nullptr;
        }

        auto turn = std::make_unique<nova_turn>(chat->tmpls.get(), vocab, inputs);
        if (!callable_tools.empty()) {
            common_chat_templates_inputs prompt_inputs = inputs;
            prompt_inputs.tools       = std::move(visible_tools);
            prompt_inputs.tool_choice = COMMON_CHAT_TOOL_CHOICE_AUTO;
            auto applied_prompt = common_chat_templates_apply(chat->tmpls.get(), prompt_inputs);
            turn->prompt_text         = applied_prompt.prompt.str();
            turn->stops               = std::move(applied_prompt.additional_stops);
            turn->prompt_delimiters   = std::move(applied_prompt.message_delimiters);
            turn->prompt_delimiters.tokenize(vocab);
            turn->use_prompt_override = true;
        }

        common_params_sampling sp;
        sp.temp  = sampling.temperature;
        sp.top_k = sampling.top_k;
        sp.top_p = sampling.top_p;
        sp.seed  = sampling.seed;
        turn->session.apply_sampling(sp);
        turn->grammar_text = sp.grammar.grammar;

        sp.reasoning_budget_tokens = -1;
        const std::string & start_tag = turn->session.thinking_start_tag();
        if (!start_tag.empty()) {
            sp.reasoning_budget_start = common_tokenize(vocab, start_tag, false, true);
        }
        for (const std::string & end_tag : turn->session.thinking_end_tags()) {
            if (!end_tag.empty()) {
                sp.reasoning_budget_end.push_back(common_tokenize(vocab, end_tag, false, true));
            }
        }

        turn->sampling_params = sp;
        turn->sampler = common_sampler_init(model, sp);
        if (!turn->sampler) {
            set_err(err, "common_sampler_init returned null (grammar may have failed to parse)");
            return nullptr;
        }

        return turn.release();
    } catch (const std::exception & e) {
        set_err(err, e.what());
        return nullptr;
    } catch (...) {
        set_err(err, "unknown C++ exception in nova_turn_begin");
        return nullptr;
    }
}

char * nova_turn_prompt(const nova_turn * turn) {
    try {
        if (!turn) {
            return nullptr;
        }
        common_json stops = common_json::array();
        const auto & src_stops = turn->use_prompt_override ? turn->stops : turn->session.additional_stops();
        for (const auto & s : src_stops) {
            stops.push_back(s);
        }
        common_json out = common_json::object();
        out["prompt"] = turn->use_prompt_override ? turn->prompt_text : turn->session.prompt().str();
        out["stops"]  = std::move(stops);
        return dup_cstr(out.dump_safe());
    } catch (...) {
        return nullptr;
    }
}

char * nova_turn_grammar(const nova_turn * turn) {
    try {
        if (!turn) {
            return nullptr;
        }
        return dup_cstr(turn->grammar_text);
    } catch (...) {
        return nullptr;
    }
}

int32_t nova_turn_set_grammar(nova_turn * turn, const struct llama_model * model,
                              const char * grammar, char ** err) {
    try {
        if (!turn || !model || !grammar) {
            set_err(err, "invalid argument to nova_turn_set_grammar");
            return -1;
        }
        if (turn->sampling_params.grammar.grammar.empty()) {
            set_err(err, "nova_turn_set_grammar: the turn has no tool-call grammar");
            return -1;
        }
        // Keeps the grammar's type, laziness and triggers; only its text changes.
        common_params_sampling sp = turn->sampling_params;
        sp.grammar.grammar        = grammar;
        common_sampler * sampler  = common_sampler_init(model, sp);
        if (!sampler) {
            set_err(err, "common_sampler_init returned null (grammar may have failed to parse)");
            return -1;
        }
        if (turn->sampler) {
            common_sampler_free(turn->sampler);
        }
        turn->sampler         = sampler;
        turn->sampling_params = std::move(sp);
        turn->grammar_text    = grammar;
        return 0;
    } catch (const std::exception & e) {
        set_err(err, e.what());
        return -1;
    } catch (...) {
        set_err(err, "unknown C++ exception in nova_turn_set_grammar");
        return -1;
    }
}

int32_t nova_turn_sample(nova_turn * turn, struct llama_context * ctx, char ** err) {
    try {
        if (!turn || !turn->sampler || !ctx) {
            set_err(err, "invalid argument to nova_turn_sample");
            return -1;
        }
        llama_token tok = common_sampler_sample(turn->sampler, ctx, -1);
        common_sampler_accept(turn->sampler, tok, true);
        return static_cast<int32_t>(tok);
    } catch (const std::exception & e) {
        set_err(err, e.what());
        return -1;
    } catch (...) {
        set_err(err, "unknown C++ exception in nova_turn_sample");
        return -1;
    }
}

char * nova_turn_feed(nova_turn * turn, const char * text, char ** err) {
    try {
        if (!turn || !text) {
            set_err(err, "invalid argument to nova_turn_feed");
            return nullptr;
        }
        if (turn->finished) {
            set_err(err, "nova_turn_feed called after finish");
            return nullptr;
        }
        // ponytail: re-tokenizes raw_text on each chunk (O(n^2) over reply length) because
        // llama.cpp's PEG parser matches special tags (<tool_call>, <think>) by token ID, not text,
        // and nova_turn_feed receives text that may split a tag across calls. Upgrade path: pass
        // (piece, token_id) pairs across the C boundary instead of text-only feed.
        turn->raw_text.append(text);
        common_chat_input input = common_chat_input_tokenize(turn->vocab, turn->raw_text);
        common_chat_msg   msg   = common_chat_parse(input, true, turn->parse_params);
        if (!msg.empty()) {
            turn->last_msg = std::move(msg);
        }
        return dup_cstr(msg_to_json(turn->last_msg));
    } catch (const std::exception & e) {
        set_err(err, e.what());
        return nullptr;
    } catch (...) {
        set_err(err, "unknown C++ exception in nova_turn_feed");
        return nullptr;
    }
}

char * nova_turn_finish(nova_turn * turn, char ** err) {
    try {
        if (!turn) {
            set_err(err, "invalid argument to nova_turn_finish");
            return nullptr;
        }
        if (turn->finished) {
            set_err(err, "nova_turn_finish called twice");
            return nullptr;
        }
        turn->finished = true;
        common_chat_input input = common_chat_input_tokenize(turn->vocab, turn->raw_text);
        common_chat_msg   msg   = common_chat_parse(input, false, turn->parse_params);
        if (!msg.empty()) {
            turn->last_msg = std::move(msg);
        }
        return dup_cstr(msg_to_json(turn->last_msg));
    } catch (const std::exception & e) {
        set_err(err, e.what());
        return nullptr;
    } catch (...) {
        set_err(err, "unknown C++ exception in nova_turn_finish");
        return nullptr;
    }
}

char * nova_turn_message_starts(const nova_turn * turn, const llama_token * tokens,
                                size_t n_tokens, char ** err) {
    try {
        if (!turn || (!tokens && n_tokens > 0)) {
            set_err(err, "invalid argument to nova_turn_message_starts");
            return nullptr;
        }
        std::vector<llama_token> tok_vec;
        if (n_tokens > 0) {
            tok_vec.assign(tokens, tokens + n_tokens);
        }
        const auto & delims = turn->use_prompt_override
            ? turn->prompt_delimiters
            : turn->session.message_delimiters();
        common_chat_msg_spans spans = delims.split(tok_vec);
        common_json out = common_json::array();
        for (const auto & span : spans.spans) {
            if (!span.valid()) {
                continue;
            }
            const char * role = common_chat_role_to_string(span.role);
            if (!role || role[0] == '\0') {
                continue;
            }
            common_json entry = common_json::object();
            entry["role"] = role;
            entry["pos"]  = span.pos;
            out.push_back(std::move(entry));
        }
        return dup_cstr(out.dump_safe());
    } catch (const std::exception & e) {
        set_err(err, e.what());
        return nullptr;
    } catch (...) {
        set_err(err, "unknown C++ exception in nova_turn_message_starts");
        return nullptr;
    }
}

void nova_turn_free(nova_turn * turn) {
    try {
        delete turn;
    } catch (...) {
    }
}

void nova_free_string(char * s) {
    std::free(s);
}


struct nova_media {
    const llama_model *  model = nullptr;
    mtmd::context_ptr    mctx;
    common_chat_templates_ptr tmpls;
};

nova_media * nova_media_init(const struct llama_model * model, const char * mmproj_path, int32_t n_threads,
                             int32_t image_max_tokens, char ** err) {
    try {
        if (!model || !mmproj_path) {
            set_err(err, "nova_media_init: model and mmproj path are required");
            return nullptr;
        }
        mtmd_context_params p = mtmd_context_params_default();
        p.use_gpu       = false;
        p.print_timings = false;
        p.n_threads     = n_threads > 0 ? n_threads : 4;
        p.warmup        = false;
        if (image_max_tokens > 0) {
            p.image_max_tokens = image_max_tokens;
        }
        auto media   = std::make_unique<nova_media>();
        media->model = model;
        media->mctx.reset(mtmd_init_from_file(mmproj_path, model, p));
        if (!media->mctx) {
            set_err(err, std::string("failed to load projector ") + mmproj_path);
            return nullptr;
        }
        media->tmpls = common_chat_templates_init(model, "");
        return media.release();
    } catch (const std::exception & e) {
        set_err(err, e.what());
        return nullptr;
    } catch (...) {
        set_err(err, "unknown C++ exception in nova_media_init");
        return nullptr;
    }
}

void nova_media_free(nova_media * media) {
    try {
        delete media;
    } catch (...) {
    }
}

const char * nova_media_marker(void) {
    return mtmd_default_marker();
}

int32_t nova_media_eval(nova_media * media, struct llama_context * ctx, const char * prompt_tail,
                        const char * const * media_paths, size_t n_media, int32_t n_past, int32_t n_batch,
                        int32_t * new_n_past, char ** err) {
    try {
        if (!media || !ctx || !prompt_tail || (n_media > 0 && !media_paths)) {
            set_err(err, "nova_media_eval: bad arguments");
            return -1;
        }
        std::vector<mtmd::bitmap_ptr> owned;
        std::vector<const mtmd_bitmap *> bitmaps;
        for (size_t i = 0; i < n_media; i++) {
            auto w = mtmd_helper_bitmap_init_from_file(media->mctx.get(), media_paths[i], false,
                                                       mtmd_helper_init_opt_default());
            if (w.video_ctx) {
                mtmd_helper_video_free(w.video_ctx);
            }
            if (!w.bitmap) {
                set_err(err, std::string("cannot read media file ") + media_paths[i]);
                return -1;
            }
            owned.emplace_back(w.bitmap);
            bitmaps.push_back(w.bitmap);
        }
        mtmd_input_text text;
        text.text          = prompt_tail;
        text.text_len      = std::strlen(prompt_tail);
        text.add_special   = false;
        text.parse_special = true;
        mtmd::input_chunks_ptr chunks(mtmd_input_chunks_init());
        const int32_t rc = mtmd_tokenize(media->mctx.get(), chunks.get(), &text, bitmaps.data(), bitmaps.size());
        if (rc != 0) {
            set_err(err, "mtmd_tokenize failed (" + std::to_string(rc) + "): markers and media files must match");
            return -1;
        }
        llama_pos out = n_past;
        if (mtmd_helper_eval_chunks(media->mctx.get(), ctx, chunks.get(), n_past, 0, n_batch, true, &out) != 0) {
            set_err(err, "evaluating the media prompt failed");
            return -1;
        }
        *new_n_past = out;
        return 0;
    } catch (const std::exception & e) {
        set_err(err, e.what());
        return -1;
    } catch (...) {
        set_err(err, "unknown C++ exception in nova_media_eval");
        return -1;
    }
}

// Mono float samples from a RIFF/WAVE buffer (16-bit PCM or 32-bit float).
static bool wav_to_pcm(const char * data, size_t len, std::vector<float> & out) {
    auto u32 = [&](size_t at) {
        uint32_t v;
        std::memcpy(&v, data + at, 4);
        return v;
    };
    auto u16 = [&](size_t at) {
        uint16_t v;
        std::memcpy(&v, data + at, 2);
        return v;
    };
    if (len < 12 || std::memcmp(data, "RIFF", 4) != 0 || std::memcmp(data + 8, "WAVE", 4) != 0) {
        return false;
    }
    uint16_t fmt = 0, channels = 1, bits = 0;
    size_t pos = 12;
    while (pos + 8 <= len) {
        const uint32_t size = u32(pos + 4);
        const size_t body = pos + 8;
        if (std::memcmp(data + pos, "fmt ", 4) == 0 && body + 16 <= len) {
            fmt      = u16(body);
            channels = u16(body + 2);
            bits     = u16(body + 14);
        } else if (std::memcmp(data + pos, "data", 4) == 0) {
            const size_t n_bytes = std::min<size_t>(size, len - body);
            if (channels == 0) {
                return false;
            }
            if (fmt == 1 && bits == 16) {
                const size_t n = n_bytes / 2 / channels;
                out.resize(n);
                for (size_t i = 0; i < n; i++) {
                    int16_t s;
                    std::memcpy(&s, data + body + i * 2 * channels, 2);
                    out[i] = s / 32768.0f;
                }
                return true;
            }
            if (fmt == 3 && bits == 32) {
                const size_t n = n_bytes / 4 / channels;
                out.resize(n);
                for (size_t i = 0; i < n; i++) {
                    std::memcpy(&out[i], data + body + i * 4 * channels, 4);
                }
                return true;
            }
            return false;
        }
        pos = body + size + (size & 1);
    }
    return false;
}

int32_t nova_media_speak(nova_media * media, struct llama_context * ctx, const char * text, const char * voice,
                         float ** pcm, size_t * n_samples, int32_t * sample_rate, char ** err) {
    constexpr llama_seq_id SPEECH_SEQ = 1;
    llama_memory_t mem = ctx ? llama_get_memory(ctx) : nullptr;
    struct cleanup {
        llama_context * ctx;
        llama_memory_t  mem;
        ~cleanup() {
            if (ctx) {
                llama_set_embeddings(ctx, false);
            }
            if (mem) {
                llama_memory_seq_rm(mem, SPEECH_SEQ, -1, -1);
            }
        }
    } guard{ ctx, mem };
    try {
        if (!media || !ctx || !text || !pcm || !n_samples || !sample_rate) {
            set_err(err, "nova_media_speak: bad arguments");
            return -1;
        }
        mtmd_context * mctx = media->mctx.get();
        if (mtmd_gen_audio_get_info(mctx).type == MTMD_GEN_AUDIO_TYPE_NONE) {
            set_err(err, "this projector cannot speak");
            return -1;
        }
        std::string voice_name = voice ? voice : "";
        mtmd::bitmap_ptr speaker;
        if (mtmd_gen_audio_get_info(mctx).n_voices > 0) {
            if (voice_name.empty()) {
                voice_name = mtmd_gen_audio_voice_name(mctx, 0);
            }
            speaker.reset(mtmd_gen_audio_get_voice(mctx, voice_name.c_str()));
            if (!speaker) {
                set_err(err, "unknown voice " + voice_name);
                return -1;
            }
        }
        const std::string lang = "en";
        std::string prompt = common_chat_get_tts_prompt(media->tmpls.get(), text, lang, voice_name,
                                                        [&](const std::string & word) {
            char buf[512];
            return mtmd_gen_audio_g2p(mctx, word.c_str(), buf, sizeof(buf)) > 0 ? std::string(buf) : std::string();
        });
        if (prompt.empty()) {
            prompt = text;
        }
        llama_memory_seq_rm(mem, SPEECH_SEQ, -1, -1);
        llama_set_embeddings(ctx, true);

        mtmd_helper::gen_audio gen;
        gen.init(ctx, mctx);
        if (!gen.valid()) {
            set_err(err, "this context cannot generate audio");
            return -1;
        }
        mtmd_helper_gen_audio_inp inp = mtmd_helper_gen_audio_inp_default();
        inp.seq_id      = SPEECH_SEQ;
        inp.prompt      = prompt.c_str();
        inp.prompt_len  = prompt.size();
        inp.speaker_ref = speaker.get();
        inp.lang        = lang.c_str();
        if (gen.set_input(&inp) != 0) {
            set_err(err, "speech input failed");
            return -1;
        }
        for (;;) {
            const int32_t ret = gen.step_prompt(llama_n_batch(ctx));
            if (ret < 0) {
                set_err(err, "speech prompt failed");
                return -1;
            }
            if (ret == 0) {
                break;
            }
        }
        common_params_sampling sp;
        common_sampler_ptr smpl(common_sampler_init(media->model, sp));
        if (!smpl) {
            set_err(err, "speech sampler failed");
            return -1;
        }
        auto sample = [&]() {
            llama_token t = common_sampler_sample(smpl.get(), ctx, -1);
            common_sampler_accept(smpl.get(), t, true);
            return t;
        };
        const int max_frames = gen.max_frames(0);
        llama_token sampled = sample();
        const float * h = llama_get_embeddings_ith(ctx, -1);
        bool stop = false;
        for (int n = 0; !stop && n < max_frames; n++) {
            const float * h_next = nullptr;
            if (gen.step_gen(sampled, h, &h_next, &stop) != 0) {
                set_err(err, "speech generation failed");
                return -1;
            }
            if (!h_next) {
                break;
            }
            h       = h_next;
            sampled = sample();
        }
        int32_t      rate = 0;
        const char * data = nullptr;
        size_t       len  = 0;
        if (gen.get_output(&rate, &data, &len) != 0 || !data) {
            set_err(err, "speech output failed");
            return -1;
        }
        std::vector<float> samples;
        if (!wav_to_pcm(data, len, samples)) {
            set_err(err, "speech output is not a WAV this shim reads");
            return -1;
        }
        float * buf = static_cast<float *>(std::malloc(std::max<size_t>(samples.size(), 1) * sizeof(float)));
        if (!buf) {
            set_err(err, "out of memory");
            return -1;
        }
        std::memcpy(buf, samples.data(), samples.size() * sizeof(float));
        *pcm         = buf;
        *n_samples   = samples.size();
        *sample_rate = rate;
        return 0;
    } catch (const std::exception & e) {
        set_err(err, e.what());
        return -1;
    } catch (...) {
        set_err(err, "unknown C++ exception in nova_media_speak");
        return -1;
    }
}

void nova_free_pcm(float * pcm) {
    std::free(pcm);
}

} // extern "C"
