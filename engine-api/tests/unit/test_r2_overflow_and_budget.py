"""第二轮回归：事件溢出按序号回填、审批挂起字段保留、预算代次防旧写入。"""

from __future__ import annotations

import uuid
from datetime import UTC, datetime, timedelta

import pytest
from redis.exceptions import WatchError

from app.commands.base import (
    CommandResult,
    idempotency_key,
    make_fingerprint,
    make_operation_id,
)
from app.commands.idempotency import IdempotencyLedger
from app.engine.replay import (
    hydrate_events,
    rebuild_state_hydrated,
    resolve_overflow_payloads,
)
from app.engine.requests import ExecuteRequest
from app.events.types import EventType
from app.governance.budget import BudgetLedger
from app.nodes.tool import ConnectorRegistry, ToolExecutor

from .conftest import InMemoryEventStore, make_execute_request, make_stack
from .test_scheduler import wait_terminal


async def test_gate_suspended_overflow_keeps_structured_fields_and_full_payload():
    store = InMemoryEventStore(max_bytes=512)
    eid = uuid.uuid4()
    timeout_at = (datetime.now(UTC) + timedelta(seconds=30)).isoformat()
    payload = {
        "approversRule": {"type": "ROLE", "role": "ADMIN"},
        "prompt": "需要审批 " + "x" * 2000,
        "timeoutMs": 60_000,
        "timeoutAt": timeout_at,
        "onTimeout": "DEFAULT_BRANCH",
        "defaultBranch": "approved",
    }
    ev = await store.append(eid, EventType.GATE_SUSPENDED, payload, node_key="gate")
    assert ev.payload["_overflow"] is True
    # 事件引用本身仍保留超时裁决/审批人所需结构化字段
    assert ev.payload["timeoutAt"] == timeout_at
    assert ev.payload["onTimeout"] == "DEFAULT_BRANCH"
    assert ev.payload["defaultBranch"] == "approved"
    assert ev.payload["approversRule"] == {"type": "ROLE", "role": "ADMIN"}

    # 超时扫描读到的必须是回填后的完整 payload，而不是溢出标记
    gates = await store.suspended_gates()
    gate = next(g for g in gates if g[0] == eid)
    assert gate[2]["prompt"] == payload["prompt"]

    # 恢复折叠的事件也拿到完整载荷
    hydrated = await hydrate_events(store, eid, await store.read_all(eid))
    gate_event = next(e for e in hydrated if e.event_type == EventType.GATE_SUSPENDED)
    assert gate_event.payload["prompt"] == payload["prompt"]


async def test_side_effect_and_node_completed_overflow_do_not_mix(settings, fake_redis):
    store = InMemoryEventStore(max_bytes=512)
    eid = uuid.uuid4()
    big_result = "A" * 2000
    big_output = "B" * 2000
    op = make_operation_id(eid, "charge")
    fp = make_fingerprint("test.echo", "echo", {"order": "A-1"})
    key = idempotency_key(eid, "charge", fp)

    await store.append(
        eid,
        EventType.SIDE_EFFECT_INTENDED,
        {"operationId": op, "fingerprint": fp, "idempotencyKey": key, "status": "INTENDED"},
        node_key="charge",
    )
    se = await store.append(
        eid,
        EventType.SIDE_EFFECT_COMPLETED,
        {
            "operationId": op,
            "fingerprint": fp,
            "idempotencyKey": key,
            "status": "COMPLETED",
            "result": {"blob": big_result},
        },
        node_key="charge",
    )
    nc = await store.append(
        eid,
        EventType.NODE_COMPLETED,
        {"attempt": 1, "output": {"blob": big_output}, "tokenUsed": 5},
        node_key="charge",
    )
    assert se.payload.get("_overflow") is True and nc.payload.get("_overflow") is True

    events = await store.read_all(eid)
    overflow = await resolve_overflow_payloads(store, eid, events)
    assert overflow[se.seq]["result"]["blob"] == big_result
    assert overflow[nc.seq]["output"]["blob"] == big_output
    assert len(events) == 3 and se.seq < nc.seq

    hydrated = await hydrate_events(store, eid, events)
    ledger = IdempotencyLedger.from_events(eid, hydrated)
    assert ledger.has_completed_result(key)
    assert ledger.lookup(key).result == {"blob": big_result}
    state = await rebuild_state_hydrated(eid, events, store)
    assert state.nodes["charge"].output["blob"] == big_output


async def test_legacy_node_io_fallback_only_matches_matching_digest():
    import hashlib

    class LegacyStore:
        def __init__(self) -> None:
            self.payload = {"output": {"text": "other"}}

        async def get_node_io(self, _execution_id, _node_key):
            return {"in": None, "out": {"payload": self.payload}}

    store = LegacyStore()
    eid = uuid.uuid4()
    import json

    raw = json.dumps({"output": {"text": "full"}}, ensure_ascii=False, default=str).encode()
    from app.events.types import Event

    event = Event(
        seq=7,
        execution_id=eid,
        event_type=EventType.NODE_COMPLETED,
        node_key="n1",
        payload={
            "_overflow": True,
            "digest": hashlib.sha256(raw).hexdigest(),
            "size": len(raw),
        },
        aggregate_version=1,
        created_at=datetime.now(UTC),
    )
    # 摘要不匹配（同节点另一类事件的载荷）：绝不回填串台
    assert await resolve_overflow_payloads(store, eid, [event]) == {}
    store.payload = {"output": {"text": "full"}}
    resolved = await resolve_overflow_payloads(store, eid, [event])
    assert resolved[event.seq] == {"output": {"text": "full"}}


async def test_gate_timeout_sweep_reads_hydrated_overflow_payload(settings, fake_redis):
    """溢出后的审批挂起仍能按 onTimeout/defaultBranch 自动裁决。"""
    dsl = {
        "dslVersion": "1.0",
        "variables": {},
        "defaults": {"timeoutMs": 5000, "maxParallelism": 2},
        "nodes": [
            {"key": "start", "type": "start", "config": {}},
            {
                "key": "gate",
                "type": "human_gate",
                "config": {
                    "approvers": {"type": "ROLE", "role": "ADMIN"},
                    "promptTemplate": "审批 " + "p" * 1500,
                    "timeoutMs": 60000,
                    "onTimeout": {"action": "DEFAULT_BRANCH", "defaultBranch": "approved"},
                },
            },
            {
                "key": "ok",
                "type": "end",
                "config": {"resultMapping": {"branch": "approved"}},
            },
            {
                "key": "no",
                "type": "end",
                "config": {"resultMapping": {"branch": "rejected"}},
            },
        ],
        "edges": [
            {"from": "start", "to": "gate"},
            {"from": "gate", "to": "ok", "branch": "approved"},
            {"from": "gate", "to": "no", "branch": "rejected"},
        ],
    }
    store = InMemoryEventStore(max_bytes=512)
    eid = uuid.uuid4()
    req = ExecuteRequest.model_validate(
        make_execute_request(dsl, executionId=str(eid), initialVariables={})
    )
    await store.put_spec(eid, req.canonical_dump())
    past = (datetime.now(UTC) - timedelta(seconds=5)).isoformat()
    await store.append(eid, EventType.EXECUTION_CREATED, {"executionSeed": "s"})
    await store.append(eid, EventType.EXECUTION_STARTED, {"workerId": "w"})
    for key in ("start", "gate"):
        await store.append(eid, EventType.NODE_SCHEDULED, {"attempt": 1}, node_key=key)
        await store.append(eid, EventType.NODE_STARTED, {"attempt": 1}, node_key=key)
    await store.append(
        eid, EventType.NODE_COMPLETED, {"output": {"variables": {}}}, node_key="start"
    )
    await store.append(eid, EventType.NODE_SUSPENDED, {"reason": "HUMAN_GATE"}, node_key="gate")
    gate_payload = {
        "approversRule": {"type": "ROLE", "role": "ADMIN"},
        "prompt": "审批 " + "p" * 1500,
        "timeoutMs": 60000,
        "timeoutAt": past,
        "onTimeout": "DEFAULT_BRANCH",
        "defaultBranch": "approved",
    }
    ev = await store.append(eid, EventType.GATE_SUSPENDED, gate_payload, node_key="gate")
    assert ev.payload["_overflow"] is True

    dispatcher, _, _ = make_stack(settings, fake_redis, store)
    handled = await dispatcher.sweep_gates()
    assert handled == 1
    status = await wait_terminal(store, eid)
    assert status == "SUCCEEDED"
    events = await store.read_all(eid)
    resolved = next(e for e in events if e.event_type == EventType.GATE_RESOLVED)
    assert resolved.payload["decision"] == "TIMEOUT"
    completed = next(
        e for e in events if e.event_type == EventType.NODE_COMPLETED and e.node_key == "gate"
    )
    assert completed.payload["output"]["branch"] == "approved"


class _ForbiddenConnector:
    connector_id = "test.echo"

    def __init__(self) -> None:
        self.calls = 0

    async def invoke(self, **_: object) -> CommandResult:
        self.calls += 1
        raise AssertionError("已完成的大结果不应被视为未完成意图而重放")


async def test_recovery_reuses_overflowed_side_effect_result(settings, fake_redis):
    dsl = {
        "dslVersion": "1.0",
        "variables": {},
        "defaults": {"timeoutMs": 5000, "maxParallelism": 2},
        "nodes": [
            {"key": "start", "type": "start", "config": {}},
            {
                "key": "charge",
                "type": "tool",
                "config": {
                    "connectorId": "test.echo",
                    "operation": "echo",
                    "paramsMapping": {"order": "A-1"},
                    "idempotency": "KEY_BASED",
                },
            },
            {
                "key": "end",
                "type": "end",
                "config": {
                    "resultMapping": {"size": "{{ nodes.charge.output.result.blob | length }}"}
                },
            },
        ],
        "edges": [
            {"from": "start", "to": "charge"},
            {"from": "charge", "to": "end"},
        ],
    }
    store = InMemoryEventStore(max_bytes=512)
    eid = uuid.uuid4()
    req = ExecuteRequest.model_validate(
        make_execute_request(
            dsl,
            executionId=str(eid),
            initialVariables={},
            authorizedConnectorIds=["test.echo"],
        )
    )
    await store.put_spec(eid, req.canonical_dump())
    await store.append(eid, EventType.EXECUTION_CREATED, {"executionSeed": "s"})
    await store.append(eid, EventType.EXECUTION_STARTED, {"workerId": "old"})
    for key in ("start",):
        await store.append(eid, EventType.NODE_SCHEDULED, {"attempt": 1}, node_key=key)
        await store.append(eid, EventType.NODE_STARTED, {"attempt": 1}, node_key=key)
        await store.append(
            eid, EventType.NODE_COMPLETED, {"output": {"variables": {}}}, node_key=key
        )
    op = make_operation_id(eid, "charge")
    fp = make_fingerprint("test.echo", "echo", {"order": "A-1"})
    key = idempotency_key(eid, "charge", fp)
    await store.append(eid, EventType.NODE_SCHEDULED, {"attempt": 1}, node_key="charge")
    await store.append(eid, EventType.NODE_STARTED, {"attempt": 1}, node_key="charge")
    await store.append(
        eid,
        EventType.SIDE_EFFECT_INTENDED,
        {"operationId": op, "fingerprint": fp, "idempotencyKey": key, "attempt": 1},
        node_key="charge",
    )
    big = await store.append(
        eid,
        EventType.SIDE_EFFECT_COMPLETED,
        {
            "operationId": op,
            "fingerprint": fp,
            "idempotencyKey": key,
            "status": "COMPLETED",
            "result": {"blob": "Z" * 2000},
            "attempt": 1,
        },
        node_key="charge",
    )
    assert big.payload["_overflow"] is True

    forbidden = _ForbiddenConnector()
    tool_executor = ToolExecutor(ConnectorRegistry(lambda _cid: forbidden))
    dispatcher, _, _ = make_stack(settings, fake_redis, store, tool_executor=tool_executor)
    await dispatcher._recover_one(eid, attempts=1)
    assert await wait_terminal(store, eid) == "SUCCEEDED"
    assert forbidden.calls == 0
    end_done = next(
        e
        for e in await store.read_all(eid)
        if e.event_type == EventType.NODE_COMPLETED and e.node_key == "end"
    )
    assert end_done.payload["output"]["result"]["size"] == "2000"


# ---------------------------------------------------------------- budget fencing


async def test_stale_generation_settle_is_discarded_after_takeover(fake_redis):
    ledger = BudgetLedger(fake_redis)
    eid = uuid.uuid4()
    grant = await ledger.reserve(eid, 100, 60, generation=1)
    assert grant == 60
    # 接管：新代次重置在途并按事件流已用额度重建
    await ledger.reconcile(eid, used=20, reset_inflight=True, generation=2)
    assert await ledger.used(eid) == 20

    # 旧进程迟到的结算（代次 1 < 2）必须被丢弃，不能把新账本扣成负数/少记
    await ledger.settle(eid, grant, actual=0, generation=1)
    assert await ledger.used(eid) == 20
    assert await ledger.reserve(eid, 100, 10, generation=1) == -1

    g2 = await ledger.reserve(eid, 100, 10, generation=2)
    assert g2 == 10
    await ledger.settle(eid, g2, actual=10, generation=2)
    assert await ledger.used(eid) == 30


async def test_settle_never_drives_used_negative(fake_redis):
    ledger = BudgetLedger(fake_redis)
    eid = uuid.uuid4()
    grant = await ledger.reserve(eid, 100, 50, generation=7)
    await fake_redis.set(ledger._key(eid), 0)
    await ledger.settle(eid, grant, actual=0, generation=7)
    assert await ledger.used(eid) == 0


class _WatchFailPipeline:
    def __init__(self, inner, *, fail_op: bool = False) -> None:
        self._inner = inner
        self._fail_op = fail_op

    async def __aenter__(self):
        await self._inner.__aenter__()
        return self

    async def __aexit__(self, *args):
        return await self._inner.__aexit__(*args)

    async def watch(self, *keys):
        await self._inner.unwatch()
        raise WatchError("simulated optimistic conflict")

    def __getattr__(self, name):
        if self._fail_op and name in {"incrby", "decrby", "set"}:

            def _boom(*_args, **_kwargs):
                raise RuntimeError("redis write failed")

            return _boom
        return getattr(self._inner, name)


class _WatchFailRedis:
    def __init__(self, inner, *, fail_op: bool = False) -> None:
        self._inner = inner
        self._fail_op = fail_op

    def pipeline(self):
        return _WatchFailPipeline(self._inner.pipeline(), fail_op=self._fail_op)

    async def get(self, key):
        return await self._inner.get(key)

    async def set(self, key, value, **kwargs):
        return await self._inner.set(key, value, **kwargs)


async def test_settle_watch_exhaustion_falls_back_and_keeps_charge(fake_redis):
    ledger = BudgetLedger(fake_redis)
    eid = uuid.uuid4()
    await ledger.reserve(eid, 100, 50, generation=1)
    ledger._r = _WatchFailRedis(fake_redis)  # type: ignore[assignment]
    await ledger.settle(eid, 50, actual=20, generation=1)
    assert await fake_redis.get(ledger._key(eid)) == "20"
    assert int(await fake_redis.get(ledger._inflight_key(eid)) or 0) == 0


async def test_settle_fallback_failure_raises_instead_of_silently_dropping(fake_redis):
    ledger = BudgetLedger(fake_redis)
    eid = uuid.uuid4()
    await ledger.reserve(eid, 100, 50, generation=1)
    ledger._r = _WatchFailRedis(fake_redis, fail_op=True)  # type: ignore[assignment]
    with pytest.raises(RuntimeError, match="redis write failed"):
        await ledger.settle(eid, 50, actual=20, generation=1)


async def test_reserve_watch_exhaustion_falls_back_with_generation(fake_redis):
    ledger = BudgetLedger(fake_redis)
    eid = uuid.uuid4()
    ledger._r = _WatchFailRedis(fake_redis)  # type: ignore[assignment]
    grant = await ledger.reserve(eid, 100, 40, generation=3)
    assert grant == 40
    assert await ledger.used(eid) == 40
    assert await fake_redis.get(ledger._epoch_key(eid)) == "3"
    # 过期代次在兜底路径同样被拒绝；预算耗尽返回 -1
    assert await ledger.reserve(eid, 100, 10, generation=2) == -1
    assert await ledger.reserve(eid, 40, 10, generation=3) == -1


async def test_reserve_fallback_failure_returns_minus_one(fake_redis):
    ledger = BudgetLedger(fake_redis)
    eid = uuid.uuid4()
    ledger._r = _WatchFailRedis(fake_redis, fail_op=True)  # type: ignore[assignment]
    assert await ledger.reserve(eid, 100, 10, generation=1) == -1


async def test_settle_fallback_discards_stale_generation_and_clamps_negative(fake_redis):
    ledger = BudgetLedger(fake_redis)
    eid = uuid.uuid4()
    await ledger.reserve(eid, 100, 50, generation=1)
    await fake_redis.set(ledger._epoch_key(eid), 5)
    ledger._r = _WatchFailRedis(fake_redis)  # type: ignore[assignment]
    await ledger.settle(eid, 50, actual=0, generation=1)
    assert await fake_redis.get(ledger._key(eid)) == "50"

    eid2 = uuid.uuid4()
    ledger2 = BudgetLedger(fake_redis)
    await ledger2.reserve(eid2, 100, 50, generation=1)
    await fake_redis.set(ledger2._key(eid2), 0)
    ledger2._r = _WatchFailRedis(fake_redis)  # type: ignore[assignment]
    await ledger2.settle(eid2, 50, actual=0, generation=1)
    assert await fake_redis.get(ledger2._key(eid2)) == "0"


async def test_reconcile_generation_branches_and_watch_exhaustion(fake_redis):
    ledger = BudgetLedger(fake_redis)
    eid = uuid.uuid4()
    # 空账本 + 代次：写入事件流额度并落代次
    assert await ledger.reconcile(eid, used=7, generation=3) == 0
    assert await ledger.used(eid) == 7
    assert await fake_redis.get(ledger._epoch_key(eid)) == "3"
    # 旧代次对账被丢弃
    assert await ledger.reconcile(eid, used=99, generation=2) == 0
    assert await ledger.used(eid) == 7
    # reset 且 used=0 时删除已有键
    assert await ledger.reconcile(eid, used=0, reset_inflight=True) == 7
    assert await fake_redis.get(ledger._key(eid)) is None
    # Watch 冲突重试耗尽显式抛错，不静默
    ledger._r = _WatchFailRedis(fake_redis)  # type: ignore[assignment]
    with pytest.raises(RuntimeError, match="exhausted retries"):
        await ledger.reconcile(eid, used=1)


def test_redact_helpers_handle_empty_and_malformed_inputs():
    from app.governance.redact import (
        redact_text,
        safe_exc_info_summary,
        safe_exception_summary,
    )

    assert redact_text("x" * 500, limit=10) == "x" * 10
    assert safe_exception_summary(RuntimeError("")) == "RuntimeError"
    assert safe_exc_info_summary(()) == ""
    assert safe_exc_info_summary((RuntimeError, None, None)) == ""


def test_prompt_template_context_handles_non_mapping_shapes():
    from app.governance.untrusted import prompt_template_context

    ctx = prompt_template_context({"vars": "raw", "nodes": {"a": "raw-node"}, "extra": 1})
    assert ctx["vars"] == "raw"
    assert ctx["nodes"]["a"].startswith('<untrusted source="node:a">')
    assert ctx["extra"] == 1


async def test_budget_charge_adds_unreserved_usage_and_discards_stale_generation(fake_redis):
    ledger = BudgetLedger(fake_redis)
    eid = uuid.uuid4()
    await ledger.charge(eid, 15, generation=2)
    assert await ledger.used(eid) == 15
    assert await fake_redis.get(ledger._epoch_key(eid)) == "2"
    # 旧代次写入丢弃；0/负数不产生账本
    await ledger.charge(eid, 99, generation=1)
    await ledger.charge(eid, 0, generation=2)
    assert await ledger.used(eid) == 15
    ttl = await fake_redis.ttl(ledger._key(eid))
    assert 0 < ttl <= 7 * 24 * 3600


async def test_budget_charge_watch_fallback_and_failure(fake_redis):
    ledger = BudgetLedger(fake_redis)
    eid = uuid.uuid4()
    ledger._r = _WatchFailRedis(fake_redis)  # type: ignore[assignment]
    await ledger.charge(eid, 12, generation=1)
    assert await fake_redis.get(ledger._key(eid)) == "12"
    # 兜底路径同样校验代次
    await fake_redis.set(ledger._epoch_key(eid), 5)
    await ledger.charge(eid, 99, generation=1)
    assert await fake_redis.get(ledger._key(eid)) == "12"

    eid2 = uuid.uuid4()
    ledger2 = BudgetLedger(fake_redis)
    ledger2._r = _WatchFailRedis(fake_redis, fail_op=True)  # type: ignore[assignment]
    with pytest.raises(RuntimeError, match="redis write failed"):
        await ledger2.charge(eid2, 5, generation=1)


async def test_charge_budget_quietly_counts_or_logs_failure():
    from app.nodes.base import charge_budget_quietly

    captured: list[tuple] = []

    class _Budget:
        async def charge(self, execution_id, tokens, *, generation=None):
            captured.append((execution_id, tokens, generation))

    eid = uuid.uuid4()
    await charge_budget_quietly(_Budget(), eid, 15, generation=3)
    assert captured == [(eid, 15, 3)]
    await charge_budget_quietly(_Budget(), eid, 0, generation=3)  # 0 不调用
    await charge_budget_quietly(None, eid, 15)  # 无 budget 跳过
    await charge_budget_quietly(object(), eid, 15)  # 无 charge 方法跳过

    class _BrokenBudget:
        async def charge(self, *_args, **_kwargs):
            raise RuntimeError("redis down")

    await charge_budget_quietly(_BrokenBudget(), eid, 5, node_key="n")  # 记 ERROR 不抛出
