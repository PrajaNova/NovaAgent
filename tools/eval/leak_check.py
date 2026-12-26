#!/usr/bin/env python3
"""Check retrieval search lines and examples for word-overlap leaks against eval sets.

Usage: python3 tools/eval/leak_check.py
Standard library only; takes no arguments. Prints flagged pairs and exits 1 if any.
"""

from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[2]
HELDOUT_FILES = [
    ("tools/eval/heldout.txt", True),
    ("tools/router/fresh.txt", False),
]
SKILLS_DIR = ROOT / "packages" / "skills"
RETRIEVAL_RS = ROOT / "packages" / "nova-brain" / "src" / "retrieval" / "mod.rs"


def normalize_words(text: str) -> list[str]:
    lowered = text.lower()
    cleaned = re.sub(r"[^a-z0-9\s]", "", lowered)
    return cleaned.split()


def load_eval_requests() -> list[tuple[str, str, list[str], set[str]]]:
    entries: list[tuple[str, str, list[str], set[str]]] = []
    for rel, has_group in HELDOUT_FILES:
        path = ROOT / rel
        for raw_line in path.read_text(encoding="utf-8").splitlines():
            line = raw_line.strip()
            if not line or line.startswith("#") or "|" not in line:
                continue
            if has_group:
                parts = line.split("|", 3)
                req = parts[1].strip()
                if " >> " in req:
                    sub_reqs = [p.strip() for p in req.split(" >> ") if p.strip()]
                else:
                    sub_reqs = [req]
            else:
                req = line.split("|", 1)[0].strip()
                sub_reqs = [req]
            for r in sub_reqs:
                words = normalize_words(r)
                if words:
                    entries.append((rel, r, words, set(words)))
    return entries


def extract_quoted_strings(block: str) -> list[str]:
    # Walk outside strings so URLs containing "https://" are never truncated as comments.
    strings: list[str] = []
    i = 0
    n = len(block)
    while i < n:
        ch = block[i]
        if ch == "/" and i + 1 < n and block[i + 1] == "/":
            newline = block.find("\n", i + 2)
            if newline == -1:
                break
            i = newline + 1
            continue
        if ch == '"':
            j = i + 1
            chars: list[str] = []
            while j < n:
                c = block[j]
                if c == "\\" and j + 1 < n:
                    chars.append(block[j + 1])
                    j += 2
                    continue
                if c == '"':
                    break
                chars.append(c)
                j += 1
            strings.append("".join(chars))
            i = j + 1
            continue
        i += 1
    return strings


def extract_rust_const_block(source: str, name: str) -> str:
    match = re.search(rf"const\s+{re.escape(name)}\s*:[^=]+=\s*&\[", source)
    if not match:
        raise RuntimeError(f"Could not find const {name} in {RETRIEVAL_RS}")
    start = match.end() - 1
    depth = 0
    in_string = False
    escaped = False
    for idx in range(start, len(source)):
        ch = source[idx]
        if in_string:
            if escaped:
                escaped = False
            elif ch == "\\":
                escaped = True
            elif ch == '"':
                in_string = False
            continue
        if ch == '"':
            in_string = True
        elif ch == "[":
            depth += 1
        elif ch == "]":
            depth -= 1
            if depth == 0:
                return source[start : idx + 1]
    raise RuntimeError(f"Unterminated const {name} in {RETRIEVAL_RS}")


def parse_tool_table(source: str, const_name: str, field: str) -> list[tuple[str, str]]:
    block = extract_rust_const_block(source, const_name)
    items: list[tuple[str, str]] = []
    pos = 0
    while True:
        match = re.search(r'"([^"]+)"\s*,\s*&\[', block[pos:])
        if not match:
            break
        tool = match.group(1)
        list_start = pos + match.end() - 1
        depth = 0
        in_string = False
        escaped = False
        list_end = -1
        for idx in range(list_start, len(block)):
            ch = block[idx]
            if in_string:
                if escaped:
                    escaped = False
                elif ch == "\\":
                    escaped = True
                elif ch == '"':
                    in_string = False
                continue
            if ch == '"':
                in_string = True
            elif ch == "[":
                depth += 1
            elif ch == "]":
                depth -= 1
                if depth == 0:
                    list_end = idx + 1
                    break
        if list_end == -1:
            raise RuntimeError(f"Unterminated slice for tool {tool} in {const_name}")
        inner = block[list_start:list_end]
        for s in extract_quoted_strings(inner):
            items.append((f"{const_name}:{tool} ({field})", s))
        pos = list_end
    return items


def load_candidates() -> list[tuple[str, str]]:
    candidates: list[tuple[str, str]] = []

    for skill_dir in sorted(SKILLS_DIR.iterdir()):
        if not skill_dir.is_dir():
            continue
        skill_md = skill_dir / "SKILL.md"
        if not skill_md.is_file():
            continue
        lines = skill_md.read_text(encoding="utf-8").splitlines()
        if not lines or lines[0].strip() != "---":
            continue
        for line in lines[1:]:
            if line.strip() == "---":
                break
            if ":" not in line:
                continue
            key, val = line.split(":", 1)
            key = key.strip()
            if key in ("examples", "search"):
                for item in val.split("|"):
                    item = item.strip()
                    if item:
                        candidates.append((f"skill:{skill_dir.name} ({key})", item))

    rust_src = RETRIEVAL_RS.read_text(encoding="utf-8")
    none_block = extract_rust_const_block(rust_src, "NONE_EXAMPLES")
    for s in extract_quoted_strings(none_block):
        candidates.append(("NONE_EXAMPLES (examples)", s))
    candidates.extend(parse_tool_table(rust_src, "TOOL_EXAMPLES", "examples"))
    candidates.extend(parse_tool_table(rust_src, "TOOL_SEARCH_TEXT", "search"))
    return candidates


def main() -> int:
    eval_requests = load_eval_requests()
    candidates = load_candidates()
    flagged: list[tuple[str, str, str, str, float, str]] = []

    for cand_src, cand_text in candidates:
        c_words = normalize_words(cand_text)
        c_set = set(c_words)
        if not c_set:
            continue
        for eval_file, eval_text, e_words, e_set in eval_requests:
            inter = len(c_set & e_set)
            union = len(c_set | e_set)
            jaccard = inter / union if union else 0.0
            reason = ""
            if jaccard >= 0.6:
                reason = f"jaccard={jaccard:.3f}"
            elif 1 <= len(c_words) <= 3 and c_words == e_words:
                reason = "short_exact_match"
            if reason:
                flagged.append((cand_src, cand_text, eval_file, eval_text, jaccard, reason))

    if flagged:
        print(f"LEAK CHECK FAILED: {len(flagged)} flagged pair(s) (checked {len(candidates)} lines vs {len(eval_requests)} eval requests):")
        for cand_src, cand_text, eval_file, eval_text, _j, reason in flagged:
            print(f"  [{reason}] {cand_src}: {cand_text!r}  <->  {eval_file}: {eval_text!r}")
        return 1

    print(f"LEAK CHECK OK: 0 flagged pairs (checked {len(candidates)} lines vs {len(eval_requests)} eval requests).")
    return 0


if __name__ == "__main__":
    sys.exit(main())
