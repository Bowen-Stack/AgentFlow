"""Command 对象：一切外部副作用的统一描述与幂等键派生。

 身份分层：
- operationId = executionId / nodeKey —— 稳定，与 attempt 无关，幂等键主体
- fingerprint = sha256(canonical_json(connector, tool, params)) —— 参数摘要，防同键异参
- attemptId = operationId / attempt —— 仅诊断与日志
- callId —— 降级为 attempt 级诊断标识，绝不再作为幂等键

幂等键是 (operationId, fingerprint)。崩溃恢复时 attempt 递增会改变 callId /
attemptId，但 operationId 与 fingerprint 不变，因此连接器按稳定键去重，
外部副作用只发生一次。
"""

from __future__ import annotations

import hashlib
import json
import uuid
from dataclasses import dataclass, field
from enum import StrEnum
from typing import Any

# 这些字段不进入参数摘要：诊断/追踪字段与副作用语义无关，
# 纳入会导致同一逻辑操作在重放时被误判为「异参」（traceId 每次都不同）。
_FINGERPRINT_EXCLUDED_KEYS = frozenset(
    {"traceId", "trace_id", "callId", "call_id", "attempt", "attemptId", "latencyMs"}
)


class CommandKind(StrEnum):
    LLM = "LLM"
    TOOL = "TOOL"
    RETRIEVAL = "RETRIEVAL"


class IdempotencyCapability(StrEnum):
    """工具幂等能力声明：按能力分流恢复策略。"""

    IDEMPOTENT = "IDEMPOTENT"  # 天然幂等 / 纯读，可安全重放
    KEY_BASED = "KEY_BASED"  # 支持幂等键 / 唯一约束，稳定键重放效果只发生一次
    QUERYABLE = "QUERYABLE"  # 支持结果查询，先查再决定，误判窗口可收敛
    NONE = "NONE"  # 非幂等且不可查询/补偿，UNKNOWN 硬停转人工，禁止自动重放


@dataclass
class CommandResult:
    ok: bool
    data: dict[str, Any] | None = None
    error_code: str | None = None
    transient: bool = False
    token_usage: int = 0
    latency_ms: int = 0
    extra: dict[str, Any] = field(default_factory=dict)


def make_call_id(execution_id: uuid.UUID | str, node_key: str, attempt: int) -> str:
    """attempt 级诊断标识（后不再是幂等键）。

    保留原格式仅为兼容历史事件与现有可读日志；幂等判定一律走 operation_id +
    fingerprint。任何新代码都不得用它做去重。
    """
    return f"{execution_id}/{node_key}/{attempt}"


def make_operation_id(execution_id: uuid.UUID | str, node_key: str) -> str:
    """稳定操作身份：与 attempt 无关，是幂等键的主体。"""
    return f"{execution_id}/{node_key}"


def canonical_params(params: dict[str, Any] | None) -> dict[str, Any]:
    """规范化参数：剔除纯诊断字段，供参数摘要使用（顺序无关）。"""
    if not params:
        return {}
    return {k: v for k, v in params.items() if k not in _FINGERPRINT_EXCLUDED_KEYS}


def make_fingerprint(connector: str, tool: str, params: dict[str, Any] | None) -> str:
    """参数摘要：sha256(canonical_json(connector, tool, params))。

    canonical = sort_keys + 紧凑分隔，保证同一逻辑参数在任何一次重放里
    摘要一致；diagnostic 字段被排除，避免 traceId 变化造成假异参。
    """
    raw = json.dumps(
        {"connector": connector, "tool": tool, "params": canonical_params(params or {})},
        ensure_ascii=False,
        sort_keys=True,
        separators=(",", ":"),
        default=str,
    )
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


def make_attempt_id(operation_id: str, attempt: int) -> str:
    """attempt 级标识：仅诊断与日志，不参与幂等。"""
    return f"{operation_id}/{attempt}"


def idempotency_key(execution_id: uuid.UUID | str, node_key: str, fingerprint: str) -> str:
    """稳定幂等键 = (operationId, fingerprint)，与 attempt 无关。"""
    return f"{make_operation_id(execution_id, node_key)}#{fingerprint}"


def digest_of(obj: Any) -> str:
    raw = json.dumps(obj, ensure_ascii=False, sort_keys=True, default=str)
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()
