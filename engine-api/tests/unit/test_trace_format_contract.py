"""trace 格式跨语言对账：Python 发的 traceparent 必须能被 Java 解析回去。

两边各写一份正则最容易漂移：Java 只认 32 位小写 hex 且非全零，Python 侧一旦放宽
（或先发全零、大写），下游会按「无父上下文」另起一条 trace——表面透传、实际断链。
所以这里直接读 Java 源码里的 Pattern，拿它当裁判。
"""

from __future__ import annotations

import pathlib
import re

from app.observability.trace import extract_trace_id, new_traceparent

AGENTFLOW = pathlib.Path(__file__).resolve().parents[3]
JAVA_TRACE = (
    AGENTFLOW
    / "common"
    / "src"
    / "main"
    / "java"
    / "com"
    / "agentflow"
    / "common"
    / "trace"
    / "TraceIdContext.java"
)
JAVA_MATCHER = (
    AGENTFLOW
    / "common"
    / "src"
    / "main"
    / "java"
    / "com"
    / "agentflow"
    / "common"
    / "web"
    / "TraceIdFilter.java"
)
TRACE = "0123456789abcdef0123456789abcdef"


def _java_regex(name: str) -> re.Pattern[str]:
    """从 Java 源码里取出 Pattern.compile("...") 的字面量并编译成 Python 正则。"""
    text = JAVA_TRACE.read_text(encoding="utf-8")
    pattern = re.search(rf'{name}\s*=\s*Pattern\.compile\(\s*"([^"]+)"\s*\)', text)
    assert pattern is not None, f"Java 侧找不到 {name} 的定义"
    return re.compile(pattern.group(1))


def test_java_side_keeps_the_w3c_field_names() -> None:
    text = JAVA_TRACE.read_text(encoding="utf-8")
    assert 'HEADER_TRACEPARENT = "traceparent"' in text
    assert 'HEADER_X_TRACE_ID = "X-Trace-Id"' in text
    assert 'MDC_KEY = "traceId"' in text


def test_python_traceparent_is_accepted_by_the_java_pattern() -> None:
    java_traceparent = _java_regex("TRACEPARENT")
    for trace_id in (TRACE, "f" * 32, "0" * 31 + "1"):
        tp = new_traceparent(trace_id)
        match = java_traceparent.match(tp)
        assert match is not None, f"Java 会丢弃这个 traceparent：{tp}"
        assert match.group(1) == trace_id


def test_python_traceparent_for_illegal_input_is_still_accepted_by_java() -> None:
    """非法入参兜底值必须也是 Java 认得的形态，否则断链发生在兜底之后。"""
    java_traceparent = _java_regex("TRACEPARENT")
    java_trace = _java_regex("TRACE_ID")
    for bogus in ("", "trace-1", "0" * 32, "ABC" * 10 + "AB"):
        tp = new_traceparent(bogus)
        match = java_traceparent.match(tp)
        assert match is not None, tp
        assert java_trace.match(match.group(1)) is not None
        assert match.group(1) != "0" * 32


def test_java_generated_traceparent_is_parsed_back_by_python() -> None:
    """Java 的出站格式（00-<trace>-<span>-01）必须能被 Python 侧还原成同一 trace。"""
    java_traceparent = _java_regex("TRACEPARENT")
    java_span = "0011223344556677"
    header = f"00-{TRACE}-{java_span}-01"
    assert java_traceparent.match(header) is not None

    assert extract_trace_id({"traceparent": header}) == TRACE
    # 同时带上 X-Trace-Id 且两者不一致时，以 traceparent 为准（与 Java resolve 同序）
    assert extract_trace_id({"traceparent": header, "x-trace-id": "f" * 32}) == TRACE


def test_java_filter_reads_the_same_headers_python_emits() -> None:
    """出站头名与 Java 入站过滤器读的头名必须逐字一致（HTTP 头大小写不敏感，别靠猜）。"""
    text = JAVA_MATCHER.read_text(encoding="utf-8")
    assert "TraceIdContext.HEADER_TRACEPARENT" in text or '"traceparent"' in text
    assert "TraceIdContext.HEADER_X_TRACE_ID" in text or '"X-Trace-Id"' in text
