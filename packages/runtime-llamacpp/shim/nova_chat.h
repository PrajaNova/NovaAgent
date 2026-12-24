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

// Media (images, audio in, speech out) through llama.cpp's mtmd and a projector (mmproj) file.
typedef struct nova_media nova_media;

nova_media * nova_media_init(const struct llama_model * model, const char * mmproj_path, int32_t n_threads,
                             int32_t image_max_tokens, char ** err);
void         nova_media_free(nova_media * media);
// The marker that stands for one image or audio clip in a prompt.
const char * nova_media_marker(void);
// Evaluates prompt_tail (text from the first marker on, one marker per path in order) on seq 0 from n_past,
// with logits for the last token. Image and audio files are told apart by their contents. Returns 0, or -1 with *err.
int32_t      nova_media_eval(nova_media * media, struct llama_context * ctx, const char * prompt_tail,
                             const char * const * media_paths, size_t n_media, int32_t n_past, int32_t n_batch,
                             int32_t * new_n_past, char ** err);
// Speaks text in voice ("female"/"male", NULL or "" for the model default) on seq 1, which is emptied afterwards;
// seq 0 is not touched. *pcm (mono float samples) is freed with nova_free_pcm. Returns 0, or -1 with *err.
int32_t      nova_media_speak(nova_media * media, struct llama_context * ctx, const char * text, const char * voice,
                              float ** pcm, size_t * n_samples, int32_t * sample_rate, char ** err);
void         nova_free_pcm(float * pcm);

#ifdef __cplusplus
}
#endif
