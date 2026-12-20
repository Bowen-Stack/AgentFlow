"""错误分类单一事实源：哪些码可重试、哪些必须硬停。

引擎的重试与降级只读 ``EngineError.transient``，但「某个码属于哪一类」原先散落在
各节点 ``raise`` 的那一行——同一个 ``LLM-UPSTREAM-001`` 在 llm 节点既被当瞬时
（上游 5xx、可重试）又被当永久（空响应、重试也没用），于是同一条事件在审计里
说不清该不该重放。这里把分类收成一张表，并由
``tests/unit/test_error_taxonomy.py`` 对源码逐点对账，改错分类会直接红。

约定：
- ``TRANSIENT_CODES``：环境/上游抖动导致、原样重试可能成功的码。
- ``PERMANENT_CODES``：参数、授权、配置或响应非法导致、重试必然同样失败的码。
- 两个集合互斥；新增码必须先归类再抛。
- 非错误码语义的字符串（如 ``CONN-INFLIGHT`` 这类状态标记）不入表。
"""

from __future__ import annotations

from typing import Literal

ErrorClass = Literal["transient", "permanent", "unknown"]

TRANSIENT_CODES: frozenset[str] = frozenset(
    {
        # 引擎自身
        "NODE-TIMEOUT",
        # 模型调用
        "LLM-TIMEOUT-001",
        "LLM-RATE_LIMIT-001",
        "LLM-UPSTREAM-001",
        "LLM-TRANSIENT",
        # 向量化 / 检索 / 重排
        "EMBED-TIMEOUT-001",
        "EMBED-UPSTREAM-001",
        "RETRIEVAL-TIMEOUT-001",
        "RETRIEVAL-UPSTREAM-001",
        "RERANK-TIMEOUT-001",
        "RERANK-UPSTREAM-001",
        # 子工作流等待上游消费/发布
        "SUBWF-UNAVAILABLE-001",
        # 连接器与工具出口
        "CONN-TIMEOUT",
        "CONN-HTTP-5XX",
        "CONN-UPSTREAM-001",
        "MCP-UNKNOWN",
        "TOOL-FLAKY",
    }
)

PERMANENT_CODES: frozenset[str] = frozenset(
    {
        # 配置与授权：重试不会让凭据/授权变好
        "CONN-FORBIDDEN-001",
        "CONN-NOT_FOUND-001",
        "CONN-CREDENTIAL-001",
        "CONN-CREDENTIAL-002",
        "CONN-CREDENTIAL-EXPIRED",
        "CONN-CONFIG-001",
        "CONN-SANDBOX-001",
        "LLM-CONNECTION-001",
        "LLM-PROVIDER-001",
        "LLM-NOT_CONFIGURED-001",
        "LLM-AUTH-001",
        "LLM-CREDENTIAL-001",
        "RETRIEVAL-NOT_CONFIGURED-001",
        "RETRIEVAL-VECTOR-NOT_CONFIGURED-001",
        "RERANK-NOT_CONFIGURED-001",
        "RERANK-AUTH-001",
        # 请求/响应非法
        "LLM-REQUEST-001",
        "LLM-RESPONSE-001",
        "LLM-SCHEMA-001",
        "EMBED-REQUEST-001",
        "EMBED-RESPONSE-001",
        "EMBED-AUTH-001",
        "RETRIEVAL-RESPONSE-001",
        "RETRIEVAL-NOT_FOUND-001",
        "RETRIEVAL-INDEX-CAP-001",
        "RERANK-REQUEST-001",
        "RERANK-RESPONSE-001",
        "NODE-INTERNAL-001",
        "EXEC-INPUT-001",
        "EXEC-MAX_STEPS_EXCEEDED",
        "EXEC-BUDGET_EXHAUSTED",
        "EXEC-LOOP_LIMIT_EXCEEDED",
        "EXPR-EVAL-001",
        "PII-BLOCKED-001",
        "LOOP-ITEMS-001",
        "PARALLEL-ALL-FAILED",
        "PARALLEL-BRANCH-FAILED",
        "AGENT-TOOL_LIMIT-001",
        "SUBGRAPH-DEPTH-001",
        "SUBGRAPH-GATE-001",
        "SUBGRAPH-RUNTIME-001",
        "SUBWF-NORESOLVER-001",
        "SUBWF-NOT-FOUND-001",
        "SUBWF-RESOLVE-001",
        "SUBWF-RECURSION-001",
        "SIDE-EFFECT-NEEDS-RECONCILIATION",
        "SIDE-EFFECT-CONFLICT-001",
        "WF-STATE-001",
        "EVT-CONCURRENCY-001",
        "EVT-TERMINAL-001",
        "EXEC-CANCELLED",
        "EXEC-DEADLINE_EXCEEDED",
        "EXEC-DISPATCH_REJECTED-001",
        "EXEC-GATE_BUSY-001",
    }
)


def classify(code: str) -> ErrorClass:
    """把错误码归到瞬时/永久；未登记的码返回 ``unknown``（按永久对待）。"""
    if code in TRANSIENT_CODES:
        return "transient"
    if code in PERMANENT_CODES:
        return "permanent"
    return "unknown"


def is_retryable(code: str) -> bool:
    """只有显式登记为瞬时的码才允许重试；未知码按 fail-closed 不重试。"""
    return code in TRANSIENT_CODES


__all__ = [
    "PERMANENT_CODES",
    "TRANSIENT_CODES",
    "ErrorClass",
    "classify",
    "is_retryable",
]
