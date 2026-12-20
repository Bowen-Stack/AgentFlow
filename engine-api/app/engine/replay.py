"""确定性重放：按 aggregate_version 折叠事件，重建内存状态。

重放只读事件，不重新执行任何已成功节点、不重发任何 Command。
溢出事件的 payload 只是引用，重建聚合前先从 event_overflow（按事件序号）
回填完整内容；对历史数据（只写入了 node_io 的旧事件）按 digest 精确匹配回填，
不会把同节点另一类/另一次事件的载荷串过来。
"""

from __future__ import annotations

import dataclasses
import hashlib
import json
import uuid
from typing import Any

from ..events.types import Event
from .state import ExecutionState


def _is_overflow(event: Event) -> bool:
    return isinstance(event.payload, dict) and bool(event.payload.get("_overflow"))


def _payload_digest(payload: dict[str, Any]) -> str:
    raw = json.dumps(payload, ensure_ascii=False, default=str).encode("utf-8")
    return hashlib.sha256(raw).hexdigest()


async def resolve_overflow_payloads(
    store: Any, execution_id: uuid.UUID, events: list[Event]
) -> dict[int, dict[str, Any]]:
    """回填溢出事件的完整 payload，返回 {event.seq: payload}。

    优先读 event_overflow（写入时与事件同事务、按事件序号一一对应）；
    历史数据只在 node_io(OUT) 里有完整内容时，仅当内容摘要与事件记录的 digest
    完全一致才采用，确保不会把同节点下 NodeCompleted 与 SideEffectCompleted
    的载荷互相串用。
    """
    out: dict[int, dict[str, Any]] = {}
    overflow_events = [e for e in events if _is_overflow(e)]
    if not overflow_events:
        return out
    getter = getattr(store, "get_overflow_payloads", None)
    if callable(getter):
        seqs = [e.seq for e in overflow_events]
        found = await getter(execution_id, seqs)
        if isinstance(found, dict):
            for seq, payload in found.items():
                if isinstance(payload, dict):
                    out[int(seq)] = payload
    for event in overflow_events:
        if event.seq in out or event.node_key is None:
            continue
        digest = event.payload.get("digest")
        if not isinstance(digest, str) or not digest:
            continue
        io = await store.get_node_io(execution_id, event.node_key)
        spilled = io.get("out") if isinstance(io, dict) else None
        payload = spilled.get("payload") if isinstance(spilled, dict) else None
        if isinstance(payload, dict) and _payload_digest(payload) == digest:
            out[event.seq] = payload
    return out


async def hydrate_events(store: Any, execution_id: uuid.UUID, events: list[Event]) -> list[Event]:
    """返回回填了溢出载荷的事件列表（不修改入参）。"""
    overflow = await resolve_overflow_payloads(store, execution_id, events)
    if not overflow:
        return list(events)
    hydrated: list[Event] = []
    for event in events:
        if _is_overflow(event):
            full = overflow.get(event.seq)
            if full is not None:
                hydrated.append(dataclasses.replace(event, payload=full))
                continue
        hydrated.append(event)
    return hydrated


async def rebuild_state_hydrated(
    execution_id: uuid.UUID,
    events: list[Event],
    store: Any,
    *,
    seed_fallback: str = "",
    initial_variables_fallback: dict[str, Any] | None = None,
) -> ExecutionState:
    """恢复入口：先回填溢出事件，再折叠状态（同步 rebuild_state 的 async 包装）。"""
    hydrated = await hydrate_events(store, execution_id, events)
    return rebuild_state(
        execution_id,
        hydrated,
        seed_fallback=seed_fallback,
        initial_variables_fallback=initial_variables_fallback,
    )


def rebuild_state(
    execution_id: uuid.UUID,
    events: list[Event],
    *,
    seed_fallback: str = "",
    overflow_payloads: dict[int, dict[str, Any]] | None = None,
    initial_variables_fallback: dict[str, Any] | None = None,
) -> ExecutionState:
    state = ExecutionState(
        execution_id=execution_id,
        seed=seed_fallback,
        _initial_variables_fallback=initial_variables_fallback,
    )
    for event in sorted(events, key=lambda e: e.aggregate_version):
        if overflow_payloads and _is_overflow(event):
            full = overflow_payloads.get(event.seq)
            if full is not None:
                event = dataclasses.replace(event, payload=full)
        state.apply(event)
    return state
