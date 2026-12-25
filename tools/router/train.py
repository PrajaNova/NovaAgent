"""Train the NovaAgent multi-label linear tool router using Python stdlib only.

Features (must match packages/nova-brain/src/router.rs identically):
  - Normalize: ASCII lowercase, non-ASCII-alphanumeric -> space, split on whitespace.
  - Signed FNV-1a 32-bit hashing into 8192 buckets:
      * word unigrams:  b"w:" + word           (weight 2.0)
      * word bigrams:   b"b:" + w1 + b"_" + w2 (weight 1.5)
      * char trigrams:  b"c:" + tri over " " + word + " " (weight 0.5)
  - L2-normalize the sparse feature vector.

Model:
  - One-vs-rest binary logistic regression, quantized to signed int8 per label with
    per-label f32 scale and f32 bias.
  - Binary format written to packages/nova-brain/src/router_weights.bin (~205 KB).
  - Parity vectors written to tools/router/parity.json for Rust unit tests.
"""

import json
import math
import random
import struct
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(Path(__file__).parent))
import data as router_data  # noqa: E402

MAGIC = b"NVRT"
VERSION = 1
NUM_BUCKETS = 8192
MAX_TOOLS = 3

UNIGRAM_W = 2.0
BIGRAM_W = 1.5
CHAR3_W = 0.5

WEIGHTS_OUT = ROOT / "packages" / "nova-brain" / "src" / "router_weights.bin"
PARITY_OUT = Path(__file__).parent / "parity.json"
DEFAULT_DATA = Path(__file__).parent / "dataset.jsonl"


def fnv1a_32(raw: bytes) -> int:
    h = 0x811C9DC5
    for b in raw:
        h ^= b
        h = (h * 0x01000193) & 0xFFFFFFFF
    return h


def tokenize(text: str) -> list[str]:
    out = []
    cur = []
    for ch in text:
        if "A" <= ch <= "Z":
            cur.append(chr(ord(ch) + 32))
        elif ("a" <= ch <= "z") or ("0" <= ch <= "9"):
            cur.append(ch)
        else:
            if cur:
                out.append("".join(cur))
                cur.clear()
    if cur:
        out.append("".join(cur))
    return out


def extract_features(text: str) -> list[tuple[int, float]]:
    words = tokenize(text)
    if not words:
        return []
    acc: dict[int, float] = {}
    mask = NUM_BUCKETS - 1

    def add(key: bytes, weight: float):
        h = fnv1a_32(key)
        bucket = h & mask
        sign = 1.0 if (h >> 31) == 0 else -1.0
        acc[bucket] = acc.get(bucket, 0.0) + sign * weight

    for w in words:
        wb = w.encode("ascii")
        add(b"w:" + wb, UNIGRAM_W)
        padded = b" " + wb + b" "
        for i in range(len(padded) - 2):
            add(b"c:" + padded[i : i + 3], CHAR3_W)

    for i in range(len(words) - 1):
        add(b"b:" + words[i].encode("ascii") + b"_" + words[i + 1].encode("ascii"), BIGRAM_W)

    norm_sq = sum(v * v for v in acc.values())
    if norm_sq <= 0.0:
        return []
    inv_norm = 1.0 / math.sqrt(norm_sq)
    return sorted((b, v * inv_norm) for b, v in acc.items() if v != 0.0)


def sigmoid(z: float) -> float:
    if z >= 0.0:
        return 1.0 / (1.0 + math.exp(-z))
    ez = math.exp(z)
    return ez / (1.0 + ez)


def train_label(
    features: list[list[tuple[int, float]]],
    targets: list[int],
    epochs: int = 18,
    lr0: float = 1.4,
    l2: float = 2e-5,
    pos_weight: float = 2.0,
    seed: int = 1,
) -> tuple[list[float], float]:
    """L2-regularized logistic regression with lazy scalar scaling (exact and fast)."""
    r = random.Random(seed)
    n = len(features)
    order = list(range(n))
    w = [0.0] * NUM_BUCKETS
    scale = 1.0
    bias = -2.5
    step = 0

    for _ in range(epochs):
        r.shuffle(order)
        for idx in order:
            step += 1
            feats = features[idx]
            if not feats:
                continue
            y = targets[idx]
            lr = lr0 / (1.0 + 0.00003 * step)

            dot = 0.0
            for b, val in feats:
                dot += w[b] * val
            z = bias + scale * dot
            p = sigmoid(z)
            err = (p - y) * (pos_weight if y == 1 else 1.0)

            # Lazy L2 decay on w via scalar multiplier.
            scale *= 1.0 - lr * l2
            if abs(scale) < 1e-4:
                for b in range(NUM_BUCKETS):
                    w[b] *= scale
                scale = 1.0

            g = -(lr * err) / scale
            for b, val in feats:
                w[b] += g * val
            bias -= lr * err

    if scale != 1.0:
        w = [v * scale for v in w]
    return w, bias


def quantize(w: list[float]) -> tuple[float, list[int]]:
    max_abs = max((abs(v) for v in w), default=0.0)
    if max_abs <= 1e-12:
        return 1.0, [0] * len(w)
    # Use float32-rounded scale so Python and Rust agree identically.
    q_scale = struct.unpack("<f", struct.pack("<f", max_abs / 127.0))[0]
    if q_scale == 0.0:
        return 1.0, [0] * len(w)
    inv = 1.0 / q_scale
    q_w = [max(-127, min(127, round(v * inv))) for v in w]
    return q_scale, q_w


def score_quantized(
    feats: list[tuple[int, float]],
    scales: list[float],
    biases: list[float],
    q_weights: list[list[int]],
) -> list[float]:
    if not feats:
        return [0.0] * len(scales)
    probs = []
    for l in range(len(scales)):
        row = q_weights[l]
        dot = 0.0
        for b, val in feats:
            dot += row[b] * val
        probs.append(sigmoid(biases[l] + scales[l] * dot))
    return probs


def predict_from_probs(
    probs: list[float], labels: list[str], threshold: float, max_tools: int = MAX_TOOLS
) -> list[str]:
    hits = [(i, p) for i, p in enumerate(probs) if p >= threshold]
    hits.sort(key=lambda x: (-x[1], x[0]))
    return [labels[i] for i, _ in hits[:max_tools]]


def eval_set(
    feats_list: list[list[tuple[int, float]]],
    golds: list[list[str]],
    labels: list[str],
    scales: list[float],
    biases: list[float],
    q_weights: list[list[int]],
    threshold: float,
):
    probs_all = [score_quantized(f, scales, biases, q_weights) for f in feats_list]
    tool_total = 0
    tool_covered = 0
    label_hits = 0
    label_total = 0
    no_tool_total = 0
    no_tool_fp = 0
    for probs, gold in zip(probs_all, golds):
        pred = predict_from_probs(probs, labels, threshold, MAX_TOOLS)
        if not gold:
            no_tool_total += 1
            if pred:
                no_tool_fp += 1
        else:
            tool_total += 1
            pred_set = set(pred)
            gold_set = set(gold)
            if gold_set.issubset(pred_set):
                tool_covered += 1
            label_hits += len(gold_set & pred_set)
            label_total += len(gold_set)
    return {
        "full_recall@3": tool_covered / max(1, tool_total),
        "label_recall@3": label_hits / max(1, label_total),
        "no_tool_fp": no_tool_fp / max(1, no_tool_total),
        "tool_covered": tool_covered,
        "tool_total": tool_total,
        "no_tool_fp_n": no_tool_fp,
        "no_tool_total": no_tool_total,
    }


def write_weights(
    path: Path,
    labels: list[str],
    threshold: float,
    scales: list[float],
    biases: list[float],
    q_weights: list[list[int]],
):
    buf = bytearray()
    buf.extend(MAGIC)
    buf.extend(struct.pack("<IIIfI", VERSION, NUM_BUCKETS, len(labels), threshold, MAX_TOOLS))
    for name in labels:
        nb = name.encode("utf-8")
        buf.extend(struct.pack("<H", len(nb)))
        buf.extend(nb)
    for sc, bi in zip(scales, biases):
        buf.extend(struct.pack("<ff", sc, bi))
    for row in q_weights:
        buf.extend(struct.pack(f"<{NUM_BUCKETS}b", *row))
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(buf)
    return len(buf)


def main():
    data_path = Path(sys.argv[1]) if len(sys.argv) > 1 else DEFAULT_DATA
    if not data_path.exists():
        print(f"{data_path} missing; generating...")
        examples = router_data.generate(42)
        with data_path.open("w", encoding="utf-8") as f:
            for ex in examples:
                f.write(json.dumps(ex, ensure_ascii=True) + "\n")
    else:
        examples = [json.loads(line) for line in data_path.read_text(encoding="utf-8").splitlines() if line.strip()]

    labels = router_data.LABELS
    r = random.Random(123)
    r.shuffle(examples)
    split = int(len(examples) * 0.85)
    train_ex = examples[:split]
    val_ex = examples[split:]
    print(f"Loaded {len(examples)} examples (train={len(train_ex)}, val={len(val_ex)}, labels={len(labels)})")

    train_feats = [extract_features(ex["text"]) for ex in train_ex]
    val_feats = [extract_features(ex["text"]) for ex in val_ex]
    val_golds = [ex["tools"] for ex in val_ex]

    scales = []
    biases = []
    q_weights = []
    for i, label in enumerate(labels):
        targets = [1 if label in ex["tools"] else 0 for ex in train_ex]
        pos = sum(targets)
        w, b = train_label(
            train_feats,
            targets,
            epochs=18,
            lr0=1.4,
            l2=2e-5,
            pos_weight=2.0,
            seed=100 + i,
        )
        qs, qw = quantize(w)
        b32 = struct.unpack("<f", struct.pack("<f", b))[0]
        scales.append(qs)
        biases.append(b32)
        q_weights.append(qw)
        if (i + 1) % 5 == 0 or i == len(labels) - 1:
            print(f"  trained {i + 1}/{len(labels)} (last={label}, pos={pos}, scale={qs:.5f}, bias={b32:.3f})")

    best = None
    best_th = 0.5
    # Pick the threshold maximizing full_recall@3 - 1.5 * no_tool_fp (prefer low FP).
    for k in range(25, 76, 5):
        th = k / 100.0
        m = eval_set(val_feats, val_golds, labels, scales, biases, q_weights, th)
        print(
            f"  th={th:.2f}: full_recall@3={m['full_recall@3']:.3f} ({m['tool_covered']}/{m['tool_total']}), "
            f"label_recall@3={m['label_recall@3']:.3f}, no_tool_fp={m['no_tool_fp']:.3f} ({m['no_tool_fp_n']}/{m['no_tool_total']})"
        )
        score = m["full_recall@3"] - 1.5 * m["no_tool_fp"]
        if best is None or score > best[0]:
            best = (score, m)
            best_th = th

    th32 = struct.unpack("<f", struct.pack("<f", best_th))[0]
    size = write_weights(WEIGHTS_OUT, labels, th32, scales, biases, q_weights)
    bm = best[1]
    print(
        f"Chosen threshold={th32:.2f} -> full_recall@3={bm['full_recall@3']:.3f}, "
        f"label_recall@3={bm['label_recall@3']:.3f}, no_tool_fp={bm['no_tool_fp']:.3f}"
    )
    print(f"Wrote {WEIGHTS_OUT} ({size} bytes, {size / 1024:.1f} KB)")

    parity_texts = [
        "",
        "!!!",
        "hi",
        "what is the capital of Japan",
        "turn on the back light",
        "flshlight off",
        "dim the screen and mute media volume",
        "open Wi-Fi settings",
        "turn off bluetooth",
        "how much battery is left",
        "set a 5 min timer and wake me up at 7 am",
        "save a note: buy AA batteries",
        "forget my home address",
        "every morning at 8, give me a briefing",
        "navigate to the train station",
        "open https://docs.python.org",
        "email deepak@example.org that the invoice is attached",
        "call Asha please",
        "in Swiggy, order a masala dosa",
        "find my screenshots and delete them",
        "check my calendar tomorrow and WhatsApp Asha the time",
        "PLAY JAZZ MIX ON YOUTUBE!!!",
        "what's on my screen right now",
        "read my unread notifications and reply to Asha",
        "pause the music, turn on dnd, and save a note",
    ]
    parity = []
    for text in parity_texts:
        feats = extract_features(text)
        probs = score_quantized(feats, scales, biases, q_weights)
        pred = predict_from_probs(probs, labels, th32, MAX_TOOLS)
        parity.append({
            "text": text,
            "probs": [round(p, 7) for p in probs],
            "predicted": pred,
        })
    PARITY_OUT.write_text(
        json.dumps({"labels": labels, "threshold": th32, "vectors": parity}, indent=2) + "\n",
        encoding="utf-8",
    )
    print(f"Wrote {PARITY_OUT} ({len(parity)} vectors)")


if __name__ == "__main__":
    main()
