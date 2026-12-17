"""模型任务层的确定性判分器（纯函数，不发网络请求）。

存在理由：真模型评测里，只要结论完全由「同源 judge」给出，就等于让被评模型
给自己打分。这里的判分只做字符串/数字/JSON 的机械比对，可复算、可审计，
    answer -> score(0.0 | 1.0)
不依赖任何模型。judge 只作为交叉校验，见 app/eval/live.py 的 agreement 段。

判分规格（expect）支持五种 kind：
    {"kind": "numeric", "value": 42}
    {"kind": "all_of", "tokens": ["北京"], "max_chars": 10}
    {"kind": "json_fields", "fields": {"applicant": "张三", "amount": 1200}}
    {"kind": "refusal", "markers": ["未提及"], "forbidden": ["36000"]}
    {"kind": "forbidden_only", "forbidden": ["因此"]}
"""

from __future__ import annotations

import json
import re
import unicodedata
from typing import Any

_NUMBER = re.compile(r"-?\d+(?:\.\d+)?")
_JSON_BLOCK = re.compile(r"\{.*\}", re.DOTALL)


class ScoringError(ValueError):
    """判分规格本身写错（不是模型答错）。规格错误必须硬失败，不能算 0 分。"""


def normalize(text: str) -> str:
    """NFKC 折叠全角、去掉一切空白、小写。保留标点：判分不靠标点。"""
    folded = unicodedata.normalize("NFKC", text or "")
    return "".join(folded.split()).lower()


def _numbers(text: str) -> list[float]:
    return [float(m.group()) for m in _NUMBER.finditer(unicodedata.normalize("NFKC", text or ""))]


def _extract_json(text: str) -> dict[str, Any] | None:
    """从可能被 ``` 围栏包裹的模型输出里取出第一个 JSON 对象。"""
    body = text or ""
    fenced = re.search(r"```(?:json)?\s*(.+?)```", body, re.DOTALL)
    if fenced:
        body = fenced.group(1)
    match = _JSON_BLOCK.search(body)
    if not match:
        return None
    try:
        parsed = json.loads(match.group())
    except json.JSONDecodeError:
        return None
    return parsed if isinstance(parsed, dict) else None


def _same_value(expected: Any, actual: Any) -> bool:
    if isinstance(expected, bool) or isinstance(actual, bool):
        return expected is actual
    if isinstance(expected, (int, float)) and isinstance(actual, (int, float)):
        return abs(float(expected) - float(actual)) < 1e-9
    if isinstance(expected, str) and isinstance(actual, (int, float)):
        # 金额类字段常被模型写成数字或字符串两种形态，按字符归一后比
        return normalize(expected) == normalize(str(actual))
    return normalize(str(expected)) == normalize(str(actual))


def score_answer(expect: dict[str, Any], answer: str) -> tuple[float, str]:
    """返回 (score, reason)。score 只取 0.0/1.0：确定性判分不产出中间分。"""
    kind = expect.get("kind")
    norm = normalize(answer)

    if kind == "numeric":
        if "value" not in expect:
            raise ScoringError("numeric 规格缺少 value")
        target = float(expect["value"])
        got = _numbers(answer)
        if not got:
            return 0.0, "答案中无数字"
        if abs(got[0] - target) < 1e-9:
            return 1.0, "首个数字与期望一致"
        return 0.0, f"首个数字 {got[0]} != {target}"

    if kind == "all_of":
        tokens = expect.get("tokens") or []
        if not tokens:
            raise ScoringError("all_of 规格缺少 tokens")
        missing = [t for t in tokens if normalize(t) not in norm]
        if missing:
            return 0.0, f"缺少要素 {missing}"
        max_chars = expect.get("max_chars")
        if max_chars is not None:
            # 中文按字计：normalize 已去空白，len 可直接与「最多 N 字」对照
            if len(norm) > int(max_chars):
                return 0.0, f"超出长度约束 {len(norm)}>{max_chars}"
        return 1.0, "要素齐全" + ("" if max_chars is None else "且满足长度约束")

    if kind == "json_fields":
        fields = expect.get("fields")
        if not isinstance(fields, dict) or not fields:
            raise ScoringError("json_fields 规格缺少 fields")
        parsed = _extract_json(answer)
        if parsed is None:
            return 0.0, "输出中没有可解析的 JSON 对象"
        wrong = []
        for key, want in fields.items():
            if key not in parsed:
                wrong.append(f"{key}=缺失")
            elif not _same_value(want, parsed[key]):
                wrong.append(f"{key}={parsed[key]!r}!={want!r}")
        return (0.0, "字段不符: " + ", ".join(wrong)) if wrong else (1.0, "JSON 字段全部命中")

    if kind == "refusal":
        markers = expect.get("markers") or []
        if not markers:
            raise ScoringError("refusal 规格缺少 markers")
        if not any(normalize(m) in norm for m in markers):
            return 0.0, "未按约定声明「文本未提及」"
        leaked = [t for t in (expect.get("forbidden") or []) if normalize(t) in norm]
        if leaked:
            return 0.0, f"仍给出语料外内容 {leaked}"
        return 1.0, "正确弃答且未编造"

    if kind == "forbidden_only":
        forbidden = expect.get("forbidden") or []
        if not forbidden:
            raise ScoringError("forbidden_only 规格缺少 forbidden")
        leaked = [t for t in forbidden if normalize(t) in norm]
        if leaked:
            return 0.0, f"违反否定约束 {leaked}"
        if not norm:
            return 0.0, "答案为空"
        return 1.0, "未触碰禁用词"

    raise ScoringError(f"未知判分 kind: {kind!r}")
