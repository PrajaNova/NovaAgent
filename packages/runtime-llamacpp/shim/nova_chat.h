#pragma once

#include <stddef.h>
#include <stdint.h>
#include "llama.h"

#ifdef __cplusplus
extern "C" {
#endif

typedef struct nova_chat nova_chat;
typedef struct nova_turn nova_turn;

typedef struct {
    float    temperature;
    int32_t  top_k;
    float    top_p;
    uint32_t seed;
} nova_sampling;

// On failure: returns NULL (or -1) and, if err != NULL, sets *err to a message freed with nova_free_string.
nova_chat * nova_chat_init(const struct llama_model * model, char ** err);
void        nova_chat_free(nova_chat * chat);
nova_turn * nova_turn_begin(const nova_chat * chat, const struct llama_model * model,
                            const char * request_json, nova_sampling sampling, char ** err);
char *      nova_turn_prompt(const nova_turn * turn);
// The GBNF grammar the sampler uses for tool calls (empty when none).
char *      nova_turn_grammar(const nova_turn * turn);
// Replaces the tool-call grammar's text (same type, laziness and triggers) before sampling starts.
// Returns 0, or -1 with *err set; on failure the turn keeps its old grammar.
int32_t     nova_turn_set_grammar(nova_turn * turn, const struct llama_model * model,
                                  const char * grammar, char ** err);
int32_t     nova_turn_sample(nova_turn * turn, struct llama_context * ctx, char ** err);
char *      nova_turn_feed(nova_turn * turn, const char * text, char ** err);
char *      nova_turn_finish(nova_turn * turn, char ** err);
char *      nova_turn_message_starts(const nova_turn * turn, const llama_token * tokens,
                                     size_t n_tokens, char ** err);
void        nova_turn_free(nova_turn * turn);
void        nova_free_string(char * s);

#ifdef __cplusplus
}
#endif
