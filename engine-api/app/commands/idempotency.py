"""副作用幂等账本：从事件流折叠出的持久化状态机。

事件流（PostgreSQL）是真相，MySQL 投影与 Redis 缓存都只是派生。账本按稳定键
(operationId, fingerprint) 记录一次外部副作用的生命周期：

    (无记录) ──INTENDED──> INTENDED ──IN_PROGRESS──> IN_PROGRESS
                              │ │
                              │ COMPLETED(resultRef)
                              └── UNKNOWN（超时 / 断连 / 进程崩）

恢复决策：
- COMPLETED + 有结果：直接返回缓存结果，绝不重放外部调用。
- UNKNOWN：禁止盲目自动重放。按工具能力分流——
  · IDEMPOTENT / KEY_BASED：可用稳定键安全重放（效果只发生一次）。
  · QUERYABLE：应先查询再决定（由 connector-service 的 resultQuery 承担）。
  · NONE：硬停，标记 NEEDS_RECONCILIATION 转人工对账。
- 同键异参（同 operationId 但不同 fingerprint）：拒绝并告警，防止复用错误结果。
"""

from __future__ import annotations

import uuid
from dataclasses import dataclass
from typing import Any

from ..events.types import Event, EventType
from .base import IdempotencyCapability


class SideEffectConflict(Exception):
    """同键异参：同一操作身份出现不同参数摘要，禁止复用结果。"""

    def __init__(self, operation_id: str, expected: str, actual: str) -> None:
        super().__init__(
            f"idempotency conflict on {operation_id}: fingerprint {expected} != {actual}"
        )
        self.operation_id = operation_id
        self.expected = expected
        self.actual = actual


@dataclass
class SideEffectRecord:
    status: str  # INTENDED | IN_PROGRESS | COMPLETED | UNKNOWN
    fingerprint: str
    result_ref: dict[str, Any] | None = None
    result: dict[str, Any] | None = None
    last_attempt: int = 0
    needs_reconciliation: bool = False


class IdempotencyLedger:
    """按稳定键折叠事件流得到的幂等状态视图（只读，不产生副作用）。"""

    def __init__(self) -> None:
        self._records: dict[str, SideEffectRecord] = {}
        # operationId -> fingerprint：检测同键异参
        self._operation_fingerprints: dict[str, str] = {}

    @classmethod
    def from_events(cls, execution_id: uuid.UUID | str, events: list[Event]) -> IdempotencyLedger:
        ledger = cls()
        for event in events:
            if event.execution_id != execution_id:
                continue
            ledger.apply(event)
        return ledger

    def apply(self, event: Event) -> None:
        payload = event.payload if isinstance(event.payload, dict) else {}
        et = event.event_type
        if et == EventType.SIDE_EFFECT_INTENDED:
            op = str(payload.get("operationId", ""))
            fp = str(payload.get("fingerprint", ""))
            if not op or not fp:
                return
            known = self._operation_fingerprints.setdefault(op, fp)
            if known != fp:
                # 同键异参：记录冲突但以首次为准，绝不覆盖已存在的结果。
                existing = self._records.get(idempotency_key_from_op(op, fp))
                if existing is not None:
                    existing.needs_reconciliation = True
                return
            key = idempotency_key_from_op(op, fp)
            self._records.setdefault(
                key,
                SideEffectRecord(
                    status="INTENDED",
                    fingerprint=fp,
                    last_attempt=int(payload.get("attempt", 0) or 0),
                ),
            )
        elif et == EventType.SIDE_EFFECT_IN_PROGRESS:
            key = self._key_from_payload(payload)
            if key is None:
                return
            rec = self._records.get(key)
            if rec is not None and rec.status == "INTENDED":
                rec.status = "IN_PROGRESS"
                rec.last_attempt = int(payload.get("attempt", rec.last_attempt) or rec.last_attempt)
        elif et == EventType.SIDE_EFFECT_COMPLETED:
            key = self._key_from_payload(payload)
            if key is None:
                return
            rec = self._records.get(key)
            if rec is not None:
                rec.status = "COMPLETED"
                rec.result_ref = payload.get("resultRef", rec.result_ref)
                # REUSED 只是「再次确认已有结果」，通常不重复携带大结果体。
                # 不能用 None 覆盖首次 COMPLETED 的缓存，否则下一次恢复反而无结果可复用。
                if payload.get("result") is not None:
                    rec.result = payload.get("result")
                rec.needs_reconciliation = False
        elif et == EventType.SIDE_EFFECT_UNKNOWN:
            key = self._key_from_payload(payload)
            if key is None:
                return
            rec = self._records.get(key)
            if rec is not None and rec.status != "COMPLETED":
                rec.status = "UNKNOWN"

    @staticmethod
    def _key_from_payload(payload: dict[str, Any]) -> str | None:
        op = payload.get("operationId")
        fp = payload.get("fingerprint")
        if not op or not fp:
            return None
        return idempotency_key_from_op(str(op), str(fp))

    def lookup(self, key: str) -> SideEffectRecord | None:
        return self._records.get(key)

    def has_completed_result(self, key: str) -> bool:
        rec = self._records.get(key)
        return rec is not None and rec.status == "COMPLETED" and rec.result is not None

    def check_no_conflict(self, operation_id: str, fingerprint: str) -> None:
        """同键异参校验：调用外部副作用前必须执行。"""
        known = self._operation_fingerprints.get(operation_id)
        if known is not None and known != fingerprint:
            raise SideEffectConflict(operation_id, known, fingerprint)


def idempotency_key_from_op(operation_id: str, fingerprint: str) -> str:
    """与 idempotency_key() 同构，但输入已是 operationId（避免二次拼接执行 id）。"""
    return f"{operation_id}#{fingerprint}"


def recovery_decision(record: SideEffectRecord | None, capability: IdempotencyCapability) -> str:
    """恢复决策：返回 SAFE_REPLAY / REUSE_RESULT / QUERY_FIRST / HALT。

    纯函数，便于故障注入测试直接断言语义，不依赖事件库或连接器。
    """
    if record is None:
        # 意图尚未落库 → 外部调用一定还没发出，可安全进入 attempt。
        return "SAFE_REPLAY"
    if record.status == "COMPLETED" and record.result is not None:
        return "REUSE_RESULT"
    if record.status == "UNKNOWN" or record.needs_reconciliation:
        if capability in (IdempotencyCapability.IDEMPOTENT, IdempotencyCapability.KEY_BASED):
            return "SAFE_REPLAY"
        if capability is IdempotencyCapability.QUERYABLE:
            return "QUERY_FIRST"
        # NONE：结果未知且无法对账，硬停转人工。
        return "HALT"
    # INTENDED / IN_PROGRESS：意图已落库但无终态，外部调用可能已发生。
    if capability in (IdempotencyCapability.IDEMPOTENT, IdempotencyCapability.KEY_BASED):
        return "SAFE_REPLAY"
    if capability is IdempotencyCapability.QUERYABLE:
        return "QUERY_FIRST"
    return "HALT"


__all__ = [
    "IdempotencyLedger",
    "SideEffectConflict",
    "SideEffectRecord",
    "recovery_decision",
]
