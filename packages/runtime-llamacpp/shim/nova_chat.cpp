#include "nova_chat.h"

#include "chat.h"
#include "common.h"
#include "json.h"
#include "sampling.h"

#include <cstdlib>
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

        const bool supports_tool_ref =
            common_chat_templates_source(chat->tmpls.get(), "").find("<additional_tools>") !=
            std::string::npos;

        common_json messages = common_json::array();
        for (const auto & orig : j.at("messages")) {
            if (orig.is_object() && orig.contains("tool_ref_content")) {
                common_json m = common_json::object();
                m["role"] = orig.at("role");
                if (orig.contains("tool_call_id")) {
                    m["tool_call_id"] = orig.at("tool_call_id");
                }
                if (orig.contains("name")) {
                    m["name"] = orig.at("name");
                }
                if (supports_tool_ref) {
                    m["content"] = orig.at("tool_ref_content");
                } else {
                    m["content"] = orig.at("content");
                }
                messages.push_back(std::move(m));
            } else {
                messages.push_back(orig);
            }
        }

        common_chat_templates_inputs inputs;
        inputs.messages = common_chat_msgs_parse_oaicompat(messages);
        std::vector<common_chat_tool> visible_tools;
        if (j.contains("tools")) {
            visible_tools = common_chat_tools_parse_oaicompat(j.at("tools"));
        }
        std::vector<common_chat_tool> callable_tools;
        if (j.contains("callable_tools") && j.at("callable_tools").is_array()) {
            callable_tools = common_chat_tools_parse_oaicompat(j.at("callable_tools"));
            if (!supports_tool_ref) {
                for (auto & tool : callable_tools) {
                    tool.defer_loading = false;
                }
            }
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
            bool has_deferred_callable = false;
            for (const auto & tool : callable_tools) {
                if (tool.defer_loading) {
                    has_deferred_callable = true;
                    break;
                }
            }
            common_chat_templates_inputs prompt_inputs = inputs;
            prompt_inputs.tools       = std::move(visible_tools);
            if (has_deferred_callable) {
                for (auto tool : callable_tools) {
                    bool in_visible = false;
                    for (const auto & vt : prompt_inputs.tools) {
                        if (vt.name == tool.name) {
                            in_visible = true;
                            break;
                        }
                    }
                    if (!in_visible) {
                        tool.defer_loading = true;
                        prompt_inputs.tools.push_back(std::move(tool));
                    }
                }
            }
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

} // extern "C"
