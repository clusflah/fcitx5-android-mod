#!/usr/bin/env python3
# SPDX-License-Identifier: LGPL-2.1-or-later
"""
Train, calibrate, export, quantize, and evaluate a split Context-Cached Neural
Chinese Pinyin Candidate Reranker (PinyinRerankerNet) on Google Colab A100/L4
for fcitx5-android-mod.

Outputs (under /content/ime_rerank_work/output/):
  - reranker_ctx.int8.onnx     (8-layer causal ContextEncoder, float32 hidden [1, L_ctx, 384])
  - reranker_score.int8.onnx   (3-layer cross-attention CandidateScorer, float32 scores [K])
  - reranker_vocab.txt         (~8,500 char vocab, one token per line)
  - reranker_meta.json         (metrics, latencies, FP32/INT8 parity, calibrated alpha/margin)
  - reranker_golden.json       (25 realistic Chinese contextual homophone test cases)
"""

import json
import math
import os
import pickle
import random
import re
import shutil
import subprocess
import sys
import time
import urllib.request
from collections import Counter, defaultdict
from pathlib import Path

for _pkg in ("onnx", "onnxruntime", "pypinyin"):
    try:
        __import__(_pkg)
    except ImportError:
        subprocess.check_call([sys.executable, "-m", "pip", "install", "-q", _pkg])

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


WORK_DIR = Path("/content/ime_rerank_work")
OUT_DIR = WORK_DIR / "output"
DRIVE_ROOT = Path("/content/drive/MyDrive")
PERSIST_DIR = (DRIVE_ROOT / "ime_rerank_work") if DRIVE_ROOT.exists() else WORK_DIR
WORK_DIR.mkdir(parents=True, exist_ok=True)
OUT_DIR.mkdir(parents=True, exist_ok=True)
PERSIST_DIR.mkdir(parents=True, exist_ok=True)

SEED = 2026
random.seed(SEED)
np.random.seed(SEED)
torch.manual_seed(SEED)
torch.set_float32_matmul_precision("high")

PAD_TOKEN = "<pad>"
UNK_TOKEN = "<unk>"
BOS_TOKEN = "<bos>"
EOS_TOKEN = "<eos>"
PAD_ID = 0
UNK_ID = 1
BOS_ID = 2
EOS_ID = 3

MAX_VOCAB = 8500
MAX_CTX_LEN = 48
MAX_CAND_LEN = 16
NUM_CANDS = 12

D_MODEL = 384
N_CTX_LAYERS = 8
N_SCORE_LAYERS = 3
N_HEADS = 6
D_FF = 1536
DROPOUT = 0.05

# High-frequency confusable single-character Chinese sets to prioritize in sampling
CONFUSABLE_1CHAR_SETS = [
    "的地得", "他她它", "在再", "做作", "那哪", "像象", "带戴", "以已",
    "须需", "进近", "查察", "划画", "买卖", "坐座做", "首手", "形型",
    "常长", "是事", "和合", "分份", "记纪", "历厉", "连联", "反返",
    "度渡", "具俱", "克刻", "决绝", "密秘", "期欺", "清青", "即既",
    "至致", "布步", "定订", "炼练", "蓝篮", "采彩", "废费", "倍备",
]
CONFUSABLE_CHARS = {ch for grp in CONFUSABLE_1CHAR_SETS for ch in grp}

HANZI_RE = re.compile(r"[\u4e00-\u9fff]+")
PURE_HANZI_RE = re.compile(r"^[\u4e00-\u9fff]+$")
PURE_PY_RE = re.compile(r"^[a-z]{1,8}$")
CLEAN_SENT_RE = re.compile(r"[^\u4e00-\u9fff0-9a-zA-Z，。！？、；：（）“”‘’,.!?;:\"'()-]+")


def is_hanzi(ch: str) -> bool:
    return "\u4e00" <= ch <= "\u9fff"


def norm_pinyin_syls(raw: str) -> str | None:
    parts = raw.lower().replace("ü", "v").strip().split()
    if not parts:
        return None
    for p in parts:
        if not PURE_PY_RE.match(p):
            return None
    return " ".join(parts)


def fuzzy_syllable_variants(syl: str) -> list[str]:
    out = []
    if syl.startswith(("zh", "ch", "sh")):
        out.append(syl[0] + syl[2:])
    elif syl.startswith(("z", "c", "s")):
        out.append(syl[0] + "h" + syl[1:])
    if syl.startswith("n") and len(syl) > 1:
        out.append("l" + syl[1:])
    elif syl.startswith("l") and len(syl) > 1:
        out.append("n" + syl[1:])
    if syl.endswith("ing"):
        out.append(syl[:-1])
    elif syl.endswith("in"):
        out.append(syl + "g")
    elif syl.endswith("eng"):
        out.append(syl[:-1])
    elif syl.endswith("en"):
        out.append(syl + "g")
    elif syl.endswith("ang"):
        out.append(syl[:-1])
    elif syl.endswith("an"):
        out.append(syl + "g")
    return out


def fetch_rime_frost():
    pkl_path = WORK_DIR / "rime_frost_dicts.pkl"
    if pkl_path.exists():
        print("[1/5] Loading cached rime-frost dictionaries...", flush=True)
        with open(pkl_path, "rb") as f:
            return pickle.load(f)

    print("[1/5] Fetching gaboolic/rime-frost dictionaries...", flush=True)
    py_word_weights: dict[str, dict[str, int]] = defaultdict(dict)
    word_best_py: dict[str, tuple[str, int]] = {}
    word_freq: dict[str, int] = defaultdict(int)
    char_py_weights: dict[str, dict[str, int]] = defaultdict(dict)
    py_char_weights: dict[str, dict[str, int]] = defaultdict(dict)
    frost_chars: Counter = Counter()

    for name in ["8105.dict.yaml", "base.dict.yaml", "ext.dict.yaml"]:
        url = f"https://raw.githubusercontent.com/gaboolic/rime-frost/master/cn_dicts/{name}"
        cnt = 0
        try:
            with urllib.request.urlopen(url, timeout=45) as resp:
                text = resp.read().decode("utf-8", errors="ignore")
            in_body = False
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
                word = parts[0].strip()
                if not (1 <= len(word) <= 6) or not PURE_HANZI_RE.match(word):
                    continue
                py = norm_pinyin_syls(parts[1])
                if not py or len(py.split()) != len(word):
                    continue
                weight = 1
                if len(parts) >= 3:
                    try:
                        weight = max(1, int(float(parts[2])))
                    except ValueError:
                        weight = 1
                cnt += 1
                for ch in word:
                    frost_chars[ch] += max(1, min(weight, 1000))
                if weight > word_freq[word]:
                    word_freq[word] = weight
                prev_w = py_word_weights[py].get(word, 0)
                if weight > prev_w:
                    py_word_weights[py][word] = weight
                prev_py = word_best_py.get(word)
                if prev_py is None or weight > prev_py[1]:
                    word_best_py[word] = (py, weight)
                if len(word) == 1:
                    if weight > char_py_weights[word].get(py, 0):
                        char_py_weights[word][py] = weight
                    if weight > py_char_weights[py].get(word, 0):
                        py_char_weights[py][word] = weight
            print(f"    -> {name}: {cnt:,} entries", flush=True)
        except Exception as e:
            print(f"    Warning fetching {name}: {e}", flush=True)

    pinyin_to_words: dict[str, list[str]] = {}
    for py, wm in py_word_weights.items():
        pinyin_to_words[py] = [w for w, _ in sorted(wm.items(), key=lambda x: (-x[1], x[0]))[:48]]

    word_to_pinyin = {w: py for w, (py, _) in word_best_py.items()}

    char_to_pinyins = {
        ch: [py for py, _ in sorted(pm.items(), key=lambda x: -x[1])]
        for ch, pm in char_py_weights.items()
    }
    pinyin_to_chars = {
        py: [ch for ch, _ in sorted(cm.items(), key=lambda x: (-x[1], x[0]))[:40]]
        for py, cm in py_char_weights.items()
    }

    length_to_words: dict[int, list[str]] = defaultdict(list)
    for w, freq in sorted(word_freq.items(), key=lambda x: -x[1]):
        if len(length_to_words[len(w)]) < 8000:
            length_to_words[len(w)].append(w)

    bundle = {
        "pinyin_to_words": pinyin_to_words,
        "word_to_pinyin": word_to_pinyin,
        "char_to_pinyins": char_to_pinyins,
        "pinyin_to_chars": pinyin_to_chars,
        "word_freq": dict(word_freq),
        "length_to_words": dict(length_to_words),
        "frost_chars": frost_chars,
    }
    with open(pkl_path, "wb") as f:
        pickle.dump(bundle, f, protocol=pickle.HIGHEST_PROTOCOL)
    print(f"  Rime-frost summary: words={len(word_to_pinyin):,}, pinyin_keys={len(pinyin_to_words):,}, chars={len(char_to_pinyins):,}", flush=True)
    return bundle


def build_corpus_and_vocab(dicts: dict):
    train_path = WORK_DIR / "train_sentences.txt"
    val_path = WORK_DIR / "val_sentences.txt"
    vocab_path = WORK_DIR / "vocab_list.json"

    if train_path.exists() and val_path.exists() and vocab_path.exists():
        print("[1/5] Using cached train_sentences.txt, val_sentences.txt & vocab_list.json...", flush=True)
        with open(train_path, "r", encoding="utf-8") as f:
            train_sents = [ln.strip() for ln in f if ln.strip()]
        with open(val_path, "r", encoding="utf-8") as f:
            val_sents = [ln.strip() for ln in f if ln.strip()]
        with open(vocab_path, "r", encoding="utf-8") as f:
            vocab_list = json.load(f)
        print(f"  Train={len(train_sents):,}, Val={len(val_sents):,}, Vocab={len(vocab_list):,}", flush=True)
        return train_sents, val_sents, vocab_list

    print("[1/5] Building Chinese contextual corpus from 5 HF datasets...", flush=True)
    sources = [
        ("YeungNLP/firefly-train-1.1M", ["input", "target"], 1_600_000),
        ("BelleGroup/train_3.5M_CN", ["conversations"], 2_800_000),
        ("BelleGroup/train_2M_CN", ["instruction", "output"], 1_600_000),
        ("wangrui6/Zhihu-KOL", ["INSTRUCTION", "RESPONSE"], 1_800_000),
        ("opencsg/chinese-fineweb-edu", ["text"], 2_200_000),
    ]

    split_re = re.compile(r"[。！？\n\r]+")
    char_counts: Counter = Counter(dicts["frost_chars"])
    train_sents: list[str] = []
    val_sents: list[str] = []
    val_seen: set[str] = set()

    for repo, keys, max_sents in sources:
        added = 0
        print(f"  Streaming {repo}...", flush=True)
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
                    for seg in split_re.split(txt):
                        seg = CLEAN_SENT_RE.sub("", seg).strip()
                        if not (8 <= len(seg) <= 110):
                            continue
                        n_hanzi = sum(1 for c in seg if is_hanzi(c))
                        if n_hanzi < 6 or n_hanzi * 2 < len(seg):
                            continue
                        if len(val_sents) < 10_000 and 12 <= len(seg) <= 64 and random.random() < 0.004:
                            if seg not in val_seen:
                                val_seen.add(seg)
                                val_sents.append(seg)
                                continue
                        if seg in val_seen:
                            continue
                        train_sents.append(seg)
                        added += 1
                        if added % 4 == 0:
                            char_counts.update(seg)
                        if added >= max_sents:
                            break
                    if added >= max_sents:
                        break
                if added >= max_sents:
                    break
        except Exception as e:
            print(f"    Warning on {repo}: {e}", flush=True)
        print(f"    -> {repo}: {added:,} clauses (total train={len(train_sents):,}, val={len(val_sents):,})", flush=True)

    # Guarantee deterministic vocab: specials first, then confusables + top chars by frequency
    vocab_list = [PAD_TOKEN, UNK_TOKEN, BOS_TOKEN, EOS_TOKEN]
    seen_tok = set(vocab_list)
    for ch in sorted(CONFUSABLE_CHARS):
        if ch not in seen_tok:
            seen_tok.add(ch)
            vocab_list.append(ch)
    for ch, _ in char_counts.most_common():
        if len(vocab_list) >= MAX_VOCAB:
            break
        if ch not in seen_tok and len(ch) == 1 and not ch.isspace():
            seen_tok.add(ch)
            vocab_list.append(ch)
    for extra in "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ，。！？、；：（）“”‘’,.!?;:'\"-":
        if len(vocab_list) < MAX_VOCAB and extra not in seen_tok:
            seen_tok.add(extra)
            vocab_list.append(extra)

    with open(train_path, "w", encoding="utf-8") as ft:
        for s in train_sents:
            ft.write(s + "\n")
    with open(val_path, "w", encoding="utf-8") as fv:
        for s in val_sents:
            fv.write(s + "\n")
    with open(vocab_path, "w", encoding="utf-8") as fvoc:
        json.dump(vocab_list, fvoc, ensure_ascii=False)
    return train_sents, val_sents, vocab_list


def span_to_pinyin(target: str, dicts: dict, allow_pypinyin: bool = True) -> str | None:
    word_to_py = dicts["word_to_pinyin"]
    if target in word_to_py:
        return word_to_py[target]
    char_to_pys = dicts["char_to_pinyins"]
    parts = []
    all_known = True
    for ch in target:
        pys = char_to_pys.get(ch)
        if pys:
            parts.append(pys[0])
        else:
            all_known = False
            break
    if all_known and len(parts) == len(target):
        return " ".join(parts)
    if not allow_pypinyin:
        return None
    syls = lazy_pinyin(target, style=Style.NORMAL, v_to_u=False, errors="ignore")
    if len(syls) != len(target):
        return None
    return norm_pinyin_syls(" ".join(syls))


def generate_homophone_candidates(
    target: str,
    py: str,
    dicts: dict,
    rng: random.Random,
    k_limit: int = NUM_CANDS,
    shuffle: bool = True,
) -> tuple[list[str], int] | None:
    L = len(target)
    pinyin_to_words = dicts["pinyin_to_words"]
    char_to_pys = dicts["char_to_pinyins"]
    pinyin_to_chars = dicts["pinyin_to_chars"]
    length_to_words = dicts["length_to_words"]
    word_freq = dicts["word_freq"]

    seen = {target}
    negatives: list[str] = []

    # 1. Exact same-pinyin words from rime-frost (sorted descending by weight)
    for cand in pinyin_to_words.get(py, ()):
        if cand not in seen and len(cand) == L:
            seen.add(cand)
            negatives.append(cand)
            if len(negatives) >= k_limit - 1:
                break

    # 2. Fuzzy-pinyin competitors
    if len(negatives) < k_limit - 1:
        syls = py.split()
        for pos in range(len(syls)):
            for fz in fuzzy_syllable_variants(syls[pos]):
                f_py = " ".join(syls[:pos] + [fz] + syls[pos + 1 :])
                for cand in pinyin_to_words.get(f_py, ()):
                    if cand not in seen and len(cand) == L:
                        seen.add(cand)
                        negatives.append(cand)
                        if len(negatives) >= k_limit - 1:
                            break
                if len(negatives) >= k_limit - 1:
                    break
            if len(negatives) >= k_limit - 1:
                break

    # 3. Compositional character-level homophone substitutions for multi-char spans
    if len(negatives) < k_limit - 1 and L >= 2:
        syls = py.split()
        pos_order = list(range(L))
        rng.shuffle(pos_order)
        for pos in pos_order:
            s_py = syls[pos] if pos < len(syls) else (char_to_pys.get(target[pos], [None])[0])
            if not s_py:
                continue
            for alt_ch in pinyin_to_chars.get(s_py, ()):
                if alt_ch == target[pos]:
                    continue
                cand = target[:pos] + alt_ch + target[pos + 1 :]
                if cand not in seen:
                    seen.add(cand)
                    negatives.append(cand)
                    if len(negatives) >= k_limit - 1:
                        break
            if len(negatives) >= k_limit - 1:
                break

    # Must have at least 1 genuine homophone competitor to be meaningful
    if not negatives:
        return None

    # 4. Pad remaining slots with random same-length rime-frost words so batch tensors are dense
    pool = length_to_words.get(L) or length_to_words.get(2, [])
    tries = 0
    while len(negatives) < k_limit - 1 and tries < 40 and pool:
        tries += 1
        w = pool[rng.randrange(min(len(pool), 2500))]
        if w not in seen and len(w) == L:
            seen.add(w)
            negatives.append(w)

    while len(negatives) < k_limit - 1:
        negatives.append(negatives[len(negatives) % max(1, len(negatives))])

    cands = [target] + negatives[: k_limit - 1]
    if shuffle:
        order = list(range(len(cands)))
        rng.shuffle(order)
        cands = [cands[i] for i in order]
        tgt_idx = order.index(0)
    else:
        # Sort by rime-frost frequency descending (ties deterministic)
        cands = sorted(cands, key=lambda w: (-word_freq.get(w, 0), 0 if w != target else 1, w))
        # Ensure deduplicated target lookup cleanly works
        tgt_idx = cands.index(target)
    return cands, tgt_idx


def sample_example_from_sentence(
    sent: str,
    dicts: dict,
    rng: random.Random,
    shuffle_cands: bool = True,
):
    n = len(sent)
    if n < 3:
        return None
    word_to_py = dicts["word_to_pinyin"]
    py_to_words = dicts["pinyin_to_words"]

    r = rng.random()
    if r < 0.25:
        desired_lens = [1, 2]
    elif r < 0.60:
        desired_lens = [2, 3, 1]
    elif r < 0.85:
        desired_lens = [3, 4, 2]
    else:
        desired_lens = [5, 6, 4, 3, 2]

    # Collect valid anchor positions
    hanzi_positions = [i for i, c in enumerate(sent) if is_hanzi(c)]
    if not hanzi_positions:
        return None

    # Bias 1-char picks toward confusable sets when present
    conf_positions = [i for i in hanzi_positions if sent[i] in CONFUSABLE_CHARS]
    for _ in range(10):
        if desired_lens[0] == 1 and conf_positions and rng.random() < 0.55:
            a = rng.choice(conf_positions)
        else:
            a = rng.choice(hanzi_positions)
        # Allow empty context ~5% of the time, otherwise require >=1 context char
        if a == 0 and rng.random() >= 0.05:
            continue

        chosen_target = None
        chosen_py = None
        for span_l in desired_lens:
            b = a + span_l
            if b > n:
                continue
            sub = sent[a:b]
            if not PURE_HANZI_RE.match(sub):
                continue
            if span_l >= 2 and sub not in word_to_py and rng.random() < 0.65:
                continue
            py = span_to_pinyin(sub, dicts, allow_pypinyin=not shuffle_cands)
            if not py:
                continue
            if len(py_to_words.get(py, ())) >= 2 or span_l >= 2:
                chosen_target = sub
                chosen_py = py
                break

        if chosen_target is None or chosen_py is None:
            continue

        res = generate_homophone_candidates(
            chosen_target, chosen_py, dicts, rng, k_limit=NUM_CANDS, shuffle=shuffle_cands
        )
        if res is None:
            continue
        cands, tgt_idx = res
        ctx = "" if (a == 0 or rng.random() < 0.04) else sent[max(0, a - (MAX_CTX_LEN - 1)) : a]
        return ctx, chosen_target, chosen_py, cands, tgt_idx

    return None


def encode_text(text: str, tok2id: dict[str, int], max_len: int, add_bos: bool) -> list[int]:
    ids = [tok2id.get(ch, UNK_ID) for ch in text]
    if add_bos:
        keep = max_len - 1
        if len(ids) > keep:
            ids = ids[-keep:]
        return [BOS_ID] + ids
    return ids[:max_len]


class RerankerDataset(IterableDataset):
    def __init__(self, sentences: list[str], dicts: dict, tok2id: dict[str, int], batch_size: int):
        super().__init__()
        self.sentences = sentences
        self.dicts = dicts
        self.tok2id = tok2id
        self.batch_size = batch_size

    def __iter__(self):
        info = torch.utils.data.get_worker_info()
        wid = info.id if info else 0
        rng = random.Random(SEED + wid * 2027 + int(time.time() * 1000) % 100000)
        n_sents = len(self.sentences)

        while True:
            ctx_ids = np.full((self.batch_size, MAX_CTX_LEN), PAD_ID, dtype=np.int64)
            ctx_mask = np.zeros((self.batch_size, MAX_CTX_LEN), dtype=np.float32)
            ctx_lens = np.zeros((self.batch_size,), dtype=np.int64)
            lm_tgt = np.full((self.batch_size, MAX_CTX_LEN), -100, dtype=np.int64)
            cand_ids = np.full((self.batch_size, NUM_CANDS, MAX_CAND_LEN), PAD_ID, dtype=np.int64)
            cand_mask = np.zeros((self.batch_size, NUM_CANDS, MAX_CAND_LEN), dtype=np.float32)
            labels = np.zeros((self.batch_size,), dtype=np.int64)

            max_ctx = 1
            max_cand = 1
            b = 0
            while b < self.batch_size:
                sent = self.sentences[rng.randrange(n_sents)]
                ex = sample_example_from_sentence(sent, self.dicts, rng, shuffle_cands=True)
                if ex is None:
                    continue
                ctx, target, _, cands, tgt_idx = ex
                c_enc = encode_text(ctx, self.tok2id, MAX_CTX_LEN, add_bos=True)
                lc = len(c_enc)
                ctx_ids[b, :lc] = c_enc
                ctx_mask[b, :lc] = 1.0
                ctx_lens[b] = lc
                if lc > max_ctx:
                    max_ctx = lc
                # Supervise next-char LM across context + first char of target at last context position
                for i in range(lc - 1):
                    lm_tgt[b, i] = c_enc[i + 1]
                if target:
                    lm_tgt[b, lc - 1] = self.tok2id.get(target[0], UNK_ID)

                for k, cw in enumerate(cands):
                    w_enc = encode_text(cw, self.tok2id, MAX_CAND_LEN, add_bos=False)
                    lw = len(w_enc)
                    cand_ids[b, k, :lw] = w_enc
                    cand_mask[b, k, :lw] = 1.0
                    if lw > max_cand:
                        max_cand = lw

                labels[b] = tgt_idx
                b += 1

            yield (
                torch.from_numpy(ctx_ids[:, :max_ctx].copy()),
                torch.from_numpy(ctx_mask[:, :max_ctx].copy()),
                torch.from_numpy(ctx_lens.copy()),
                torch.from_numpy(lm_tgt[:, :max_ctx].copy()),
                torch.from_numpy(cand_ids[:, :, :max_cand].copy()),
                torch.from_numpy(cand_mask[:, :, :max_cand].copy()),
                torch.from_numpy(labels.copy()),
            )


class CausalContextBlock(nn.Module):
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

    def forward(self, x: torch.Tensor, causal_mask: torch.Tensor | None, use_sdpa: bool):
        B, L, D = x.shape
        h = self.ln1(x)
        qkv = self.qkv(h).view(B, L, 3, self.n_heads, self.head_dim)
        q = qkv[:, :, 0].transpose(1, 2)
        k = qkv[:, :, 1].transpose(1, 2)
        v = qkv[:, :, 2].transpose(1, 2)

        if use_sdpa:
            attn = F.scaled_dot_product_attention(q, k, v, is_causal=True)
        else:
            scores = torch.matmul(q, k.transpose(-2, -1)) / math.sqrt(self.head_dim)
            if causal_mask is not None:
                scores = scores.masked_fill(~causal_mask, -1e4)
            probs = F.softmax(scores, dim=-1)
            attn = torch.matmul(probs, v)

        x = x + self.drop(self.proj(attn.transpose(1, 2).contiguous().view(B, L, D)))
        h2 = self.ln2(x)
        x = x + self.drop(self.fc2(F.gelu(self.fc1(h2), approximate="tanh")))
        return x


class ContextEncoder(nn.Module):
    def __init__(self, vocab_size: int):
        super().__init__()
        self.tok_emb = nn.Embedding(vocab_size, D_MODEL)
        self.pos_emb = nn.Embedding(MAX_CTX_LEN, D_MODEL)
        nn.init.normal_(self.tok_emb.weight, std=0.02)
        nn.init.normal_(self.pos_emb.weight, std=0.02)
        self.drop = nn.Dropout(DROPOUT)
        self.blocks = nn.ModuleList(
            [CausalContextBlock(D_MODEL, N_HEADS, D_FF, DROPOUT) for _ in range(N_CTX_LAYERS)]
        )
        self.ln_f = nn.LayerNorm(D_MODEL)

    def forward(self, ctx_ids: torch.Tensor, use_sdpa: bool = True) -> torch.Tensor:
        L = ctx_ids.shape[1]
        pos = torch.arange(L, device=ctx_ids.device, dtype=torch.long).unsqueeze(0)
        x = self.drop(self.tok_emb(ctx_ids) + self.pos_emb(pos))
        causal_mask = None
        if not use_sdpa:
            causal_mask = torch.tril(
                torch.ones((L, L), device=ctx_ids.device, dtype=torch.bool)
            ).unsqueeze(0).unsqueeze(0)
        for blk in self.blocks:
            x = blk(x, causal_mask, use_sdpa=use_sdpa)
        return self.ln_f(x)


class ScorerCrossBlock(nn.Module):
    def __init__(self, d_model: int, n_heads: int, d_ff: int, dropout: float):
        super().__init__()
        self.n_heads = n_heads
        self.head_dim = d_model // n_heads
        # Masked self-attention over candidate tokens
        self.ln1 = nn.LayerNorm(d_model)
        self.self_qkv = nn.Linear(d_model, 3 * d_model)
        self.self_proj = nn.Linear(d_model, d_model)
        # Cross-attention from candidate tokens to context hidden states
        self.ln2 = nn.LayerNorm(d_model)
        self.cross_q = nn.Linear(d_model, d_model)
        self.cross_k = nn.Linear(d_model, d_model)
        self.cross_v = nn.Linear(d_model, d_model)
        self.cross_proj = nn.Linear(d_model, d_model)
        # FFN
        self.ln3 = nn.LayerNorm(d_model)
        self.fc1 = nn.Linear(d_model, d_ff)
        self.fc2 = nn.Linear(d_ff, d_model)
        self.drop = nn.Dropout(dropout)

    def forward(
        self,
        x: torch.Tensor,            # [B*K, Lc, D] or [K, Lc, D]
        cand_mask: torch.Tensor,    # [B*K, Lc]
        ctx_hidden: torch.Tensor,   # [B, L_ctx, D] or [1, L_ctx, D]
        ctx_mask: torch.Tensor | None,  # [B, L_ctx] or None
        k_repeat: int,
        use_sdpa: bool = True,
    ) -> torch.Tensor:
        BK, Lc, D = x.shape
        h = self.ln1(x)
        qkv = self.self_qkv(h).view(BK, Lc, 3, self.n_heads, self.head_dim)
        qs = qkv[:, :, 0].transpose(1, 2)
        ks = qkv[:, :, 1].transpose(1, 2)
        vs = qkv[:, :, 2].transpose(1, 2)
        if use_sdpa:
            s_mask = (1.0 - cand_mask).unsqueeze(1).unsqueeze(1).to(qs.dtype) * (-1e4)
            s_attn = F.scaled_dot_product_attention(qs, ks, vs, attn_mask=s_mask)
        else:
            s_scores = torch.matmul(qs, ks.transpose(-2, -1)) / math.sqrt(self.head_dim)
            # Mask out padded candidate keys; shape [BK, 1, 1, Lc]
            s_mask = (1.0 - cand_mask).unsqueeze(1).unsqueeze(1) * (-1e4)
            s_probs = F.softmax(s_scores + s_mask, dim=-1)
            s_attn = torch.matmul(s_probs, vs)
        x = x + self.drop(self.self_proj(s_attn.transpose(1, 2).contiguous().view(BK, Lc, D)))

        # Cross-attention
        h2 = self.ln2(x)
        B_ctx, L_ctx, _ = ctx_hidden.shape
        kc = self.cross_k(ctx_hidden).view(B_ctx, L_ctx, self.n_heads, self.head_dim).transpose(1, 2)
        vc = self.cross_v(ctx_hidden).view(B_ctx, L_ctx, self.n_heads, self.head_dim).transpose(1, 2)

        if use_sdpa:
            qc_flat = self.cross_q(h2).view(B_ctx, k_repeat * Lc, self.n_heads, self.head_dim).transpose(1, 2)
            c_mask = None if ctx_mask is None else (1.0 - ctx_mask).view(B_ctx, 1, 1, L_ctx).to(qc_flat.dtype) * (-1e4)
            c_attn = F.scaled_dot_product_attention(qc_flat, kc, vc, attn_mask=c_mask)
            x = x + self.drop(self.cross_proj(c_attn.transpose(1, 2).contiguous().view(BK, Lc, D)))
        else:
            qc = self.cross_q(h2).view(BK, Lc, self.n_heads, self.head_dim).transpose(1, 2)
            if B_ctx == 1 and ctx_mask is None:
                # Broadcast [K, H, Lc, dh] x [1, H, dh, L_ctx] directly (fast ONNX export path)
                c_scores = torch.matmul(qc, kc.transpose(-2, -1)) / math.sqrt(self.head_dim)
                c_probs = F.softmax(c_scores, dim=-1)
                c_attn = torch.matmul(c_probs, vc)
            else:
                qc_b = qc.view(B_ctx, k_repeat, self.n_heads, Lc, self.head_dim)
                c_scores = torch.matmul(
                    qc_b, kc.unsqueeze(1).transpose(-2, -1)
                ) / math.sqrt(self.head_dim)
                if ctx_mask is not None:
                    cm = (1.0 - ctx_mask).view(B_ctx, 1, 1, 1, L_ctx) * (-1e4)
                    c_scores = c_scores + cm
                c_probs = F.softmax(c_scores, dim=-1)
                c_attn = torch.matmul(c_probs, vc.unsqueeze(1)).view(BK, self.n_heads, Lc, self.head_dim)
            x = x + self.drop(self.cross_proj(c_attn.transpose(1, 2).contiguous().view(BK, Lc, D)))

        h3 = self.ln3(x)
        x = x + self.drop(self.fc2(F.gelu(self.fc1(h3), approximate="tanh")))
        return x


class CandidateScorer(nn.Module):
    def __init__(self, shared_tok_emb: nn.Embedding):
        super().__init__()
        self.tok_emb = shared_tok_emb
        self.cand_pos_emb = nn.Embedding(MAX_CAND_LEN, D_MODEL)
        nn.init.normal_(self.cand_pos_emb.weight, std=0.02)
        self.drop = nn.Dropout(DROPOUT)
        self.blocks = nn.ModuleList(
            [ScorerCrossBlock(D_MODEL, N_HEADS, D_FF, DROPOUT) for _ in range(N_SCORE_LAYERS)]
        )
        self.ln_f = nn.LayerNorm(D_MODEL)
        self.pool_attn = nn.Linear(D_MODEL, 1)
        self.head = nn.Sequential(
            nn.Linear(D_MODEL * 3, D_MODEL),
            nn.GELU(approximate="tanh"),
            nn.Linear(D_MODEL, 1),
        )

    def forward(
        self,
        ctx_hidden: torch.Tensor,       # [B, L_ctx, D] or [1, L_ctx, D]
        cand_ids: torch.Tensor,         # [B*K, Lc] or [K, Lc]
        cand_mask: torch.Tensor,        # [B*K, Lc] or [K, Lc]
        ctx_mask: torch.Tensor | None = None,
        ctx_last: torch.Tensor | None = None,
        k_repeat: int = NUM_CANDS,
        use_sdpa: bool = True,
    ) -> torch.Tensor:
        BK, Lc = cand_ids.shape
        pos = torch.arange(Lc, device=cand_ids.device, dtype=torch.long).unsqueeze(0)
        x = self.drop(self.tok_emb(cand_ids) + self.cand_pos_emb(pos))
        for blk in self.blocks:
            x = blk(x, cand_mask, ctx_hidden, ctx_mask, k_repeat=k_repeat, use_sdpa=use_sdpa)
        x = self.ln_f(x)

        # Attention pooling + masked mean pooling over non-pad candidate chars
        mask_bias = (1.0 - cand_mask) * (-1e4)
        attn_w = F.softmax(self.pool_attn(x).squeeze(-1) + mask_bias, dim=-1).unsqueeze(-1)
        h_attn = (x * attn_w).sum(dim=1)
        h_mean = (x * cand_mask.unsqueeze(-1)).sum(dim=1) / cand_mask.sum(dim=1, keepdim=True).clamp_min(1.0)

        if ctx_last is None:
            # ONNX inference: ctx_hidden has shape [1, L_ctx, D] (no padding)
            ctx_last_rep = ctx_hidden[:, -1, :].expand(BK, -1)
        else:
            ctx_last_rep = ctx_last.repeat_interleave(k_repeat, dim=0)

        feat = torch.cat([h_attn, h_mean, h_attn * ctx_last_rep], dim=-1)
        return self.head(feat).squeeze(-1)


class PinyinRerankerNet(nn.Module):
    def __init__(self, vocab_size: int):
        super().__init__()
        self.ctx_encoder = ContextEncoder(vocab_size)
        self.scorer = CandidateScorer(self.ctx_encoder.tok_emb)
        # Auxiliary LM head shares embedding matrix during training only
        self.lm_bias = nn.Parameter(torch.zeros(vocab_size))

    def forward(
        self,
        ctx_ids: torch.Tensor,
        ctx_mask: torch.Tensor,
        ctx_lens: torch.Tensor,
        cand_ids: torch.Tensor,     # [B, K, Lc]
        cand_mask: torch.Tensor,    # [B, K, Lc]
        use_sdpa: bool = True,
    ):
        B, K, Lc = cand_ids.shape
        ctx_hidden = self.ctx_encoder(ctx_ids, use_sdpa=use_sdpa)
        lm_logits = F.linear(ctx_hidden, self.ctx_encoder.tok_emb.weight, self.lm_bias)

        b_idx = torch.arange(B, device=ctx_ids.device)
        ctx_last = ctx_hidden[b_idx, ctx_lens - 1, :]
        scores = self.scorer(
            ctx_hidden,
            cand_ids.view(B * K, Lc),
            cand_mask.view(B * K, Lc),
            ctx_mask=ctx_mask,
            ctx_last=ctx_last,
            k_repeat=K,
            use_sdpa=use_sdpa,
        ).view(B, K)
        return scores, lm_logits


class ContextEncoderExport(nn.Module):
    def __init__(self, encoder: ContextEncoder):
        super().__init__()
        self.encoder = encoder

    def forward(self, ctx_ids: torch.Tensor) -> torch.Tensor:
        return self.encoder(ctx_ids, use_sdpa=False)


class CandidateScorerExport(nn.Module):
    def __init__(self, scorer: CandidateScorer):
        super().__init__()
        self.scorer = scorer

    def forward(self, ctx_hidden: torch.Tensor, cand_ids: torch.Tensor, cand_mask: torch.Tensor) -> torch.Tensor:
        return self.scorer(ctx_hidden, cand_ids, cand_mask, ctx_mask=None, ctx_last=None, k_repeat=1, use_sdpa=False)


def prepare_val_examples(val_sents: list[str], dicts: dict, max_items: int = 10000):
    cache_path = WORK_DIR / "val_examples.pkl"
    if cache_path.exists():
        with open(cache_path, "rb") as f:
            return pickle.load(f)
    rng = random.Random(12345)
    items = []
    for sent in val_sents:
        if len(items) >= max_items:
            break
        # Order candidates by rime-frost frequency (same as real candidate bar!)
        ex = sample_example_from_sentence(sent, dicts, rng, shuffle_cands=False)
        if ex is None:
            continue
        items.append(ex)
    # Extra samples if val_sents had skips
    idx = 0
    while len(items) < min(max_items, len(val_sents)):
        ex = sample_example_from_sentence(val_sents[idx % len(val_sents)], dicts, rng, shuffle_cands=False)
        if ex is not None:
            items.append(ex)
        idx += 1
        if idx > max_items * 5:
            break
    with open(cache_path, "wb") as f:
        pickle.dump(items, f, protocol=pickle.HIGHEST_PROTOCOL)
    return items


@torch.no_grad()
def evaluate_validation(
    model: PinyinRerankerNet,
    val_items: list,
    tok2id: dict[str, int],
    device: torch.device,
    limit: int = 3000,
    return_raw: bool = False,
):
    model.eval()
    sub = val_items[:limit]
    bs = 128
    rime_ok, neural_ok = [], []
    by_len_rime = defaultdict(list)
    by_len_neural = defaultdict(list)
    raw_records = []

    for start in range(0, len(sub), bs):
        chunk = sub[start : start + bs]
        B = len(chunk)
        ctx_ids = np.full((B, MAX_CTX_LEN), PAD_ID, dtype=np.int64)
        ctx_mask = np.zeros((B, MAX_CTX_LEN), dtype=np.float32)
        ctx_lens = np.zeros((B,), dtype=np.int64)
        cand_ids = np.full((B, NUM_CANDS, MAX_CAND_LEN), PAD_ID, dtype=np.int64)
        cand_mask = np.zeros((B, NUM_CANDS, MAX_CAND_LEN), dtype=np.float32)
        max_ctx, max_cand = 1, 1

        for b, (ctx, _, _, cands, _) in enumerate(chunk):
            c_enc = encode_text(ctx, tok2id, MAX_CTX_LEN, add_bos=True)
            lc = len(c_enc)
            ctx_ids[b, :lc] = c_enc
            ctx_mask[b, :lc] = 1.0
            ctx_lens[b] = lc
            if lc > max_ctx:
                max_ctx = lc
            for k, cw in enumerate(cands):
                w_enc = encode_text(cw, tok2id, MAX_CAND_LEN, add_bos=False)
                lw = len(w_enc)
                cand_ids[b, k, :lw] = w_enc
                cand_mask[b, k, :lw] = 1.0
                if lw > max_cand:
                    max_cand = lw

        with torch.amp.autocast("cuda", dtype=torch.bfloat16, enabled=(device.type == "cuda")):
            scores, _ = model(
                torch.from_numpy(ctx_ids[:, :max_ctx]).to(device),
                torch.from_numpy(ctx_mask[:, :max_ctx]).to(device),
                torch.from_numpy(ctx_lens).to(device),
                torch.from_numpy(cand_ids[:, :, :max_cand]).to(device),
                torch.from_numpy(cand_mask[:, :, :max_cand]).to(device),
                use_sdpa=True,
            )
        sc_np = scores.float().cpu().numpy()
        for b, (ctx, target, py, cands, tgt_idx) in enumerate(chunk):
            pred_idx = int(np.argmax(sc_np[b]))
            r_hit = int(tgt_idx == 0)
            n_hit = int(pred_idx == tgt_idx)
            rime_ok.append(r_hit)
            neural_ok.append(n_hit)
            L = len(target)
            bucket = "1char" if L == 1 else ("2char" if L == 2 else "3plus")
            by_len_rime[bucket].append(r_hit)
            by_len_neural[bucket].append(n_hit)
            if return_raw:
                raw_records.append((tgt_idx, L, sc_np[b].tolist()))

    model.train()
    metrics = {
        "rime_top1": 100.0 * float(np.mean(rime_ok)),
        "neural_top1": 100.0 * float(np.mean(neural_ok)),
        "rime_1char": 100.0 * float(np.mean(by_len_rime["1char"])) if by_len_rime["1char"] else 0.0,
        "neural_1char": 100.0 * float(np.mean(by_len_neural["1char"])) if by_len_neural["1char"] else 0.0,
        "rime_2char": 100.0 * float(np.mean(by_len_rime["2char"])) if by_len_rime["2char"] else 0.0,
        "neural_2char": 100.0 * float(np.mean(by_len_neural["2char"])) if by_len_neural["2char"] else 0.0,
        "rime_3plus": 100.0 * float(np.mean(by_len_rime["3plus"])) if by_len_rime["3plus"] else 0.0,
        "neural_3plus": 100.0 * float(np.mean(by_len_neural["3plus"])) if by_len_neural["3plus"] else 0.0,
    }
    return (metrics, raw_records) if return_raw else metrics


def calibrate_fusion(records: list[tuple[int, int, list[float]]]):
    def eval_params(sub, alpha: float, margin: float):
        top1 = 0
        helped = 0
        harmed = 0
        for tgt_idx, _, sc in sub:
            fused = [sc[k] - alpha * math.log(k + 1.0) for k in range(len(sc))]
            best_k = max(range(len(fused)), key=lambda k: fused[k])
            if best_k != 0 and fused[best_k] > fused[0] + margin:
                chosen = best_k
            else:
                chosen = 0
            if chosen == tgt_idx:
                top1 += 1
            if tgt_idx != 0 and chosen == tgt_idx:
                helped += 1
            elif tgt_idx == 0 and chosen != 0:
                harmed += 1
        n = len(sub)
        return 100.0 * top1 / n, 100.0 * helped / n, 100.0 * harmed / n

    cal_set = records[: len(records) // 2]
    test_set = records[len(records) // 2 :]

    best_alpha, best_margin, best_cal_acc = 0.25, 0.2, -1.0
    for a_i in range(0, 13):
        alpha = a_i * 0.1
        for m_i in range(0, 13):
            margin = m_i * 0.1
            acc, _, harm = eval_params(cal_set, alpha, margin)
            if harm <= 2.0 and acc > best_cal_acc:
                best_cal_acc = acc
                best_alpha, best_margin = alpha, margin

    if best_cal_acc < 0:
        best_alpha, best_margin = 0.3, 0.3

    t_acc, t_help, t_harm = eval_params(test_set, best_alpha, best_margin)
    base_rime = 100.0 * sum(1 for tgt, _, _ in test_set if tgt == 0) / max(1, len(test_set))
    pure_nn = 100.0 * sum(1 for tgt, _, sc in test_set if int(np.argmax(sc)) == tgt) / max(1, len(test_set))
    return {
        "alpha": round(best_alpha, 2),
        "margin": round(best_margin, 2),
        "test_rime_top1": round(base_rime, 2),
        "test_pure_neural_top1": round(pure_nn, 2),
        "test_fused_top1": round(t_acc, 2),
        "test_helped_pct": round(t_help, 2),
        "test_harmed_pct": round(t_harm, 2),
    }


def train_model(train_sents: list[str], val_items: list, dicts: dict, vocab_list: list[str], tok2id: dict[str, int]):
    ckpt_path = PERSIST_DIR / "reranker_best.pt"
    resume_path = PERSIST_DIR / "reranker_resume.pt"
    done_flag = PERSIST_DIR / "training_done.flag"
    max_steps_per_run = 50000

    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    model = PinyinRerankerNet(len(vocab_list)).to(device)
    ctx_p = sum(p.numel() for p in model.ctx_encoder.parameters())
    sc_p = sum(p.numel() for p in model.scorer.parameters()) - model.ctx_encoder.tok_emb.weight.numel()
    print(f"[2/5] PinyinRerankerNet on {device}: ctx={ctx_p:,} + scorer_non_emb={sc_p:,} params", flush=True)

    if done_flag.exists() and ckpt_path.exists():
        print("  Found training_done.flag & reranker_best.pt, loading...", flush=True)
        model.load_state_dict(torch.load(ckpt_path, map_location=device))
        metrics, raw_records = evaluate_validation(model, val_items, tok2id, device, limit=len(val_items), return_raw=True)
        calib = calibrate_fusion(raw_records)
        print("  Cached metrics:", metrics, "Calib:", calib, flush=True)
        return model.cpu().eval(), metrics, calib

    batch_size = 512
    total_steps = 50000
    eval_every = 2500
    n_workers = min(6, os.cpu_count() or 4)
    ds = RerankerDataset(train_sents, dicts, tok2id, batch_size=batch_size)
    loader = DataLoader(ds, batch_size=None, num_workers=n_workers, prefetch_factor=4, pin_memory=True)
    it = iter(loader)

    optimizer = torch.optim.AdamW(model.parameters(), lr=7e-4, betas=(0.9, 0.95), weight_decay=0.02)

    start_step = 0
    best_acc = -1.0
    best_metrics = {}
    if resume_path.exists():
        st = torch.load(resume_path, map_location=device)
        model.load_state_dict(st["model"])
        optimizer.load_state_dict(st["optimizer"])
        start_step = int(st["step"])
        best_acc = float(st["best_acc"])
        best_metrics = dict(st.get("best_metrics", {}))
        print(f"  Resuming from reranker_resume.pt at step={start_step}/{total_steps} (best_acc={best_acc:.2f}%)", flush=True)

    def lr_at(step: int):
        warmup = 2500
        if step < warmup:
            return 7e-4 * (step + 1) / warmup
        prog = (step - warmup) / max(total_steps - warmup, 1)
        return 2e-5 + 0.5 * (7e-4 - 2e-5) * (1.0 + math.cos(math.pi * prog))

    end_step = min(total_steps, start_step + max_steps_per_run)
    t0 = time.time()
    model.train()
    print(f"[3/5] Training PinyinRerankerNet steps {start_step} -> {end_step} (target={total_steps:,}, batch={batch_size})...", flush=True)

    for step in range(start_step, end_step):
        lr = lr_at(step)
        for pg in optimizer.param_groups:
            pg["lr"] = lr

        ctx_ids, ctx_mask, ctx_lens, lm_tgt, cand_ids, cand_mask, labels = next(it)
        ctx_ids = ctx_ids.to(device, non_blocking=True)
        ctx_mask = ctx_mask.to(device, non_blocking=True)
        ctx_lens = ctx_lens.to(device, non_blocking=True)
        lm_tgt = lm_tgt.to(device, non_blocking=True)
        cand_ids = cand_ids.to(device, non_blocking=True)
        cand_mask = cand_mask.to(device, non_blocking=True)
        labels = labels.to(device, non_blocking=True)

        lm_w = 0.35 - 0.25 * (step / total_steps)
        optimizer.zero_grad(set_to_none=True)
        with torch.amp.autocast("cuda", dtype=torch.bfloat16, enabled=(device.type == "cuda")):
            scores, lm_logits = model(ctx_ids, ctx_mask, ctx_lens, cand_ids, cand_mask, use_sdpa=True)
            rerank_loss = F.cross_entropy(scores, labels)
            lm_loss = F.cross_entropy(
                lm_logits.view(-1, lm_logits.size(-1)),
                lm_tgt.view(-1),
                ignore_index=-100,
            )
            loss = rerank_loss + lm_w * lm_loss

        loss.backward()
        torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
        optimizer.step()

        is_chunk_end = (step + 1 == end_step)
        if step == start_step:
            print(f"  [Step {step+1}/{total_steps}] loss={loss.item():.4f} rr={rerank_loss.item():.4f} lm={lm_loss.item():.4f}", flush=True)
        elif (step + 1) % eval_every == 0 or is_chunk_end:
            metrics = evaluate_validation(model, val_items, tok2id, device, limit=2500)
            if metrics["neural_top1"] > best_acc:
                best_acc = metrics["neural_top1"]
                best_metrics = metrics
                torch.save(model.state_dict(), ckpt_path)
            tmp_res = PERSIST_DIR / "reranker_resume.pt.tmp"
            torch.save(
                {
                    "step": step + 1,
                    "best_acc": best_acc,
                    "best_metrics": best_metrics,
                    "model": model.state_dict(),
                    "optimizer": optimizer.state_dict(),
                },
                tmp_res,
            )
            tmp_res.replace(resume_path)
            print(
                f"  [Step {step+1}/{total_steps}] loss={loss.item():.4f} "
                f"rime={metrics['rime_top1']:.2f}% -> neural={metrics['neural_top1']:.2f}% "
                f"(1ch={metrics['rime_1char']:.1f}->{metrics['neural_1char']:.1f}%, "
                f"2ch={metrics['rime_2char']:.1f}->{metrics['neural_2char']:.1f}%, "
                f"3+ch={metrics['rime_3plus']:.1f}->{metrics['neural_3plus']:.1f}%) "
                f"({time.time() - t0:.0f}s)",
                flush=True,
            )
        elif (step + 1) % 500 == 0:
            print(
                f"  [Step {step+1}/{total_steps}] loss={loss.item():.4f} rr={rerank_loss.item():.4f} lm={lm_loss.item():.4f} ({time.time() - t0:.0f}s)",
                flush=True,
            )

    if end_step < total_steps:
        print(f"CHUNK_DONE step={end_step}/{total_steps} best_acc={best_acc:.2f}%", flush=True)
        return None, None, None

    done_flag.write_text("done\n")
    model.load_state_dict(torch.load(ckpt_path, map_location=device))
    full_metrics, raw_records = evaluate_validation(model, val_items, tok2id, device, limit=len(val_items), return_raw=True)
    calib = calibrate_fusion(raw_records)
    print(f"  Full Val ({len(val_items)}): {full_metrics}", flush=True)
    print(f"  Calibrated Fusion: {calib}", flush=True)
    return model.cpu().eval(), full_metrics, calib


def export_quantize_and_verify(
    model: PinyinRerankerNet,
    dicts: dict,
    vocab_list: list[str],
    tok2id: dict[str, int],
    metrics: dict,
    calib: dict,
):
    print("[4/5] Exporting ContextEncoder & CandidateScorer ONNX (opset 17) & INT8 quantization...", flush=True)
    ctx_fp32 = WORK_DIR / "reranker_ctx.fp32.onnx"
    score_fp32 = WORK_DIR / "reranker_score.fp32.onnx"
    ctx_int8 = OUT_DIR / "reranker_ctx.int8.onnx"
    score_int8 = OUT_DIR / "reranker_score.int8.onnx"
    vocab_out = OUT_DIR / "reranker_vocab.txt"

    with open(vocab_out, "w", encoding="utf-8") as fv:
        for tok in vocab_list:
            fv.write(tok + "\n")

    ctx_mod = ContextEncoderExport(model.ctx_encoder).eval()
    score_mod = CandidateScorerExport(model.scorer).eval()

    d_ctx = torch.tensor([[BOS_ID, 4, 5, 6, 7]], dtype=torch.long)
    torch.onnx.export(
        ctx_mod,
        (d_ctx,),
        str(ctx_fp32),
        dynamo=False,
        export_params=True,
        opset_version=17,
        do_constant_folding=True,
        input_names=["ctx_ids"],
        output_names=["ctx_hidden"],
        dynamic_axes={"ctx_ids": {1: "ctx_len"}, "ctx_hidden": {1: "ctx_len"}},
    )

    d_hidden = torch.randn((1, 5, D_MODEL), dtype=torch.float32)
    d_cids = torch.tensor([[4, 5, PAD_ID], [6, 7, 8]], dtype=torch.long)
    d_cmask = torch.tensor([[1.0, 1.0, 0.0], [1.0, 1.0, 1.0]], dtype=torch.float32)
    torch.onnx.export(
        score_mod,
        (d_hidden, d_cids, d_cmask),
        str(score_fp32),
        dynamo=False,
        export_params=True,
        opset_version=17,
        do_constant_folding=True,
        input_names=["ctx_hidden", "cand_ids", "cand_mask"],
        output_names=["scores"],
        dynamic_axes={
            "ctx_hidden": {1: "ctx_len"},
            "cand_ids": {0: "num_cands", 1: "cand_len"},
            "cand_mask": {0: "num_cands", 1: "cand_len"},
            "scores": {0: "num_cands"},
        },
    )

    quantize_dynamic(str(ctx_fp32), str(ctx_int8), weight_type=QuantType.QInt8)
    quantize_dynamic(str(score_fp32), str(score_int8), weight_type=QuantType.QInt8)

    ctx_mb = ctx_int8.stat().st_size / 1_048_576
    sc_mb = score_int8.stat().st_size / 1_048_576
    vocab_mb = vocab_out.stat().st_size / 1_048_576
    print(
        f"  INT8 sizes: ctx={ctx_mb:.2f} MB, score={sc_mb:.2f} MB, vocab={vocab_mb:.2f} MB (total={ctx_mb+sc_mb+vocab_mb:.2f} MB)",
        flush=True,
    )

    print("[5/5] Verifying ONNX dynamic shapes, FP32-vs-INT8 parity, CPU latency & realistic showcase...", flush=True)
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 4
    opts.inter_op_num_threads = 1
    so_ctx_fp = ort.InferenceSession(str(ctx_fp32), sess_options=opts, providers=["CPUExecutionProvider"])
    so_sc_fp = ort.InferenceSession(str(score_fp32), sess_options=opts, providers=["CPUExecutionProvider"])
    so_ctx_q = ort.InferenceSession(str(ctx_int8), sess_options=opts, providers=["CPUExecutionProvider"])
    so_sc_q = ort.InferenceSession(str(score_int8), sess_options=opts, providers=["CPUExecutionProvider"])

    def encode_cands_np(cands: list[str]):
        max_l = max(len(c) for c in cands)
        cids = np.full((len(cands), max_l), PAD_ID, dtype=np.int64)
        cmask = np.zeros((len(cands), max_l), dtype=np.float32)
        for i, w in enumerate(cands):
            enc = encode_text(w, tok2id, MAX_CAND_LEN, add_bos=False)
            cids[i, : len(enc)] = enc
            cmask[i, : len(enc)] = 1.0
        return cids, cmask

    def run_pair(so_ctx, so_sc, ctx_text: str, cands: list[str]):
        c_enc = encode_text(ctx_text, tok2id, MAX_CTX_LEN, add_bos=True)
        cid_np = np.array([c_enc], dtype=np.int64)
        hid = so_ctx.run(["ctx_hidden"], {"ctx_ids": cid_np})[0]
        w_ids, w_mask = encode_cands_np(cands)
        sc = so_sc.run(["scores"], {"ctx_hidden": hid, "cand_ids": w_ids, "cand_mask": w_mask})[0]
        return sc

    # Dynamic shape verification
    for ctx_t, cs in [("a", ["在", "再"]), ("把代码提交到", ["仓库", "苍酷"]), ("今天天气真不错我们一起去公园散步吧", ["散步", "三步", "散布"])]:
        s_q = run_pair(so_ctx_q, so_sc_q, ctx_t, cs)
        assert s_q.shape == (len(cs),), f"Unexpected shape {s_q.shape}"

    showcase = [
        ("把代码推到", ["仓库", "苍酷", "藏库"], "仓库"),
        ("他", ["的", "地", "得"], "的"),
        ("跑", ["的", "地", "得"], "得"),
        ("高兴", ["的", "地", "得"], "地"),
        ("说", ["得", "的", "地"], "得"),
        ("我明天", ["在", "再", "载"], "再"),
        ("我住", ["在", "再", "载"], "在"),
        ("今天要", ["做", "作", "坐", "座"], "做"),
        ("写完", ["作", "做", "坐"], "作"),
        ("这本书我早就看", ["过", "果", "国"], "过"),
        ("这首歌的旋律很", ["动听", "洞庭", "冻挺"], "动听"),
        ("去江西旅游看了", ["洞庭", "动听"], "洞庭"),
        ("请大家", ["佩", "配", "赔"], "配"),
        ("他", ["以", "已", "椅"], "已"),
        ("可", ["以", "已", "椅"], "以"),
        ("你去", ["哪", "那", "拿"], "哪"),
        ("在", ["那", "哪", "拿"], "那"),
        ("这件衣服很", ["合身", "和深", "河神"], "合身"),
        ("把微信", ["账", "帐", "涨"], "账"),
        ("一定要", ["注意", "主意", "主义"], "注意"),
        ("我有个好", ["主意", "注意", "主义"], "主意"),
        ("他们正在", ["举行", "句型", "巨型"], "举行"),
        ("请核对一下收件", ["地址", "抵制", "地质"], "地址"),
        ("大家都很", ["期待", "气带", "七代"], "期待"),
        ("这次比赛我们一定要", ["加油", "加由", "假油"], "加油"),
    ]

    agree = 0
    golden = []
    print("\n=== Sample Contextual Homophone Reranking (INT8 ONNX) ===", flush=True)
    for ctx_t, cands, expect in showcase:
        s_fp = run_pair(so_ctx_fp, so_sc_fp, ctx_t, cands)
        s_q = run_pair(so_ctx_q, so_sc_q, ctx_t, cands)
        top_fp = int(np.argmax(s_fp))
        top_q = int(np.argmax(s_q))
        if top_fp == top_q:
            agree += 1
        pred_w = cands[top_q]
        ok = pred_w == expect
        tag = "OK  " if ok else "DIFF"
        print(f"  [{tag}] {ctx_t} + [{', '.join(cands)}] -> {pred_w} (expect: {expect})", flush=True)
        golden.append({"ctx": ctx_t, "cands": cands, "pred": pred_w, "expect": expect, "scores_int8": [round(float(x), 3) for x in s_q]})

    agree_pct = 100.0 * agree / len(showcase)

    # Benchmark CPU latency on representative IME shapes (L_ctx=24, K=12, L_cand=2)
    ctx_bench = np.array([encode_text("我今天下班后打算去楼下吃火锅你要不要一起来", tok2id, MAX_CTX_LEN, add_bos=True)], dtype=np.int64)
    hid_bench = so_ctx_q.run(["ctx_hidden"], {"ctx_ids": ctx_bench})[0]
    w_ids_b, w_mask_b = encode_cands_np(["一起", "义气", "仪器", "遗弃", "驿骑", "意气", "异奇", "弈棋", "衣器", "亿起", "艺伎", "宜其"])

    for _ in range(5):
        so_ctx_q.run(["ctx_hidden"], {"ctx_ids": ctx_bench})
        so_sc_q.run(["scores"], {"ctx_hidden": hid_bench, "cand_ids": w_ids_b, "cand_mask": w_mask_b})

    t_c = []
    for _ in range(30):
        t0 = time.perf_counter()
        so_ctx_q.run(["ctx_hidden"], {"ctx_ids": ctx_bench})
        t_c.append((time.perf_counter() - t0) * 1000.0)

    t_s = []
    for _ in range(50):
        t0 = time.perf_counter()
        so_sc_q.run(["scores"], {"ctx_hidden": hid_bench, "cand_ids": w_ids_b, "cand_mask": w_mask_b})
        t_s.append((time.perf_counter() - t0) * 1000.0)

    ctx_ms = float(np.mean(t_c))
    score_ms = float(np.mean(t_s))
    print(f"\nFP32 vs INT8 Top-1 agreement: {agree_pct:.1f}% | CPU latency: ctx={ctx_ms:.2f} ms, scorer(K=12)={score_ms:.2f} ms", flush=True)

    meta = {
        "architecture": "PinyinRerankerNet",
        "d_model": D_MODEL,
        "n_ctx_layers": N_CTX_LAYERS,
        "n_score_layers": N_SCORE_LAYERS,
        "n_heads": N_HEADS,
        "d_ff": D_FF,
        "vocab_size": len(vocab_list),
        "max_ctx_len": MAX_CTX_LEN,
        "max_cand_len": MAX_CAND_LEN,
        "ctx_int8_mb": round(ctx_mb, 2),
        "score_int8_mb": round(sc_mb, 2),
        "vocab_mb": round(vocab_mb, 2),
        "total_mb": round(ctx_mb + sc_mb + vocab_mb, 2),
        "fp32_int8_agreement_pct": round(agree_pct, 2),
        "mean_ctx_cpu_ms": round(ctx_ms, 2),
        "mean_score_cpu_ms": round(score_ms, 2),
        "alpha": calib["alpha"],
        "margin": calib["margin"],
        "val_metrics": {k: round(v, 2) for k, v in metrics.items()},
        "calibration": calib,
    }
    with open(OUT_DIR / "reranker_meta.json", "w", encoding="utf-8") as fm:
        json.dump(meta, fm, ensure_ascii=False, indent=2)
    with open(OUT_DIR / "reranker_golden.json", "w", encoding="utf-8") as fg:
        json.dump(golden, fg, ensure_ascii=False, indent=2)
    if PERSIST_DIR != WORK_DIR:
        persist_out = PERSIST_DIR / "output"
        persist_out.mkdir(parents=True, exist_ok=True)
        for p in OUT_DIR.iterdir():
            if p.is_file():
                shutil.copy2(p, persist_out / p.name)
    print(f"DONE! Reranker artifacts saved in: {OUT_DIR}", flush=True)


def main():
    dicts = fetch_rime_frost()
    train_sents, val_sents, vocab_list = build_corpus_and_vocab(dicts)
    tok2id = {t: i for i, t in enumerate(vocab_list)}
    val_items = prepare_val_examples(val_sents, dicts, max_items=10000)
    print(f"  Prepared {len(val_items):,} held-out validation homophone tasks.", flush=True)
    model, metrics, calib = train_model(train_sents, val_items, dicts, vocab_list, tok2id)
    if model is None:
        return
    export_quantize_and_verify(model, dicts, vocab_list, tok2id, metrics, calib)


if __name__ == "__main__":
    main()
