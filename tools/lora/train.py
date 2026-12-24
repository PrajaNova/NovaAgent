"""LoRA on LFM3-1.7B for NovaAgent tool calling. Loss only on the model's turn (target)."""
import json
import math
import os
import random
import sys
import time

import torch
from peft import LoraConfig, get_peft_model
from transformers import AutoModelForCausalLM, AutoTokenizer

DATA, OUT = sys.argv[1], sys.argv[2]
EPOCHS = float(sys.argv[3]) if len(sys.argv) > 3 else 2
RANK = int(sys.argv[4]) if len(sys.argv) > 4 else 16
LR, BS, ACC, WARM = 2e-4, 2, 8, 30
BASE = os.environ.get("LORA_BASE", "base")
dev = "mps" if torch.backends.mps.is_available() else "cpu"

tok = AutoTokenizer.from_pretrained(BASE)
model = AutoModelForCausalLM.from_pretrained(BASE, dtype=torch.bfloat16, trust_remote_code=True).to(dev)
model.config.use_cache = False
model = get_peft_model(model, LoraConfig(
    r=RANK, lora_alpha=2 * RANK, lora_dropout=0.05, bias="none", task_type="CAUSAL_LM",
    target_modules=["q_proj", "k_proj", "v_proj", "o_proj", "w1", "w2", "w3", "in_proj", "out_proj"]))
model.print_trainable_parameters()

rows = [json.loads(l) for l in open(DATA)]
# Hold out whole requests, not rounds.
reqs = sorted({r["request"] for r in rows})
random.Random(1).shuffle(reqs)
val_reqs = set(reqs[: max(1, len(reqs) // 20)])


def enc(r):
    p = tok(r["prompt"], add_special_tokens=False)["input_ids"]
    t = tok(r["target"], add_special_tokens=False)["input_ids"]
    return p + t, [-100] * len(p) + t


train = [enc(r) for r in rows if r["request"] not in val_reqs]
val = [enc(r) for r in rows if r["request"] in val_reqs]
print(f"train {len(train)} val {len(val)}", flush=True)


def batches(data, shuffle):
    idx = list(range(len(data)))
    if shuffle:
        random.shuffle(idx)
    # Bucket by length inside chunks so padding stays small.
    chunks = [sorted(idx[i:i + BS * 16], key=lambda j: len(data[j][0])) for i in range(0, len(idx), BS * 16)]
    bs = [c[i:i + BS] for c in chunks for i in range(0, len(c), BS)]
    if shuffle:
        random.shuffle(bs)
    for b in bs:
        n = max(len(data[j][0]) for j in b)
        ids = torch.full((len(b), n), tok.pad_token_id or 0)
        lab = torch.full((len(b), n), -100)
        att = torch.zeros((len(b), n), dtype=torch.long)
        for k, j in enumerate(b):
            x, y = data[j]
            ids[k, : len(x)] = torch.tensor(x)
            lab[k, : len(y)] = torch.tensor(y)
            att[k, : len(x)] = 1
        yield ids.to(dev), lab.to(dev), att.to(dev)


inner = model.base_model.model  # Lfm3ForCausalLM with LoRA layers injected


def target_loss(ids, lab, att):
    """Cross-entropy on target positions only: the lm_head runs on those rows, not on every token."""
    h = inner.model(input_ids=ids, attention_mask=att).last_hidden_state[:, :-1]
    y = lab[:, 1:]
    sel = y != -100
    logits = inner.lm_head(h[sel]).float()
    return torch.nn.functional.cross_entropy(logits, y[sel]), int(sel.sum())


def evaluate():
    model.eval()
    tot, n = 0.0, 0
    with torch.no_grad():
        for ids, lab, att in batches(val, False):
            loss, k = target_loss(ids, lab, att)
            tot += loss.item() * k
            n += k
    model.train()
    return tot / max(n, 1)


opt = torch.optim.AdamW([p for p in model.parameters() if p.requires_grad], lr=LR, weight_decay=0.0)
steps_per_epoch = math.ceil(len(train) / BS / ACC)
total = int(steps_per_epoch * EPOCHS)
sched = torch.optim.lr_scheduler.LambdaLR(
    opt, lambda s: min(1, (s + 1) / WARM) * 0.5 * (1 + math.cos(math.pi * min(s, total) / total)))
print(f"{total} optimizer steps", flush=True)
random.seed(0)
step, micro, t0, run = 0, 0, time.time(), 0.0
model.train()
while step < total:
    for ids, lab, att in batches(train, True):
        loss = target_loss(ids, lab, att)[0] / ACC
        loss.backward()
        run += loss.item()
        micro += 1
        if micro % ACC == 0:
            torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
            opt.step(); sched.step(); opt.zero_grad()
            step += 1
            if step % 10 == 0:
                print(f"step {step}/{total} loss {run / 10:.4f} lr {sched.get_last_lr()[0]:.2e} {time.time() - t0:.0f}s", flush=True)
                run = 0.0
            if step % 100 == 0 or step == total:
                print(f"step {step} val loss {evaluate():.4f}", flush=True)
            if step >= total:
                break
model.save_pretrained(OUT)
print("saved", OUT, flush=True)
