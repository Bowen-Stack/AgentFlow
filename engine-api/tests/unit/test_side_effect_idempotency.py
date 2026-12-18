"""副作用治理回归：身份分层 / 意图先行 / 幂等状态机 / 5 个崩溃点。

核心不变量：崩溃恢复时 attempt 递增会改变 callId，但 operationId 与 fingerprint
稳定；外部副作用按稳定键只发生一次，UNKNOWN 不盲目重放。

崩溃点测试在 ToolExecutor 层直接注入可控连接器 + 真实事件库：
dispatcher 的执行器实际挂在 `_scheduler._runner._executors`（不是 dispatcher 上），
且 kill -9 用自定义 BaseException 模拟，避免 KeyboardInterrupt 掀翻 pytest 的事件循环。
"""

from __future__ import annotations

import datetime
import uuid
from typing import Any

import pytest

from app.commands.base import (
    CommandResult,
    IdempotencyCapability,
    idempotency_key,
    make_attempt_id,
    make_fingerprint,
    make_operation_id,
)
from app.commands.idempotency import (
    IdempotencyLedger,
    SideEffectConflict,
    recovery_decision,
)
from app.dsl.models import ToolConfig, ToolNode
from app.errors import NeedsReconciliationError, TransientNodeError
from app.events.log import EventLog
from app.events.types import Event, EventType
from app.nodes.base import NodeContext, Policy
from app.nodes.tool import ConnectorRegistry, ToolExecutor
from tests.support.mocks import FakeToolConnector
from tests.unit.conftest import InMemoryEventStore, NullPublisher

# ---- ① 身份分层：operationId 稳定，attemptId/callId 随 attempt 变化 ----


def test_operation_identity_stable_across_attempts() -> None:
    eid = uuid.uuid4()
    op = make_operation_id(eid, "charge")
    fp = make_fingerprint("pay-connector", "charge", {"order": "A-1", "amount": 100})
    key = idempotency_key(eid, "charge", fp)

    for attempt in (1, 2, 3):
        assert make_operation_id(eid, "charge") == op
        assert make_fingerprint("pay-connector", "charge", {"amount": 100, "order": "A-1"}) == fp
        assert idempotency_key(eid, "charge", fp) == key  # 幂等键跨 attempt 不变
        assert make_attempt_id(op, attempt) == f"{op}/{attempt}"  # 诊断标识随 attempt 变


def test_fingerprint_excludes_diagnostic_fields() -> None:
    """traceId/attempt 等诊断字段不进摘要，避免同操作被误判异参。"""
    base = {"order": "A-1"}
    fp1 = make_fingerprint("c", "charge", base)
    fp2 = make_fingerprint("c", "charge", {**base, "traceId": "t1", "attempt": 9})
    assert fp1 == fp2


# ---- ③ 幂等状态机 + 恢复决策 ----


def _side_effect_event(et: EventType, payload: dict[str, Any], eid: uuid.UUID) -> Event:
    return Event(
        seq=1,
        execution_id=eid,
        event_type=et,
        node_key="charge",
        payload=payload,
        aggregate_version=1,
        created_at=datetime.datetime.now(datetime.UTC),
    )


def test_ledger_state_machine_and_unknown_is_not_replayed_for_none_capability() -> None:
    eid = uuid.uuid4()
    op = make_operation_id(eid, "charge")
    fp = make_fingerprint("pay", "charge", {"order": "A"})
    key = idempotency_key(eid, "charge", fp)
    meta = {"operationId": op, "fingerprint": fp, "idempotencyKey": key}

    ledger = IdempotencyLedger.from_events(
        eid,
        [
            _side_effect_event(EventType.SIDE_EFFECT_INTENDED, {**meta, "attempt": 1}, eid),
            _side_effect_event(EventType.SIDE_EFFECT_UNKNOWN, {**meta, "reason": "timeout"}, eid),
        ],
    )
    rec = ledger.lookup(key)
    assert rec is not None and rec.status == "UNKNOWN"
    # NONE 能力 + UNKNOWN → 硬停转人工，绝不自动重放
    assert recovery_decision(rec, IdempotencyCapability.NONE) == "HALT"
    # KEY_BASED / IDEMPOTENT 可用稳定键安全重放
    assert recovery_decision(rec, IdempotencyCapability.KEY_BASED) == "SAFE_REPLAY"
    assert recovery_decision(rec, IdempotencyCapability.IDEMPOTENT) == "SAFE_REPLAY"
    assert recovery_decision(rec, IdempotencyCapability.QUERYABLE) == "QUERY_FIRST"


def test_ledger_completed_result_is_reused_not_replayed() -> None:
    eid = uuid.uuid4()
    op = make_operation_id(eid, "charge")
    fp = make_fingerprint("pay", "charge", {"order": "B"})
    key = idempotency_key(eid, "charge", fp)
    meta = {"operationId": op, "fingerprint": fp, "idempotencyKey": key}

    ledger = IdempotencyLedger.from_events(
        eid,
        [
            _side_effect_event(EventType.SIDE_EFFECT_INTENDED, {**meta, "attempt": 1}, eid),
            _side_effect_event(
                EventType.SIDE_EFFECT_COMPLETED,
                {**meta, "result": {"txn": "T-1"}, "status": "COMPLETED"},
                eid,
            ),
        ],
    )
    assert ledger.has_completed_result(key)
    assert recovery_decision(ledger.lookup(key), IdempotencyCapability.NONE) == "REUSE_RESULT"


def test_reused_completion_does_not_erase_cached_result() -> None:
    eid = uuid.uuid4()
    op = make_operation_id(eid, "charge")
    fp = make_fingerprint("pay", "charge", {"order": "B"})
    key = idempotency_key(eid, "charge", fp)
    meta = {"operationId": op, "fingerprint": fp, "idempotencyKey": key}
    ledger = IdempotencyLedger.from_events(
        eid,
        [
            _side_effect_event(EventType.SIDE_EFFECT_INTENDED, meta, eid),
            _side_effect_event(
                EventType.SIDE_EFFECT_COMPLETED,
                {**meta, "result": {"txn": "T-1"}, "status": "COMPLETED"},
                eid,
            ),
            _side_effect_event(
                EventType.SIDE_EFFECT_COMPLETED, {**meta, "status": "REUSED"}, eid
            ),
        ],
    )
    assert ledger.lookup(key).result == {"txn": "T-1"}


def test_same_operation_id_different_params_is_rejected() -> None:
    eid = uuid.uuid4()
    op = make_operation_id(eid, "charge")
    fp1 = make_fingerprint("pay", "charge", {"order": "A"})
    fp2 = make_fingerprint("pay", "charge", {"order": "B"})
    key = idempotency_key(eid, "charge", fp1)

    ledger = IdempotencyLedger.from_events(
        eid,
        [
            _side_effect_event(
                EventType.SIDE_EFFECT_INTENDED, {"operationId": op, "fingerprint": fp1}, eid
            )
        ],
    )
    ledger.check_no_conflict(op, fp1)  # 同参通过
    with pytest.raises(SideEffectConflict):
        ledger.check_no_conflict(op, fp2)  # 同键异参拒绝
    assert key.startswith(op)


# ---- 5 个崩溃点：真实事件库 + 可控连接器，断言外部执行次数与恢复语义 ----


class _KillNine(BaseException):
    """模拟 kill -9 硬杀进程：继承 BaseException，不被 except Exception 吞掉。

    不用 KeyboardInterrupt：asyncio 会把它从 run_forever 抛出来掀翻整个测试循环。
    """


class _ForbiddenConnector:
    """恢复后本不该被调用的连接器：一旦被调用就记数并断言失败。"""

    connector_id = "test.echo"

    def __init__(self) -> None:
        self.calls = 0

    async def invoke(self, **_: Any) -> CommandResult:
        self.calls += 1
        raise AssertionError("外部副作用被禁止重放，但连接器被调用了")


class _CountingConnector(FakeToolConnector):
    """在精确时点模拟崩溃；counter 记录「真实外部执行」次数（缓存命中不计数）。"""

    def __init__(
        self,
        redis,
        counter: list[str],
        *,
        crash_before_call: bool = False,
        crash_after_call: bool = False,
        transient_after_work: bool = False,
        skip_cache_write: bool = False,
    ) -> None:
        super().__init__(redis, "test.echo")
        self.counter = counter
        self.crash_before_call = crash_before_call
        self.crash_after_call = crash_after_call
        self.transient_after_work = transient_after_work
        self.skip_cache_write = skip_cache_write
        self._current_call_id = ""

    def _execute(self, operation: str, params: dict[str, Any]) -> dict[str, Any]:
        # 每个真实执行（非缓存命中）都记一次，用稳定键标识
        self.counter.append(self._current_call_id)
        return super()._execute(operation, params)

    async def invoke(self, **kwargs: Any) -> CommandResult:
        self._current_call_id = kwargs["call_id"]
        if self.crash_before_call:
            raise _KillNine("simulated kill -9 before side effect")
        if self.transient_after_work:
            self._execute(kwargs["operation"], kwargs["params"])  # 外部已执行
            raise TransientNodeError("TOOL-TIMEOUT", "response not returned")
        if self.skip_cache_write:
            # 外部成功，但连接器幂等缓存写入前进程消失
            return CommandResult(
                ok=True,
                data=self._execute(kwargs["operation"], kwargs["params"]),
                latency_ms=1,
            )
        result = await super().invoke(**kwargs)  # 真执行 + 写缓存
        if self.crash_after_call:
            # 外部已执行、响应已回，但引擎完成事件还没落库
            raise _KillNine("simulated kill -9 after side effect, before completion event")
        return result


def _tool_node(*, idempotency: str = "NONE", params: dict[str, str] | None = None) -> ToolNode:
    return ToolNode(
        key="charge",
        type="tool",
        config=ToolConfig(
            connector_id="test.echo",
            operation="echo",
            params_mapping=params or {"order": "A-1"},
            idempotency=idempotency,  # type: ignore[arg-type]
        ),
    )


def _executor_and_ctx(
    store: InMemoryEventStore,
    eid: uuid.UUID,
    connector: Any,
    *,
    attempt: int = 1,
    ledger: IdempotencyLedger | None = None,
    resumed: bool = False,
) -> tuple[ToolExecutor, NodeContext]:
    """把 ToolExecutor 接到真实事件库：emit 直接 append，可事后折叠账本。"""
    event_log = EventLog(store, NullPublisher())

    async def emit(event_type: Any, payload: dict[str, Any], *, node_key: str | None = None):
        return await event_log.append(eid, str(event_type), payload, node_key=node_key or "charge")

    executor = ToolExecutor(ConnectorRegistry(lambda _cid: connector))
    ctx = NodeContext(
        execution_id=eid,
        node_key="charge",
        attempt=attempt,
        seed="seed",
        trace_id="trace",
        variables={},
        variables_spec={},
        outputs={},
        node_statuses={},
        policy=Policy(),
        budget=None,
        emit=emit,
        authorized_connector_ids=frozenset({"test.echo"}),
        idempotency_ledger=ledger,
        resumed=resumed,
    )
    return executor, ctx


def _charge_key(eid: uuid.UUID, params: dict[str, str] | None = None) -> tuple[str, str]:
    fp = make_fingerprint("test.echo", "echo", params or {"order": "A-1"})
    return fp, idempotency_key(eid, "charge", fp)


async def _event_types(store: InMemoryEventStore, eid: uuid.UUID) -> list[EventType]:
    return [e.event_type for e in await store.read_all(eid)]


@pytest.mark.asyncio
async def test_crash_point_1_before_external_call_no_side_effect(fake_redis) -> None:
    """崩溃点1：外部调用发出前崩溃 → INTENDED 已落库，外部执行次数 0。"""
    counter: list[str] = []
    eid = uuid.uuid4()
    store = InMemoryEventStore()
    connector = _CountingConnector(fake_redis, counter, crash_before_call=True)
    executor, ctx = _executor_and_ctx(store, eid, connector)

    with pytest.raises(_KillNine):
        await executor.execute(_tool_node(), ctx)

    types = await _event_types(store, eid)
    assert types.count(EventType.SIDE_EFFECT_INTENDED) == 1, "调用前必须先落意图事件"
    assert EventType.SIDE_EFFECT_COMPLETED not in types
    assert counter == [], "外部调用发出前崩溃，不得有外部副作用"


@pytest.mark.asyncio
async def test_crash_point_2_unknown_not_replayed_when_capability_none(fake_redis) -> None:
    """崩溃点2：外部已执行、响应未返回 → UNKNOWN，NONE 能力硬停且不自动重放。"""
    counter: list[str] = []
    eid = uuid.uuid4()
    store = InMemoryEventStore()
    connector = _CountingConnector(fake_redis, counter, transient_after_work=True)
    executor, ctx = _executor_and_ctx(store, eid, connector)

    with pytest.raises(TransientNodeError):
        await executor.execute(_tool_node(), ctx)

    events = await store.read_all(eid)
    assert EventType.SIDE_EFFECT_UNKNOWN in [e.event_type for e in events]
    ledger = IdempotencyLedger.from_events(eid, events)
    _fp, key = _charge_key(eid)
    rec = ledger.lookup(key)
    assert rec is not None and rec.status == "UNKNOWN"
    assert recovery_decision(rec, IdempotencyCapability.NONE) == "HALT"

    # 恢复尝试：账本存在 → NONE 能力直接 hard-stop，绝不再次调连接器
    forbidden = _ForbiddenConnector()
    executor2, ctx2 = _executor_and_ctx(
        store, eid, forbidden, attempt=2, ledger=ledger, resumed=True
    )
    with pytest.raises(NeedsReconciliationError):
        await executor2.execute(_tool_node(), ctx2)
    assert forbidden.calls == 0
    assert len(counter) == 1, "外部只执行一次，且 UNKNOWN 未被自动重放"


@pytest.mark.asyncio
async def test_crash_point_3_connector_cache_not_written_reuses_engine_result(fake_redis) -> None:
    """崩溃点3：外部成功、连接器缓存未写入 → 引擎完成事件是唯一结果来源，恢复复用。"""
    counter: list[str] = []
    eid = uuid.uuid4()
    store = InMemoryEventStore()
    connector = _CountingConnector(fake_redis, counter, skip_cache_write=True)
    executor, ctx = _executor_and_ctx(store, eid, connector)

    first = await executor.execute(_tool_node(), ctx)
    assert first.output["result"]["echo"] == {"order": "A-1"}

    ledger = IdempotencyLedger.from_events(eid, await store.read_all(eid))
    _fp, key = _charge_key(eid)
    assert ledger.has_completed_result(key), "引擎必须从 SIDE_EFFECT_COMPLETED 折叠出结果"

    # 恢复：账本已有结果 → REUSE_RESULT，不调用连接器（缓存本来就没写成功）
    forbidden = _ForbiddenConnector()
    executor2, ctx2 = _executor_and_ctx(
        store, eid, forbidden, attempt=2, ledger=ledger, resumed=True
    )
    second = await executor2.execute(_tool_node(), ctx2)
    assert second.output["replayed"] is True
    assert second.output["result"] == first.output["result"]
    assert forbidden.calls == 0
    assert len(counter) == 1


@pytest.mark.asyncio
async def test_crash_point_4_connector_ok_event_not_landed_replays_once(fake_redis) -> None:
    """崩溃点4：连接器成功、引擎完成事件未落库 → KEY_BASED 按稳定键重放，外部只执行 1 次。"""
    counter: list[str] = []
    eid = uuid.uuid4()
    store = InMemoryEventStore()
    connector = _CountingConnector(fake_redis, counter, crash_after_call=True)
    executor, ctx = _executor_and_ctx(store, eid, connector)

    with pytest.raises(_KillNine):
        await executor.execute(_tool_node(idempotency="KEY_BASED"), ctx)

    events = await store.read_all(eid)
    types = [e.event_type for e in events]
    assert EventType.SIDE_EFFECT_INTENDED in types
    assert EventType.SIDE_EFFECT_COMPLETED not in types
    _fp, key = _charge_key(eid)
    ledger = IdempotencyLedger.from_events(eid, events)
    assert recovery_decision(ledger.lookup(key), IdempotencyCapability.KEY_BASED) == "SAFE_REPLAY"

    # 恢复：attempt=2，稳定键不变 → 连接器缓存命中，外部执行次数仍为 1
    recovery_counter: list[str] = []
    recovery = _CountingConnector(fake_redis, recovery_counter)
    executor2, ctx2 = _executor_and_ctx(
        store, eid, recovery, attempt=2, ledger=ledger, resumed=True
    )
    result = await executor2.execute(_tool_node(idempotency="KEY_BASED"), ctx2)
    assert result.output["result"]["echo"] == {"order": "A-1"}
    assert recovery_counter == [], "恢复调用命中缓存，不得产生第二次外部执行"
    assert len(counter) == 1
    assert EventType.SIDE_EFFECT_COMPLETED in await _event_types(store, eid)


@pytest.mark.asyncio
async def test_crash_point_5_completed_event_replayed_without_external_call() -> None:
    """崩溃点5：完成事件落库、投影未更新 → replay 重建，不再触发外部调用。"""
    eid = uuid.uuid4()
    store = InMemoryEventStore()
    await store.append(eid, EventType.EXECUTION_CREATED, {"executionSeed": "s"})
    await store.append(
        eid,
        EventType.SIDE_EFFECT_INTENDED,
        {"operationId": f"{eid}/charge", "fingerprint": "fp"},
        node_key="charge",
    )
    await store.append(
        eid,
        EventType.SIDE_EFFECT_COMPLETED,
        {"operationId": f"{eid}/charge", "fingerprint": "fp", "result": {"txn": "T-1"}},
        node_key="charge",
    )

    from app.engine.replay import rebuild_state

    events = await store.read_all(eid)
    state = rebuild_state(eid, events)
    # 账本折叠出 COMPLETED，恢复决策为复用结果；replay 只读事件，不重发 Command
    ledger = IdempotencyLedger.from_events(eid, events)
    key = f"{eid}/charge#fp"
    assert ledger.has_completed_result(key)
    assert recovery_decision(ledger.lookup(key), IdempotencyCapability.NONE) == "REUSE_RESULT"
    assert state.version == len(events), "rebuild 必须折叠全部事件且不产生外部调用"


@pytest.mark.asyncio
async def test_redis_unavailable_deduplicates_by_event_ledger(fake_redis) -> None:
    """Redis 不可用（缓存全丢）时，恢复仍按事件账本决定，不产生重复副作用。"""
    counter: list[str] = []
    eid = uuid.uuid4()
    store = InMemoryEventStore()
    connector = _CountingConnector(fake_redis, counter, skip_cache_write=True)
    executor, ctx = _executor_and_ctx(store, eid, connector)
    await executor.execute(_tool_node(), ctx)
    assert len(counter) == 1

    # 模拟 Redis 全丢：换一个全新的连接器（无任何缓存），但事件账本仍在
    ledger = IdempotencyLedger.from_events(eid, await store.read_all(eid))
    fresh_counter: list[str] = []
    fresh = _CountingConnector(fake_redis, fresh_counter)
    executor2, ctx2 = _executor_and_ctx(store, eid, fresh, attempt=2, ledger=ledger, resumed=True)
    result = await executor2.execute(_tool_node(), ctx2)
    assert result.output["replayed"] is True
    assert fresh_counter == [], "Redis 失效也不能重复执行外部副作用"
