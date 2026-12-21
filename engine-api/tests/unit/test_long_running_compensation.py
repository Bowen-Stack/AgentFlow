"""-4 长运行业务流：模型决策 → 工具副作用 → 人工审批 → 崩溃恢复 → 结果对账 → 补偿。

边界声明：
- 引擎定位是确定性 DAG 工作流引擎，不是自主 Agent 循环；"模型决策"由确定性 provider
  替身驱动，被测的是事件溯源 / 租约单活 / 副作用幂等 / 条件补偿 / 投影一致性，
  不宣称验证了真实模型质量或 connector-service 的出网行为。
- 补偿与对账用现有 tool + condition + human_gate 原语编排，不新增 DSL 节点类型
  （方案停手信号：不为本阶段新增节点类型与页面）。
- 外部支付系统用带 Redis 去重缓存的连接器替身，外部执行次数按缓存写入前计数。
"""

from __future__ import annotations

import asyncio
import copy
import json
import uuid
from dataclasses import dataclass, field
from typing import Any

import pytest

from app.commands.base import CommandResult
from app.dsl.validate import validate_dsl
from app.engine.replay import rebuild_state_hydrated
from app.engine.requests import ExecuteRequest
from app.events.types import EXECUTION_STATUS_OF_EVENT, EventType
from app.nodes.tool import ConnectorRegistry, ToolExecutor
from tests.unit.conftest import make_execute_request, make_stack
from tests.unit.test_scheduler import wait_terminal


class _KillNine(BaseException):
    """模拟 kill -9：不被 except Exception 吞掉，也不掀翻 pytest 事件循环。"""


class _DecisionProvider:
    """确定性模型替身：JSON 模式返回决策/金额，不是真实模型能力。"""

    name = "openai-compatible"

    def __init__(self, decision: str = "CHARGE", amount: int = 120) -> None:
        self.decision = decision
        self.amount = amount
        self.calls = 0

    async def complete(
        self,
        *,
        model: str,
        prompt: str,
        system: str | None = None,
        temperature: float = 0.7,
        max_tokens: int = 1024,
        output_mode: str = "text",
        output_schema: dict[str, Any] | None = None,
        seed: str,
        trace_id: str,
        call_id: str = "",
        space_id: str = "",
    ) -> CommandResult:
        self.calls += 1
        parsed = {"decision": self.decision, "amount": self.amount, "reason": "规则命中"}
        text = json.dumps(parsed, ensure_ascii=False) if output_mode == "json" else prompt[:80]
        return CommandResult(
            ok=True,
            data={"text": text, "parsed": parsed if output_mode == "json" else None},
            token_usage=37,
            latency_ms=1,
            extra={"usage": {"prompt": 20, "completion": 17, "total": 37}},
        )


class _PayConnector:
    """支付连接器替身：稳定 callId 去重 + 外部执行计数 + 可注入 kill -9。

    crash_after[op]=n 表示第 n 次"真实外部执行成功、响应尚未交付引擎"时硬杀进程，
    与崩溃点 4 同语义；重放命中 Redis 缓存时不再计外部执行、不再触发崩溃。
    """

    connector_id = "test.pay"

    def __init__(
        self,
        redis: Any,
        *,
        crash_after: dict[str, int] | None = None,
        recon_status: str | None = None,
    ) -> None:
        self._r = redis
        self.crash_after = dict(crash_after or {})
        self.recon_status = recon_status
        self.external_calls: list[str] = []

    async def invoke(
        self,
        *,
        call_id: str,
        operation: str,
        params: dict[str, Any],
        timeout_ms: int,
        trace_id: str,
        space_id: str = "",
        capability: str | None = None,
    ) -> CommandResult:
        cached = await self._r.get(f"af:pay:result:{call_id}")
        if cached is not None:
            return CommandResult(
                ok=True, data={**json.loads(cached), "_replayed": True}, latency_ms=1
            )
        data = await self._external(operation, params)
        await self._r.set(f"af:pay:result:{call_id}", json.dumps(data, ensure_ascii=False))
        await self._r.incr(f"af:pay:count:{operation}")
        self.external_calls.append(operation)
        left = self.crash_after.get(operation, 0)
        if left > 0:
            self.crash_after[operation] = left - 1
            raise _KillNine(f"kill -9 after external {operation}")
        return CommandResult(ok=True, data=data, latency_ms=1)

    async def _external(self, operation: str, params: dict[str, Any]) -> dict[str, Any]:
        order_id = str(params["orderId"])
        ledger = f"af:pay:ledger:{order_id}"
        if operation == "charge":
            txn = f"TXN-{order_id}"
            await self._r.hset(
                ledger,
                mapping={
                    "status": "CHARGED",
                    "txn": txn,
                    "amount": str(params.get("amount", "0")),
                },
            )
            return {"orderId": order_id, "txn": txn, "status": "CHARGED"}
        if operation == "settle":
            await self._r.hset(ledger, "status", "SETTLED")
            return {"orderId": order_id, "settleTxn": f"SETTLE-{order_id}", "status": "SETTLED"}
        if operation == "query":
            raw = await self._r.hgetall(ledger)
            status = str(raw.get("status", "UNKNOWN"))
            # recon_status 模拟「对账源与内部账本不一致」（如只读副本滞后）
            return {"orderId": order_id, "status": self.recon_status or status}
        if operation == "refund":
            await self._r.hset(ledger, "status", "REFUNDED")
            return {"orderId": order_id, "refundTxn": f"REFUND-{order_id}", "status": "REFUNDED"}
        raise RuntimeError(f"unexpected operation: {operation}")


def _long_flow_dsl() -> dict[str, Any]:
    """一条长业务流：一个 DSL，无补偿专用节点；未命中分支自动 SKIPPED。"""
    return {
        "dslVersion": "1.0",
        "variables": {"orderId": {"type": "string", "required": True}},
        "defaults": {
            "timeoutMs": 5000,
            "maxParallelism": 2,
            "retry": {"maxAttempts": 2, "backoffMs": 100, "backoffMultiplier": 2},
        },
        "nodes": [
            {"key": "start", "type": "start", "config": {}},
            {
                "key": "decide",
                "type": "llm",
                "config": {
                    "model": "mock-large",
                    "promptTemplate": "订单 {{ vars.orderId }}：判断是否扣款并给出金额。",
                    "maxTokens": 96,
                    "outputMode": "json",
                    "outputSchema": {"type": "object"},
                },
            },
            {
                "key": "charge",
                "type": "tool",
                "config": {
                    "connectorId": "test.pay",
                    "operation": "charge",
                    "paramsMapping": {
                        "orderId": "{{ vars.orderId }}",
                        "amount": "{{ nodes.decide.output.parsed.amount }}",
                    },
                    "idempotency": "KEY_BASED",
                },
            },
            {
                "key": "gate",
                "type": "human_gate",
                "config": {
                    "approvers": {"type": "ROLE", "role": "ADMIN"},
                    "promptTemplate": "订单 {{ vars.orderId }} 已扣款，是否批准履约？",
                    "timeoutMs": 60_000,
                    "onTimeout": {"action": "REJECT"},
                },
            },
            {
                "key": "settle",
                "type": "tool",
                "config": {
                    "connectorId": "test.pay",
                    "operation": "settle",
                    "paramsMapping": {
                        "orderId": "{{ vars.orderId }}",
                        "txn": "{{ nodes.charge.output.result.txn }}",
                    },
                    "idempotency": "KEY_BASED",
                },
            },
            {
                "key": "recon",
                "type": "tool",
                "config": {
                    "connectorId": "test.pay",
                    "operation": "query",
                    "paramsMapping": {"orderId": "{{ vars.orderId }}"},
                    "idempotency": "QUERYABLE",
                },
            },
            {
                "key": "check",
                "type": "condition",
                "config": {
                    "cases": [
                        {"name": "ok", "when": 'nodes.recon.output.result.status == "SETTLED"'}
                    ],
                    "elseBranch": "mismatch",
                },
            },
            {
                "key": "refund",
                "type": "tool",
                "config": {
                    "connectorId": "test.pay",
                    "operation": "refund",
                    "paramsMapping": {
                        "orderId": "{{ vars.orderId }}",
                        "txn": "{{ nodes.charge.output.result.txn }}",
                    },
                    "idempotency": "KEY_BASED",
                },
            },
            {
                "key": "end_ok",
                "type": "end",
                "config": {
                    "resultMapping": {
                        "outcome": "COMPLETED",
                        "orderId": "{{ vars.orderId }}",
                        "settleTxn": "{{ nodes.settle.output.result.settleTxn }}",
                    }
                },
            },
            {
                "key": "end_comp",
                "type": "end",
                "config": {
                    "resultMapping": {
                        "outcome": "COMPENSATED",
                        "orderId": "{{ vars.orderId }}",
                        "refundTxn": "{{ nodes.refund.output.result.refundTxn }}",
                    }
                },
            },
        ],
        "edges": [
            {"from": "start", "to": "decide"},
            {"from": "decide", "to": "charge"},
            {"from": "charge", "to": "gate"},
            {"from": "gate", "to": "settle", "branch": "approved"},
            {"from": "gate", "to": "refund", "branch": "rejected"},
            {"from": "settle", "to": "recon"},
            {"from": "recon", "to": "check"},
            {"from": "check", "to": "end_ok", "branch": "ok"},
            {"from": "check", "to": "refund", "branch": "mismatch"},
            {"from": "refund", "to": "end_comp"},
        ],
    }


_NODE_PROJECTION: dict[EventType, tuple[str, int]] = {
    EventType.NODE_SCHEDULED: ("SCHEDULED", 0),
    EventType.NODE_STARTED: ("RUNNING", 0),
    EventType.NODE_COMPLETED: ("SUCCEEDED", 0),
    EventType.NODE_FAILED: ("FAILED", 0),
    EventType.NODE_SKIPPED: ("SKIPPED", 0),
    EventType.NODE_SUSPENDED: ("SUSPENDED", 0),
}


@dataclass
class _Projection:
    """按 ProjectorWriter 的映射规则折叠事件（SQL 端细节由 Java 单测覆盖）。

    - 终态保护：终态不被迟到的 ExecutionStarted/GateResolved 回写；
    - 节点行按 (executionId, nodeKey, attempt) upsert；
    - 成本按事件 seq 去重累加；游标 = 本批最大 seq，同事务提交。
    """

    executions: dict[str, str] = field(default_factory=dict)
    nodes: dict[tuple[str, str, int], str] = field(default_factory=dict)
    tokens: dict[str, int] = field(default_factory=dict)
    gates: dict[tuple[str, str], str] = field(default_factory=dict)
    seen: set[int] = field(default_factory=set)
    cursor: int = 0

    @property
    def snapshot(self) -> dict[str, Any]:
        return {
            "executions": dict(sorted(self.executions.items())),
            "nodes": dict(sorted(self.nodes.items())),
            "tokens": dict(sorted(self.tokens.items())),
            "gates": dict(sorted(self.gates.items())),
            "cursor": self.cursor,
        }

    def apply(self, events: list[Any]) -> None:
        for ev in events:
            self._one(ev)
            self.cursor = max(self.cursor, ev.seq)

    def _one(self, ev: Any) -> None:
        et = ev.event_type
        eid = str(ev.execution_id)
        node_key = ev.node_key or ""
        payload = ev.payload if isinstance(ev.payload, dict) else {}
        terminal = self.executions.get(eid) in {"SUCCEEDED", "FAILED", "CANCELLED", "TIMED_OUT"}
        if et == EventType.EXECUTION_CREATED:
            return  # Java ProjectorWriter 也不投影 ExecutionCreated
        if et in EXECUTION_STATUS_OF_EVENT:
            self.executions[eid] = str(EXECUTION_STATUS_OF_EVENT[et])
        elif et == EventType.GATE_SUSPENDED:
            self.executions[eid] = "SUSPENDED"
            self.gates[(eid, node_key)] = "PENDING"
        elif et == EventType.GATE_RESOLVED:
            decision = str(payload.get("decision", ""))
            self.gates[(eid, node_key)] = (
                "APPROVED"
                if decision == "APPROVED"
                else "TIMEOUT"
                if decision == "TIMEOUT"
                else "REJECTED"
            )
            if not terminal:
                self.executions[eid] = "RUNNING"
        elif node_key and et in _NODE_PROJECTION:
            status, attempt = _NODE_PROJECTION[et]
            self.nodes[(eid, node_key, int(payload.get("attempt", attempt) or attempt))] = status
        if et == EventType.NODE_COMPLETED and ev.seq not in self.seen:
            self.seen.add(ev.seq)
            self.tokens[eid] = self.tokens.get(eid, 0) + int(payload.get("tokenUsed", 0) or 0)


def _request(dsl: dict[str, Any] | None = None, **overrides: Any) -> ExecuteRequest:
    return ExecuteRequest.model_validate(
        make_execute_request(
            dsl or _long_flow_dsl(),
            authorizedConnectorIds=["test.pay"],
            initialVariables={"orderId": "ORD-2026-001"},
            **overrides,
        )
    )


def _executor(connector: _PayConnector) -> ToolExecutor:
    return ToolExecutor(ConnectorRegistry(lambda _cid: connector))


def _stack(settings: Any, redis: Any, store: Any, connector: _PayConnector, provider: Any = None):
    return make_stack(
        settings,
        redis,
        store,
        llm_providers={"openai-compatible": provider or _DecisionProvider()},
        tool_executor=_executor(connector),
    )


async def _wait_gate(store: Any, eid: uuid.UUID, timeout_s: float = 10.0) -> list[Any]:
    for _ in range(int(timeout_s / 0.02)):
        events = await store.read_all(eid)
        if any(e.event_type == EventType.GATE_SUSPENDED for e in events):
            return events
        await asyncio.sleep(0.02)
    raise AssertionError("human gate did not suspend in time")


def _final_result(events: list[Any]) -> dict[str, Any]:
    done = [e for e in events if e.event_type == EventType.EXECUTION_COMPLETED]
    assert done, [str(e.event_type) for e in events]
    return done[-1].payload["result"]


async def _assert_projection(store: Any, eid: uuid.UUID) -> _Projection:
    """事件流 → 重建状态 → 投影：三者必须收敛到同一份事实。"""
    events = await store.read_all(eid)
    state = await rebuild_state_hydrated(eid, events, store)
    proj = _Projection()
    proj.apply(events)
    assert state.status == "SUCCEEDED"
    assert state.version == len(events)
    assert proj.executions[str(eid)] == state.status
    assert proj.tokens[str(eid)] == state.token_used
    assert proj.tokens[str(eid)] == next(
        e.payload["tokenUsed"] for e in events if e.event_type == EventType.EXECUTION_COMPLETED
    )
    assert proj.cursor == events[-1].seq
    assert proj.gates[(str(eid), "gate")] in ("APPROVED", "REJECTED")
    latest: dict[str, str] = {}
    for (_eid, key, _attempt), status in proj.nodes.items():
        latest[key] = status
    assert latest == {k: n.status for k, n in state.nodes.items() if n.status != "PENDING"}
    return proj


async def test_long_flow_decision_charge_approval_reconciliation(settings, fake_redis, mem_store):
    """批准路径：决策 → 扣款 → 审批 → 履约 → 对账一致 → 完成（不触发补偿）。"""
    dsl = _long_flow_dsl()
    assert validate_dsl(dsl, settings).ok
    connector = _PayConnector(fake_redis)
    provider = _DecisionProvider()
    dispatcher, _, _ = _stack(settings, fake_redis, mem_store, connector, provider)
    req = _request(dsl)

    assert (await dispatcher.submit(req))["status"] == "PENDING"
    pre_gate = await _wait_gate(mem_store, req.execution_id)
    suspended = next(e for e in pre_gate if e.event_type == EventType.GATE_SUSPENDED)
    assert "ORD-2026-001" in suspended.payload["prompt"]
    assert connector.external_calls == ["charge"]

    resolved = await dispatcher.resolve_gate(
        req.execution_id, "gate", "APPROVED", "u-admin", "同意履约"
    )
    assert resolved["branch"] == "approved"
    assert await wait_terminal(mem_store, req.execution_id) == "SUCCEEDED"

    events = await mem_store.read_all(req.execution_id)
    assert _final_result(events)["outcome"] == "COMPLETED"
    assert _final_result(events)["settleTxn"] == "SETTLE-ORD-2026-001"
    assert connector.external_calls == ["charge", "settle", "query"]
    assert {e.node_key for e in events if e.event_type == EventType.NODE_SKIPPED} == {
        "refund",
        "end_comp",
    }
    assert provider.calls == 1
    proj = await _assert_projection(mem_store, req.execution_id)
    assert proj.gates[(str(req.execution_id), "gate")] == "APPROVED"


async def test_crash_after_charge_recovers_without_second_charge(settings, fake_redis, mem_store):
    """扣款外部已发生、引擎完成事件未落库 → 恢复按稳定键复用结果，扣款只发生一次。"""
    connector = _PayConnector(fake_redis, crash_after={"charge": 1})
    provider = _DecisionProvider()
    dispatcher, _, _ = _stack(settings, fake_redis, mem_store, connector, provider)
    req = _request()
    await dispatcher.submit(req)
    task = dispatcher._tasks[req.execution_id]
    with pytest.raises(_KillNine):
        await task

    events = await mem_store.read_all(req.execution_id)
    assert not any(
        e.event_type
        in {
            EventType.EXECUTION_COMPLETED,
            EventType.EXECUTION_FAILED,
        }
        for e in events
    )
    assert connector.external_calls == ["charge"]
    assert await fake_redis.get("af:pay:count:charge") == "1"

    # 新 worker 读到同 spec/事件流，恢复扫描重新 submit 同一 executionId；
    # 新连接器实例无本地状态，只有 Redis 去重缓存是共享的。
    fresh = _PayConnector(fake_redis)
    recovered, _, _ = _stack(settings, fake_redis, mem_store, fresh, provider)
    result = await recovered.submit(req)
    assert result["resumed"] is True
    await _wait_gate(mem_store, req.execution_id)
    await recovered.resolve_gate(req.execution_id, "gate", "APPROVED", "u-admin", None)
    assert await wait_terminal(mem_store, req.execution_id) == "SUCCEEDED"

    events = await mem_store.read_all(req.execution_id)
    assert _final_result(events)["outcome"] == "COMPLETED"
    assert "charge" not in fresh.external_calls, "恢复调用必须命中扣款的去重缓存"
    assert await fake_redis.get("af:pay:count:charge") == "1", "外部扣款不得发生第二次"
    assert provider.calls == 1, "已完成的决策节点不得重跑"
    charge_attempts = [
        e.payload["attempt"]
        for e in events
        if e.node_key == "charge" and e.event_type == EventType.NODE_STARTED
    ]
    assert charge_attempts == [1, 2]
    state_events = await rebuild_state_hydrated(req.execution_id, events, mem_store)
    assert state_events.completed_outputs()["charge"]["result"]["_replayed"] is True
    await _assert_projection(mem_store, req.execution_id)


async def test_rejected_gate_compensates_once(settings, fake_redis, mem_store):
    """拒绝分支：已扣款必须退款补偿一次；批准分支的节点全部 SKIPPED。"""
    connector = _PayConnector(fake_redis)
    dispatcher, _, _ = _stack(settings, fake_redis, mem_store, connector)
    req = _request()
    await dispatcher.submit(req)
    await _wait_gate(mem_store, req.execution_id)
    decision = await dispatcher.resolve_gate(
        req.execution_id, "gate", "REJECTED", "u-admin", "不批准"
    )
    assert decision["branch"] == "rejected"
    assert await wait_terminal(mem_store, req.execution_id) == "SUCCEEDED"

    events = await mem_store.read_all(req.execution_id)
    assert _final_result(events) == {
        "outcome": "COMPENSATED",
        "orderId": "ORD-2026-001",
        "refundTxn": "REFUND-ORD-2026-001",
    }
    assert connector.external_calls == ["charge", "refund"]
    assert await fake_redis.get("af:pay:count:settle") is None
    assert {"settle", "recon", "check", "end_ok"} <= {
        e.node_key for e in events if e.event_type == EventType.NODE_SKIPPED
    }
    await _assert_projection(mem_store, req.execution_id)


async def test_reconciliation_mismatch_triggers_compensation(settings, fake_redis, mem_store):
    """对账不一致：即使履约已成功，也以对账结果为准走补偿分支。"""
    connector = _PayConnector(fake_redis, recon_status="MISMATCH")
    dispatcher, _, _ = _stack(settings, fake_redis, mem_store, connector)
    req = _request()
    await dispatcher.submit(req)
    await _wait_gate(mem_store, req.execution_id)
    await dispatcher.resolve_gate(req.execution_id, "gate", "APPROVED", "u-admin", None)
    assert await wait_terminal(mem_store, req.execution_id) == "SUCCEEDED"

    events = await mem_store.read_all(req.execution_id)
    assert _final_result(events)["outcome"] == "COMPENSATED"
    assert connector.external_calls == ["charge", "settle", "query", "refund"]
    state = await rebuild_state_hydrated(req.execution_id, events, mem_store)
    assert state.completed_outputs()["check"]["branch"] == "mismatch"
    assert state.completed_outputs()["recon"]["result"]["status"] == "MISMATCH"
    assert await fake_redis.hget("af:pay:ledger:ORD-2026-001", "status") == "REFUNDED"
    assert {e.node_key for e in events if e.event_type == EventType.NODE_SKIPPED} == {"end_ok"}
    await _assert_projection(mem_store, req.execution_id)


async def test_compensation_crash_replays_once_without_second_refund(
    settings, fake_redis, mem_store
):
    """补偿自身崩溃：外部已退款、引擎未落完成事件 → 恢复后退款也只能发生一次。"""
    connector = _PayConnector(fake_redis, crash_after={"refund": 1})
    dispatcher, _, _ = _stack(settings, fake_redis, mem_store, connector)
    req = _request()
    await dispatcher.submit(req)
    await _wait_gate(mem_store, req.execution_id)
    await dispatcher.resolve_gate(req.execution_id, "gate", "REJECTED", "u-admin", None)
    task = dispatcher._tasks[req.execution_id]
    with pytest.raises(_KillNine):
        await task

    events = await mem_store.read_all(req.execution_id)
    assert connector.external_calls == ["charge", "refund"]
    assert await fake_redis.get("af:pay:count:refund") == "1"
    assert not any(e.event_type == EventType.EXECUTION_COMPLETED for e in events)

    fresh = _PayConnector(fake_redis)
    recovered, _, _ = _stack(settings, fake_redis, mem_store, fresh)
    assert (await recovered.submit(req))["resumed"] is True
    assert await wait_terminal(mem_store, req.execution_id) == "SUCCEEDED"

    events = await mem_store.read_all(req.execution_id)
    assert _final_result(events)["outcome"] == "COMPENSATED"
    assert fresh.external_calls == []
    assert await fake_redis.get("af:pay:count:refund") == "1"
    completed_refunds = [
        e
        for e in events
        if e.node_key == "refund" and e.event_type == EventType.SIDE_EFFECT_COMPLETED
    ]
    assert len(completed_refunds) == 1
    assert (
        len(
            [
                e
                for e in events
                if e.node_key == "refund" and e.event_type == EventType.SIDE_EFFECT_INTENDED
            ]
        )
        == 2
    )
    await _assert_projection(mem_store, req.execution_id)


async def test_concurrent_recovery_and_gate_resolution_have_single_winner(
    settings, fake_redis, mem_store
):
    """两个 worker 同时 submit / 同时裁决：租约保证单活，副作用与 GateResolved 不重复。"""
    a, _, _ = _stack(settings, fake_redis, mem_store, _PayConnector(fake_redis))
    b, _, _ = _stack(settings, fake_redis, mem_store, _PayConnector(fake_redis))
    req = _request()

    submitted = await asyncio.gather(a.submit(req), b.submit(req))
    assert sum(r["status"] == "PENDING" for r in submitted) == 1, submitted
    assert any("note" in r or r["status"] == "RUNNING" for r in submitted)
    await _wait_gate(mem_store, req.execution_id)

    decisions = await asyncio.gather(
        a.resolve_gate(req.execution_id, "gate", "APPROVED", "u-a", None),
        b.resolve_gate(req.execution_id, "gate", "APPROVED", "u-b", None),
    )
    assert sum(r.get("status") == "RESOLVED" for r in decisions) == 1, decisions
    assert await wait_terminal(mem_store, req.execution_id, timeout_s=15) == "SUCCEEDED"

    events = await mem_store.read_all(req.execution_id)
    assert len([e for e in events if e.event_type == EventType.EXECUTION_CREATED]) == 1
    assert len([e for e in events if e.event_type == EventType.GATE_RESOLVED]) == 1
    assert await fake_redis.get("af:pay:count:charge") == "1"
    assert await fake_redis.get("af:pay:count:settle") == "1"
    assert _final_result(events)["outcome"] == "COMPLETED"
    await _assert_projection(mem_store, req.execution_id)


async def test_projection_replay_from_cursor_is_idempotent(settings, fake_redis, mem_store):
    """投影从游标续读 + 批次重投：结果等于一次性投影，成本不重复累加。"""
    dispatcher, _, _ = _stack(settings, fake_redis, mem_store, _PayConnector(fake_redis))
    req = _request()
    await dispatcher.submit(req)
    await _wait_gate(mem_store, req.execution_id)
    await dispatcher.resolve_gate(req.execution_id, "gate", "REJECTED", "u-admin", None)
    assert await wait_terminal(mem_store, req.execution_id) == "SUCCEEDED"

    events = await mem_store.read_all(req.execution_id)
    baseline = await _assert_projection(mem_store, req.execution_id)

    # 整批至少一次重投：upsert + seq 去重应吸收重复
    duplicate = _Projection()
    duplicate.apply(events)
    duplicate.apply(events)
    assert duplicate.snapshot == baseline.snapshot

    # 投影到一半崩溃：Java writeBatch 同事务回滚，游标不动；从游标续读整批。
    # tailEvents(afterSeq) 只会返回 seq > cursor 的事件，不会把已投影的旧事件倒着重放。
    cut = len(events) // 2
    committed = _Projection()
    committed.apply(events[:cut])
    rolled_back = copy.deepcopy(committed)
    rolled_back.apply(events[cut : cut + 3])  # 事务未提交，丢弃
    assert rolled_back.snapshot != baseline.snapshot, "半批提交会留下不一致投影"
    resumed = copy.deepcopy(committed)
    resumed.apply([e for e in events if e.seq > committed.cursor])
    assert resumed.snapshot == baseline.snapshot
    assert committed.cursor == events[cut - 1].seq
    assert resumed.cursor == events[-1].seq
