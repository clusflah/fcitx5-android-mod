# SPDX-License-Identifier: LGPL-2.1-or-later
"""Post-clean and normalize tools/rime-extra-dict/output/mod_extra.dict.yaml."""

from __future__ import annotations

import hashlib
import json
import random
import re
from collections import Counter, defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SCRATCH_RAW = Path(
    r"C:\Users\crusf\.gemini\antigravity\brain\4361991c-50bf-4f97-9b74-83f05fc6ed94\scratch\mod_extra_v2_raw.dict.yaml"
)
OUT_DICT = ROOT / "tools" / "rime-extra-dict" / "output" / "mod_extra.dict.yaml"
OUT_META = ROOT / "tools" / "rime-extra-dict" / "output" / "mod_extra_meta.json"
CACHE_DIR = ROOT / "tools" / "rime-extra-dict" / ".cache"
FROST_DICTS_DIR = ROOT / "app" / "build" / "rime-frost" / "cn_dicts"

PRONS = ("我们", "你们", "他们", "她们", "它们", "人们", "大家", "您", "咱")

BAD_SUBSTRINGS = (
    "一个", "一种", "一些", "一段", "一篇", "一首", "一句", "一份", "一项", "一步", "一次", "一本", "一条", "一只", "一张", "一位", "一家", "一场", "一款", "一棵", "一朵", "一辆",
    "这个", "那个", "这些", "那些", "这种", "那种", "这里", "那里", "这样", "那样",
    "如何", "怎样", "怎么", "为什么", "什么", "哪些", "哪儿", "哪里",
    "棕色狐狸", "句子翻译", "句子是", "出现次数", "以下代码", "文本内容", "这段代码",
    "该函数", "文章生成", "关系判断", "现在请", "目前已", "带来更多", "提供更多", "玩家可以",
    "小时以上", "分钟以内", "分钟左右", "越来越", "大部分", "与此同时",
)

BAD_PREFIXES_MULTI = (
    "如果", "因为", "虽然", "但是", "不过", "然而", "因此", "所以", "而且", "并且", "不仅",
    "或者", "还是", "以及", "从而", "于是", "进而", "即使", "既然", "只要", "除非", "无论",
    "关于", "对于", "为了", "通过", "由于", "根据", "按照", "除了", "包括", "其中",
    "以下", "以上", "下面", "上面", "首先", "然后", "接着", "正在", "将会", "不会", "不是",
    "没有", "不能", "无法", "不要", "请", "帮助", "提供", "生成", "描述", "选择", "回答",
    "解释", "确保", "非常", "更加", "极其", "比较", "可以", "能够", "需要", "应该", "必须", "可能",
    "所有", "现在", "目前", "已经", "还有", "都将", "都是", "也是", "就是", "才是", "只是",
    "总是", "已是", "却是", "并在", "则在", "是在", "也在", "都在", "或在", "而在", "但在", "仍在",
    "从小", "从这", "从那", "从一", "从以", "将这", "将那", "将两", "将下", "将给", "将文",
    "对该", "对这", "对那", "对我", "对公", "为公", "在我", "在你", "在他", "在这", "在那",
    "有个", "有一", "有这", "有那", "是个", "是一",
    "不只", "不再", "不需", "不必", "不想", "不愿", "不好", "不同",
    "加大对", "提高对", "加强对", "实现从",
    "通常", "同时", "往往", "经常", "一般", "大多", "多数", "少数", "很多", "许多", "不少",
    "整个", "全部", "各种", "各类", "众多", "其他", "其它", "变得", "建议", "方式", "进行",
    "获取", "详细", "提取", "具有", "两种", "加强", "打一",
)

BAD_INTERNAL_SUBSTRINGS = (
    "可以", "能够", "应该", "需要", "将会", "已经", "非常", "更加", "比较",
    "的是", "也是", "都是", "就是", "不是", "还是", "却是", "只是", "才是", "并在", "都在",
    "了", "着", "过", "吗", "呢", "把", "被", "给", "们", "的",
)

BAD_START_1_MULTI = set(
    "在是从把被给让对向往为将按据与或及并而但如若因虽即既又也还都就仅只才已曾正再很太更最每各该某那这哪谁什怎和来去要能会可于由则个种年用写上中下等其以受应"
)
ALLOWED_START_MULTI = (
    "和平", "和谐", "和睦", "和硕", "和田", "和顺", "和林", "和政", "和静",
    "在线", "在职", "在建", "在逃", "在编", "在案", "在读", "在押", "在野", "在位",
    "从业", "从容", "从事", "从军", "从政", "从医", "从商", "从严", "从轻", "从重", "从速",
    "对外", "对内", "对冲", "对称", "对比", "对立", "对抗", "对话", "对接", "对策", "对焦", "对偶", "对数", "对角",
    "年轻", "年代", "年度", "年均", "年产", "年终", "年会", "年鉴", "年薪", "年化", "年龄",
    "来源", "来历", "来电", "来宾", "来料", "来回",
    "个人", "个体", "个性", "个别", "个股", "个税",
    "种子", "种类", "种植", "种群", "种质", "种族",
    "用户", "用品", "用途", "用地", "用电", "用水", "用工", "用料", "用例", "用语", "用词",
    "可靠", "可行", "可持续", "可视", "可读", "可写", "可逆", "可调", "可燃", "可塑", "可溶", "可控",
    "可微", "可导", "可积", "可穿戴", "可降解", "可再生", "可编程",
    "等待", "等级", "等腰", "等比", "等差", "等分", "等号", "等边", "等效", "等同", "等价", "等式",
    "等温", "等压", "等高", "等距", "等离子", "等位", "等闲", "等量", "等值",
    "上海", "上市", "上游", "上行", "上证", "上交所", "上汽", "上古", "上岗", "上瘾", "上饶", "上虞",
    "中国", "中央", "中华", "中医", "中药", "中枢", "中心", "中游", "中证", "中芯", "中兴", "中核",
    "中船", "中铁", "中建", "中交", "中粮", "中航", "中海油", "中石油", "中石化",
    "中小学", "中晚期", "中世纪", "中长期", "中低端", "中高端", "中东", "中亚", "中欧", "中美", "中日", "中俄",
    "下游", "下行", "下肢", "下颌", "下水道", "下城区", "下沙",
    "合并", "并购", "并联", "并行", "并发", "并网", "并列", "并存",
    "将军", "将来", "将领", "将士",
    "以太", "以往", "以前", "以后", "以内", "以外", "以上", "以下", "以便", "以免", "以防", "以为", "以色列",
    "受益", "受贿", "受托", "受控", "受理", "受众", "受限", "受害", "受孕", "受精", "受凉", "受潮", "受热",
    "应急", "应当", "应用", "应届", "应聘", "应对", "应答", "应试", "应战", "应激", "应验", "应景", "应收", "应付", "应酬", "应允", "供应商", "供应链", "响应式",
)

BAD_START_1_TWO = set("从把被给让按据并虽即既才曾只很太更最每各该那这哪谁什怎极则于为写是来等对在其和中请")
ALLOWED_TWO_WORDS = {
    "和牛", "和弦", "和尚", "和面", "和解", "和畅", "和声", "和暖", "和局", "和约", "和平", "和谐", "和睦",
    "在线", "在职", "在编", "在建", "在逃",
    "从事", "从容", "从政", "从军", "从业",
    "对冲", "对称", "对焦", "对偶", "对数",
    "中性", "中医", "中药", "中枢", "中游", "中控", "中台", "中标", "中继",
    "并购", "并行", "并发", "并联", "并网",
    "等待", "等级", "等式", "等比", "等差", "等价", "等效", "等温", "等压", "等高", "等距",
}

BAD_END_1_MULTI = set("的是了着过吗呢吧啊呀嘛啦哦在为有和与或于中上下内外里前后时对把被给去一这那某各每不已也还都就且所请等用到找较该至多")
ALLOWED_END_SUFFIXES = (
    "进行时", "国内外", "市中", "空中", "高中", "初中", "雪中", "水中", "居中", "集中", "命中", "适中",
    "线上", "线下", "网上", "至上", "以上", "以下", "之内", "之外", "以内", "以外", "之间", "之前", "之后",
    "目前", "从前", "以前", "以后", "最后", "前后", "左右", "上下", "内外",
    "第一", "唯一", "统一", "专一", "单一", "万一", "之一", "不一",
    "所有", "国有", "私有", "专有", "独有", "稀有", "共有", "原有", "固有", "特有", "现有", "已有",
    "百年", "千年", "万年", "周年", "今年", "去年", "明年", "全年", "常年", "历年", "当年", "往年",
    "早年", "晚年", "青年", "少年", "中年", "老年", "童年", "成年", "未成年", "新年", "旧年", "近年",
    "连年", "逐年", "半年", "整年",
    "专用", "通用", "商用", "家用", "医用", "军用", "民用", "外用", "内用", "信用", "费用", "作用", "效用", "实用", "日用", "食用", "饮用", "药用", "农用", "车用", "船用",
    "一等", "二等", "三等", "特等", "高等", "中等", "初等", "低等", "优等", "劣等", "上等", "下等", "平等", "同等",
    "报到", "签到", "迟到", "做到", "周到", "独到", "老到",
    "诸多", "拼多多", "奥利多", "波尔多", "厄瓜多", "多伦多", "萨尔瓦多", "基多", "科莫多", "卡尔多", "利多", "做多", "看多", "唱多",
    "截至", "甚至", "乃至", "以至", "直至于", "冬至", "夏至",
)
BAD_END_1_TWO = set("的是了着过吗呢吧啊呀嘛在为给和与或于所一不也还都就已请我你他她它这那谁怎")
ALLOWED_PRONOUN_TWO_OR_MORE = {
    "他乡", "他人", "他山", "他日", "他年", "他杀", "他物", "他心", "他国", "他方",
    "我国", "我家", "我军", "我方", "我省", "我市", "我县", "我校", "我院", "我行", "我部", "自我",
}

DOMAIN_KEYWORD_RULES: list[tuple[str, tuple[str, ...]]] = [
    ("IT/AI/科技", (
        "软件", "硬件", "算法", "模型", "智能", "算力", "芯片", "代码", "编程", "程序",
        "网络", "数据", "云", "服务器", "数据库", "前端", "后端", "架构", "协议", "接口",
        "开源", "容器", "镜像", "终端", "系统", "内核", "驱动", "加密", "解密", "量子",
        "机器人", "传感", "半导体", "光刻", "蓝牙", "无线", "光纤", "宽带", "路由",
        "模态", "微调", "推理", "提示词", "向量", "权重", "编译", "虚拟机", "防火墙",
    )),
    ("财经/金融/商业", (
        "金融", "银行", "基金", "股票", "债券", "期货", "期权", "证券", "保险", "信托",
        "投资", "融资", "估值", "市值", "股价", "红利", "分红", "股息", "营收", "利润",
        "财报", "审计", "税务", "税收", "发票", "会计", "核算", "汇率", "利率", "央行",
        "信贷", "按揭", "抵押", "通胀", "通缩", "并购", "上市", "供应链", "零售",
        "电商", "营销", "创业", "风投", "股权", "结算", "清算", "资产", "负债",
    )),
    ("医学/健康", (
        "医学", "医疗", "医院", "临床", "诊断", "治疗", "手术", "麻醉", "内科", "外科",
        "儿科", "妇科", "眼科", "口腔", "肿瘤", "癌症", "病毒", "细菌", "免疫", "疫苗",
        "抗体", "核酸", "基因", "细胞", "器官", "神经", "心血管", "血压", "血糖", "胰岛",
        "贫血", "发炎", "炎症", "感染", "康复", "理疗", "药理学", "制剂", "剂量", "处方",
        "医保", "急诊", "重症", "护理", "体检", "营养", "维生素", "失眠", "焦虑", "抑郁",
    )),
    ("法律/政务", (
        "法律", "法规", "法条", "宪法", "民法", "刑法", "诉讼", "仲裁", "法院", "检察",
        "法官", "律师", "辩护", "起诉", "胜诉", "败诉", "判决", "裁定", "执行", "合同",
        "违约", "侵权", "赔偿", "专利", "商标", "版权", "合规", "监管", "条例",
        "行政", "政务", "审批", "备案", "公示", "户籍", "社保", "公积金", "海关",
        "公证", "遗嘱", "继承", "取证", "保释", "缓刑", "刑期",
    )),
    ("汽车/出行", (
        "汽车", "新能源", "电动车", "混动", "纯电", "充电桩", "续航", "电池", "底盘", "悬挂",
        "变速箱", "发动机", "涡轮", "刹车", "制动", "安全带", "气囊", "雷达", "智驾", "导航",
        "高速", "高架", "立交", "隧道", "地铁", "轻轨", "高铁", "动车", "航班", "机场",
        "航站楼", "登机", "签证", "护照", "酒店", "民宿", "自驾", "车险", "年检", "违章",
    )),
    ("饮食/日常生活", (
        "美食", "菜系", "烹饪", "火锅", "烧烤", "烘焙", "甜品", "奶茶", "咖啡", "早餐",
        "外卖", "厨房", "厨具", "冰箱", "空调", "洗衣机", "装修", "家具", "家政", "快递",
        "超市", "购物", "护肤", "防晒", "洗发", "穿搭", "鞋帽", "宠物", "猫咪",
        "养狗", "绿植", "阳台", "租房", "物业", "水电", "取暖", "消暑", "节日", "礼品",
    )),
    ("地名/地理/文旅", (
        "省", "市", "县", "区", "镇", "乡", "村", "江", "河", "湖", "海", "山", "峰",
        "岛", "湾", "海峡", "高原", "盆地", "平原", "沙漠", "景区", "古镇", "博物馆",
    )),
    ("影音/游戏/体育/文娱", (
        "电影", "剧集", "动漫", "动画", "番剧", "综艺", "音乐", "专辑", "演唱会", "歌剧",
        "游戏", "副本", "赛季", "皮肤", "段位", "电竞", "体育", "足球", "篮球", "羽毛球",
        "乒乓球", "马拉松", "游泳", "瑜伽", "健身", "摄影", "相机", "镜头", "剪辑", "直播",
    )),
    ("自然/理工/学科", (
        "物理", "化学", "生物", "数学", "几何", "微积分", "矩阵", "概率", "方程", "力学",
        "光学", "热学", "电磁", "原子", "分子", "晶体", "生态", "植物", "动物", "昆虫",
        "天文", "地质", "气象", "地理", "矿物", "海洋", "细菌", "真菌",
    )),
    ("人文/历史/文学/名人", (
        "历史", "朝代", "文物", "遗址", "诗词", "古文", "散文", "小说", "哲学", "儒家",
        "道家", "书法", "国画", "京剧", "昆曲", "非遗", "传记", "典故", "人物", "学者",
    )),
    ("成语/俗语", ("成语",)),
]


def normalize_pinyin(word: str, py_str: str) -> str:
    pys = py_str.split()
    if len(pys) != len(word):
        return py_str

    # Phrase-level mainland fixes first
    if "垃圾" in word:
        for i in range(len(word) - 1):
            if word[i] == "垃" and word[i + 1] == "圾":
                pys[i] = "la"
                pys[i + 1] = "ji"

    if "乐山" in word and word != "仁者乐山":
        for i in range(len(word) - 1):
            if word[i] == "乐" and word[i + 1] == "山" and pys[i] == "yao":
                pys[i] = "le"

    char_fixes = {
        "和": ("han", "he"),
        "酵": ("xiao", "jiao"),
        "括": ("gua", "kuo"),
        "携": ("xi", "xie"),
        "掺": ("can", "chan"),
        "暂": ("zhan", "zan"),
        "聘": ("ping", "pin"),
        "被": ("pi", "bei"),
        "熟": ("shou", "shu"),
    }
    for i, ch in enumerate(word):
        if ch in char_fixes:
            bad, good = char_fixes[ch]
            if pys[i] == bad:
                if ch == "熟" and word == "熟了":
                    continue
                pys[i] = good

    return " ".join(pys)


def is_clean_lexical(word: str) -> bool:
    n = len(word)
    if n < 2 or n > 7:
        return False
    if not all("\u4e00" <= c <= "\u9fff" for c in word):
        return False
    for sub in BAD_SUBSTRINGS:
        if sub in word:
            return False
    for p in PRONS:
        if p in word:
            return False

    if word[0] in "我你他她它" and not word.startswith("自我") and word not in ALLOWED_PRONOUN_TWO_OR_MORE:
        return False
    if n >= 3:
        if any(c in word for c in "我你他她它"):
            if not (word.startswith(tuple(ALLOWED_PRONOUN_TWO_OR_MORE)) or word.endswith(("自我", "忘我", "无我", "敌我", "利他", "排他", "其他", "其它"))):
                return False
        if word.endswith("不好") or word.endswith("出来") or word.endswith("下来") or word.endswith("上去"):
            return False

    if n >= 3:
        if word[0] in BAD_START_1_MULTI and not any(word.startswith(p) for p in ALLOWED_START_MULTI):
            return False
        for bp in BAD_PREFIXES_MULTI:
            if word.startswith(bp) and word != bp:
                return False
        for sub in BAD_INTERNAL_SUBSTRINGS:
            if sub in word:
                return False
        if word[-1] in BAD_END_1_MULTI and not any(word.endswith(s) for s in ALLOWED_END_SUFFIXES):
            return False
        if word.startswith("等") and not any(word.startswith(p) for p in ALLOWED_START_MULTI):
            return False
    else:  # n == 2
        if word not in ALLOWED_TWO_WORDS:
            if word[0] in BAD_START_1_TWO or word[1] in BAD_END_1_TWO:
                return False
        if word.startswith("等") and word not in ALLOWED_TWO_WORDS:
            return False

    # Reject obvious verb/adj+de fragments or dangling two-char stubs
    if re.search(r"^[一二三四五六七八九十两几每各该某那这][个种些位段条句篇次岁天月年]$", word):
        return False

    return True


def load_frost_words() -> set[str]:
    words: set[str] = set()
    if not FROST_DICTS_DIR.exists():
        return words
    for p in sorted(FROST_DICTS_DIR.glob("*.dict.yaml")):
        in_body = False
        for line in p.read_text(encoding="utf-8").splitlines():
            s = line.strip()
            if not in_body:
                if s == "...":
                    in_body = True
                continue
            if not s or s.startswith("#"):
                continue
            w = s.split("\t", 1)[0].strip()
            if w:
                words.add(w)
    return words


def load_domain_taggers() -> dict[str, set[str]]:
    sets: dict[str, set[str]] = defaultdict(set)
    thuocl_map = {
        "THUOCL_IT.txt": "IT/AI/科技",
        "THUOCL_caijing.txt": "财经/金融/商业",
        "THUOCL_law.txt": "法律/政务",
        "THUOCL_medical.txt": "医学/健康",
        "THUOCL_car.txt": "汽车/出行",
        "THUOCL_food.txt": "饮食/日常生活",
        "THUOCL_diming.txt": "地名/地理/文旅",
        "THUOCL_chengyu.txt": "成语/俗语",
        "THUOCL_lishimingren.txt": "人文/历史/文学/名人",
        "THUOCL_poem.txt": "人文/历史/文学/名人",
        "THUOCL_animal.txt": "自然/理工/学科",
    }
    for fn, dom in thuocl_map.items():
        p = CACHE_DIR / fn
        if p.exists():
            for line in p.read_text(encoding="utf-8", errors="ignore").splitlines():
                s = line.strip()
                if s:
                    sets[dom].add(s.split("\t", 1)[0].split()[0].strip())

    wx_map = {
        "wx_diming.dict.yaml": "地名/地理/文旅",
        "wx_mingren.dict.yaml": "人文/历史/文学/名人",
        "wx_yiren.dict.yaml": "影音/游戏/体育/文娱",
    }
    for fn, dom in wx_map.items():
        p = CACHE_DIR / fn
        if p.exists():
            in_body = False
            for line in p.read_text(encoding="utf-8").splitlines():
                s = line.strip()
                if not in_body:
                    if s == "...":
                        in_body = True
                    continue
                if not s or s.startswith("#"):
                    continue
                sets[dom].add(s.split("\t", 1)[0].strip())
    return sets


def classify_domain(word: str, domain_sets: dict[str, set[str]]) -> str:
    for dom, wset in domain_sets.items():
        if word in wset:
            return dom
    for dom, kws in DOMAIN_KEYWORD_RULES:
        for kw in kws:
            if kw in word:
                if dom == "地名/地理/文旅" and len(kw) == 1 and len(word) < 3:
                    continue
                return dom
    return "现代通用高频词"


def main() -> None:
    src = SCRATCH_RAW if SCRATCH_RAW.exists() else OUT_DICT
    raw_lines = src.read_text(encoding="utf-8").splitlines()
    header: list[str] = []
    entries: list[tuple[str, str, int]] = []
    in_body = False
    for line in raw_lines:
        s = line.rstrip("\r\n")
        if not in_body:
            header.append(s)
            if s == "...":
                in_body = True
            continue
        if not s or s.startswith("#"):
            continue
        w, py, wt_str = s.split("\t")
        entries.append((w, py, int(wt_str)))

    frost_words = load_frost_words()
    domain_sets = load_domain_taggers()

    cleaned: list[tuple[str, str, int]] = []
    seen: set[str] = set()
    removed_fragment = 0
    removed_frost_overlap = 0
    py_fixed_count = 0

    for w, py, wt in entries:
        if w in frost_words:
            removed_frost_overlap += 1
            continue
        if w in seen:
            continue
        if not is_clean_lexical(w):
            removed_fragment += 1
            continue
        new_py = normalize_pinyin(w, py)
        if new_py != py:
            py_fixed_count += 1
        seen.add(w)
        capped_wt = max(6, min(5000, wt))
        cleaned.append((w, new_py, capped_wt))

    cleaned.sort(key=lambda x: x[0])

    OUT_DICT.parent.mkdir(parents=True, exist_ok=True)
    with OUT_DICT.open("w", encoding="utf-8", newline="\n") as f:
        for h in header:
            if h.startswith("# ") and "entries:" in h:
                f.write(f"# entries: {len(cleaned)} (post-cleaned mainland standard)\n")
            else:
                f.write(h + "\n")
        for w, py, wt in cleaned:
            f.write(f"{w}\t{py}\t{wt}\n")

    raw_bytes = OUT_DICT.read_bytes()
    sha256 = hashlib.sha256(raw_bytes).hexdigest()

    # Stats & domain verification
    domain_counts: Counter[str] = Counter()
    domain_samples: dict[str, list[tuple[str, str, int]]] = defaultdict(list)
    by_wt = sorted(cleaned, key=lambda x: (-x[2], x[0]))
    for w, py, wt in by_wt:
        dom = classify_domain(w, domain_sets)
        domain_counts[dom] += 1
        if len(domain_samples[dom]) < 8:
            domain_samples[dom].append((w, py, wt))

    # Residual bug spot-check
    residual_checks = {
        "和->han": sum(1 for w, py, _ in cleaned if any(c == "和" and p == "han" for c, p in zip(w, py.split()))),
        "酵->xiao": sum(1 for w, py, _ in cleaned if any(c == "酵" and p == "xiao" for c, p in zip(w, py.split()))),
        "括->gua": sum(1 for w, py, _ in cleaned if any(c == "括" and p == "gua" for c, p in zip(w, py.split()))),
        "携->xi": sum(1 for w, py, _ in cleaned if any(c == "携" and p == "xi" for c, p in zip(w, py.split()))),
        "掺->can": sum(1 for w, py, _ in cleaned if any(c == "掺" and p == "can" for c, p in zip(w, py.split()))),
        "垃圾->le se": sum(1 for w, py, _ in cleaned if "垃圾" in w and "le se" in py),
        "暂->zhan": sum(1 for w, py, _ in cleaned if any(c == "暂" and p == "zhan" for c, p in zip(w, py.split()))),
        "聘->ping": sum(1 for w, py, _ in cleaned if any(c == "聘" and p == "ping" for c, p in zip(w, py.split()))),
        "熟->shou": sum(1 for w, py, _ in cleaned if any(c == "熟" and p == "shou" for c, p in zip(w, py.split()))),
    }

    meta = {
        "total_words": len(cleaned),
        "raw_v2_words": len(entries),
        "removed_fragments": removed_fragment,
        "removed_frost_overlap": removed_frost_overlap,
        "pinyin_fixes_applied": py_fixed_count,
        "file_bytes": len(raw_bytes),
        "file_mb": round(len(raw_bytes) / (1024 * 1024), 2),
        "sha256": sha256,
        "overlap_with_rime_frost": sum(1 for w, _, _ in cleaned if w in frost_words),
        "residual_polyphone_checks": residual_checks,
        "domain_counts": dict(domain_counts.most_common()),
        "domain_top_samples": {k: v for k, v in domain_samples.items()},
        "top_50_by_weight": by_wt[:50],
    }
    OUT_META.write_text(json.dumps(meta, ensure_ascii=False, indent=2), encoding="utf-8")

    print(f"Cleaned entries: {len(cleaned)} (from {len(entries)}, removed_fragments={removed_fragment}, py_fixed={py_fixed_count})")
    print(f"File: {len(raw_bytes)} bytes ({meta['file_mb']} MB), SHA256={sha256}")
    print(f"Overlap with frost: {meta['overlap_with_rime_frost']}")
    print("Residual polyphone checks:", residual_checks)
    print("\nTop 50 by weight:")
    for i, r in enumerate(by_wt[:50], 1):
        print(f" {i:2d}. {r[0]}\t{r[1]}\t{r[2]}")

    print("\nDomain counts & top samples:")
    for dom, cnt in domain_counts.most_common():
        samples = ", ".join(w for w, _, _ in domain_samples[dom][:6])
        print(f"  {dom}: {cnt} -> {samples}")

    random.seed(123)
    print("\n20 random samples:")
    for r in random.sample(cleaned, 20):
        print(" ", r)


if __name__ == "__main__":
    main()
