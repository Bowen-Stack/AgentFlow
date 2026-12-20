"""租约丢失取消不被清理异常掩盖，以及执行截止时间对在途节点/退避的约束。"""

from __future__ import annotations

import asyncio
import time

import pytest
from redis.exceptions import ConnectionError as RedisConnectionError

from app.commands.base import CommandResult
from app.dsl.models import LlmNode
from app.engine.requests import ExecuteRequest
from app.errors import TransientNodeError
from app.events.types import EventType
from app.nodes.base import NodeContext, Policy
from app.nodes.llm import LlmExecutor

from .conftest import make_execute_request, make_stack


class _CancelProvider:
    name = "openai-compatible"

    async def complete(self, **kwargs):
        raise asyncio.CancelledError()


class _BrokenSettleBudget:
    def __init__(self) -> None:
        self.settle_calls = 0

    async def reserve(self, execution_id, budget, requested):
        return requested

    async def settle(self, execution_id, grant, actual):
        self.settle_calls += 1
        raise RedisConnectionError("redis down")


async def test_llm_cancelled_error_is_not_masked_by_budget_settle_failure():
    budget = _BrokenSettleBudget()
    node = LlmNode(
        key="call",
        type="llm",
        config={"model": "test-model", "promptTemplate": "hi", "maxTokens": 8},
    )

    async def emit(*_args, **_kwargs):
        return None

    ctx = NodeContext(
        execution_id=__import__("uuid").uuid4(),
        node_key="call",
        attempt=1,
        seed="seed",
        trace_id="trace",
        variables={},
        variables_spec={},
        outputs={},
        node_statuses={},
        policy=Policy(token_budget=10_000),
        budget=budget,
        emit=emit,
    )
    executor = LlmExecutor({"openai-compatible": _CancelProvider()})
    with pytest.raises(asyncio.CancelledError):
        await executor.execute(node, ctx)
    assert budget.settle_calls == 1


class _SleepingLLM:
    name = "openai-compatible"

    def __init__(self) -> None:
        self.started = asyncio.Event()

    async def complete(self, **kwargs):
        self.started.set()
        await asyncio.sleep(10)
        return CommandResult(ok=True, data={"text": "never"}, latency_ms=1, token_usage=1)


async def test_lease_lost_during_llm_with_broken_settle_writes_no_failure_or_terminal(
    settings, fake_redis, mem_store
):
    dsl = {
        "dslVersion": "1.0",
        "variables": {},
        "defaults": {"timeoutMs": 5000, "maxParallelism": 2},
        "nodes": [
            {"key": "start", "type": "start", "config": {}},
            {
                "key": "call",
                "type": "llm",
                "config": {"model": "test-model", "promptTemplate": "hi", "maxTokens": 8},
            },
            {"key": "end", "type": "end", "config": {"resultMapping": {"ok": "1"}}},
        ],
        "edges": [{"from": "start", "to": "call"}, {"from": "call", "to": "end"}],
    }
    settings = settings.model_copy(update={"lease_renew_ms": 20})
    provider = _SleepingLLM()
    dispatcher, _, budget = make_stack(
        settings, fake_redis, mem_store, llm_providers={"openai-compatible": provider}
    )

    settle_calls = 0

    async def broken_settle(*_args, **_kwargs):
        nonlocal settle_calls
        settle_calls += 1
        raise RedisConnectionError("redis down")

    budget.settle = broken_settle
    req = ExecuteRequest.model_validate(
        make_execute_request(
            dsl, initialVariables={}, policy={"tokenBudget": 8000, "deadlineMs": 60000}
        )
    )
    await dispatcher.submit(req)
    await asyncio.wait_for(provider.started.wait(), timeout=1.0)
    await fake_redis.delete(f"af:lease:{req.execution_id}")
    await asyncio.wait_for(dispatcher._tasks[req.execution_id], timeout=3.0)

    assert settle_calls == 1
    events = await mem_store.read_all(req.execution_id)
    assert not any(e.event_type == EventType.NODE_FAILED for e in events)
    assert not any(
        e.event_type
        in (
            EventType.EXECUTION_FAILED,
            EventType.EXECUTION_COMPLETED,
            EventType.EXECUTION_TIMED_OUT,
        )
        for e in events
    )


async def test_execution_deadline_caps_inflight_node_timeout(settings, fake_redis, mem_store):
    dsl = {
        "dslVersion": "1.0",
        "variables": {},
        "defaults": {"timeoutMs": 5000, "maxParallelism": 2},
        "nodes": [
            {"key": "start", "type": "start", "config": {}},
            {
                "key": "slow",
                "type": "tool",
                "config": {
                    "connectorId": "test.echo",
                    "operation": "sleep",
                    "paramsMapping": {"sleepMs": "2000"},
                },
            },
            {"key": "end", "type": "end", "config": {"resultMapping": {"ok": "1"}}},
        ],
        "edges": [{"from": "start", "to": "slow"}, {"from": "slow", "to": "end"}],
    }
    dispatcher, _, _ = make_stack(settings, fake_redis, mem_store)
    req = ExecuteRequest.model_validate(
        make_execute_request(
            dsl,
            initialVariables={},
            policy={"tokenBudget": 8000, "deadlineMs": 200},
        )
    )
    started = time.monotonic()
    await dispatcher.submit(req)
    await asyncio.wait_for(dispatcher._tasks[req.execution_id], timeout=3.0)
    elapsed = time.monotonic() - started
    assert elapsed < 0.7, f"in-flight node outlived execution deadline ({elapsed:.2f}s)"
    events = await mem_store.read_all(req.execution_id)
    assert any(e.event_type == EventType.EXECUTION_TIMED_OUT for e in events)
    assert not any(
        e.event_type == EventType.NODE_COMPLETED and e.node_key == "slow" for e in events
    )


class _AlwaysTransientLLM:
    name = "openai-compatible"

    def __init__(self) -> None:
        self.calls = 0

    async def complete(self, **kwargs):
        self.calls += 1
        raise TransientNodeError("LLM-TRANSIENT", "boom")


async def test_execution_deadline_caps_retry_backoff(settings, fake_redis, mem_store):
    dsl = {
        "dslVersion": "1.0",
        "variables": {},
        "defaults": {
            "timeoutMs": 5000,
            "maxParallelism": 2,
            "retry": {"maxAttempts": 3, "backoffMs": 5000, "backoffMultiplier": 2},
        },
        "nodes": [
            {"key": "start", "type": "start", "config": {}},
            {
                "key": "call",
                "type": "llm",
                "config": {"model": "test-model", "promptTemplate": "hi", "maxTokens": 8},
            },
            {"key": "end", "type": "end", "config": {"resultMapping": {"ok": "1"}}},
        ],
        "edges": [{"from": "start", "to": "call"}, {"from": "call", "to": "end"}],
    }
    provider = _AlwaysTransientLLM()
    dispatcher, _, _ = make_stack(
        settings, fake_redis, mem_store, llm_providers={"openai-compatible": provider}
    )
    req = ExecuteRequest.model_validate(
        make_execute_request(
            dsl,
            initialVariables={},
            policy={"tokenBudget": 8000, "deadlineMs": 250},
        )
    )
    started = time.monotonic()
    await dispatcher.submit(req)
    await asyncio.wait_for(dispatcher._tasks[req.execution_id], timeout=3.0)
    elapsed = time.monotonic() - started
    assert elapsed < 0.8, f"retry backoff outlived execution deadline ({elapsed:.2f}s)"
    events = await mem_store.read_all(req.execution_id)
    assert any(e.event_type == EventType.EXECUTION_TIMED_OUT for e in events)
    retry_events = [e for e in events if e.event_type == EventType.NODE_RETRY_SCHEDULED]
    assert retry_events and retry_events[0].payload["delayMs"] <= 260
    # The capped backoff can elapse just before the deadline check on a fast machine,
    # so a second attempt may start; what must hold is that the deadline, not the
    # configured 5s backoff, ends the loop before every attempt is used.
    assert 1 <= provider.calls < 3
