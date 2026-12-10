#!/usr/bin/env python3
# SPDX-License-Identifier: LGPL-2.1-or-later
"""
Train, distill/fine-tune on synthetic daily mobile chat, export, quantize, and verify
a stronger v2 Chinese IME next-word / short-phrase prediction model (ONNX INT8, <= 40 MB)
for fcitx5-android-mod. Drop-in compatible with OfflinePredict.kt and onnx_predict.cpp.
"""

import gc
import json
import math
import os
import random
import re
import sys
import time
import unicodedata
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
from onnx import TensorProto, helper, numpy_helper
import onnxruntime as ort
from onnxruntime.quantization import QuantType, quantize_dynamic
import sentencepiece as spm
import torch
import torch.nn as nn
import torch.nn.functional as F
from datasets import load_dataset


WORK_DIR = Path("/content/ime_v2_work")
OUT_DIR = WORK_DIR / "output"
WORK_DIR.mkdir(parents=True, exist_ok=True)
OUT_DIR.mkdir(parents=True, exist_ok=True)

SEED = 2026
random.seed(SEED)
np.random.seed(SEED)
torch.manual_seed(SEED)

# Upgraded v2 hyperparameters: ~25.6M params -> ~34 MB INT8 ONNX (per-row uint8 Gather)
VOCAB_SIZE = 20480
MAX_SEQ_LEN = 64
D_MODEL = 384
N_LAYERS = 10
N_HEADS = 6
D_FF = 1536
DROPOUT = 0.05

UNK_ID = 0
BOS_ID = 1
EOS_ID = 2
PAD_ID = 3

URL_RE = re.compile(r"https?://\S+|www\.\S+", re.IGNORECASE)
HTML_RE = re.compile(r"<[^>]+>")
WS_RE = re.compile(r"[ \t\u3000]+")
CJK_RE = re.compile(r"[\u4e00-\u9fff]")
BAD_CHARS_RE = re.compile(r"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]")
PREFIX_RE = re.compile(r"^(?:#+\s*|[-*•·]\s*|\d+[.、)）]\s*)")
TRAD_ONLY_CHARS = set("對說這來們會時後發開問個實動種經頭點見現長進業過話樣機書還給讓邊關認覺麼為無與從體學國")


def clean_lines(text: str, min_len: int = 6, max_len: int = 220, drop_trad: bool = True) -> list[str]:
    if not text:
        return []
    text = URL_RE.sub("", text)
    text = HTML_RE.sub("", text)
    text = BAD_CHARS_RE.sub("", text)
    lines = []
    for raw in text.replace("\r", "\n").split("\n"):
        s = WS_RE.sub(" ", raw).strip()
        s = PREFIX_RE.sub("", s).strip()
        s = s.rstrip(":：")
        if len(s) < min_len:
            continue
        cjk_chars = CJK_RE.findall(s)
        cjk_cnt = len(cjk_chars)
        if cjk_cnt < 4 or cjk_cnt / max(len(s), 1) < 0.45:
            continue
        if drop_trad:
            trad_cnt = sum(1 for ch in cjk_chars if ch in TRAD_ONLY_CHARS)
            if trad_cnt / max(cjk_cnt, 1) > 0.03:
                continue
        if any(tok in s for tok in ("```", "http", "def ", "class ", "import ", "SELECT ", "{", "}", "###")):
            continue
        if len(s) > max_len:
            parts = re.split(r"(?<=[。！？；])", s)
            buf = ""
            for p in parts:
                p = p.strip()
                if not p:
                    continue
                if len(buf) + len(p) <= max_len:
                    buf += p
                else:
                    if len(buf) >= min_len:
                        lines.append(buf)
                    buf = p[:max_len]
            if len(buf) >= min_len:
                lines.append(buf)
        else:
            lines.append(s)
    return lines


def extract_texts(row: dict, keys: list[str]) -> list[str]:
    out = []
    for k in keys:
        val = row.get(k)
        if isinstance(val, str) and val:
            out.append(val)
        elif isinstance(val, list):
            for item in val:
                if isinstance(item, dict):
                    txt = item.get("value") or item.get("content") or item.get("text")
                    if isinstance(txt, str) and txt:
                        out.append(txt)
                elif isinstance(item, str) and item:
                    out.append(item)
    return out


def stream_corpus(conv_target_mb: float = 680.0, gen_target_mb: float = 340.0):
    conv_file = WORK_DIR / "corpus_conv.txt"
    gen_file = WORK_DIR / "corpus_gen.txt"
    val_file = WORK_DIR / "corpus_val.txt"

    if conv_file.exists() and gen_file.exists() and val_file.exists():
        print("[1/7] Using cached cleaned v2 corpus files.", flush=True)
        return conv_file, gen_file, val_file

    print("[1/7] Streaming & cleaning ~1.0 GB Simplified Chinese corpus...", flush=True)
    seen_hashes = set()
    val_lines = []

    def dedup_accept(line: str) -> bool:
        if len(line) < 6:
            return False
        h = hash(line[:48] + line[-16:])
        if h in seen_hashes:
            return False
        if len(seen_hashes) < 6_000_000:
            seen_hashes.add(h)
        return True

    conv_sources = [
        ("YeungNLP/firefly-train-1.1M", None, ["input", "target"], 150 * 1024 * 1024),
        ("BelleGroup/train_3.5M_CN", None, ["conversations"], 220 * 1024 * 1024),
        ("BelleGroup/train_2M_CN", None, ["instruction", "output"], 140 * 1024 * 1024),
        ("wangrui6/Zhihu-KOL", None, ["INSTRUCTION", "RESPONSE"], 120 * 1024 * 1024),
        ("BAAI/COIG-PC-core", None, ["instruction", "output"], 80 * 1024 * 1024),
    ]

    conv_bytes = 0
    with open(conv_file, "w", encoding="utf-8") as f_conv:
        for repo, cfg, keys, quota in conv_sources:
            if conv_bytes >= conv_target_mb * 1024 * 1024:
                break
            src_bytes = 0
            print(f"  Streaming {repo}...", flush=True)
            try:
                ds = load_dataset(repo, cfg, split="train", streaming=True, token=False)
                for row in ds:
                    for val in extract_texts(row, keys):
                        for ln in clean_lines(val):
                            if not dedup_accept(ln):
                                continue
                            if len(val_lines) < 2500 and random.random() < 0.004:
                                val_lines.append(ln)
                                continue
                            encoded = (ln + "\n").encode("utf-8")
                            f_conv.write(ln + "\n")
                            b = len(encoded)
                            src_bytes += b
                            conv_bytes += b
                    if src_bytes >= quota or conv_bytes >= conv_target_mb * 1024 * 1024:
                        break
            except Exception as e:
                print(f"  Warning on {repo}: {e}", flush=True)
            print(f"  -> {repo}: {src_bytes / 1048576:.1f} MB (conv total: {conv_bytes / 1048576:.1f} MB)", flush=True)

    gen_sources = [
        ("opencsg/chinese-fineweb-edu", None, ["text"], 230 * 1024 * 1024),
        ("pleisto/wikipedia-cn-20230720-filtered", None, ["completion"], 110 * 1024 * 1024),
    ]

    gen_bytes = 0
    with open(gen_file, "w", encoding="utf-8") as f_gen:
        for repo, cfg, keys, quota in gen_sources:
            if gen_bytes >= gen_target_mb * 1024 * 1024:
                break
            src_bytes = 0
            print(f"  Streaming {repo}...", flush=True)
            try:
                ds = load_dataset(repo, cfg, split="train", streaming=True, token=False)
                for row in ds:
                    for val in extract_texts(row, keys):
                        for ln in clean_lines(val):
                            if not dedup_accept(ln):
                                continue
                            if len(val_lines) < 3000 and random.random() < 0.002:
                                val_lines.append(ln)
                                continue
                            encoded = (ln + "\n").encode("utf-8")
                            f_gen.write(ln + "\n")
                            b = len(encoded)
                            src_bytes += b
                            gen_bytes += b
                    if src_bytes >= quota or gen_bytes >= gen_target_mb * 1024 * 1024:
                        break
            except Exception as e:
                print(f"  Warning on {repo}: {e}", flush=True)
            print(f"  -> {repo}: {src_bytes / 1048576:.1f} MB (gen total: {gen_bytes / 1048576:.1f} MB)", flush=True)

    with open(val_file, "w", encoding="utf-8") as f_val:
        for ln in val_lines[:2500]:
            f_val.write(ln + "\n")
    print(f"  -> Corpus ready: conv={conv_bytes / 1048576:.1f} MB, gen={gen_bytes / 1048576:.1f} MB, val={min(len(val_lines), 2500)} lines", flush=True)
    return conv_file, gen_file, val_file


class UnigramRefTokenizer:
    """Exact Unigram Viterbi encoder matching OfflinePredict.kt (with NFKC)."""

    def __init__(self, vocab_tsv: Path):
        self.pieces: list[str] = []
        self.scores: list[float] = []
        self.trie: dict = {}
        min_score = 0.0
        with open(vocab_tsv, "r", encoding="utf-8") as f:
            for line in f:
                line = line.rstrip("\n")
                if not line:
                    continue
                idx_s, esc_piece, score_s = line.split("\t")
                idx = int(idx_s)
                piece = self._unescape(esc_piece)
                score = float(score_s)
                assert idx == len(self.pieces)
                self.pieces.append(piece)
                self.scores.append(score)
                if idx >= 4:
                    if score < min_score:
                        min_score = score
                    node = self.trie
                    for ch in piece:
                        node = node.setdefault(ch, {})
                    node[None] = (idx, score)
        self.unk_score = min_score - 10.0

    @staticmethod
    def _unescape(s: str) -> str:
        if "\\" not in s:
            return s
        out = []
        i = 0
        while i < len(s):
            if s[i] == "\\" and i + 1 < len(s):
                nxt = s[i + 1]
                if nxt == "\\":
                    out.append("\\"); i += 2
                elif nxt == "t":
                    out.append("\t"); i += 2
                elif nxt == "n":
                    out.append("\n"); i += 2
                elif nxt == "r":
                    out.append("\r"); i += 2
                else:
                    out.append(s[i]); i += 1
            else:
                out.append(s[i]); i += 1
        return "".join(out)

    def encode(self, text: str) -> list[int]:
        if not text:
            return []
        norm = unicodedata.normalize("NFKC", text).replace(" ", "\u2581")
        n = len(norm)
        best_score = [-1e30] * (n + 1)
        best_len = [1] * (n + 1)
        best_id = [UNK_ID] * (n + 1)
        best_score[0] = 0.0

        for i in range(n):
            if best_score[i] <= -1e29:
                continue
            node = self.trie
            j = i
            while j < n and norm[j] in node:
                node = node[norm[j]]
                j += 1
                if None in node:
                    tid, sc = node[None]
                    cand = best_score[i] + sc
                    if cand > best_score[j]:
                        best_score[j] = cand
                        best_len[j] = j - i
                        best_id[j] = tid
            cand_unk = best_score[i] + self.unk_score
            if cand_unk > best_score[i + 1]:
                best_score[i + 1] = cand_unk
                best_len[i + 1] = 1
                best_id[i + 1] = UNK_ID

        ids = []
        pos = n
        while pos > 0:
            tid = best_id[pos]
            step = best_len[pos]
            if not (tid == UNK_ID and ids and ids[-1] == UNK_ID):
                ids.append(tid)
            pos -= step
        ids.reverse()
        return ids

    def decode(self, ids: list[int]) -> str:
        return "".join(self.pieces[tid] for tid in ids if 4 <= tid < len(self.pieces)).replace("\u2581", " ")


def train_tokenizer(conv_file: Path, gen_file: Path, val_file: Path):
    spm_prefix = WORK_DIR / "ime_spm_v2"
    spm_model = WORK_DIR / "ime_spm_v2.model"
    vocab_tsv = OUT_DIR / "vocab.tsv"
    golden_json = OUT_DIR / "tokenizer_golden.json"

    if not spm_model.exists():
        print("[2/7] Training SentencePiece Unigram tokenizer (20,480)...", flush=True)
        sample_file = WORK_DIR / "spm_sample.txt"
        with open(sample_file, "w", encoding="utf-8") as fout:
            with open(conv_file, "r", encoding="utf-8") as f:
                for idx, ln in enumerate(f):
                    if idx >= 300_000:
                        break
                    fout.write(ln)
            with open(gen_file, "r", encoding="utf-8") as f:
                for idx, ln in enumerate(f):
                    if idx >= 120_000:
                        break
                    fout.write(ln)

        spm.SentencePieceTrainer.train(
            input=str(sample_file),
            model_prefix=str(spm_prefix),
            vocab_size=VOCAB_SIZE,
            model_type="unigram",
            input_sentence_size=280_000,
            shuffle_input_sentence=True,
            character_coverage=0.9995,
            max_sentencepiece_length=6,
            add_dummy_prefix=False,
            remove_extra_whitespaces=False,
            split_by_unicode_script=True,
            split_by_number=True,
            unk_id=UNK_ID,
            bos_id=BOS_ID,
            eos_id=EOS_ID,
            pad_id=PAD_ID,
            num_threads=min(8, os.cpu_count() or 4),
        )
    else:
        print("[2/7] Using existing SentencePiece v2 model.", flush=True)

    sp = spm.SentencePieceProcessor(model_file=str(spm_model))
    with open(vocab_tsv, "w", encoding="utf-8") as f:
        for i in range(sp.get_piece_size()):
            piece = sp.id_to_piece(i)
            esc = (
                piece.replace("\\", "\\\\")
                .replace("\t", "\\t")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
            )
            f.write(f"{i}\t{esc}\t{sp.get_score(i):.6f}\n")

    ref_tok = UnigramRefTokenizer(vocab_tsv)
    test_strings = [
        "我们", "明天下午", "不好意思，今天有点忙", "我觉得这个方案不错",
        "今天天气真好啊", "谢谢你的帮助", "晚上一起去吃饭吧", "请问一下怎么走",
        "好的没问题", "最近工作怎么样", "Hello world你好世界", "2026年12月9日",
        "大概10点半左右", "能不能发个定位给我", "哈哈哈哈笑死我了", "先这样，回头联系",
        "我已经到楼下了", "这个功能真的很好用", "等会儿开完会再说", "买了一杯冰美式咖啡",
    ]
    val_samples = []
    with open(val_file, "r", encoding="utf-8") as fv:
        for idx, ln in enumerate(fv):
            if idx >= 480:
                break
            val_samples.append(ln.strip())
    all_checks = test_strings + val_samples
    exact = sum(1 for s in all_checks if ref_tok.encode(s) == sp.encode(s, out_type=int))
    pct = 100.0 * exact / max(len(all_checks), 1)
    print(f"  Tokenizer parity vs SentencePiece (with NFKC): {exact}/{len(all_checks)} ({pct:.2f}%)", flush=True)
    assert pct >= 99.0, f"Tokenizer parity too low: {pct:.2f}%"

    golden = [{"text": s, "ids": sp.encode(s, out_type=int)} for s in test_strings]
    with open(golden_json, "w", encoding="utf-8") as fg:
        json.dump(golden, fg, ensure_ascii=False, indent=2)

    return sp, ref_tok


def encode_file_to_bin(src: Path, dst: Path, sp: spm.SentencePieceProcessor, max_lines: int = 8_000_000):
    if dst.exists():
        n_toks = dst.stat().st_size // 2
        print(f"  -> {dst.name} (cached): {n_toks:,} tokens", flush=True)
        return
    buf = []
    total_toks = 0
    with open(src, "r", encoding="utf-8") as fin, open(dst, "wb") as fout:
        batch = []
        for idx, ln in enumerate(fin):
            if idx >= max_lines:
                break
            s = ln.strip()
            if not s:
                continue
            batch.append(s)
            if len(batch) >= 8192:
                for ids in sp.encode(batch, out_type=int):
                    buf.append(BOS_ID)
                    buf.extend(ids)
                    buf.append(EOS_ID)
                fout.write(np.array(buf, dtype=np.uint16).tobytes())
                total_toks += len(buf)
                buf.clear()
                batch.clear()
        if batch:
            for ids in sp.encode(batch, out_type=int):
                buf.append(BOS_ID)
                buf.extend(ids)
                buf.append(EOS_ID)
            fout.write(np.array(buf, dtype=np.uint16).tobytes())
            total_toks += len(buf)
    print(f"  -> {dst.name}: {total_toks:,} tokens", flush=True)


class CausalBlock(nn.Module):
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

    def forward(self, x: torch.Tensor, mask: torch.Tensor | None = None) -> torch.Tensor:
        b, t, c = x.shape
        h = self.ln1(x)
        qkv = self.qkv(h).view(b, t, 3, self.n_heads, self.head_dim)
        q = qkv[:, :, 0].transpose(1, 2)
        k = qkv[:, :, 1].transpose(1, 2)
        v = qkv[:, :, 2].transpose(1, 2)
        if mask is None:
            y = F.scaled_dot_product_attention(q, k, v, is_causal=True)
        else:
            att = torch.matmul(q, k.transpose(-2, -1)) * (1.0 / math.sqrt(self.head_dim))
            att = F.softmax(att + mask, dim=-1)
            y = torch.matmul(att, v)
        y = y.transpose(1, 2).contiguous().view(b, t, c)
        x = x + self.drop(self.proj(y))
        x = x + self.drop(self.fc2(F.gelu(self.fc1(self.ln2(x)))))
        return x


class ImeNanoGPTv2(nn.Module):
    def __init__(self):
        super().__init__()
        self.tok_emb = nn.Embedding(VOCAB_SIZE, D_MODEL)
        self.pos_emb = nn.Embedding(MAX_SEQ_LEN, D_MODEL)
        self.drop = nn.Dropout(DROPOUT)
        self.blocks = nn.ModuleList(
            [CausalBlock(D_MODEL, N_HEADS, D_FF, DROPOUT) for _ in range(N_LAYERS)]
        )
        self.ln_f = nn.LayerNorm(D_MODEL)
        self.lm_head = nn.Linear(D_MODEL, VOCAB_SIZE, bias=False)
        self.lm_head.weight = self.tok_emb.weight
        self.apply(self._init_weights)

    def _init_weights(self, m):
        if isinstance(m, nn.Linear):
            nn.init.normal_(m.weight, mean=0.0, std=0.02)
            if m.bias is not None:
                nn.init.zeros_(m.bias)
        elif isinstance(m, nn.Embedding):
            nn.init.normal_(m.weight, mean=0.0, std=0.02)

    def forward(self, input_ids: torch.Tensor) -> torch.Tensor:
        b, t = input_ids.shape
        pos = torch.arange(0, t, dtype=torch.long, device=input_ids.device).unsqueeze(0)
        x = self.drop(self.tok_emb(input_ids) + self.pos_emb(pos))
        for blk in self.blocks:
            x = blk(x, None)
        x = self.ln_f(x)
        return self.lm_head(x)


class ImePredictExport(nn.Module):
    def __init__(self, model: ImeNanoGPTv2):
        super().__init__()
        self.model = model

    def forward(self, input_ids: torch.Tensor) -> torch.Tensor:
        b, t = input_ids.shape
        pos = torch.arange(0, t, dtype=torch.long, device=input_ids.device).unsqueeze(0)
        x = self.model.tok_emb(input_ids) + self.model.pos_emb(pos)
        tri = torch.triu(torch.ones((t, t), device=input_ids.device, dtype=x.dtype), diagonal=1)
        mask = (tri * -1e4).unsqueeze(0).unsqueeze(0)
        for blk in self.model.blocks:
            x = blk(x, mask)
        x = self.model.ln_f(x)
        return self.model.lm_head(x[:, -1, :])


def sample_batch_vec(
    mm_a: np.memmap,
    bos_a: np.ndarray,
    mm_b: np.memmap | None,
    bos_b: np.ndarray | None,
    prob_a: float,
    batch_size: int,
    seq_len: int,
    device: torch.device,
) -> tuple[torch.Tensor, torch.Tensor]:
    """Fully vectorized NumPy batch sampler (zero Python loop over batch_size)."""
    use_a = np.ones(batch_size, dtype=bool) if mm_b is None else (np.random.random(batch_size) < prob_a)
    xs = np.empty((batch_size, seq_len), dtype=np.int64)
    ys = np.empty((batch_size, seq_len), dtype=np.int64)

    def fill_source(mask: np.ndarray, mm: np.memmap, bos: np.ndarray):
        cnt = int(mask.sum())
        if cnt == 0:
            return
        max_valid_bos = int(np.searchsorted(bos, len(mm) - seq_len - 2, side="left"))
        is_bos = np.random.random(cnt) < 0.65
        n_bos = int(is_bos.sum())
        n_rnd = cnt - n_bos
        sub_x = np.empty((cnt, seq_len), dtype=np.int64)
        sub_y = np.empty((cnt, seq_len), dtype=np.int64)
        offs = np.arange(seq_len + 1, dtype=np.int64)[None, :]
        if n_bos > 0 and max_valid_bos > 0:
            sel = bos[np.random.randint(0, max_valid_bos, size=n_bos)].astype(np.int64)
            chunks = mm[sel[:, None] + offs].astype(np.int64)
            sub_x[is_bos] = chunks[:, :-1]
            sub_y[is_bos] = chunks[:, 1:]
        elif n_bos > 0:
            n_rnd = cnt
            is_bos[:] = False
        if n_rnd > 0:
            max_start = max(len(mm) - seq_len - 2, 1)
            sel_r = np.random.randint(0, max_start, size=n_rnd, dtype=np.int64)
            chunks_r = mm[sel_r[:, None] + offs[:, :-1]].astype(np.int64)
            sub_x[~is_bos, 0] = BOS_ID
            sub_x[~is_bos, 1:] = chunks_r[:, :-1]
            sub_y[~is_bos] = chunks_r
        xs[mask] = sub_x
        ys[mask] = sub_y

    fill_source(use_a, mm_a, bos_a)
    if mm_b is not None and bos_b is not None:
        fill_source(~use_a, mm_b, bos_b)
    return torch.from_numpy(xs).to(device, non_blocking=True), torch.from_numpy(ys).to(device, non_blocking=True)


@torch.no_grad()
def evaluate(model: ImeNanoGPTv2, val_mm: np.memmap, val_bos: np.ndarray, device: torch.device) -> float:
    model.eval()
    losses = []
    for _ in range(32):
        x, y = sample_batch_vec(val_mm, val_bos, None, None, 1.0, 64, MAX_SEQ_LEN, device)
        with torch.amp.autocast("cuda", dtype=torch.bfloat16, enabled=(device.type == "cuda")):
            logits = model(x)
            loss = F.cross_entropy(logits.view(-1, VOCAB_SIZE), y.view(-1))
        losses.append(loss.item())
    model.train()
    return float(np.mean(losses))


def run_stage1_pretrain(conv_bin: Path, gen_bin: Path, val_bin: Path):
    ckpt_s1 = WORK_DIR / "ckpt_stage1.pt"
    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    model = ImeNanoGPTv2().to(device)
    n_params = sum(p.numel() for p in model.parameters())
    print(f"[4/7] Stage 1 Pretraining on {device}: {n_params:,} params", flush=True)

    if ckpt_s1.exists():
        print("  Found cached ckpt_stage1.pt, loading...", flush=True)
        model.load_state_dict(torch.load(ckpt_s1, map_location=device))
        val_mm = np.memmap(val_bin, dtype=np.uint16, mode="r")
        val_bos = np.nonzero(val_mm == BOS_ID)[0]
        v = evaluate(model, val_mm, val_bos, device)
        print(f"  Cached Stage 1 val_loss={v:.4f} ppl={math.exp(min(v, 20)):.2f}", flush=True)
        return model, v

    conv_mm = np.memmap(conv_bin, dtype=np.uint16, mode="r")
    gen_mm = np.memmap(gen_bin, dtype=np.uint16, mode="r")
    val_mm = np.memmap(val_bin, dtype=np.uint16, mode="r")
    conv_bos = np.nonzero(conv_mm == BOS_ID)[0]
    gen_bos = np.nonzero(gen_mm == BOS_ID)[0]
    val_bos = np.nonzero(val_mm == BOS_ID)[0]

    # 22,000 steps * batch 512 * seq_len 64 = ~720M tokens
    total_steps = 22000
    batch_size = 512
    optimizer = torch.optim.AdamW(model.parameters(), lr=8e-4, betas=(0.9, 0.95), weight_decay=0.05)

    def lr_at(step: int):
        warmup = int(total_steps * 0.05)
        if step < warmup:
            return 8e-4 * (step + 1) / max(warmup, 1)
        prog = (step - warmup) / max(total_steps - warmup, 1)
        return 6e-5 + 0.5 * (8e-4 - 6e-5) * (1.0 + math.cos(math.pi * prog))

    t0 = time.time()
    best_val = 1e9
    model.train()
    for step in range(total_steps):
        lr = lr_at(step)
        for pg in optimizer.param_groups:
            pg["lr"] = lr
        x, y = sample_batch_vec(conv_mm, conv_bos, gen_mm, gen_bos, 0.68, batch_size, MAX_SEQ_LEN, device)
        optimizer.zero_grad(set_to_none=True)
        with torch.amp.autocast("cuda", dtype=torch.bfloat16, enabled=(device.type == "cuda")):
            logits = model(x)
            loss = F.cross_entropy(logits.view(-1, VOCAB_SIZE), y.view(-1))
        loss.backward()
        torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
        optimizer.step()

        if (step + 1) % 1000 == 0 or step == 0:
            val_loss = evaluate(model, val_mm, val_bos, device)
            if val_loss < best_val:
                best_val = val_loss
                torch.save(model.state_dict(), ckpt_s1)
            elapsed = time.time() - t0
            print(
                f"  [S1 {step+1}/{total_steps}] train_loss={loss.item():.4f} "
                f"val_loss={val_loss:.4f} ppl={math.exp(min(val_loss, 20)):.2f} "
                f"lr={lr:.2e} ({elapsed:.0f}s)",
                flush=True,
            )

    model.load_state_dict(torch.load(ckpt_s1, map_location=device))
    return model, best_val


def generate_synthetic_mobile_chat(sp: spm.SentencePieceProcessor):
    synth_file = WORK_DIR / "corpus_synth_chat.txt"
    chat_val_file = WORK_DIR / "corpus_chat_val.txt"
    synth_bin = WORK_DIR / "synth_tokens.bin"
    chat_val_bin = WORK_DIR / "chat_val_tokens.bin"

    if synth_file.exists() and chat_val_file.exists():
        print("[5/7] Using cached synthetic everyday mobile chat corpus.", flush=True)
        encode_file_to_bin(synth_file, synth_bin, sp, max_lines=500_000)
        encode_file_to_bin(chat_val_file, chat_val_bin, sp, max_lines=5_000)
        return synth_bin, chat_val_bin

    print("[5/7] Generating authentic everyday Chinese mobile chat via Qwen/Qwen2.5-7B-Instruct...", flush=True)
    from transformers import AutoModelForCausalLM, AutoTokenizer

    model_id = "Qwen/Qwen2.5-7B-Instruct"
    tok = AutoTokenizer.from_pretrained(model_id, token=False, padding_side="left")
    if tok.pad_token is None:
        tok.pad_token = tok.eos_token
    llm = AutoModelForCausalLM.from_pretrained(
        model_id,
        token=False,
        torch_dtype=torch.bfloat16,
        device_map="auto",
    ).eval()

    topics = [
        "微信约朋友晚上吃火锅或烧烤", "下班通勤路上抱怨堵车和地铁挤", "问同事刚才开会说的需求怎么改",
        "和对象分享今天天气和心情", "给爸妈发消息提醒多穿衣服注意身体", "问朋友周末有没有空一起逛街看电影",
        "点外卖拼单问同事吃什么喝什么奶茶", "快递到了让室友帮忙拿一下", "加班太晚发消息说今晚晚点回",
        "刚起床跟朋友聊昨晚睡得怎么样", "在医院排队或买药跟家里人报备", "网上买东西比价问朋友哪个划算",
        "打游戏喊朋友上线开黑", "临时有事迟到十分钟赶紧道歉解释", "旅游订酒店机票攻略讨论",
        "问朋友某家店位置怎么走好不好吃", "吐槽天气突然降温或者下雨没带伞", "发定位和到楼下了让对方下来",
        "讨论最近新出的电影电视剧综艺", "租房看房问房东水电物业费情况", "帮朋友参谋买手机还是买耳机",
        "周末在家睡懒觉打算做顿好吃的", "聚会结束报平安说已经安全到家", "跟同事确认明早几点出差坐高铁",
        "问朋友借个充电宝或者雨伞", "健身跑步打卡互相鼓励一下", "过节发祝福和闲聊近况",
        "讨论宠物猫猫狗狗犯傻的日常", "忘记带钥匙在门外等家人回来", "请假调休跟朋友商量出去玩",
        "深夜饿了想点夜宵纠结吃什么", "分享一个好笑的短视频或段子", "刚发工资想买点一直想买的东西",
        "咖啡奶茶店新品测评和推荐", "体检完交流一下结果和注意事项", "修电脑或手机出小毛病求助朋友",
    ]
    roles = ["好朋友", "普通同事", "情侣", "家人", "同学/室友"]

    prompts = []
    for idx in range(6400):
        topic = topics[idx % len(topics)]
        role = roles[(idx // len(topics)) % len(roles)]
        user_msg = (
            f"请模拟两个中国普通人（关系：{role}）在手机微信上聊「{topic}」。"
            "直接写出8到10句连续、接地气的日常口语对话，每行一句。"
            "严格要求：不要编号、不要引号、不要“甲：/乙：/A：”标签，不要书面语和AI腔，每句5到35个字。"
        )
        text = tok.apply_chat_template(
            [{"role": "user", "content": user_msg}],
            tokenize=False,
            add_generation_prompt=True,
        )
        prompts.append(text)

    seen = set()
    collected = []
    batch_size = 64
    t0 = time.time()
    with torch.no_grad():
        for start in range(0, len(prompts), batch_size):
            batch_txt = prompts[start : start + batch_size]
            enc = tok(batch_txt, return_tensors="pt", padding=True).to(llm.device)
            gen = llm.generate(
                **enc,
                max_new_tokens=200,
                do_sample=True,
                temperature=0.92,
                top_p=0.95,
                pad_token_id=tok.pad_token_id,
            )
            prompt_len = enc["input_ids"].shape[1]
            decoded = tok.batch_decode(gen[:, prompt_len:], skip_special_tokens=True)
            for reply in decoded:
                for raw in reply.replace("\r", "\n").split("\n"):
                    s = WS_RE.sub(" ", raw).strip()
                    s = PREFIX_RE.sub("", s).strip()
                    s = re.sub(r"^(?:甲|乙|A|B|我|他|她|对方)[:：]\s*", "", s)
                    s = s.strip("\"'“”‘’「」")
                    if not (5 <= len(s) <= 80):
                        continue
                    cjk_cnt = len(CJK_RE.findall(s))
                    if cjk_cnt < 3 or cjk_cnt / len(s) < 0.5:
                        continue
                    if s not in seen:
                        seen.add(s)
                        collected.append(s)
            if (start // batch_size + 1) % 10 == 0 or start + batch_size >= len(prompts):
                print(
                    f"  [Synth {start + len(batch_txt)}/{len(prompts)}] collected={len(collected):,} lines ({time.time() - t0:.0f}s)",
                    flush=True,
                )

    random.shuffle(collected)
    val_split = collected[:1500]
    train_split = collected[1500:]
    with open(chat_val_file, "w", encoding="utf-8") as fv:
        for ln in val_split:
            fv.write(ln + "\n")
    with open(synth_file, "w", encoding="utf-8") as ft:
        for ln in train_split:
            ft.write(ln + "\n")
    print(f"  Synthetic mobile chat saved: train={len(train_split):,}, val={len(val_split):,}", flush=True)

    del llm, tok
    gc.collect()
    torch.cuda.empty_cache()

    encode_file_to_bin(synth_file, synth_bin, sp, max_lines=500_000)
    encode_file_to_bin(chat_val_file, chat_val_bin, sp, max_lines=5_000)
    return synth_bin, chat_val_bin


def run_stage3_finetune(model: ImeNanoGPTv2, conv_bin: Path, synth_bin: Path, chat_val_bin: Path):
    ckpt_s3 = WORK_DIR / "ckpt_stage3.pt"
    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    model = model.to(device)

    synth_mm = np.memmap(synth_bin, dtype=np.uint16, mode="r")
    conv_mm = np.memmap(conv_bin, dtype=np.uint16, mode="r")
    cval_mm = np.memmap(chat_val_bin, dtype=np.uint16, mode="r")
    synth_bos = np.nonzero(synth_mm == BOS_ID)[0]
    conv_bos = np.nonzero(conv_mm == BOS_ID)[0]
    cval_bos = np.nonzero(cval_mm == BOS_ID)[0]

    total_steps = 4500
    batch_size = 256
    optimizer = torch.optim.AdamW(model.parameters(), lr=1.5e-4, betas=(0.9, 0.95), weight_decay=0.05)

    print(f"[6/7] Stage 3 Everyday Mobile Chat Fine-Tuning ({total_steps} steps, 55% synth / 45% conv)...", flush=True)
    best_chat_val = evaluate(model, cval_mm, cval_bos, device)
    torch.save(model.state_dict(), ckpt_s3)
    print(f"  [S3 0/{total_steps}] initial chat_val_loss={best_chat_val:.4f} ppl={math.exp(min(best_chat_val, 20)):.2f}", flush=True)

    t0 = time.time()
    model.train()
    for step in range(total_steps):
        prog = step / max(total_steps - 1, 1)
        lr = 5e-6 + 0.5 * (1.5e-4 - 5e-6) * (1.0 + math.cos(math.pi * prog))
        for pg in optimizer.param_groups:
            pg["lr"] = lr
        x, y = sample_batch_vec(synth_mm, synth_bos, conv_mm, conv_bos, 0.55, batch_size, MAX_SEQ_LEN, device)
        optimizer.zero_grad(set_to_none=True)
        with torch.amp.autocast("cuda", dtype=torch.bfloat16, enabled=(device.type == "cuda")):
            logits = model(x)
            loss = F.cross_entropy(logits.view(-1, VOCAB_SIZE), y.view(-1))
        loss.backward()
        torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
        optimizer.step()

        if (step + 1) % 500 == 0:
            cval = evaluate(model, cval_mm, cval_bos, device)
            if cval < best_chat_val:
                best_chat_val = cval
                torch.save(model.state_dict(), ckpt_s3)
            print(
                f"  [S3 {step+1}/{total_steps}] train_loss={loss.item():.4f} "
                f"chat_val_loss={cval:.4f} ppl={math.exp(min(cval, 20)):.2f} ({time.time() - t0:.0f}s)",
                flush=True,
            )

    model.load_state_dict(torch.load(ckpt_s3, map_location="cpu"))
    return model.cpu().eval(), best_chat_val


def compress_gather_embeddings_per_row_uint8(onnx_path: Path):
    """
    Replace the FP32 Gather embedding table (20480 x 384 = 31.5 MB) with per-row
    affine uint8 (7.86 MB) + float32 scale & zero_point (0.16 MB) using standard
    opset-17 Gather + Cast + Sub + Mul so model.int8.onnx fits well under 40 MB.
    """
    m = onnx.load(str(onnx_path))
    g = m.graph
    init_map = {init.name: init for init in g.initializer}
    changed = False

    for node in list(g.node):
        if node.op_type == "Gather" and node.input[0] in init_map:
            init = init_map[node.input[0]]
            if init.data_type == TensorProto.FLOAT:
                w = numpy_helper.to_array(init)
                if w.ndim == 2 and w.shape[0] == VOCAB_SIZE:
                    w_min = w.min(axis=1, keepdims=True)
                    w_max = w.max(axis=1, keepdims=True)
                    scale = np.maximum((w_max - w_min) / 255.0, 1e-8).astype(np.float32)
                    zp_f = np.clip(np.round(-w_min / scale), 0, 255)
                    q = np.clip(np.round(w / scale + zp_f), 0, 255).astype(np.uint8)
                    zp = zp_f.astype(np.float32)

                    q_name = init.name + "_u8"
                    s_name = init.name + "_scale"
                    z_name = init.name + "_zp"
                    g.initializer.extend([
                        numpy_helper.from_array(q, name=q_name),
                        numpy_helper.from_array(scale, name=s_name),
                        numpy_helper.from_array(zp, name=z_name),
                    ])

                    idx_in = node.input[1]
                    out_name = node.output[0]
                    q_out = out_name + "_q_u8"
                    q_f_out = out_name + "_q_f32"
                    s_out = out_name + "_s"
                    z_out = out_name + "_z"
                    sub_out = out_name + "_centered"

                    node.input[0] = q_name
                    node.output[0] = q_out

                    pos = list(g.node).index(node)
                    new_nodes = [
                        helper.make_node("Cast", [q_out], [q_f_out], to=TensorProto.FLOAT),
                        helper.make_node("Gather", [s_name, idx_in], [s_out], axis=0),
                        helper.make_node("Gather", [z_name, idx_in], [z_out], axis=0),
                        helper.make_node("Sub", [q_f_out, z_out], [sub_out]),
                        helper.make_node("Mul", [sub_out, s_out], [out_name]),
                    ]
                    for offset, n_new in enumerate(new_nodes):
                        g.node.insert(pos + 1 + offset, n_new)

                    if not any(init.name in n.input for n in g.node):
                        g.initializer.remove(init)
                    changed = True

    if changed:
        onnx.checker.check_model(m)
        onnx.save(m, str(onnx_path))


def export_quantize_and_verify(model: ImeNanoGPTv2, tok: UnigramRefTokenizer, val_loss_s1: float, chat_val_loss: float):
    print("[7/7] Exporting ONNX (opset 17), quantizing INT8 + per-row uint8 embeddings, & verifying...", flush=True)
    fp32_onnx = WORK_DIR / "model_v2.fp32.onnx"
    int8_onnx = OUT_DIR / "model.int8.onnx"

    export_mod = ImePredictExport(model).eval()
    dummy = torch.tensor([[BOS_ID, 10, 20, 30]], dtype=torch.long)
    export_kwargs = dict(
        export_params=True,
        opset_version=17,
        do_constant_folding=True,
        input_names=["input_ids"],
        output_names=["logits"],
        dynamic_axes={"input_ids": {0: "batch", 1: "seq_len"}, "logits": {0: "batch"}},
    )
    try:
        torch.onnx.export(export_mod, dummy, str(fp32_onnx), dynamo=False, **export_kwargs)
    except TypeError:
        torch.onnx.export(export_mod, dummy, str(fp32_onnx), **export_kwargs)

    quantize_dynamic(
        model_input=str(fp32_onnx),
        model_output=str(int8_onnx),
        weight_type=QuantType.QUInt8,
        op_types_to_quantize=["MatMul", "Gemm"],
    )
    compress_gather_embeddings_per_row_uint8(int8_onnx)

    fp32_mb = fp32_onnx.stat().st_size / 1048576
    int8_mb = int8_onnx.stat().st_size / 1048576
    print(f"  FP32 ONNX: {fp32_mb:.2f} MB -> INT8 ONNX: {int8_mb:.2f} MB", flush=True)
    assert 10.0 <= int8_mb <= 40.0, f"Model size {int8_mb:.2f} MB exceeds 40 MB!"

    sess_fp32 = ort.InferenceSession(str(fp32_onnx), providers=["CPUExecutionProvider"])
    sess_int8 = ort.InferenceSession(str(int8_onnx), providers=["CPUExecutionProvider"])

    for b, s in [(1, 1), (1, 5), (4, 16), (1, 64)]:
        arr = np.full((b, s), BOS_ID, dtype=np.int64)
        out = sess_int8.run(["logits"], {"input_ids": arr})[0]
        assert out.shape == (b, VOCAB_SIZE)

    prompts = [
        # Original 30 prompts from v1
        "我们", "明天下午", "不好意思", "我觉得这个", "今天天气",
        "谢谢你的", "晚上一起", "请问一下", "好的没", "最近工作",
        "我已经", "等会儿", "能不能", "你现在", "真的好",
        "什么时候", "在哪里", "我觉得", "不要太", "太好了",
        "怎么回事", "先这样", "周末去", "发个", "买了一",
        "吃过饭", "起床了", "路上小心", "祝你", "有点",
        # 15 new daily WeChat mobile prompts
        "到了吗", "晚上吃啥", "不好意思刚才", "发我一下", "明天几点",
        "太离谱了", "在忙吗", "辛苦啦", "回家路上", "周末有空吗",
        "刚下班", "帮我看一下", "没关系", "差不多", "我马上",
    ]

    overlaps = []
    latencies_ms = []
    print("\n=== Sample v2 Chinese IME Predictions (INT8 ONNX) ===", flush=True)
    for p in prompts:
        ids = [BOS_ID] + tok.encode(p)[-63:]
        x = np.array([ids], dtype=np.int64)
        logits_fp32 = sess_fp32.run(["logits"], {"input_ids": x})[0][0]
        t0 = time.perf_counter()
        logits_int8 = sess_int8.run(["logits"], {"input_ids": x})[0][0]
        latencies_ms.append((time.perf_counter() - t0) * 1000.0)

        top_fp32 = set(np.argsort(logits_fp32)[-5:])
        top_int8 = set(np.argsort(logits_int8)[-5:])
        overlaps.append(len(top_fp32 & top_int8) / 5.0)

        probs = np.exp(logits_int8 - np.max(logits_int8))
        probs /= probs.sum()
        cands, expand_inputs, expand_tokens = [], [], []
        for tid in np.argsort(logits_int8)[::-1]:
            if tid < 4:
                continue
            txt = tok.decode([int(tid)])
            if not txt.strip() or all(c in "，。！？、；：“”‘’（）().,!? " for c in txt):
                continue
            cands.append((txt, float(probs[tid])))
            if len(expand_inputs) < 4 and len(txt.strip()) <= 2:
                expand_inputs.append((ids + [int(tid)])[-64:])
                expand_tokens.append((txt, float(probs[tid])))
            if len(cands) >= 10:
                break

        phrases = []
        if expand_inputs:
            b_logits = sess_int8.run(["logits"], {"input_ids": np.array(expand_inputs, dtype=np.int64)})[0]
            for row_idx, (base_txt, base_p) in enumerate(expand_tokens):
                rl = b_logits[row_idx]
                rp = np.exp(rl - np.max(rl))
                rp /= rp.sum()
                for n_tid in np.argsort(rl)[::-1][:6]:
                    if n_tid < 4:
                        continue
                    nxt = tok.decode([int(n_tid)])
                    if not nxt.strip() or all(c in "，。！？、；：“”‘’（）().,!? " for c in nxt):
                        continue
                    comb = (base_txt + nxt).strip()
                    if 2 <= len(comb) <= 8 and float(rp[n_tid]) > 0.08:
                        phrases.append((comb, base_p * float(rp[n_tid])))
                        break

        merged, seen = [], set()
        for t, _ in sorted(phrases + cands, key=lambda z: -z[1]):
            tc = t.strip()
            if tc and tc not in seen:
                seen.add(tc)
                merged.append(tc)
            if len(merged) >= 5:
                break
        print(f"  {p!r:12s} -> {merged}", flush=True)

    mean_overlap = 100.0 * float(np.mean(overlaps))
    mean_lat = float(np.mean(latencies_ms))
    print(f"\nFP32 vs INT8 top-5 agreement: {mean_overlap:.1f}% | Mean CPU latency: {mean_lat:.2f} ms", flush=True)

    meta = {
        "version": "v2",
        "vocab_size": VOCAB_SIZE,
        "max_seq_len": MAX_SEQ_LEN,
        "d_model": D_MODEL,
        "n_layers": N_LAYERS,
        "n_heads": N_HEADS,
        "d_ff": D_FF,
        "bos_id": BOS_ID,
        "eos_id": EOS_ID,
        "pad_id": PAD_ID,
        "unk_id": UNK_ID,
        "stage1_val_loss": round(val_loss_s1, 4),
        "stage1_val_ppl": round(math.exp(min(val_loss_s1, 20)), 2),
        "chat_val_loss": round(chat_val_loss, 4),
        "chat_val_ppl": round(math.exp(min(chat_val_loss, 20)), 2),
        "int8_size_mb": round(int8_mb, 2),
        "fp32_int8_top5_agreement_pct": round(mean_overlap, 1),
    }
    with open(OUT_DIR / "meta.json", "w", encoding="utf-8") as fm:
        json.dump(meta, fm, ensure_ascii=False, indent=2)
    print("DONE! v2 outputs saved in:", OUT_DIR, flush=True)


def main():
    conv_file, gen_file, val_file = stream_corpus()
    sp, ref_tok = train_tokenizer(conv_file, gen_file, val_file)
    print("[3/7] Tokenizing v2 corpora into uint16 binary files...", flush=True)
    conv_bin = WORK_DIR / "conv_tokens.bin"
    gen_bin = WORK_DIR / "gen_tokens.bin"
    val_bin = WORK_DIR / "val_tokens.bin"
    encode_file_to_bin(conv_file, conv_bin, sp, max_lines=8_000_000)
    encode_file_to_bin(gen_file, gen_bin, sp, max_lines=4_000_000)
    encode_file_to_bin(val_file, val_bin, sp, max_lines=10_000)

    model, val_loss_s1 = run_stage1_pretrain(conv_bin, gen_bin, val_bin)
    synth_bin, chat_val_bin = generate_synthetic_mobile_chat(sp)
    model, chat_val_loss = run_stage3_finetune(model, conv_bin, synth_bin, chat_val_bin)
    export_quantize_and_verify(model, ref_tok, val_loss_s1, chat_val_loss)


if __name__ == "__main__":
    main()
