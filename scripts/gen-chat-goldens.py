#!/usr/bin/env python3
"""Generate Qwen3.5 chat-template golden prompt fixtures from GGUF metadata.

Setup (venv outside the repo):
    python3 -m venv ~/bench-llamacpp/venv
    ~/bench-llamacpp/venv/bin/pip install jinja2 gguf

Run:
    ~/bench-llamacpp/venv/bin/python scripts/gen-chat-goldens.py

Reads `tokenizer.chat_template` from ~/bench-llamacpp/models/Qwen3.5-4B-Q4_0.gguf
and renders each core/crates/adapters/format-qwen/tests/fixtures/<name>.json
(an `nova_types::LlmRequest` serialized as JSON) to <name>.txt.
"""

from __future__ import annotations

import datetime
import json
import pathlib
import sys

from gguf import GGUFReader
from jinja2.sandbox import ImmutableSandboxedEnvironment

ROOT = pathlib.Path(__file__).resolve().parent.parent
FIXTURES_DIR = ROOT / "core/crates/adapters/format-qwen/tests/fixtures"
DEFAULT_MODEL = pathlib.Path.home() / "bench-llamacpp/models/Qwen3.5-4B-Q4_0.gguf"

TOOL_CALL_OPEN = "<tool_call>"
TOOL_CALL_CLOSE = "</tool_call>"


def read_chat_template(model_path: pathlib.Path) -> str:
    reader = GGUFReader(str(model_path))
    field = reader.fields.get("tokenizer.chat_template")
    if field is None:
        raise RuntimeError(f"tokenizer.chat_template missing in {model_path}")
    return bytes(field.parts[field.data[0]]).decode("utf-8")


def raise_exception(message: str) -> None:
    raise RuntimeError(message)


def strftime_now(fmt: str) -> str:
    return datetime.datetime.now().strftime(fmt)


def tojson_hf(value, ensure_ascii=False, indent=None, separators=None, sort_keys=False):
    # Matches HuggingFace transformers and llama.cpp common/jinja tojson defaults:
    # no HTML escaping, preserve key order, UTF-8 characters kept literal.
    return json.dumps(
        value,
        ensure_ascii=ensure_ascii,
        indent=indent,
        separators=separators,
        sort_keys=sort_keys,
    )


def build_env(template_src: str):
    env = ImmutableSandboxedEnvironment(trim_blocks=True, lstrip_blocks=True)
    env.filters["tojson"] = tojson_hf
    env.globals["raise_exception"] = raise_exception
    env.globals["strftime_now"] = strftime_now
    return env.from_string(template_src)


def tool_spec_to_openai(spec: dict) -> dict:
    props = {}
    required = []
    for p in spec.get("params", []):
        ptype = "integer" if p.get("param_type") == "Int" else "string"
        prop = {
            "type": ptype,
            "description": p.get("description", ""),
        }
        if p.get("param_type") == "Enum":
            prop["enum"] = list(p.get("enum_values", []))
        props[p["name"]] = prop
        if p.get("required"):
            required.append(p["name"])
    return {
        "type": "function",
        "function": {
            "name": spec["name"],
            "description": spec.get("description", ""),
            "parameters": {
                "type": "object",
                "properties": props,
                "required": required,
            },
        },
    }


def try_parse_tool_call(text: str) -> dict | None:
    t = text.strip()
    if not (t.startswith(TOOL_CALL_OPEN) and t.endswith(TOOL_CALL_CLOSE)):
        return None
    inner = t[len(TOOL_CALL_OPEN) : -len(TOOL_CALL_CLOSE)].strip()
    try:
        obj = json.loads(inner)
    except json.JSONDecodeError:
        return None
    if not isinstance(obj, dict) or set(obj.keys()) != {"name", "arguments"}:
        return None
    if not isinstance(obj["name"], str) or not isinstance(obj["arguments"], dict):
        return None
    return obj


def request_to_template_args(req: dict) -> dict:
    messages: list[dict] = []
    system = req.get("system")
    if system is not None and system.strip() != "":
        messages.append({"role": "system", "content": system})

    for turn in req.get("history", []):
        role = turn["role"]
        text = turn["text"]
        if role == "User":
            if turn.get("tool") is not None:
                messages.append({"role": "tool", "content": text})
            else:
                messages.append({"role": "user", "content": text})
        elif role == "Model":
            call = try_parse_tool_call(text)
            if call is not None:
                messages.append(
                    {
                        "role": "assistant",
                        "content": "",
                        "tool_calls": [{"type": "function", "function": call}],
                    }
                )
            else:
                messages.append({"role": "assistant", "content": text})
        else:
            raise ValueError(f"Unknown LlmRole: {role!r}")

    user_text = req.get("user", "")
    if req.get("user_tool") is not None:
        messages.append({"role": "tool", "content": user_text})
    elif user_text != "":
        messages.append({"role": "user", "content": user_text})

    tools = [tool_spec_to_openai(t) for t in req.get("tools", [])]
    return {
        "messages": messages,
        "tools": tools if tools else None,
        "add_generation_prompt": True,
        "enable_thinking": req.get("thinking_tokens", 0) > 0,
    }


def main() -> int:
    model_path = pathlib.Path(sys.argv[1]) if len(sys.argv) > 1 else DEFAULT_MODEL
    template_src = read_chat_template(model_path)
    template = build_env(template_src)

    json_files = sorted(FIXTURES_DIR.glob("*.json"))
    if not json_files:
        print(f"No fixture JSON files found in {FIXTURES_DIR}", file=sys.stderr)
        return 1

    for json_path in json_files:
        req = json.loads(json_path.read_text(encoding="utf-8"))
        rendered = template.render(**request_to_template_args(req))
        out_path = json_path.with_suffix(".txt")
        out_path.write_text(rendered, encoding="utf-8")
        print(f"wrote {out_path.relative_to(ROOT)} ({len(rendered)} bytes)")

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
