#!/usr/bin/env bash
# Serves a GGUF model from this Mac so NovaAgent on the phone can use it as its hosted model (fast tool tests).
#
#   scripts/mac-llama-server.sh [path/to/model.gguf] [extra llama-server flags, e.g. -v]
#
# Default model: the phone's default, ~/bench-llamacpp/models/qwen35-2b-q40.gguf.
# The model name to type in NovaAgent is the file name without .gguf (printed below).
# Default: on the Mac's Wi-Fi address, so the phone connects without a cable:
#   NovaAgent → Settings → Connect local LLM → http://<mac-ip>:8080/v1
# LLAMA_HOST=127.0.0.1 keeps it off the network and uses adb reverse over USB instead.
set -euo pipefail

MODEL="${1:-${LLAMA_MODEL:-$HOME/bench-llamacpp/models/qwen35-2b-q40.gguf}}"
shift $(( $# > 0 ? 1 : 0 ))
[[ -f "$MODEL" ]] || { echo "No model file at $MODEL" >&2; exit 1; }
ALIAS="${LLAMA_ALIAS:-$(basename "$MODEL" .gguf)}"
SRC="${LLAMA_SRC:-$HOME/bench-llamacpp/llama.cpp}"
BUILD="${LLAMA_BUILD:-$HOME/bench-llamacpp/build-mac}"
PORT="${LLAMA_PORT:-8080}"
HOST="${LLAMA_HOST:-$(ipconfig getifaddr en0 || ipconfig getifaddr en1)}"
CMAKE_BIN="${CMAKE_BIN:-$HOME/.avm/tools/android/37.2/sdk/cmake/3.22.1/bin}"
export PATH="$CMAKE_BIN:$PATH"

if [[ ! -x "$BUILD/bin/llama-server" ]]; then
  cmake -S "$SRC" -B "$BUILD" -G Ninja -DCMAKE_BUILD_TYPE=Release -DGGML_METAL=ON -DLLAMA_CURL=OFF
  cmake --build "$BUILD" --target llama-server -j
fi

if [[ "$HOST" == "127.0.0.1" ]]; then
  adb reverse "tcp:$PORT" "tcp:$PORT"
else
  echo "Anyone on this Wi-Fi can use this server while it runs (no key)."
fi
echo "NovaAgent → Connect local LLM: URL http://$HOST:$PORT/v1, model name $ALIAS"
exec "$BUILD/bin/llama-server" -m "$MODEL" --jinja --alias "$ALIAS" --host "$HOST" --port "$PORT" -c 8192 "$@"
