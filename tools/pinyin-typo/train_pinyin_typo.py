#!/usr/bin/env python3
# SPDX-License-Identifier: LGPL-2.1-or-later
"""
Train, export, quantize, and evaluate a Touch-Aware 26-key Full-Pinyin Typo Correction
model (PinyinTypoNet, INT8 ONNX ~14-16 MB) on Google Colab A100 for fcitx5-android-mod
(Rime 白霜拼音 / 26-key QWERTY).
"""

import json
import math
import os
import random
import re
import time
import urllib.request
from pathlib import Path

os.environ["HF_HUB_DISABLE_IMPLICIT_TOKEN"] = "1"
os.environ["HF_HUB_DISABLE_PROGRESS_BARS"] = "1"
os.environ["TOKENIZERS_PARALLELISM"] = "false"

try:
    import google.colab.userdata as _ud
    _ud.get = lambda _k: None
except Exception:
    pass

import numpy as np
import onnx
import onnxruntime as ort
from onnxruntime.quantization import QuantType, quantize_dynamic
from pypinyin import Style, lazy_pinyin
import torch
import torch.nn as nn
import torch.nn.functional as F
from torch.utils.data import DataLoader, IterableDataset
from datasets import load_dataset


WORK_DIR = Path("/content/ime_typo_work")
OUT_DIR = WORK_DIR / "output"
WORK_DIR.mkdir(parents=True, exist_ok=True)
OUT_DIR.mkdir(parents=True, exist_ok=True)

SEED = 2026
random.seed(SEED)
np.random.seed(SEED)
torch.manual_seed(SEED)

# Vocabulary for char_ids: 0..25 = a..z, 26 = ', 27 = PAD
APOS_ID = 26
PAD_ID = 27
CHAR_VOCAB_SIZE = 28

# Output heads:
# sub_logits: 0..25 = a..z, 26 = ', 27 = DELETE
SUB_DELETE_ID = 27
SUB_CLASSES = 28

# ins_logits: 0 = NONE, 1..26 = insert a..z after position i
INS_NONE_ID = 0
INS_CLASSES = 27

MAX_SEQ_LEN = 48
D_MODEL = 384
N_LAYERS = 8
N_HEADS = 6
D_FF = 1536
DROPOUT = 0.05

# Exact TextKeyboard.Layout 2D QWERTY coordinates (key width=1.0, row height=1.0)
ROW0 = "qwertyuiop"  # centers x = 0.5..9.5, y = 0.5
ROW1 = "asdfghjkl"   # centers x = 1.0..9.0, y = 1.5
ROW2 = "zxcvbnm"     # centers x = 2.0..8.0, y = 2.5

KEY_CENTERS_NP = np.zeros((CHAR_VOCAB_SIZE, 2), dtype=np.float32)
for col, ch in enumerate(ROW0):
    KEY_CENTERS_NP[ord(ch) - 97] = [col + 0.5, 0.5]
for col, ch in enumerate(ROW1):
    KEY_CENTERS_NP[ord(ch) - 97] = [col + 1.0, 1.5]
for col, ch in enumerate(ROW2):
    KEY_CENTERS_NP[ord(ch) - 97] = [col + 2.0, 2.5]
# Neutral fallback coords for apostrophe / pad
KEY_CENTERS_NP[APOS_ID] = [5.0, 1.5]
KEY_CENTERS_NP[PAD_ID] = [5.0, 1.5]

# Precompute nearest neighbors for hard-neighbor swaps
NEIGHBORS: list[list[int]] = []
for i in range(26):
    dists = []
    for j in range(26):
        if i == j:
            continue
        d = float(np.linalg.norm(KEY_CENTERS_NP[i] - KEY_CENTERS_NP[j]))
        if d <= 1.55:
            dists.append((d, j))
    dists.sort()
    NEIGHBORS.append([j for _, j in dists])


def hit_test_qwerty(tx: float, ty: float) -> tuple[int, float, float]:
    """Map continuous touch point (tx, ty) into TextKeyboard key box and local (dx, dy)."""
    row = int(np.clip(math.floor(ty), 0, 2))
    if row == 0:
        col = int(np.clip(math.floor(tx), 0, 9))
        ch = ROW0[col]
        cx, cy = col + 0.5, 0.5
    elif row == 1:
        col = int(np.clip(math.floor(tx - 0.5), 0, 8))
        ch = ROW1[col]
        cx, cy = col + 1.0, 1.5
    else:
        col = int(np.clip(math.floor(tx - 1.5), 0, 6))
        ch = ROW2[col]
        cx, cy = col + 2.0, 2.5
    dx = float(np.clip(tx - cx, -0.58, 0.58))
    dy = float(np.clip(ty - cy, -0.58, 0.58))
    return ord(ch) - 97, dx, dy


HANZI_CLAUSE_RE = re.compile(r"[\u4e00-\u9fff]{2,18}")
PURE_ASCII_RE = re.compile(r"^[a-z]{2,44}$")


def hanzi_to_pinyin(clause: str) -> str | None:
    syls = lazy_pinyin(clause, style=Style.NORMAL, v_to_u=False, errors="ignore")
    if len(syls) != len(clause):
        return None
    syls = [s.lower().replace("ü", "v") for s in syls]
    joined = "".join(syls)
    if not PURE_ASCII_RE.match(joined):
        return None
    return " ".join(syls)


def fetch_rime_frost_phrases() -> list[str]:
    frost_cache = WORK_DIR / "rime_frost_pinyin.txt"
    if frost_cache.exists():
        with open(frost_cache, "r", encoding="utf-8") as f:
            lines = [ln.strip() for ln in f if ln.strip()]
        print(f"  Using cached rime-frost phrases: {len(lines):,}", flush=True)
        return lines

    print("  Fetching gaboolic/rime-frost dictionaries...", flush=True)
    phrases: list[str] = []
    dict_files = ["8105.dict.yaml", "base.dict.yaml", "ext.dict.yaml"]
    for name in dict_files:
        url = f"https://raw.githubusercontent.com/gaboolic/rime-frost/master/cn_dicts/{name}"
        try:
            with urllib.request.urlopen(url, timeout=30) as resp:
                text = resp.read().decode("utf-8", errors="ignore")
            in_body = False
            cnt = 0
            for raw in text.splitlines():
                if not in_body:
                    if raw.strip() == "...":
                        in_body = True
                    continue
                if not raw or raw.startswith("#"):
                    continue
                parts = raw.split("\t")
                if len(parts) < 2:
                    continue
                word, py_raw = parts[0].strip(), parts[1].strip().lower()
                if len(word) < 2 or len(word) > 12:
                    continue
                py_syls = py_raw.replace("ü", "v")
                py_compact = py_syls.replace(" ", "")
                if not PURE_ASCII_RE.match(py_compact):
                    continue
                weight = 1
                if len(parts) >= 3:
                    try:
                        weight = max(1, int(float(parts[2])))
                    except ValueError:
                        weight = 1
                rep = 1
                if weight >= 10000:
                    rep = 4
                elif weight >= 1000:
                    rep = 3
                elif weight >= 100:
                    rep = 2
                for _ in range(rep):
                    phrases.append(py_syls)
                cnt += 1
            print(f"    -> {name}: {cnt:,} entries", flush=True)
        except Exception as e:
            print(f"    Warning fetching {name}: {e}", flush=True)

    with open(frost_cache, "w", encoding="utf-8") as f:
        for p in phrases:
            f.write(p + "\n")
    return phrases


def build_pinyin_corpus():
    train_file = WORK_DIR / "pinyin_train.txt"
    val_file = WORK_DIR / "pinyin_val.txt"
    if train_file.exists() and val_file.exists():
        print("[1/5] Using cached pinyin_train.txt & pinyin_val.txt...", flush=True)
        with open(train_file, "r", encoding="utf-8") as f:
            train_list = [ln.strip() for ln in f if ln.strip()]
        with open(val_file, "r", encoding="utf-8") as f:
            val_list = [ln.strip() for ln in f if ln.strip()]
        print(f"  Train={len(train_list):,}, Val={len(val_list):,}", flush=True)
        return train_list, val_list

    print("[1/5] Building full-pinyin corpus from rime-frost + HF Chinese datasets...", flush=True)
    frost = fetch_rime_frost_phrases()

    sources = [
        ("YeungNLP/firefly-train-1.1M", ["input", "target"], 1_200_000),
        ("BelleGroup/train_3.5M_CN", ["conversations"], 1_800_000),
        ("BelleGroup/train_2M_CN", ["instruction", "output"], 1_200_000),
        ("wangrui6/Zhihu-KOL", ["INSTRUCTION", "RESPONSE"], 800_000),
        ("opencsg/chinese-fineweb-edu", ["text"], 800_000),
    ]

    clauses_py: list[str] = list(frost)
    val_seen = set()
    val_list: list[str] = []

    for repo, keys, max_clauses in sources:
        added = 0
        print(f"  Converting {repo} -> pinyin...", flush=True)
        try:
            ds = load_dataset(repo, split="train", streaming=True, token=False)
            for row in ds:
                texts = []
                for k in keys:
                    v = row.get(k)
                    if isinstance(v, str) and v:
                        texts.append(v)
                    elif isinstance(v, list):
                        for item in v:
                            if isinstance(item, dict):
                                t = item.get("value") or item.get("content")
                                if isinstance(t, str) and t:
                                    texts.append(t)
                for txt in texts:
                    for m in HANZI_CLAUSE_RE.finditer(txt):
                        clause = m.group(0)
                        if len(clause) < 2:
                            continue
                        py = hanzi_to_pinyin(clause)
                        if py is None:
                            continue
                        if len(val_list) < 10_000 and 4 <= len(clause) <= 12 and random.random() < 0.005:
                            if py not in val_seen:
                                val_seen.add(py)
                                val_list.append(py)
                                continue
                        clauses_py.append(py)
                        added += 1
                        if added >= max_clauses:
                            break
                    if added >= max_clauses:
                        break
                if added >= max_clauses:
                    break
        except Exception as e:
            print(f"  Warning on {repo}: {e}", flush=True)
        print(f"    -> {repo}: {added:,} pinyin clauses (total={len(clauses_py):,})", flush=True)

    # Also build combined multi-clause phrases from frost words (2-word phrases)
    if len(frost) > 1000:
        for _ in range(400_000):
            a = frost[random.randrange(len(frost))]
            b = frost[random.randrange(len(frost))]
            comb = a + " " + b
            if len(comb.replace(" ", "")) <= 44:
                clauses_py.append(comb)

    random.shuffle(clauses_py)
    with open(train_file, "w", encoding="utf-8") as ft:
        for p in clauses_py:
            ft.write(p + "\n")
    with open(val_file, "w", encoding="utf-8") as fv:
        for p in val_list:
            fv.write(p + "\n")
    print(f"  Saved train={len(clauses_py):,}, val={len(val_list):,}", flush=True)
    return clauses_py, val_list


def corrupt_pinyin_sample(raw_syls: str, rng: random.Random, force_mode: str | None = None):
    """
    Generate one training/eval example:
      returns (obs_ids, obs_xy, sub_target, ins_target, seq_len, category, clean_py)
    """
    if " " in raw_syls and force_mode is None and rng.random() < 0.08:
        # Occasionally preserve an apostrophe syllable separator (e.g. xi'an)
        parts = raw_syls.split(" ")
        split_at = rng.randint(1, len(parts) - 1)
        clean_py = "".join(parts[:split_at]) + "'" + "".join(parts[split_at:])
    else:
        clean_py = raw_syls.replace(" ", "")

    # Optional prefix truncation so incomplete tails are learned naturally
    if force_mode is None and len(clean_py) >= 5 and rng.random() < 0.25:
        cut = rng.randint(3, len(clean_py) - 1)
        clean_py = clean_py[:cut]

    n = len(clean_py)
    clean_ids = [APOS_ID if c == "'" else (ord(c) - 97) for c in clean_py]

    if force_mode is None:
        r = rng.random()
        if r < 0.25:
            mode = "clean"
        elif r < 0.78:
            mode = "gaussian_touch"
        elif r < 0.85:
            mode = "hard_neighbor"
        elif r < 0.91:
            mode = "transpose"
        elif r < 0.96:
            mode = "delete_extra"
        else:
            mode = "insert_omission"
    else:
        mode = force_mode

    obs_ids: list[int] = []
    obs_xy: list[tuple[float, float]] = []
    sub_tgt: list[int] = []
    ins_tgt: list[int] = []

    if mode == "clean":
        for cid in clean_ids:
            obs_ids.append(cid)
            dx = max(-0.36, min(0.36, rng.gauss(0.0, 0.14)))
            dy = max(-0.36, min(0.36, rng.gauss(0.0, 0.14)))
            obs_xy.append((dx, dy))
            sub_tgt.append(cid)
            ins_tgt.append(INS_NONE_ID)

    elif mode == "gaussian_touch":
        # Pick 1..2 target typo strength (sigma) so single and multi-typos happen naturally
        sigma_x = rng.uniform(0.24, 0.40)
        sigma_y = rng.uniform(0.20, 0.34)
        alpha_positions = [idx for idx, cid in enumerate(clean_ids) if cid < 26]
        n_focus = 1 if rng.random() < 0.72 else min(2, len(alpha_positions))
        focus_pos = set(rng.sample(alpha_positions, n_focus)) if alpha_positions else set()
        for idx, cid in enumerate(clean_ids):
            if cid >= 26:
                obs_ids.append(cid)
                obs_xy.append((0.0, 0.0))
                sub_tgt.append(cid)
                ins_tgt.append(INS_NONE_ID)
                continue
            cx, cy = KEY_CENTERS_NP[cid]
            if idx in focus_pos:
                tx = float(cx) + rng.gauss(0.0, sigma_x)
                ty = float(cy) + rng.gauss(0.0, sigma_y)
                c_obs, dx, dy = hit_test_qwerty(tx, ty)
            else:
                dx = max(-0.32, min(0.32, rng.gauss(0.0, 0.13)))
                dy = max(-0.32, min(0.32, rng.gauss(0.0, 0.13)))
                c_obs = cid
            obs_ids.append(c_obs)
            obs_xy.append((dx, dy))
            sub_tgt.append(cid)
            ins_tgt.append(INS_NONE_ID)

    elif mode == "hard_neighbor":
        alpha_positions = [idx for idx, cid in enumerate(clean_ids) if cid < 26]
        n_err = 1 if rng.random() < 0.8 else min(2, len(alpha_positions))
        err_pos = set(rng.sample(alpha_positions, n_err)) if alpha_positions else set()
        for idx, cid in enumerate(clean_ids):
            if cid >= 26:
                obs_ids.append(cid)
                obs_xy.append((0.0, 0.0))
                sub_tgt.append(cid)
                ins_tgt.append(INS_NONE_ID)
                continue
            if idx in err_pos and NEIGHBORS[cid]:
                # Pick among top-3 nearest neighbors
                pool = NEIGHBORS[cid][:3]
                c_obs = rng.choice(pool)
                # Subtle bias toward intended key or near-center (works even without touch)
                cx_t, cy_t = KEY_CENTERS_NP[cid]
                cx_o, cy_o = KEY_CENTERS_NP[c_obs]
                bias = rng.uniform(0.15, 0.45)
                dx = float(np.clip((cx_t - cx_o) * bias + rng.gauss(0.0, 0.1), -0.52, 0.52))
                dy = float(np.clip((cy_t - cy_o) * bias + rng.gauss(0.0, 0.1), -0.52, 0.52))
            else:
                c_obs = cid
                dx = max(-0.30, min(0.30, rng.gauss(0.0, 0.12)))
                dy = max(-0.30, min(0.30, rng.gauss(0.0, 0.12)))
            obs_ids.append(c_obs)
            obs_xy.append((dx, dy))
            sub_tgt.append(cid)
            ins_tgt.append(INS_NONE_ID)

    elif mode == "transpose" and n >= 3:
        # Swap two distinct adjacent letters
        cands = [i for i in range(n - 1) if clean_ids[i] < 26 and clean_ids[i + 1] < 26 and clean_ids[i] != clean_ids[i + 1]]
        if not cands:
            return corrupt_pinyin_sample(raw_syls, rng, force_mode="hard_neighbor")
        k = rng.choice(cands)
        for idx in range(n):
            if idx == k:
                c_obs = clean_ids[k + 1]
                sub_tgt.append(clean_ids[k])
            elif idx == k + 1:
                c_obs = clean_ids[k]
                sub_tgt.append(clean_ids[k + 1])
            else:
                c_obs = clean_ids[idx]
                sub_tgt.append(clean_ids[idx])
            obs_ids.append(c_obs)
            obs_xy.append((max(-0.3, min(0.3, rng.gauss(0.0, 0.13))),
                           max(-0.3, min(0.3, rng.gauss(0.0, 0.13)))))
            ins_tgt.append(INS_NONE_ID)

    elif mode == "delete_extra" and n >= 3 and n < MAX_SEQ_LEN - 1:
        # Accidental double-tap or stray neighbor tap inserted at position k
        k = rng.randrange(n + 1)
        if k > 0 and clean_ids[k - 1] < 26 and rng.random() < 0.65:
            extra = clean_ids[k - 1]
        else:
            ref = clean_ids[min(k, n - 1)]
            if ref >= 26:
                ref = next((c for c in clean_ids if c < 26), 0)
            extra = rng.choice(NEIGHBORS[ref][:3]) if (ref < 26 and NEIGHBORS[ref]) else ref
        for idx in range(n + 1):
            if idx == k:
                obs_ids.append(extra)
                obs_xy.append((max(-0.45, min(0.45, rng.gauss(0.0, 0.22))),
                               max(-0.45, min(0.45, rng.gauss(0.0, 0.22)))))
                sub_tgt.append(SUB_DELETE_ID)
                ins_tgt.append(INS_NONE_ID)
            else:
                orig_idx = idx if idx < k else idx - 1
                cid = clean_ids[orig_idx]
                obs_ids.append(cid)
                obs_xy.append((max(-0.3, min(0.3, rng.gauss(0.0, 0.12))),
                               max(-0.3, min(0.3, rng.gauss(0.0, 0.12)))))
                sub_tgt.append(cid)
                ins_tgt.append(INS_NONE_ID)

    elif mode == "insert_omission" and n >= 4:
        # Drop 1 letter at index k (1..n-1) so position k-1 predicts ins_tgt = clean_ids[k] + 1
        cands = [i for i in range(1, n) if clean_ids[i] < 26 and clean_ids[i - 1] < 26]
        if not cands:
            return corrupt_pinyin_sample(raw_syls, rng, force_mode="gaussian_touch")
        k = rng.choice(cands)
        omitted = clean_ids[k]
        for idx in range(n):
            if idx == k:
                continue
            cid = clean_ids[idx]
            obs_ids.append(cid)
            obs_xy.append((max(-0.3, min(0.3, rng.gauss(0.0, 0.12))),
                           max(-0.3, min(0.3, rng.gauss(0.0, 0.12)))))
            sub_tgt.append(cid)
            if idx == k - 1:
                ins_tgt.append(omitted + 1)
            else:
                ins_tgt.append(INS_NONE_ID)
    else:
        return corrupt_pinyin_sample(raw_syls, rng, force_mode="gaussian_touch")

    # 15% touch-offset dropout so model works cleanly even without touch coords
    if force_mode is None and rng.random() < 0.15:
        obs_xy = [(0.0, 0.0)] * len(obs_ids)

    L = min(len(obs_ids), MAX_SEQ_LEN)
    return obs_ids[:L], obs_xy[:L], sub_tgt[:L], ins_tgt[:L], L, mode, clean_py[:L]


class TypoBatchDataset(IterableDataset):
    def __init__(self, phrases: list[str], batch_size: int):
        super().__init__()
        self.phrases = phrases
        self.batch_size = batch_size

    def __iter__(self):
        worker_info = torch.utils.data.get_worker_info()
        wid = worker_info.id if worker_info else 0
        rng = random.Random(SEED + wid * 1009 + int(time.time() * 1000) % 10000)
        n_phrases = len(self.phrases)

        while True:
            char_ids = np.full((self.batch_size, MAX_SEQ_LEN), PAD_ID, dtype=np.int64)
            touch_xy = np.zeros((self.batch_size, MAX_SEQ_LEN, 2), dtype=np.float32)
            sub_y = np.full((self.batch_size, MAX_SEQ_LEN), -100, dtype=np.int64)
            ins_y = np.full((self.batch_size, MAX_SEQ_LEN), -100, dtype=np.int64)
            max_l = 1

            for b in range(self.batch_size):
                py = self.phrases[rng.randrange(n_phrases)]
                o_ids, o_xy, s_t, i_t, L, _, _ = corrupt_pinyin_sample(py, rng)
                char_ids[b, :L] = o_ids
                touch_xy[b, :L] = o_xy
                sub_y[b, :L] = s_t
                ins_y[b, :L] = i_t
                if L > max_l:
                    max_l = L

            yield (
                torch.from_numpy(char_ids[:, :max_l].copy()),
                torch.from_numpy(touch_xy[:, :max_l, :].copy()),
                torch.from_numpy(sub_y[:, :max_l].copy()),
                torch.from_numpy(ins_y[:, :max_l].copy()),
            )


class BidirectionalBlock(nn.Module):
    def __init__(self, d_model: int, n_heads: int, d_ff: int, dropout: float):
        super().__init__()
        self.n_heads = n_heads
        self.head_dim = d_model // n_heads
        self.ln1 = nn.LayerNorm(d_model)
        self.qkv = nn.Linear(d_model, 3 * d_model)
        self.proj = nn.Linear(d_model, d_model)
        self.ln2 = nn.LayerNorm(d_model)
        self.fc1 = nn.Linear(d_model, d_ff)
        self.fc2 = nn.Linear(d_ff, d_model)
        self.drop = nn.Dropout(dropout)

    def forward(self, x: torch.Tensor, attn_bias: torch.Tensor | None, use_sdpa: bool) -> torch.Tensor:
        b, t, c = x.shape
        h = self.ln1(x)
        qkv = self.qkv(h).view(b, t, 3, self.n_heads, self.head_dim)
        q = qkv[:, :, 0].transpose(1, 2)
        k = qkv[:, :, 1].transpose(1, 2)
        v = qkv[:, :, 2].transpose(1, 2)
        if use_sdpa:
            y = F.scaled_dot_product_attention(q, k, v, attn_mask=attn_bias, is_causal=False)
        else:
            att = torch.matmul(q, k.transpose(-2, -1)) * (1.0 / math.sqrt(self.head_dim))
            if attn_bias is not None:
                att = att + attn_bias
            att = F.softmax(att, dim=-1)
            y = torch.matmul(att, v)
        y = y.transpose(1, 2).contiguous().view(b, t, c)
        x = x + self.drop(self.proj(y))
        x = x + self.drop(self.fc2(F.gelu(self.fc1(self.ln2(x)))))
        return x


class PinyinTypoNet(nn.Module):
    def __init__(self):
        super().__init__()
        self.register_buffer("key_centers", torch.from_numpy(KEY_CENTERS_NP))          # [28, 2]
        self.register_buffer("alpha_centers", torch.from_numpy(KEY_CENTERS_NP[:26]))   # [26, 2]
        self.char_emb = nn.Embedding(CHAR_VOCAB_SIZE, D_MODEL)
        self.pos_emb = nn.Embedding(MAX_SEQ_LEN, D_MODEL)
        self.spatial_proj = nn.Linear(30, D_MODEL)
        self.drop = nn.Dropout(DROPOUT)
        self.blocks = nn.ModuleList(
            [BidirectionalBlock(D_MODEL, N_HEADS, D_FF, DROPOUT) for _ in range(N_LAYERS)]
        )
        self.ln_f = nn.LayerNorm(D_MODEL)
        self.sub_head = nn.Linear(D_MODEL, SUB_CLASSES)
        self.ins_head = nn.Linear(D_MODEL, INS_CLASSES)

    def forward(self, char_ids: torch.Tensor, touch_xy: torch.Tensor, use_sdpa: bool = True):
        b, t = char_ids.shape
        pos = torch.arange(0, t, dtype=torch.long, device=char_ids.device).unsqueeze(0)

        # Compute physical touch point (tx, ty) and 26-key Gaussian proximity
        base_xy = self.key_centers[char_ids]                     # [B, T, 2]
        abs_xy = base_xy + touch_xy                              # [B, T, 2]
        diff = abs_xy.unsqueeze(2) - self.alpha_centers.view(1, 1, 26, 2)
        dist_sq = (diff * diff).sum(dim=-1)                      # [B, T, 26]
        prox = torch.exp(-dist_sq / (2.0 * 0.45 * 0.45))         # [B, T, 26]
        spatial_feat = torch.cat([prox, touch_xy, torch.abs(touch_xy)], dim=-1)  # [B, T, 30]

        x = self.char_emb(char_ids) + self.pos_emb(pos) + self.spatial_proj(spatial_feat)
        x = self.drop(x)

        if use_sdpa:
            # Additive attention mask for padding: 0 for valid, -1e4 for PAD
            pad_mask = (char_ids == PAD_ID)
            if pad_mask.any():
                attn_bias = pad_mask.to(x.dtype) * -1e4
                attn_bias = attn_bias.unsqueeze(1).unsqueeze(2)
            else:
                attn_bias = None
        else:
            attn_bias = None

        for blk in self.blocks:
            x = blk(x, attn_bias, use_sdpa)
        x = self.ln_f(x)
        return self.sub_head(x), self.ins_head(x)


class PinyinTypoExport(nn.Module):
    """ONNX export wrapper (opset 17, dynamic batch & seq_len)."""

    def __init__(self, model: PinyinTypoNet):
        super().__init__()
        self.model = model

    def forward(self, char_ids: torch.Tensor, touch_xy: torch.Tensor):
        return self.model(char_ids, touch_xy, use_sdpa=False)


def reconstruct_from_logits(obs_ids: list[int], sub_logits: np.ndarray, ins_logits: np.ndarray) -> str:
    L = len(obs_ids)
    sub_exp = np.exp(sub_logits - np.max(sub_logits, axis=-1, keepdims=True))
    sub_probs = sub_exp / sub_exp.sum(axis=-1, keepdims=True)
    ins_exp = np.exp(ins_logits - np.max(ins_logits, axis=-1, keepdims=True))
    ins_probs = ins_exp / ins_exp.sum(axis=-1, keepdims=True)

    out = []
    for i in range(L):
        cid = obs_ids[i]
        sid = int(np.argmax(sub_probs[i]))
        s_prob = float(sub_probs[i, sid])
        if sid == SUB_DELETE_ID and s_prob >= 0.65:
            pass
        elif sid < 26 and sid != cid and s_prob >= 0.55:
            out.append(chr(97 + sid))
        elif cid < 26:
            out.append(chr(97 + cid))
        elif cid == APOS_ID:
            out.append("'")

        iid = int(np.argmax(ins_probs[i]))
        i_prob = float(ins_probs[i, iid])
        if iid > 0 and i_prob >= 0.65:
            out.append(chr(97 + iid - 1))
    return "".join(out)


@torch.no_grad()
def evaluate_validation(model: PinyinTypoNet, val_phrases: list[str], device: torch.device):
    model.eval()
    rng = random.Random(999)
    # Test clean FPR, touch-aware gaussian, no-touch gaussian, multi-typo, transpose, delete, insert
    buckets = {
        "clean": [],
        "gaussian_touch": [],
        "gaussian_notouch": [],
        "transpose": [],
        "delete_extra": [],
        "insert_omission": [],
    }
    subset = val_phrases[:1500]
    for mode in ["clean", "gaussian_touch", "transpose", "delete_extra", "insert_omission"]:
        for py in subset:
            o_ids, o_xy, _, _, L, _, clean_target = corrupt_pinyin_sample(py, rng, force_mode=mode)
            c_t = torch.tensor([o_ids], dtype=torch.long, device=device)
            xy_t = torch.tensor([o_xy], dtype=torch.float32, device=device)
            with torch.amp.autocast("cuda", dtype=torch.bfloat16, enabled=(device.type == "cuda")):
                s_log, i_log = model(c_t, xy_t, use_sdpa=True)
            pred = reconstruct_from_logits(o_ids, s_log[0].float().cpu().numpy(), i_log[0].float().cpu().numpy())
            buckets[mode].append(int(pred == clean_target))

            if mode == "gaussian_touch":
                xy_zero = torch.zeros_like(xy_t)
                with torch.amp.autocast("cuda", dtype=torch.bfloat16, enabled=(device.type == "cuda")):
                    s_z, i_z = model(c_t, xy_zero, use_sdpa=True)
                pred_z = reconstruct_from_logits(o_ids, s_z[0].float().cpu().numpy(), i_z[0].float().cpu().numpy())
                buckets["gaussian_notouch"].append(int(pred_z == clean_target))

    model.train()
    return {k: 100.0 * float(np.mean(v)) for k, v in buckets.items()}


def train_model(train_phrases: list[str], val_phrases: list[str]):
    ckpt_path = WORK_DIR / "typo_best.pt"
    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    model = PinyinTypoNet().to(device)
    n_params = sum(p.numel() for p in model.parameters())
    print(f"[2/5] PinyinTypoNet initialized on {device}: {n_params:,} params", flush=True)

    if ckpt_path.exists():
        print("  Found cached typo_best.pt, loading...", flush=True)
        model.load_state_dict(torch.load(ckpt_path, map_location=device))
        metrics = evaluate_validation(model, val_phrases, device)
        print("  Cached metrics:", metrics, flush=True)
        return model.cpu().eval(), metrics

    batch_size = 512
    total_steps = 60000
    ds = TypoBatchDataset(train_phrases, batch_size=batch_size)
    loader = DataLoader(ds, batch_size=None, num_workers=4, prefetch_factor=4, pin_memory=True)
    it = iter(loader)

    optimizer = torch.optim.AdamW(model.parameters(), lr=8e-4, betas=(0.9, 0.95), weight_decay=0.03)

    def lr_at(step: int):
        warmup = int(total_steps * 0.05)
        if step < warmup:
            return 8e-4 * (step + 1) / max(warmup, 1)
        prog = (step - warmup) / max(total_steps - warmup, 1)
        return 3e-5 + 0.5 * (8e-4 - 3e-5) * (1.0 + math.cos(math.pi * prog))

    best_score = -1.0
    best_metrics = {}
    t0 = time.time()
    model.train()

    print(f"[3/5] Training PinyinTypoNet ({total_steps:,} steps @ batch={batch_size})...", flush=True)
    for step in range(total_steps):
        lr = lr_at(step)
        for pg in optimizer.param_groups:
            pg["lr"] = lr

        char_ids, touch_xy, sub_y, ins_y = next(it)
        char_ids = char_ids.to(device, non_blocking=True)
        touch_xy = touch_xy.to(device, non_blocking=True)
        sub_y = sub_y.to(device, non_blocking=True)
        ins_y = ins_y.to(device, non_blocking=True)

        optimizer.zero_grad(set_to_none=True)
        with torch.amp.autocast("cuda", dtype=torch.bfloat16, enabled=(device.type == "cuda")):
            sub_logits, ins_logits = model(char_ids, touch_xy, use_sdpa=True)

            # Upweight actual edits so model learns substitutions/deletions/insertions decisively
            sub_loss_raw = F.cross_entropy(sub_logits.view(-1, SUB_CLASSES), sub_y.view(-1), reduction="none", ignore_index=-100)
            valid_sub = (sub_y.view(-1) != -100)
            is_sub_edit = valid_sub & (sub_y.view(-1) != char_ids.view(-1))
            sub_w = torch.where(is_sub_edit, 2.2, 1.0) * valid_sub.float()
            sub_loss = (sub_loss_raw * sub_w).sum() / sub_w.sum().clamp_min(1.0)

            ins_loss_raw = F.cross_entropy(ins_logits.view(-1, INS_CLASSES), ins_y.view(-1), reduction="none", ignore_index=-100)
            valid_ins = (ins_y.view(-1) != -100)
            is_ins_edit = valid_ins & (ins_y.view(-1) > 0)
            ins_w = torch.where(is_ins_edit, 4.0, 1.0) * valid_ins.float()
            ins_loss = (ins_loss_raw * ins_w).sum() / ins_w.sum().clamp_min(1.0)

            loss = sub_loss + 0.8 * ins_loss

        loss.backward()
        torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
        optimizer.step()

        if (step + 1) % 3000 == 0 or step == 0:
            if step == 0:
                print(f"  [Step 1/{total_steps}] loss={loss.item():.4f} (1s)", flush=True)
            else:
                metrics = evaluate_validation(model, val_phrases, device)
                # Composite score prioritizes high clean accuracy (low FPR) and touch-aware / no-touch exact match
                score = (
                    0.35 * metrics["clean"]
                    + 0.30 * metrics["gaussian_touch"]
                    + 0.20 * metrics["gaussian_notouch"]
                    + 0.05 * metrics["transpose"]
                    + 0.05 * metrics["delete_extra"]
                    + 0.05 * metrics["insert_omission"]
                )
                if score > best_score:
                    best_score = score
                    best_metrics = metrics
                    torch.save(model.state_dict(), ckpt_path)
                print(
                    f"  [Step {step+1}/{total_steps}] loss={loss.item():.4f} "
                    f"clean={metrics['clean']:.2f}% touch={metrics['gaussian_touch']:.2f}% "
                    f"notouch={metrics['gaussian_notouch']:.2f}% transp={metrics['transpose']:.2f}% "
                    f"del={metrics['delete_extra']:.2f}% ins={metrics['insert_omission']:.2f}% "
                    f"({time.time() - t0:.0f}s)",
                    flush=True,
                )

    model.load_state_dict(torch.load(ckpt_path, map_location="cpu"))
    return model.cpu().eval(), best_metrics


def export_quantize_and_verify(model: PinyinTypoNet, val_phrases: list[str], metrics: dict):
    print("[4/5] Exporting ONNX (opset 17) & quantizing to INT8...", flush=True)
    fp32_onnx = WORK_DIR / "typo_model.fp32.onnx"
    int8_onnx = OUT_DIR / "typo_model.int8.onnx"

    export_mod = PinyinTypoExport(model).eval()
    dummy_ids = torch.tensor([[13, 8, 7, 0, 14]], dtype=torch.long)
    dummy_xy = torch.zeros((1, 5, 2), dtype=torch.float32)

    export_kwargs = dict(
        export_params=True,
        opset_version=17,
        do_constant_folding=True,
        input_names=["char_ids", "touch_xy"],
        output_names=["sub_logits", "ins_logits"],
        dynamic_axes={
            "char_ids": {0: "batch", 1: "seq_len"},
            "touch_xy": {0: "batch", 1: "seq_len"},
            "sub_logits": {0: "batch", 1: "seq_len"},
            "ins_logits": {0: "batch", 1: "seq_len"},
        },
    )
    try:
        torch.onnx.export(export_mod, (dummy_ids, dummy_xy), str(fp32_onnx), dynamo=False, **export_kwargs)
    except TypeError:
        torch.onnx.export(export_mod, (dummy_ids, dummy_xy), str(fp32_onnx), **export_kwargs)

    quantize_dynamic(
        model_input=str(fp32_onnx),
        model_output=str(int8_onnx),
        weight_type=QuantType.QUInt8,
        op_types_to_quantize=["MatMul", "Gemm"],
    )

    fp32_mb = fp32_onnx.stat().st_size / 1048576
    int8_mb = int8_onnx.stat().st_size / 1048576
    print(f"  FP32 ONNX: {fp32_mb:.2f} MB -> INT8 ONNX: {int8_mb:.2f} MB", flush=True)

    print("[5/5] Verifying ONNX dynamic shapes, FP32-vs-INT8 parity, latency & realistic typos...", flush=True)
    sess_fp32 = ort.InferenceSession(str(fp32_onnx), providers=["CPUExecutionProvider"])
    sess_int8 = ort.InferenceSession(str(int8_onnx), providers=["CPUExecutionProvider"])

    for b, s in [(1, 1), (1, 3), (1, 12), (2, 24), (1, 48)]:
        ids = np.zeros((b, s), dtype=np.int64)
        xy = np.zeros((b, s, 2), dtype=np.float32)
        s_out, i_out = sess_int8.run(["sub_logits", "ins_logits"], {"char_ids": ids, "touch_xy": xy})
        assert s_out.shape == (b, s, SUB_CLASSES)
        assert i_out.shape == (b, s, INS_CLASSES)

    # FP32 vs INT8 parity on 500 validation samples
    rng = random.Random(777)
    agree = 0
    latencies = []
    for py in val_phrases[:500]:
        o_ids, o_xy, _, _, _, _, _ = corrupt_pinyin_sample(py, rng, force_mode="gaussian_touch")
        c_np = np.array([o_ids], dtype=np.int64)
        xy_np = np.array([o_xy], dtype=np.float32)
        sf, if_ = sess_fp32.run(["sub_logits", "ins_logits"], {"char_ids": c_np, "touch_xy": xy_np})
        t0 = time.perf_counter()
        si, ii = sess_int8.run(["sub_logits", "ins_logits"], {"char_ids": c_np, "touch_xy": xy_np})
        latencies.append((time.perf_counter() - t0) * 1000.0)
        if reconstruct_from_logits(o_ids, sf[0], if_[0]) == reconstruct_from_logits(o_ids, si[0], ii[0]):
            agree += 1
    agree_pct = 100.0 * agree / 500.0
    mean_lat = float(np.mean(latencies))

    showcase = [
        ("jintisn", None, "jintian"),
        ("womrn", None, "women"),
        ("buhaoyisj", None, "buhaoyisi"),
        ("nizaiganshenmr", None, "nizaiganshenme"),
        ("mingtiamxiawu", None, "mingtianxiawu"),
        ("wanshangyiqivhifan", None, "wanshangyiqichifan"),
        ("xiexirni", None, "xiexieni"),
        ("shuihiao", None, "shuijiao"),
        ("zaoshanghao", None, "zaoshanghao"),      # clean valid
        ("nihao", None, "nihao"),                  # clean valid
        ("niaho", None, "nihao"),                  # transpose
        ("niihao", None, "nihao"),                 # double tap
        ("jintan", None, "jintian"),               # omission
        ("shnme", None, "shenme"),                 # omission
        ("mihao", [(0, -0.42, 0.0)], "nihao"),     # valid pinyin + left-edge touch on m -> nihao!
        ("maitian", [(0, -0.40, 0.0)], "naitian"), # touch-disambiguated valid pinyin
        ("jintian", None, "jintian"),              # clean valid
        ("woyijinhdaolpuxiale", None, "woyijingdaolouxiale"), # multi-typo
        ("zhegefangam", None, "zhegefangan"),
        ("woshuode", None, "woshuode"),            # clean valid
    ]

    golden = []
    print("\n=== Sample 26-Key Full-Pinyin Typo Corrections (INT8 ONNX) ===", flush=True)
    for raw, touch_overrides, expected in showcase:
        o_ids = [ord(c) - 97 for c in raw]
        o_xy = [(0.0, 0.0)] * len(o_ids)
        if touch_overrides:
            for idx, dx, dy in touch_overrides:
                o_xy[idx] = (dx, dy)
        c_np = np.array([o_ids], dtype=np.int64)
        xy_np = np.array([o_xy], dtype=np.float32)
        si, ii = sess_int8.run(["sub_logits", "ins_logits"], {"char_ids": c_np, "touch_xy": xy_np})
        pred = reconstruct_from_logits(o_ids, si[0], ii[0])
        golden.append({"input": raw, "pred": pred, "expected": expected})
        tag = "TOUCH" if touch_overrides else "PLAIN"
        mark = "OK" if pred == expected else "DIFF"
        print(f"  [{tag:5s}][{mark:4s}] {raw:22s} -> {pred:22s} (expect: {expected})", flush=True)

    print(f"\nFP32 vs INT8 exact agreement: {agree_pct:.1f}% | Mean CPU latency: {mean_lat:.2f} ms", flush=True)

    meta = {
        "architecture": "PinyinTypoNet",
        "d_model": D_MODEL,
        "n_layers": N_LAYERS,
        "n_heads": N_HEADS,
        "d_ff": D_FF,
        "max_seq_len": MAX_SEQ_LEN,
        "int8_size_mb": round(int8_mb, 2),
        "fp32_int8_agreement_pct": round(agree_pct, 1),
        "mean_cpu_latency_ms": round(mean_lat, 2),
        "val_metrics": {k: round(v, 2) for k, v in metrics.items()},
    }
    with open(OUT_DIR / "typo_meta.json", "w", encoding="utf-8") as f:
        json.dump(meta, f, ensure_ascii=False, indent=2)
    with open(OUT_DIR / "typo_golden.json", "w", encoding="utf-8") as f:
        json.dump(golden, f, ensure_ascii=False, indent=2)
    print("DONE! Typo artifacts saved in:", OUT_DIR, flush=True)


def main():
    train_phrases, val_phrases = build_pinyin_corpus()
    model, metrics = train_model(train_phrases, val_phrases)
    export_quantize_and_verify(model, val_phrases, metrics)


if __name__ == "__main__":
    main()
