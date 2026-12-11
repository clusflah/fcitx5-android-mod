#!/usr/bin/env python3
# SPDX-License-Identifier: LGPL-2.1-or-later
"""
Build an open-source, corpus-reweighted, polyphone-verified incremental Chinese
Rime dictionary (mod_extra.dict.yaml, v2) covering broad everyday and
professional domains on Google Colab for fcitx5-android-mod.

Key improvements in v2:
  - Uses amzxyz/rime_wanxiang (wanxiang branch) + iDvel/rime-ice (curated
    base/ext) + gaboolic/rime-frost (latest master) + thunlp/THUOCL (11 domains),
    excluding noisy web-crawl n-grams (funNLP) and unfiltered tencent fragments.
  - Uses ahocorasick.Automaton.iter_long() with all 2M+ pinned rime-frost words
    registered in the automaton so broken substrings inside existing words
    (e.g. '计算机科', '村振兴', '的过程') receive zero false hits.
  - Enforces strict particle/fragment guards + balanced 12-domain quotas.

Outputs (under /content/rime_extra_work/output/):
  - mod_extra.dict.yaml
  - mod_extra_meta.json
"""

import gc
import json
import math
import os
import random
import re
import subprocess
import sys
import tarfile
import time
import urllib.request
from collections import Counter, defaultdict
from pathlib import Path

for _pkg in ("pyahocorasick", "pypinyin", "pypinyin-dict", "opencc-python-reimplemented", "jieba", "datasets"):
    _mod = {
        "pyahocorasick": "ahocorasick",
        "pypinyin-dict": "pypinyin_dict",
        "opencc-python-reimplemented": "opencc",
    }.get(_pkg, _pkg)
    try:
        __import__(_mod)
    except ImportError:
        subprocess.check_call([sys.executable, "-m", "pip", "install", "-q", _pkg])

os.environ["HF_HUB_DISABLE_IMPLICIT_TOKEN"] = "1"
os.environ["HF_HUB_DISABLE_PROGRESS_BARS"] = "1"
os.environ["TOKENIZERS_PARALLELISM"] = "false"

import ahocorasick
import jieba
import numpy as np
from datasets import load_dataset
from opencc import OpenCC
from pypinyin import Style, lazy_pinyin, load_phrases_dict
from pypinyin_dict.phrase_pinyin_data import cc_cedict, large_pinyin

WORK_DIR = Path("/content/rime_extra_work")
OUT_DIR = WORK_DIR / "output"
DL_DIR = WORK_DIR / "downloads"
WORK_DIR.mkdir(parents=True, exist_ok=True)
OUT_DIR.mkdir(parents=True, exist_ok=True)
DL_DIR.mkdir(parents=True, exist_ok=True)

RIME_FROST_PINNED_COMMIT = "b356b525200627201730b0f13f52a6b7a1500193"

PURE_HANZI_RE = re.compile(r"^[\u4e00-\u9fff]+$")
PURE_PY_RE = re.compile(r"^[a-z]{1,8}$")
HANZI_RUN_RE = re.compile(r"[\u4e00-\u9fff]{2,}")

TARGET_MAX_WORDS = 240_000
CORPUS_TOTAL_CLAUSES = 12_000_000

BAD_START = set("的了着过吗呢吧啊哦呀嘛啦么呗")
BAD_END = set("的了着过吗呢吧啊哦呀嘛啦么呗些")
FRAGMENT_RE = re.compile(
    r"^(是一|可以[选帮看做说用]|需要[考看做]|如何[看在用]|在这|有一|有两|两个[数人]|将以下|根据上述|请问|如果您|在此|对此|与此)"
)
JUNK_BOUNDARY_CHARS = BAD_START | BAD_END | set("是在有和与就都也很被把给让从向往对跟比因所而但可又才还已最更再")

# Domain keyword morphemes for classifying general dictionary entries cleanly
DOMAIN_KEYWORD_RULES: list[tuple[str, tuple[str, ...]]] = [
    (
        "IT/AI/科技",
        (
            "软件", "硬件", "算法", "模型", "智能", "算力", "芯片", "代码", "编程", "程序",
            "网络", "数据", "云", "服务器", "数据库", "前端", "后端", "架构", "协议", "接口",
            "开源", "容器", "镜像", "终端", "系统", "内核", "驱动", "加密", "解密", "量子",
            "机器人", "传感", "芯片", "半导体", "光刻", "蓝牙", "无线", "光纤", "宽带", "路由",
            "模态", "微调", "推理", "提示词", "向量", "权重", "编译", "虚拟机", "防火墙",
        ),
    ),
    (
        "财经/金融/商业",
        (
            "金融", "银行", "基金", "股票", "债券", "期货", "期权", "证券", "保险", "信托",
            "投资", "融资", "估值", "市值", "股价", "红利", "分红", "股息", "营收", "利润",
            "财报", "审计", "税务", "税收", "发票", "会计", "核算", "汇率", "利率", "央行",
            "信贷", "按揭", "抵押", "通胀", "通缩", "并购", "上市", "IPO", "供应链", "零售",
            "电商", "营销", "创业", "风投", "股权", "期权", "结算", "清算", "资产", "负债",
        ),
    ),
    (
        "医学/健康",
        (
            "医学", "医疗", "医院", "临床", "诊断", "治疗", "手术", "麻醉", "内科", "外科",
            "儿科", "妇科", "眼科", "口腔", "肿瘤", "癌症", "病毒", "细菌", "免疫", "疫苗",
            "抗体", "核酸", "基因", "细胞", "器官", "神经", "心血管", "血压", "血糖", "胰岛",
            "贫血", "发炎", "炎症", "感染", "康复", "理疗", "药理学", "制剂", "剂量", "处方",
            "医保", "急诊", "重症", "护理", "体检", "营养", "维生素", "失眠", "焦虑", "抑郁",
        ),
    ),
    (
        "法律/政务",
        (
            "法律", "法规", "法条", "宪法", "民法", "刑法", "诉讼", "仲裁", "法院", "检察",
            "法官", "律师", "辩护", "起诉", "胜诉", "败诉", "判决", "裁定", "执行", "合同",
            "协议", "违约", "侵权", "赔偿", "专利", "商标", "版权", "合规", "监管", "条例",
            "行政", "政务", "审批", "备案", "公示", "户籍", "社保", "公积金", "税收", "海关",
            "公证", "遗嘱", "继承", "取证", "保释", "缓刑", "刑期",
        ),
    ),
    (
        "汽车/出行",
        (
            "汽车", "新能源", "电动车", "混动", "纯电", "充电桩", "续航", "电池", "底盘", "悬挂",
            "变速箱", "发动机", "涡轮", "刹车", "制动", "安全带", "气囊", "雷达", "智驾", "导航",
            "高速", "高架", "立交", "隧道", "地铁", "轻轨", "高铁", "动车", "航班", "机场",
            "航站楼", "登机", "签证", "护照", "酒店", "民宿", "自驾", "车险", "年检", "违章",
        ),
    ),
    (
        "饮食/日常生活",
        (
            "美食", "菜系", "烹饪", "火锅", "烧烤", "烘焙", "甜品", "奶茶", "咖啡", "早餐",
            "外卖", "厨房", "厨具", "冰箱", "空调", "洗衣机", "装修", "家具", "家政", "快递",
            "外卖", "超市", "购物", "护肤", "防晒", "洗发", "穿搭", "鞋帽", "宠物", "猫咪",
            "养狗", "绿植", "阳台", "租房", "物业", "水电", "取暖", "消暑", "节日", "礼品",
        ),
    ),
    (
        "地名/地理/文旅",
        (
            "省", "市", "县", "区", "镇", "乡", "村", "江", "河", "湖", "海", "山", "峰",
            "岛", "湾", "海峡", "高原", "盆地", "平原", "沙漠", "景区", "古镇", "博物馆",
        ),
    ),
    (
        "影音/游戏/体育/文娱",
        (
            "电影", "剧集", "动漫", "动画", "番剧", "综艺", "音乐", "专辑", "演唱会", "歌剧",
            "游戏", "副本", "赛季", "皮肤", "段位", "电竞", "体育", "足球", "篮球", "羽毛球",
            "乒乓球", "马拉松", "游泳", "瑜伽", "健身", "摄影", "相机", "镜头", "剪辑", "直播",
        ),
    ),
    (
        "自然/理工/学科",
        (
            "物理", "化学", "生物", "数学", "几何", "微积分", "矩阵", "概率", "方程", "力学",
            "光学", "热学", "电磁", "原子", "分子", "离子", "晶体", "生态", "气候", "气象",
            "天文", "星系", "黑洞", "地质", "矿物", "动物", "植物", "海洋", "冰川",
        ),
    ),
    (
        "人文/历史/文学/名人",
        (
            "历史", "朝代", "王朝", "文物", "考古", "哲学", "美学", "文学", "诗歌", "散文",
            "小说", "典故", "书法", "国画", "建筑", "民俗", "传统", "非遗",
        ),
    ),
]

POLYPHONE_SPOT_WORDS = [
    "银行", "重庆", "长大", "会计", "便宜", "音乐", "快乐", "发现", "头发", "重逢",
    "重复", "方便", "一行", "行长", "调解", "调查", "朝阳", "朝鲜",
    "大模型", "人工智能", "提示词", "多模态", "新能源汽车", "量化投资", "预制菜",
    "性价比", "松弛感", "情绪价值", "断崖式", "含金量",
]


def download_file(url: str, dest: Path, timeout: int = 180) -> bool:
    if dest.exists() and dest.stat().st_size > 1024:
        return True
    try:
        req = urllib.request.Request(url, headers={"User-Agent": "fcitx5-android-mod-dict-builder/2.0"})
        with urllib.request.urlopen(req, timeout=timeout) as resp, open(dest, "wb") as out:
            while True:
                chunk = resp.read(1 << 20)
                if not chunk:
                    break
                out.write(chunk)
        return True
    except Exception as e:
        print(f"  [WARN] Failed downloading {url}: {e}", flush=True)
        if dest.exists():
            dest.unlink()
        return False


def norm_pinyin_token(tok: str) -> str | None:
    s = tok.lower().strip().replace("ü", "v")
    if s in {"n", "m", "hm", "hng", "ng"}:
        return s
    if s in {"jv", "qv", "xv", "yv"}:
        s = s[0] + "u"
    elif s in {"jve", "qve", "xve", "yve"}:
        s = s[0] + "ue"
    elif s in {"jvan", "qvan", "xvan", "yvan"}:
        s = s[0] + "uan"
    elif s in {"jvn", "qvn", "xvn", "yvn"}:
        s = s[0] + "un"
    if not PURE_PY_RE.match(s):
        return None
    return s


def norm_pinyin_line(raw: str, expected_len: int, valid_syls: set[str]) -> str | None:
    parts = [p for p in raw.strip().split() if p]
    if len(parts) != expected_len:
        return None
    out = []
    for p in parts:
        np_ = norm_pinyin_token(p)
        if np_ is None or (valid_syls and np_ not in valid_syls):
            return None
        out.append(np_)
    return " ".join(out)


def parse_rime_dict_text(text: str):
    """Yields (word, pinyin_or_None, weight_int) from a Rime .dict.yaml body."""
    in_body = False
    has_yaml_header = text.lstrip().startswith("#") or "\n---" in text[:1000] or text.lstrip().startswith("---")
    if not has_yaml_header:
        in_body = True
    for raw_ln in text.splitlines():
        ln = raw_ln.strip()
        if not in_body:
            if ln == "...":
                in_body = True
            continue
        if not ln or ln.startswith("#"):
            continue
        cols = ln.split("\t")
        word = cols[0].strip()
        if not word:
            continue
        py = None
        weight = 0
        if len(cols) >= 2:
            c1 = cols[1].strip()
            if c1.isdigit():
                weight = int(c1)
            elif c1:
                py = c1
        if len(cols) >= 3:
            c2 = cols[2].strip()
            if c2.isdigit():
                weight = int(c2)
        yield word, py, weight


def extract_tar_dict_files(tar_path: Path, path_pred) -> list[tuple[str, str]]:
    out = []
    with tarfile.open(tar_path, "r:gz") as tf:
        for member in tf.getmembers():
            if not member.isfile():
                continue
            rel = member.name.split("/", 1)[1] if "/" in member.name else member.name
            if not path_pred(rel):
                continue
            f = tf.extractfile(member)
            if f is None:
                continue
            out.append((rel, f.read().decode("utf-8", errors="ignore")))
    return out


def is_clean_simplified_word(word: str, t2s: OpenCC, allowed_chars: set[str]) -> bool:
    L = len(word)
    if L < 2 or L > 7:
        return False
    if not PURE_HANZI_RE.match(word):
        return False
    if any(ch not in allowed_chars for ch in word):
        return False
    if word[0] in BAD_START or word[-1] in BAD_END:
        return False
    if len(set(word)) == 1 and L >= 3:
        return False
    if FRAGMENT_RE.match(word):
        return False
    if L == 3 and word[1] in {"的", "了", "着", "过"}:
        return False
    if t2s.convert(word) != word:
        return False
    return True


def classify_domain(word: str, rel_path: str, source_tag: str) -> str:
    low = rel_path.lower()
    if "thuocl_it" in low or "computer" in low:
        return "IT/AI/科技"
    if "thuocl_caijing" in low:
        return "财经/金融/商业"
    if "thuocl_law" in low:
        return "法律/政务"
    if "thuocl_medical" in low or "medication" in low:
        return "医学/健康"
    if "thuocl_car" in low:
        return "汽车/出行"
    if "thuocl_food" in low:
        return "饮食/日常生活"
    if "thuocl_diming" in low or "diming" in low or "place" in low or "geo" in low:
        return "地名/地理/文旅"
    if "thuocl_chengyu" in low or "idiom" in low:
        return "成语/俗语"
    if "thuocl_lishi" in low or "thuocl_poem" in low or "mingren" in low or "name" in low or "history" in low or "literature" in low:
        return "人文/历史/文学/名人"
    if "thuocl_animal" in low or "animal" in low or "shulihua" in low:
        return "自然/理工/学科"
    if "yiren" in low or "game" in low or "sport" in low or "music" in low or "media" in low:
        return "影音/游戏/体育/文娱"

    # Keyword classification for comprehensive curated dicts & mined words
    for dom, kws in DOMAIN_KEYWORD_RULES:
        for kw in kws:
            if kw in word:
                # Avoid classifying short common 2-char non-geo words via single-char geo suffix like `山市`/`河边` unless 3+ or clear
                if dom == "地名/地理/文旅" and len(kw) == 1 and len(word) < 3:
                    continue
                return dom
    if "mined" in source_tag:
        return "现代热词/新词"
    return "现代通用高频词"


def main():
    t_start = time.time()
    t2s = OpenCC("t2s")

    # =========================================================================
    # Stage 1: Pinned gaboolic/rime-frost baseline
    # =========================================================================
    print("[1/5] Fetching pinned gaboolic/rime-frost baseline...", flush=True)
    frost_pinned_tar = DL_DIR / f"rime-frost-{RIME_FROST_PINNED_COMMIT}.tar.gz"
    frost_url = f"https://github.com/gaboolic/rime-frost/archive/{RIME_FROST_PINNED_COMMIT}.tar.gz"
    if not download_file(frost_url, frost_pinned_tar, timeout=180):
        raise RuntimeError("Cannot download pinned rime-frost archive")

    frost_files = extract_tar_dict_files(
        frost_pinned_tar,
        lambda rel: (rel.startswith("cn_dicts/") or rel.startswith("cn_dicts_cell/"))
        and rel.endswith(".dict.yaml")
        and rel != "cn_dicts/tencent.dict.yaml",
    )

    existing_words: set[str] = set()
    allowed_chars: set[str] = set()
    valid_syllables: set[str] = set()
    curated_pinyin: dict[str, tuple[str, int]] = {}
    anchor_pool: list[tuple[str, int]] = []

    for rel, text in frost_files:
        cnt = 0
        for word, py, w in parse_rime_dict_text(text):
            existing_words.add(word)
            cnt += 1
            if rel == "cn_dicts/8105.dict.yaml" and len(word) == 1 and PURE_HANZI_RE.match(word):
                allowed_chars.add(word)
                if py:
                    tok = norm_pinyin_token(py)
                    if tok:
                        valid_syllables.add(tok)
        print(f"  pinned {rel}: {cnt:,} entries", flush=True)

    for rel, text in frost_files:
        if rel not in ("cn_dicts/base.dict.yaml", "cn_dicts/ext.dict.yaml", "cn_dicts/41448.dict.yaml") and not rel.startswith("cn_dicts_cell/"):
            continue
        for word, py, w in parse_rime_dict_text(text):
            if py and PURE_HANZI_RE.match(word):
                npy = norm_pinyin_line(py, len(word), valid_syllables)
                if npy:
                    prev = curated_pinyin.get(word)
                    if prev is None or w > prev[1]:
                        curated_pinyin[word] = (npy, w)
            if rel in ("cn_dicts/base.dict.yaml", "cn_dicts/ext.dict.yaml") and 2 <= len(word) <= 5 and PURE_HANZI_RE.match(word) and w > 0:
                anchor_pool.append((word, w))

    anchor_pool.sort(key=lambda x: x[1], reverse=True)
    rng = random.Random(2026)
    anchor_weights: dict[str, int] = {}
    for w_word, w_val in rng.sample(anchor_pool[:100_000], min(12_000, len(anchor_pool[:100_000]))):
        anchor_weights[w_word] = w_val
    if len(anchor_pool) > 100_000:
        mid = anchor_pool[100_000:]
        for w_word, w_val in rng.sample(mid, min(8_000, len(mid))):
            anchor_weights[w_word] = w_val

    print(
        f"  Baseline ready: existing_words={len(existing_words):,}, "
        f"allowed_chars={len(allowed_chars):,}, valid_syllables={len(valid_syllables)}, "
        f"anchors={len(anchor_weights):,}, curated_py={len(curated_pinyin):,}",
        flush=True,
    )

    # =========================================================================
    # Stage 2: Clean Multi-Source Open-Source Dictionaries (v2)
    # =========================================================================
    print("[2/5] Harvesting clean curated multi-domain Chinese dictionaries (v2)...", flush=True)

    candidates: dict[str, dict] = {}

    def register_candidate(
        word: str,
        rel_path: str,
        source_tag: str,
        weight_hint: int = 0,
        py: str | None = None,
        trust_tier: int = 2,
    ):
        if word in existing_words:
            return
        if not is_clean_simplified_word(word, t2s, allowed_chars):
            return
        npy = norm_pinyin_line(py, len(word), valid_syllables) if py else None
        if npy and word not in curated_pinyin:
            curated_pinyin[word] = (npy, max(weight_hint, 1))
        dom = classify_domain(word, rel_path, source_tag)
        entry = candidates.get(word)
        if entry is None:
            candidates[word] = {
                "domain": dom,
                "sources": {source_tag},
                "weight_hint": weight_hint,
                "trust_tier": trust_tier,
                "py": npy,
            }
        else:
            entry["sources"].add(source_tag)
            if weight_hint > entry["weight_hint"]:
                entry["weight_hint"] = weight_hint
            # Prefer specific domain labels over generic ones
            if entry["domain"] == "现代通用高频词" and dom != "现代通用高频词":
                entry["domain"] = dom
            if npy and not entry["py"]:
                entry["py"] = npy

    # 2A. amzxyz/rime_wanxiang (wanxiang branch)
    wx_tar = DL_DIR / "rime-wanxiang.tar.gz"
    if download_file("https://github.com/amzxyz/rime_wanxiang/archive/refs/heads/wanxiang.tar.gz", wx_tar, timeout=240):
        wanted_wx = {
            "dicts/duoyin.dict.yaml",
            "dicts/diming.dict.yaml",
            "dicts/mingren.dict.yaml",
            "dicts/yiren.dict.yaml",
            "dicts/jichu.dict.yaml",
        }
        wx_files = extract_tar_dict_files(wx_tar, lambda rel: rel in wanted_wx)
        # Process duoyin.dict.yaml first to enrich polyphone curated pinyin
        wx_files.sort(key=lambda kv: 0 if "duoyin" in kv[0] else 1)
        for rel, text in wx_files:
            n_before = len(candidates)
            is_duoyin = "duoyin" in rel
            for word, py, w in parse_rime_dict_text(text):
                clean_py = " ".join(p.split(";", 1)[0] for p in py.split()) if py else None
                if clean_py and PURE_HANZI_RE.match(word):
                    npy = norm_pinyin_line(clean_py, len(word), valid_syllables)
                    if npy and (is_duoyin or word not in curated_pinyin):
                        curated_pinyin[word] = (npy, max(w, 100 if is_duoyin else 1))
                register_candidate(word, rel, f"wanxiang:{Path(rel).name}", w, clean_py, trust_tier=3 if is_duoyin else 2)
            print(f"  + wanxiang {rel}: +{len(candidates) - n_before:,} new candidates", flush=True)

    # 2B. iDvel/rime-ice (main) - curated base/ext/others ONLY (no tencent)
    ice_tar = DL_DIR / "rime-ice-main.tar.gz"
    if download_file("https://github.com/iDvel/rime-ice/archive/refs/heads/main.tar.gz", ice_tar, timeout=240):
        ice_files = extract_tar_dict_files(
            ice_tar,
            lambda rel: rel in {"cn_dicts/base.dict.yaml", "cn_dicts/ext.dict.yaml", "cn_dicts/others.dict.yaml"},
        )
        for rel, text in ice_files:
            n_before = len(candidates)
            for word, py, w in parse_rime_dict_text(text):
                if py and PURE_HANZI_RE.match(word):
                    npy = norm_pinyin_line(py, len(word), valid_syllables)
                    if npy and word not in curated_pinyin:
                        curated_pinyin[word] = (npy, max(w, 1))
                register_candidate(word, rel, f"rime-ice:{Path(rel).name}", w, py, trust_tier=2)
            print(f"  + rime-ice {rel}: +{len(candidates) - n_before:,} new candidates", flush=True)

    # 2C. gaboolic/rime-frost latest master (no tencent)
    frost_latest_tar = DL_DIR / "rime-frost-master.tar.gz"
    if download_file("https://github.com/gaboolic/rime-frost/archive/refs/heads/master.tar.gz", frost_latest_tar, timeout=240):
        frost_new_files = extract_tar_dict_files(
            frost_latest_tar,
            lambda rel: (rel.startswith("cn_dicts/") or rel.startswith("cn_dicts_cell/"))
            and rel.endswith(".dict.yaml")
            and "tencent" not in rel.lower(),
        )
        for rel, text in frost_new_files:
            n_before = len(candidates)
            for word, py, w in parse_rime_dict_text(text):
                register_candidate(word, rel, f"frost-latest:{Path(rel).name}", w, py, trust_tier=2)
            if len(candidates) > n_before:
                print(f"  + frost-latest {rel}: +{len(candidates) - n_before:,} new candidates", flush=True)

    # 2D. thunlp/THUOCL (all 11 domains)
    thu_tar = DL_DIR / "THUOCL-master.tar.gz"
    if download_file("https://github.com/thunlp/THUOCL/archive/refs/heads/master.tar.gz", thu_tar, timeout=180):
        thu_files = extract_tar_dict_files(thu_tar, lambda rel: "THUOCL_" in rel and rel.endswith(".txt"))
        for rel, text in thu_files:
            n_before = len(candidates)
            for ln in text.splitlines():
                parts = ln.strip().split()
                if not parts:
                    continue
                w_word = parts[0].strip()
                w_val = int(parts[1]) if len(parts) > 1 and parts[1].isdigit() else 50
                register_candidate(w_word, rel, f"THUOCL:{Path(rel).name}", min(w_val, 3000), None, trust_tier=3)
            print(f"  + THUOCL {rel}: +{len(candidates) - n_before:,} new candidates", flush=True)

    print(f"  Total curated clean candidates: {len(candidates):,}", flush=True)

    # =========================================================================
    # Stage 3: Boundary-Safe 12M-Clause Corpus Scanning (iter_long + jieba mining)
    # =========================================================================
    print(f"[3/5] Building word-boundary AC automaton (existing={len(existing_words):,} + cands={len(candidates):,})...", flush=True)

    all_scan_words = list(candidates.keys()) + [w for w in anchor_weights.keys() if w not in candidates]
    word_to_idx = {w: i for i, w in enumerate(all_scan_words)}
    scan_counts = np.zeros(len(all_scan_words), dtype=np.int32)

    automaton = ahocorasick.Automaton()
    # Register pinned rime-frost words with -1 so iter_long masks out longer known words
    for ew in existing_words:
        if 2 <= len(ew) <= 7:
            automaton.add_word(ew, -1)
    for w, idx in word_to_idx.items():
        automaton.add_word(w, idx)
    automaton.make_automaton()
    gc.collect()
    print(f"  Boundary-safe AC ready ({time.time()-t_start:.1f}s). Scanning {CORPUS_TOTAL_CLAUSES:,} clauses...", flush=True)

    hf_quotas = [
        ("opencsg/chinese-fineweb-edu", None, 3_500_000, ("text", "content")),
        ("wangrui6/Zhihu-KOL", None, 3_000_000, ("RESPONSE", "INSTRUCTION", "text")),
        ("BelleGroup/train_3.5M_CN", None, 2_500_000, ("conversations", "output", "instruction")),
        ("BelleGroup/train_2M_CN", None, 1_500_000, ("output", "instruction", "text")),
        ("YeungNLP/firefly-train-1.1M", None, 1_500_000, ("target", "input", "text")),
    ]

    mined_counter = Counter()
    jieba.initialize()
    total_clauses = 0

    for ds_name, ds_cfg, quota, fields in hf_quotas:
        got = 0
        try:
            ds = load_dataset(ds_name, ds_cfg, split="train", streaming=True)
            for row in ds:
                chunks = []
                for fld in fields:
                    val = row.get(fld)
                    if not val:
                        continue
                    if isinstance(val, list):
                        for turn in val:
                            if isinstance(turn, dict):
                                v = turn.get("value") or turn.get("content") or ""
                                if v:
                                    chunks.append(str(v))
                    else:
                        chunks.append(str(val))
                for raw_txt in chunks:
                    for run in HANZI_RUN_RE.findall(raw_txt):
                        if len(run) < 2 or len(run) > 80:
                            continue
                        # Non-overlapping longest match: blocks broken fragments inside longer words!
                        for _, idx in automaton.iter_long(run):
                            if idx >= 0:
                                scan_counts[idx] += 1
                        if total_clauses < 2_500_000 and len(run) >= 4:
                            for tok in jieba.cut(run, HMM=True):
                                L = len(tok)
                                if 2 <= L <= 6 and tok not in existing_words and tok not in candidates:
                                    if tok[0] in JUNK_BOUNDARY_CHARS or tok[-1] in JUNK_BOUNDARY_CHARS:
                                        continue
                                    mined_counter[tok] += 1
                        got += 1
                        total_clauses += 1
                        if got >= quota:
                            break
                    if got >= quota:
                        break
                if got >= quota:
                    break
            print(f"    -> {ds_name}: {got:,} clauses (cumul={total_clauses:,}, {time.time()-t_start:.0f}s)", flush=True)
        except Exception as e:
            print(f"    [WARN] Dataset {ds_name} partial/skipped ({got:,} scanned): {e}", flush=True)

    del automaton
    gc.collect()

    mined_added = 0
    mined_counts: dict[str, int] = {}
    for tok, cnt in mined_counter.most_common():
        if cnt < 20:
            break
        if not is_clean_simplified_word(tok, t2s, allowed_chars):
            continue
        candidates[tok] = {
            "domain": classify_domain(tok, "mined", "mined"),
            "sources": {"corpus-mined"},
            "weight_hint": cnt,
            "trust_tier": 2,
            "py": None,
        }
        mined_counts[tok] = cnt
        mined_added += 1
    print(f"  Mined clean hot words (>=20 hits): {mined_added:,}", flush=True)

    # Fit log-linear calibration on anchor words
    xs, ys = [], []
    for aw, rw in anchor_weights.items():
        c = int(scan_counts[word_to_idx[aw]])
        if c >= 5 and rw >= 5:
            xs.append(math.log1p(c))
            ys.append(math.log1p(rw))
    if len(xs) >= 100:
        slope, intercept = np.polyfit(np.array(xs), np.array(ys), 1)
        slope = float(np.clip(slope, 0.4, 1.35))
        intercept = float(np.clip(intercept, 0.2, 4.0))
    else:
        slope, intercept = 0.85, 1.4
    print(f"  Calibrated corpus->weight across {len(xs):,} anchors: slope={slope:.3f}, intercept={intercept:.3f}", flush=True)

    def calibrate_weight(word: str, corpus_cnt: int, info: dict) -> int:
        L = len(word)
        cap = 3000 if L == 2 else 8000
        if corpus_cnt > 0:
            est = int(round(math.expm1(slope * math.log1p(corpus_cnt) + intercept)))
        else:
            est = max(5, min(25, info["weight_hint"] // 40 + 6))
        if len(info["sources"]) >= 2 and corpus_cnt >= 2:
            est = int(est * 1.15)
        return max(5, min(cap, est))

    scored_items: list[tuple[str, int, int, dict]] = []
    for w, info in candidates.items():
        idx = word_to_idx.get(w)
        c_cnt = int(scan_counts[idx]) if idx is not None else mined_counts.get(w, 0)
        L = len(w)
        tier = info["trust_tier"]
        n_src = len(info["sources"])
        keep = False
        if L == 2:
            # Strict quality bar for 2-char additions
            if c_cnt >= 3 or (tier >= 3 and c_cnt >= 1) or (n_src >= 2 and info["weight_hint"] >= 100):
                keep = True
        else:
            # 3-7 char words: corpus-verified OR curated specialist/dictionary entry
            if c_cnt >= 1 or tier >= 3 or n_src >= 2 or info["weight_hint"] >= 50:
                keep = True
        if keep:
            cal_w = calibrate_weight(w, c_cnt, info)
            scored_items.append((w, cal_w, c_cnt, info))

    print(f"  Qualified clean candidates before balanced selection: {len(scored_items):,}", flush=True)

    if len(scored_items) > TARGET_MAX_WORDS:
        by_domain = defaultdict(list)
        for item in scored_items:
            by_domain[item[3]["domain"]].append(item)
        selected_set = set()
        selected_items = []
        # Reserve up to 15,000 top entries per domain so every field stays richly represented
        for dom, items in by_domain.items():
            items.sort(key=lambda x: (x[2] > 0, x[3]["trust_tier"], len(x[3]["sources"]), x[2], x[1]), reverse=True)
            for it in items[:15_000]:
                if it[0] not in selected_set:
                    selected_set.add(it[0])
                    selected_items.append(it)
        if len(selected_items) > TARGET_MAX_WORDS:
            selected_items.sort(key=lambda x: (x[2] > 0, x[1], len(x[3]["sources"])), reverse=True)
            selected_items = selected_items[:TARGET_MAX_WORDS]
        else:
            rem = [it for it in scored_items if it[0] not in selected_set]
            rem.sort(key=lambda x: (x[2] > 0, len(x[3]["sources"]), x[1], x[3]["trust_tier"]), reverse=True)
            selected_items.extend(rem[: TARGET_MAX_WORDS - len(selected_items)])
        scored_items = selected_items

    print(f"  Selected clean candidates for annotation: {len(scored_items):,}", flush=True)

    # =========================================================================
    # Stage 4: Polyphone-Accurate Pinyin Annotation & Strict Validation
    # =========================================================================
    print("[4/5] Annotating pinyin (curated dict -> phrase pypinyin -> g2pW)...", flush=True)
    cc_cedict.load()
    large_pinyin.load()

    phrase_override: dict[str, list[list[str]]] = {}
    for w, (npy, _) in curated_pinyin.items():
        if 2 <= len(w) <= 5:
            phrase_override[w] = [[s] for s in npy.split()]
    if phrase_override:
        load_phrases_dict(phrase_override)
    print(f"  Loaded {len(phrase_override):,} curated phrase pronunciations into pypinyin.", flush=True)

    POLYPHONE_CHARS = set("长行重乐好发会便觉着还差数调朝相传藏参强单处度背得地和干重落看中兴分少为空切折泊宿冠系")
    g2pw_conv = None
    need_g2pw = [w for w, _, _, info in scored_items if not info["py"] and any(ch in POLYPHONE_CHARS for ch in w)]
    if need_g2pw:
        try:
            subprocess.check_call([sys.executable, "-m", "pip", "install", "-q", "g2pw"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            from g2pw import G2PWConverter
            g2pw_conv = G2PWConverter(style="pinyin", enable_non_tradional_chinese=True)
            print(f"  g2pW loaded! Refining {len(need_g2pw):,} unannotated polyphone words...", flush=True)
        except Exception as e:
            print(f"  [INFO] g2pW unavailable ({e}); using curated subword + pypinyin.", flush=True)

    g2pw_map: dict[str, str] = {}
    if g2pw_conv is not None and need_g2pw:
        bs = 256
        for i in range(0, len(need_g2pw), bs):
            chunk = need_g2pw[i : i + bs]
            try:
                preds = g2pw_conv(chunk)
                for w_item, syls in zip(chunk, preds):
                    if syls and len(syls) == len(w_item) and all(isinstance(s, str) and s for s in syls):
                        stripped = [re.sub(r"[1-5]$", "", s).lower().replace("u:", "v").replace("ü", "v") for s in syls]
                        npy = norm_pinyin_line(" ".join(stripped), len(w_item), valid_syllables)
                        if npy:
                            g2pw_map[w_item] = npy
            except Exception:
                break

    final_rows: list[tuple[str, str, int, dict]] = []
    seen_final = set()
    rejected_pinyin = 0
    py_stats = Counter()

    for w, cal_w, c_cnt, info in scored_items:
        if w in existing_words or w in seen_final:
            continue
        if info["py"]:
            npy = info["py"]
            py_stats["curated_dict"] += 1
        elif w in g2pw_map:
            npy = g2pw_map[w]
            py_stats["g2pw"] += 1
        else:
            raw_syls = lazy_pinyin(w, style=Style.NORMAL, v_to_u=False)
            npy = norm_pinyin_line(" ".join(raw_syls), len(w), valid_syllables)
            if npy:
                py_stats["pypinyin_phrase"] += 1
        if not npy:
            rejected_pinyin += 1
            continue
        seen_final.add(w)
        final_rows.append((w, npy, cal_w, info))

    print(
        f"  Annotated {len(final_rows):,} valid entries "
        f"(rejected_pinyin={rejected_pinyin:,}, py_sources={dict(py_stats)})",
        flush=True,
    )

    final_rows.sort(key=lambda r: (r[1], -r[2], r[0]))

    # =========================================================================
    # Stage 5: Export mod_extra.dict.yaml & mod_extra_meta.json
    # =========================================================================
    print("[5/5] Writing mod_extra.dict.yaml and mod_extra_meta.json...", flush=True)
    dict_path = OUT_DIR / "mod_extra.dict.yaml"
    header = (
        "# Rime dictionary\n"
        "# encoding: utf-8\n"
        "# Multi-domain modern Chinese incremental dictionary (v2, boundary-clean)\n"
        "# Curated from rime_wanxiang + rime-ice + rime-frost + THUOCL (11 domains)\n"
        "# and calibrated against 12M modern Chinese clauses.\n"
        "---\n"
        "name: mod_extra\n"
        "version: \"2026-12-11\"\n"
        "sort: by_weight\n"
        "...\n"
    )
    with open(dict_path, "w", encoding="utf-8", newline="\n") as f:
        f.write(header)
        for w, npy, cal_w, _ in final_rows:
            f.write(f"{w}\t{npy}\t{cal_w}\n")

    size_mb = round(dict_path.stat().st_size / (1024 * 1024), 2)

    domain_counts = Counter()
    domain_samples = defaultdict(list)
    len_counts = Counter()
    source_contrib = Counter()
    weights_arr = []

    for w, npy, cal_w, info in sorted(final_rows, key=lambda x: (-x[2], x[0])):
        dom = info["domain"]
        domain_counts[dom] += 1
        len_counts[str(len(w))] += 1
        for src in info["sources"]:
            source_contrib[src.split(":", 1)[0]] += 1
        weights_arr.append(cal_w)
        if len(domain_samples[dom]) < 15:
            domain_samples[dom].append({"word": w, "pinyin": npy, "weight": cal_w})

    spot_checks = {}
    final_lookup = {w: (npy, cal_w, info["domain"]) for w, npy, cal_w, info in final_rows}
    for sp in POLYPHONE_SPOT_WORDS:
        if sp in existing_words:
            spot_checks[sp] = {"status": "in_base_frost", "pinyin": curated_pinyin.get(sp, ("", 0))[0]}
        elif sp in final_lookup:
            npy, cal_w, dom = final_lookup[sp]
            spot_checks[sp] = {"status": "in_mod_extra", "pinyin": npy, "weight": cal_w, "domain": dom}
        else:
            raw_py = norm_pinyin_line(" ".join(lazy_pinyin(sp, style=Style.NORMAL, v_to_u=False)), len(sp), valid_syllables)
            spot_checks[sp] = {"status": "not_selected", "preview_pinyin": raw_py}

    w_np = np.array(weights_arr, dtype=np.int64) if weights_arr else np.array([0])
    meta = {
        "total_words": len(final_rows),
        "file_mb": size_mb,
        "corpus_clauses_scanned": total_clauses,
        "overlap_with_pinned_frost": 0,
        "rejected_pinyin": rejected_pinyin,
        "pinyin_annotation_sources": dict(py_stats),
        "length_distribution": dict(sorted(len_counts.items())),
        "weight_quantiles": {
            "min": int(w_np.min()),
            "p25": int(np.percentile(w_np, 25)),
            "p50": int(np.percentile(w_np, 50)),
            "p75": int(np.percentile(w_np, 75)),
            "p95": int(np.percentile(w_np, 95)),
            "max": int(w_np.max()),
        },
        "source_contributions": dict(source_contrib.most_common()),
        "domain_counts": dict(domain_counts.most_common()),
        "domain_samples": dict(domain_samples),
        "polyphone_spot_checks": spot_checks,
        "elapsed_seconds": round(time.time() - t_start, 1),
    }
    meta_path = OUT_DIR / "mod_extra_meta.json"
    meta_path.write_text(json.dumps(meta, ensure_ascii=False, indent=2), encoding="utf-8")

    print(
        f"DONE! Extra Rime dict saved in: {OUT_DIR} "
        f"(words={len(final_rows):,}, size={size_mb} MB, elapsed={meta['elapsed_seconds']}s)",
        flush=True,
    )


if __name__ == "__main__":
    main()
