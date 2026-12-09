#!/usr/bin/env python3
# SPDX-License-Identifier: LGPL-2.1-or-later
"""
Train, export, quantize, and verify a lightweight Chinese IME next-word / short-phrase
prediction model (ONNX INT8, target 10-40 MB) for fcitx5-android-mod.
"""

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


WORK_DIR = Path("/content/ime_predict_work")
OUT_DIR = WORK_DIR / "output"
WORK_DIR.mkdir(parents=True, exist_ok=True)
OUT_DIR.mkdir(parents=True, exist_ok=True)

SEED = 42
random.seed(SEED)
np.random.seed(SEED)
torch.manual_seed(SEED)

# Model hyperparameters: ~18.5M params -> ~29 MB INT8 ONNX (with fp16 Gather embedding)
VOCAB_SIZE = 16384
MAX_SEQ_LEN = 64
D_MODEL = 384
N_LAYERS = 6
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


def clean_lines(text: str, min_len: int = 6, max_len: int = 220) -> list[str]:
    if not text:
        return []
    text = URL_RE.sub("", text)
    text = HTML_RE.sub("", text)
    text = BAD_CHARS_RE.sub("", text)
    lines = []
    for raw in text.replace("\r", "\n").split("\n"):
        s = WS_RE.sub(" ", raw).strip()
        if len(s) < min_len:
            continue
        cjk_cnt = len(CJK_RE.findall(s))
        if cjk_cnt < 4 or cjk_cnt / max(len(s), 1) < 0.45:
            continue
        # Skip code / markdown / heavy boilerplate lines
        if any(tok in s for tok in ("```", "http", "def ", "class ", "import ", "SELECT ", "{" , "}")):
            continue
        if len(s) > max_len:
            # Split long paragraphs on Chinese sentence boundaries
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


def stream_corpus(conv_target_mb: float = 130.0, wiki_target_mb: float = 80.0):
    conv_file = WORK_DIR / "corpus_conv.txt"
    gen_file = WORK_DIR / "corpus_gen.txt"
    val_file = WORK_DIR / "corpus_val.txt"

    if conv_file.exists() and gen_file.exists() and val_file.exists():
        print("[1/6] Using cached cleaned corpus files.", flush=True)
        return conv_file, gen_file, val_file

    print("[1/6] Streaming & cleaning Chinese datasets...", flush=True)
    seen_hashes = set()
    val_lines = []

    def dedup_accept(line: str) -> bool:
        if len(line) < 6:
            return False
        h = hash(line[:48] + line[-16:])
        if h in seen_hashes:
            return False
        if len(seen_hashes) < 2_500_000:
            seen_hashes.add(h)
        return True

    # Conversational / everyday sources
    conv_sources = [
        ("YeungNLP/firefly-train-1.1M", None, ["input", "target"], 55 * 1024 * 1024),
        ("wangrui6/Zhihu-KOL", None, ["INSTRUCTION", "RESPONSE"], 45 * 1024 * 1024),
        ("BelleGroup/train_1M_CN", None, ["instruction", "output"], 35 * 1024 * 1024),
        ("Mxode/Chinese-Instruct", None, ["prompt", "response"], 25 * 1024 * 1024),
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
                    for k in keys:
                        val = row.get(k)
                        if not isinstance(val, str) or not val:
                            continue
                        for ln in clean_lines(val):
                            if not dedup_accept(ln):
                                continue
                            if len(val_lines) < 2000 and random.random() < 0.01:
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
            print(f"  -> {repo}: {src_bytes / 1048576:.1f} MB (total conv: {conv_bytes / 1048576:.1f} MB)", flush=True)

    # General modern Chinese (Wikipedia CN)
    gen_bytes = 0
    with open(gen_file, "w", encoding="utf-8") as f_gen:
        print("  Streaming pleisto/wikipedia-cn-20230720-filtered...", flush=True)
        try:
            ds = load_dataset("pleisto/wikipedia-cn-20230720-filtered", split="train", streaming=True, token=False)
            for row in ds:
                val = row.get("completion", "")
                for ln in clean_lines(val):
                    if not dedup_accept(ln):
                        continue
                    if len(val_lines) < 2500 and random.random() < 0.005:
                        val_lines.append(ln)
                        continue
                    encoded = (ln + "\n").encode("utf-8")
                    f_gen.write(ln + "\n")
                    gen_bytes += len(encoded)
                if gen_bytes >= wiki_target_mb * 1024 * 1024:
                    break
        except Exception as e:
            print(f"  Warning on wiki: {e}", flush=True)
    print(f"  -> General corpus: {gen_bytes / 1048576:.1f} MB", flush=True)

    with open(val_file, "w", encoding="utf-8") as f_val:
        for ln in val_lines[:2000]:
            f_val.write(ln + "\n")
    print(f"  -> Validation sentences: {min(len(val_lines), 2000)}", flush=True)
    return conv_file, gen_file, val_file


class UnigramRefTokenizer:
    """Exact Unigram Viterbi encoder matching the Kotlin implementation."""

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
                piece = (
                    esc_piece.replace("\\r", "\r")
                    .replace("\\n", "\n")
                    .replace("\\t", "\t")
                    .replace("\\\\", "\\")
                )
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
            if tid == UNK_ID and ids and ids[-1] == UNK_ID:
                pass
            else:
                ids.append(tid)
            pos -= step
        ids.reverse()
        return ids

    def decode(self, ids: list[int]) -> str:
        out = []
        for tid in ids:
            if 4 <= tid < len(self.pieces):
                out.append(self.pieces[tid])
        return "".join(out).replace("\u2581", " ")


def train_tokenizer(conv_file: Path, gen_file: Path):
    spm_prefix = WORK_DIR / "ime_spm"
    spm_model = WORK_DIR / "ime_spm.model"
    vocab_tsv = OUT_DIR / "vocab.tsv"
    golden_json = OUT_DIR / "tokenizer_golden.json"

    if not spm_model.exists():
        print("[2/6] Training SentencePiece Unigram tokenizer (16,384)...", flush=True)
        sample_file = WORK_DIR / "spm_sample.txt"
        with open(sample_file, "w", encoding="utf-8") as fout:
            with open(conv_file, "r", encoding="utf-8") as f:
                for idx, ln in enumerate(f):
                    if idx >= 350_000:
                        break
                    fout.write(ln)
            with open(gen_file, "r", encoding="utf-8") as f:
                for idx, ln in enumerate(f):
                    if idx >= 180_000:
                        break
                    fout.write(ln)

        spm.SentencePieceTrainer.train(
            input=str(sample_file),
            model_prefix=str(spm_prefix),
            vocab_size=VOCAB_SIZE,
            model_type="unigram",
            input_sentence_size=200000,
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
            num_threads=min(8, os.cpu_count() or 2),
        )
    else:
        print("[2/6] Using existing SentencePiece model.", flush=True)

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
            score = sp.get_score(i)
            f.write(f"{i}\t{esc}\t{score:.6f}\n")

    ref_tok = UnigramRefTokenizer(vocab_tsv)
    test_strings = [
        "我们",
        "明天下午",
        "不好意思，今天有点忙",
        "我觉得这个方案不错",
        "今天天气真好啊",
        "谢谢你的帮助",
        "晚上一起去吃饭吧",
        "请问一下怎么走",
        "好的没问题",
        "最近工作怎么样",
        "Hello world你好世界",
        "2026年12月9日",
        "大概10点半左右",
        "能不能发个定位给我",
        "哈哈哈哈笑死我了",
        "先这样，回头联系",
        "我已经到楼下了",
        "这个功能真的很好用",
        "等会儿开完会再说",
        "买了一杯冰美式咖啡",
    ]
    # Verify on 500 strings (test_strings + validation lines)
    val_samples = []
    with open(WORK_DIR / "corpus_val.txt", "r", encoding="utf-8") as fv:
        for idx, ln in enumerate(fv):
            if idx >= 480:
                break
            val_samples.append(ln.strip())
    all_checks = test_strings + val_samples
    exact = 0
    for s in all_checks:
        if ref_tok.encode(s) == sp.encode(s, out_type=int):
            exact += 1
    pct = 100.0 * exact / max(len(all_checks), 1)
    print(f"  Tokenizer parity vs SentencePiece: {exact}/{len(all_checks)} ({pct:.2f}%)", flush=True)

    golden = [{"text": s, "ids": ref_tok.encode(s)} for s in test_strings]
    with open(golden_json, "w", encoding="utf-8") as fg:
        json.dump(golden, fg, ensure_ascii=False, indent=2)

    return sp, ref_tok


def encode_corpus_to_bin(conv_file: Path, gen_file: Path, val_file: Path, sp: spm.SentencePieceProcessor):
    conv_bin = WORK_DIR / "conv_tokens.bin"
    gen_bin = WORK_DIR / "gen_tokens.bin"
    val_bin = WORK_DIR / "val_tokens.bin"

    if conv_bin.exists() and gen_bin.exists() and val_bin.exists():
        print("[3/6] Using cached tokenized binary datasets.", flush=True)
        return conv_bin, gen_bin, val_bin

    print("[3/6] Tokenizing corpus into uint16 binary files...", flush=True)

    def encode_file(src: Path, dst: Path, max_lines: int = 2_000_000):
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
                if len(batch) >= 4096:
                    for ids in sp.encode(batch, out_type=int):
                        buf.append(BOS_ID)
                        buf.extend(ids)
                        buf.append(EOS_ID)
                    arr = np.array(buf, dtype=np.uint16)
                    fout.write(arr.tobytes())
                    total_toks += len(buf)
                    buf.clear()
                    batch.clear()
            if batch:
                for ids in sp.encode(batch, out_type=int):
                    buf.append(BOS_ID)
                    buf.extend(ids)
                    buf.append(EOS_ID)
                arr = np.array(buf, dtype=np.uint16)
                fout.write(arr.tobytes())
                total_toks += len(buf)
        print(f"  -> {dst.name}: {total_toks:,} tokens", flush=True)

    encode_file(conv_file, conv_bin, max_lines=2_500_000)
    encode_file(gen_file, gen_bin, max_lines=1_500_000)
    encode_file(val_file, val_bin, max_lines=5_000)
    return conv_bin, gen_bin, val_bin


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

    def forward(self, x: torch.Tensor, mask: torch.Tensor) -> torch.Tensor:
        b, t, c = x.shape
        h = self.ln1(x)
        qkv = self.qkv(h).view(b, t, 3, self.n_heads, self.head_dim)
        q, k, v = qkv[:, :, 0], qkv[:, :, 1], qkv[:, :, 2]
        q = q.transpose(1, 2)
        k = k.transpose(1, 2)
        v = v.transpose(1, 2)
        att = torch.matmul(q, k.transpose(-2, -1)) * (1.0 / math.sqrt(self.head_dim))
        att = att + mask
        att = F.softmax(att, dim=-1)
        y = torch.matmul(att, v).transpose(1, 2).contiguous().view(b, t, c)
        x = x + self.drop(self.proj(y))
        x = x + self.drop(self.fc2(F.gelu(self.fc1(self.ln2(x)))))
        return x


class ImeNanoGPT(nn.Module):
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
        # Upper-triangular causal mask (-1e4 for FP16/ONNX safety)
        tri = torch.triu(torch.ones((t, t), device=input_ids.device, dtype=x.dtype), diagonal=1)
        mask = tri * -1e4
        mask = mask.unsqueeze(0).unsqueeze(0)
        for blk in self.blocks:
            x = blk(x, mask)
        x = self.ln_f(x)
        return self.lm_head(x)


class ImePredictExport(nn.Module):
    """Exports ONLY the last-position logits [batch, VOCAB_SIZE] for fast mobile inference."""

    def __init__(self, model: ImeNanoGPT):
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
        last_hidden = x[:, -1, :]
        return self.model.lm_head(last_hidden)


def build_sentence_offsets(mm: np.memmap) -> np.ndarray:
    # Find all BOS_ID positions so we can sample aligned sentence starts or random mid-sentence prefixes
    bos_idx = np.nonzero(mm == BOS_ID)[0]
    return bos_idx


def sample_batch(
    mm_a: np.memmap,
    bos_a: np.ndarray,
    mm_b: np.memmap | None,
    bos_b: np.ndarray | None,
    prob_a: float,
    batch_size: int,
    seq_len: int,
    device: torch.device,
) -> tuple[torch.Tensor, torch.Tensor]:
    xs = np.full((batch_size, seq_len), PAD_ID, dtype=np.int64)
    ys = np.full((batch_size, seq_len), -100, dtype=np.int64)
    for i in range(batch_size):
        use_a = (mm_b is None) or (random.random() < prob_a)
        mm = mm_a if use_a else mm_b
        bos = bos_a if use_a else bos_b
        if random.random() < 0.65 and len(bos) > 2:
            # Start right at a sentence BOS
            s = int(bos[random.randrange(len(bos) - 1)])
            chunk = mm[s : s + seq_len + 1]
            # Stop copying after the first EOS if short sentence? No, packing multiple utterances
            # separated by EOS + BOS teaches both within-sentence and context carry-over!
            valid = min(len(chunk) - 1, seq_len)
            xs[i, :valid] = chunk[:valid]
            ys[i, :valid] = chunk[1 : valid + 1]
        else:
            # Random mid-sentence window with synthetic BOS at index 0 to match inference
            max_start = max(len(mm) - seq_len - 2, 1)
            s = random.randrange(max_start)
            chunk = mm[s : s + seq_len]
            xs[i, 0] = BOS_ID
            xs[i, 1:] = chunk[:-1]
            ys[i, :] = chunk
    return torch.from_numpy(xs).to(device), torch.from_numpy(ys).to(device)


@torch.no_grad()
def evaluate(model: ImeNanoGPT, val_mm: np.memmap, val_bos: np.ndarray, device: torch.device) -> float:
    model.eval()
    losses = []
    for _ in range(25):
        x, y = sample_batch(val_mm, val_bos, None, None, 1.0, 32, MAX_SEQ_LEN, device)
        with torch.amp.autocast("cuda", dtype=torch.float16, enabled=(device.type == "cuda")):
            logits = model(x)
            loss = F.cross_entropy(logits.view(-1, VOCAB_SIZE), y.view(-1), ignore_index=-100)
        losses.append(loss.item())
    model.train()
    return float(np.mean(losses))


def train_model(conv_bin: Path, gen_bin: Path, val_bin: Path):
    ckpt_path = WORK_DIR / "ime_model.pt"
    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    model = ImeNanoGPT().to(device)
    n_params = sum(p.numel() for p in model.parameters())
    print(f"[4/6] Model initialized on {device}: {n_params:,} params", flush=True)

    conv_mm = np.memmap(conv_bin, dtype=np.uint16, mode="r")
    gen_mm = np.memmap(gen_bin, dtype=np.uint16, mode="r")
    val_mm = np.memmap(val_bin, dtype=np.uint16, mode="r")
    conv_bos = build_sentence_offsets(conv_mm)
    gen_bos = build_sentence_offsets(gen_mm)
    val_bos = build_sentence_offsets(val_mm)

    # Stage 1: General + conversational pretraining (4,500 steps * batch 128 * 64 = ~36.8M tokens)
    # Wait: T4 runs ~6-8 steps/sec at seq_len=64, batch=128 -> 7,500 steps (~61M tokens) takes ~16-20 min!
    stage1_steps = 7500
    stage2_steps = 1500
    batch_size = 128

    optimizer = torch.optim.AdamW(model.parameters(), lr=6e-4, betas=(0.9, 0.95), weight_decay=0.05)
    scaler = torch.amp.GradScaler("cuda", enabled=(device.type == "cuda"))

    def lr_for_step(step: int, total: int, max_lr: float, min_lr: float):
        warmup = max(int(total * 0.05), 1)
        if step < warmup:
            return max_lr * (step + 1) / warmup
        progress = (step - warmup) / max(total - warmup, 1)
        return min_lr + 0.5 * (max_lr - min_lr) * (1.0 + math.cos(math.pi * progress))

    t0 = time.time()
    best_val = 1e9
    model.train()
    print(f"  Stage 1 pretraining ({stage1_steps} steps, 65% conv / 35% general)...", flush=True)
    for step in range(stage1_steps):
        lr = lr_for_step(step, stage1_steps, 6e-4, 6e-5)
        for pg in optimizer.param_groups:
            pg["lr"] = lr
        x, y = sample_batch(conv_mm, conv_bos, gen_mm, gen_bos, 0.65, batch_size, MAX_SEQ_LEN, device)
        optimizer.zero_grad(set_to_none=True)
        with torch.amp.autocast("cuda", dtype=torch.float16, enabled=(device.type == "cuda")):
            logits = model(x)
            loss = F.cross_entropy(logits.view(-1, VOCAB_SIZE), y.view(-1), ignore_index=-100)
        scaler.scale(loss).backward()
        scaler.unscale_(optimizer)
        torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
        scaler.step(optimizer)
        scaler.update()

        if (step + 1) % 500 == 0 or step == 0:
            val_loss = evaluate(model, val_mm, val_bos, device)
            if val_loss < best_val:
                best_val = val_loss
                torch.save(model.state_dict(), ckpt_path)
            elapsed = time.time() - t0
            print(
                f"  [S1 {step+1}/{stage1_steps}] train_loss={loss.item():.4f} "
                f"val_loss={val_loss:.4f} ppl={math.exp(min(val_loss, 20)):.2f} "
                f"lr={lr:.2e} ({elapsed:.0f}s)",
                flush=True,
            )

    # Stage 2: Conversational IME fine-tuning (100% conversational/chat)
    if ckpt_path.exists():
        model.load_state_dict(torch.load(ckpt_path, map_location=device))
    print(f"  Stage 2 conversational fine-tuning ({stage2_steps} steps)...", flush=True)
    for step in range(stage2_steps):
        lr = lr_for_step(step, stage2_steps, 1.5e-4, 1e-5)
        for pg in optimizer.param_groups:
            pg["lr"] = lr
        x, y = sample_batch(conv_mm, conv_bos, None, None, 1.0, batch_size, MAX_SEQ_LEN, device)
        optimizer.zero_grad(set_to_none=True)
        with torch.amp.autocast("cuda", dtype=torch.float16, enabled=(device.type == "cuda")):
            logits = model(x)
            loss = F.cross_entropy(logits.view(-1, VOCAB_SIZE), y.view(-1), ignore_index=-100)
        scaler.scale(loss).backward()
        scaler.unscale_(optimizer)
        torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
        scaler.step(optimizer)
        scaler.update()

        if (step + 1) % 300 == 0:
            val_loss = evaluate(model, val_mm, val_bos, device)
            if val_loss < best_val:
                best_val = val_loss
                torch.save(model.state_dict(), ckpt_path)
            elapsed = time.time() - t0
            print(
                f"  [S2 {step+1}/{stage2_steps}] train_loss={loss.item():.4f} "
                f"val_loss={val_loss:.4f} ppl={math.exp(min(val_loss, 20)):.2f} ({elapsed:.0f}s)",
                flush=True,
            )

    model.load_state_dict(torch.load(ckpt_path, map_location="cpu"))
    model = model.cpu().eval()
    return model, best_val


def compress_gather_embeddings_to_fp16(onnx_path: Path):
    """
    Keep Gather embedding table as float16 + Cast(FLOAT) so the tied tok_emb/lm_head
    doesn't store both a 25 MB FP32 Gather table AND a 6 MB INT8 MatMul table.
    """
    m = onnx.load(str(onnx_path))
    g = m.graph
    init_map = {init.name: init for init in g.initializer}
    changed = False
    for node in list(g.node):
        if node.op_type == "Gather" and node.input[0] in init_map:
            init = init_map[node.input[0]]
            if init.data_type == TensorProto.FLOAT:
                arr = numpy_helper.to_array(init)
                if arr.ndim == 2 and arr.shape[0] == VOCAB_SIZE:
                    fp16_name = init.name + "_fp16"
                    if fp16_name not in init_map:
                        fp16_init = numpy_helper.from_array(arr.astype(np.float16), name=fp16_name)
                        g.initializer.append(fp16_init)
                        init_map[fp16_name] = fp16_init
                    gather_out = node.output[0]
                    fp16_out = gather_out + "_fp16"
                    node.input[0] = fp16_name
                    node.output[0] = fp16_out
                    cast_node = helper.make_node(
                        "Cast",
                        inputs=[fp16_out],
                        outputs=[gather_out],
                        to=TensorProto.FLOAT,
                    )
                    idx = list(g.node).index(node)
                    g.node.insert(idx + 1, cast_node)
                    # Remove unused original FP32 initializer if no other node references it
                    still_used = any(init.name in n.input for n in g.node)
                    if not still_used:
                        g.initializer.remove(init)
                    changed = True
    if changed:
        onnx.checker.check_model(m)
        onnx.save(m, str(onnx_path))


def export_and_quantize(model: ImeNanoGPT):
    print("[5/6] Exporting ONNX (opset 17) & quantizing to INT8...", flush=True)
    fp32_onnx = WORK_DIR / "model.fp32.onnx"
    int8_onnx = OUT_DIR / "model.int8.onnx"

    export_mod = ImePredictExport(model).eval()
    dummy = torch.tensor([[BOS_ID, 10, 20, 30]], dtype=torch.long)

    # Use legacy TorchScript ONNX exporter so dynamic quantization sees standard MatMul ops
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
    compress_gather_embeddings_to_fp16(int8_onnx)

    fp32_mb = fp32_onnx.stat().st_size / 1048576
    int8_mb = int8_onnx.stat().st_size / 1048576
    print(f"  FP32 ONNX: {fp32_mb:.2f} MB -> INT8 ONNX: {int8_mb:.2f} MB", flush=True)
    assert 10.0 <= int8_mb <= 40.0, f"Model size {int8_mb:.2f} MB outside 10-40 MB target!"
    return fp32_onnx, int8_onnx


def verify_onnx_and_predictions(fp32_onnx: Path, int8_onnx: Path, tok: UnigramRefTokenizer, best_val: float):
    print("[6/6] Verifying ONNX dynamic shapes, FP32 vs INT8 parity, latency & predictions...", flush=True)
    sess_fp32 = ort.InferenceSession(str(fp32_onnx), providers=["CPUExecutionProvider"])
    sess_int8 = ort.InferenceSession(str(int8_onnx), providers=["CPUExecutionProvider"])

    # Check dynamic batch & seq_len
    for b, s in [(1, 1), (1, 5), (1, 16), (4, 12), (1, 64)]:
        arr = np.full((b, s), BOS_ID, dtype=np.int64)
        out = sess_int8.run(["logits"], {"input_ids": arr})[0]
        assert out.shape == (b, VOCAB_SIZE), f"Bad shape {out.shape}"

    prompts = [
        "我们", "明天下午", "不好意思", "我觉得这个", "今天天气",
        "谢谢你的", "晚上一起", "请问一下", "好的没", "最近工作",
        "我已经", "等会儿", "能不能", "你现在", "真的好",
        "什么时候", "在哪里", "我觉得", "不要太", "太好了",
        "怎么回事", "先这样", "周末去", "发个", "买了一",
        "吃过饭", "起床了", "路上小心", "祝你", "有点",
    ]

    overlaps = []
    latencies_ms = []
    print("\n=== Sample Chinese IME Predictions (INT8 ONNX) ===", flush=True)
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

        # Decode top single-token + 2-step batched phrase preview
        probs = np.exp(logits_int8 - np.max(logits_int8))
        probs /= probs.sum()
        cand_ids = np.argsort(logits_int8)[::-1]
        cands = []
        expand_inputs = []
        expand_tokens = []
        for tid in cand_ids:
            if tid < 4:
                continue
            txt = tok.decode([int(tid)])
            if not txt.strip() or all(c in "，。！？、；：“”‘’（）().,!? " for c in txt):
                continue
            cands.append((txt, float(probs[tid])))
            if len(expand_inputs) < 4 and len(txt.strip()) <= 2:
                expand_inputs.append((ids + [int(tid)])[-64:])
                expand_tokens.append((txt, float(probs[tid])))
            if len(cands) >= 8:
                break

        phrases = []
        if expand_inputs:
            # Right-align or same-length batch (all have len = min(len(ids)+1, 64))
            b_arr = np.array(expand_inputs, dtype=np.int64)
            b_logits = sess_int8.run(["logits"], {"input_ids": b_arr})[0]
            for row_idx, (base_txt, base_p) in enumerate(expand_tokens):
                rl = b_logits[row_idx]
                rp = np.exp(rl - np.max(rl))
                rp /= rp.sum()
                for n_tid in np.argsort(rl)[::-1][:5]:
                    if n_tid < 4:
                        continue
                    nxt = tok.decode([int(n_tid)])
                    if not nxt.strip() or all(c in "，。！？、；：“”‘’（）().,!? " for c in nxt):
                        continue
                    comb = (base_txt + nxt).strip()
                    if 2 <= len(comb) <= 8 and float(rp[n_tid]) > 0.08:
                        phrases.append((comb, base_p * float(rp[n_tid])))
                        break

        merged = []
        seen = set()
        for t, sc in sorted(phrases + cands, key=lambda z: -z[1]):
            t_clean = t.strip()
            if t_clean and t_clean not in seen:
                seen.add(t_clean)
                merged.append(t_clean)
            if len(merged) >= 5:
                break
        print(f"  {p!r:10s} -> {merged}", flush=True)

    mean_overlap = 100.0 * float(np.mean(overlaps))
    mean_lat = float(np.mean(latencies_ms))
    int8_mb = int8_onnx.stat().st_size / 1048576
    print(f"\nFP32 vs INT8 top-5 agreement: {mean_overlap:.1f}% | Mean CPU latency: {mean_lat:.2f} ms", flush=True)

    meta = {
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
        "best_val_loss": round(best_val, 4),
        "best_val_ppl": round(math.exp(min(best_val, 20)), 2),
        "int8_size_mb": round(int8_mb, 2),
        "fp32_int8_top5_agreement_pct": round(mean_overlap, 1),
    }
    with open(OUT_DIR / "meta.json", "w", encoding="utf-8") as fm:
        json.dump(meta, fm, ensure_ascii=False, indent=2)
    print("DONE! Outputs saved in:", OUT_DIR, flush=True)


def main():
    conv_file, gen_file, val_file = stream_corpus()
    sp, ref_tok = train_tokenizer(conv_file, gen_file)
    conv_bin, gen_bin, val_bin = encode_corpus_to_bin(conv_file, gen_file, val_file, sp)
    model, best_val = train_model(conv_bin, gen_bin, val_bin)
    fp32_onnx, int8_onnx = export_and_quantize(model)
    verify_onnx_and_predictions(fp32_onnx, int8_onnx, ref_tok, best_val)


if __name__ == "__main__":
    main()
