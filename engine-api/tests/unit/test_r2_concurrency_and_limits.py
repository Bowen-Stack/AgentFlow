"""第二轮回归：并行失败快速取消、子图并行度、Agent 工具上限、DSL 规模上限。"""

from __future__ import annotations

import asyncio
import time
import uuid
from datetime import UTC, datetime

import pytest

from app.commands.base import CommandResult
from app.dsl.models import SubGraph, WorkflowDsl
from app.dsl.validate import MAX_DSL_BRANCHES, MAX_DSL_NODES, validate_dsl
from app.engine.requests import ExecuteRequest
from app.engine.state import ExecutionState
from app.errors import PermanentNodeError
from app.events.types import Event, EventType
from app.nodes.agent import AgentExecutor
from app.nodes.base import NodeContext, Policy
from app.nodes.subgraph import SubgraphRunner
from app.nodes.tool import ConnectorRegistry

from .conftest import InMemoryEventStore, make_execute_request, make_stack
from .test_scheduler import wait_terminal


def _parallel_cancel_dsl() -> dict:
    return {
        "dslVersion": "1.0",
        "variables": {},
        "defaults": {
            "timeoutMs": 8000,
            "maxParallelism": 2,
            "retry": {"maxAttempts": 1, "backoffMs": 100, "backoffMultiplier": 1.0},
        },
        "nodes": [
            {"key": "start", "type": "start", "config": {}},
            {
                "key": "fan",
                "type": "parallel",
                "config": {
                    "branches": {
                        "bad": {
                            "nodes": [
                                {
                                    "key": "t_flaky",
                                    "type": "tool",
                                    "config": {
                                        "connectorId": "test.flaky",
                                        "operation": "flaky",
                                        "idempotency": "NONE",
                                    },
                                },
                                {
                                    "key": "b_end",
                                    "type": "end",
                                    "config": {"resultMapping": {"v": "bad"}},
                                },
                            ],
                            "edges": [{"from": "t_flaky", "to": "b_end"}],
                        },
                        "slow": {
                            "nodes": [
                                {
                                    "key": "t_slow",
                                    "type": "tool",
                                    "config": {
                                        "connectorId": "test.echo",
                                        "operation": "sleep",
                                        "paramsMapping": {"sleepMs": "5000"},
                                        "idempotency": "KEY_BASED",
                                    },
                                },
                                {
                                    "key": "s_end",
                                    "type": "end",
                                    "config": {"resultMapping": {"v": "slow"}},
                                },
                            ],
                            "edges": [{"from": "t_slow", "to": "s_end"}],
                        },
                    },
                    "join": "all",
                    "maxConcurrency": 2,
                },
            },
            {"key": "end", "type": "end", "config": {"resultMapping": {"v": "done"}}},
        ],
        "edges": [
            {"from": "start", "to": "fan"},
            {"from": "fan", "to": "end"},
        ],
    }


async def test_parallel_join_cancels_remaining_branches_on_first_failure(settings, fake_redis):
    store = InMemoryEventStore()
    dispatcher, _, _ = make_stack(settings, fake_redis, store)
    req = ExecuteRequest.model_validate(
        make_execute_request(
            _parallel_cancel_dsl(),
            initialVariables={},
            authorizedConnectorIds=["test.flaky", "test.echo"],
        )
    )
    started = time.monotonic()
    await dispatcher.submit(req)
    status = await wait_terminal(store, req.execution_id, timeout_s=10)
    elapsed = time.monotonic() - started
    assert status == "FAILED"
    # 慢分支会睡 5 秒；首个失败后必须立刻取消它（远小于完整等待时间）
    assert elapsed < 3.0, f"parallel slow branch was not cancelled (elapsed={elapsed:.2f}s)"
    events = await store.read_all(req.execution_id)
    failed = next(
        e for e in events if e.event_type == EventType.NODE_FAILED and e.node_key == "fan"
    )
    # parallel 不再把分支异常抹平成 PARALLEL-BRANCH-FAILED，而是保留原始错误码
    # 与瞬时性（test.flaky 抛 TOOL-FLAKY/transient），使 parallel 节点的自动重试能生效。
    assert failed.payload["errorCode"] == "TOOL-FLAKY"
    # 慢分支被取消后不应留下成功完成事件
    assert not any(
        e.event_type == EventType.NODE_COMPLETED and e.node_key and "#slow#" in e.node_key
        for e in events
    )


class _CountingRunner:
    def __init__(self, *, fail_key_suffix: str | None = None) -> None:
        self.active = 0
        self.max_active = 0
        self.fail_key_suffix = fail_key_suffix
        self.started = 0

    async def run(self, *, node, **kwargs):
        self.active += 1
        self.max_active = max(self.max_active, self.active)
        self.started += 1
        try:
            if self.fail_key_suffix and node.key.endswith(self.fail_key_suffix):
                await asyncio.sleep(0.01)
                raise PermanentNodeError("BOOM-001", "branch failed")
            await asyncio.sleep(0.03)
        finally:
            self.active -= 1
        return None


def _transform_node(key: str):
    from app.dsl.models import TransformNode

    return TransformNode(
        key=key,
        type="transform",
        config={"mappings": [{"target": "vars.v", "template": "x"}]},
    )


def _subgraph_runner(
    runner: _CountingRunner, max_parallelism: int
) -> tuple[SubgraphRunner, ExecutionState]:
    eid = uuid.uuid4()
    state = ExecutionState(execution_id=eid, seed="s")
    dsl = WorkflowDsl.model_validate(
        {
            "dslVersion": "1.0",
            "variables": {},
            "defaults": {"timeoutMs": 5000, "maxParallelism": max_parallelism},
            "nodes": [
                {"key": "start", "type": "start", "config": {}},
                {"key": "end", "type": "end", "config": {"resultMapping": {"v": "x"}}},
            ],
            "edges": [{"from": "start", "to": "end"}],
        }
    )

    async def emit(*_args, **_kwargs):
        return None

    ctx = NodeContext(
        execution_id=eid,
        node_key="fan",
        attempt=1,
        seed="s",
        trace_id="t",
        variables={},
        variables_spec={},
        outputs={},
        node_statuses={},
        policy=Policy(),
        budget=None,
        emit=emit,
    )
    return SubgraphRunner(runner, state, ctx, dsl), state


async def test_subgraph_enforces_max_parallelism():
    runner = _CountingRunner()
    sub_runner, _ = _subgraph_runner(runner, max_parallelism=2)
    sub = SubGraph(
        nodes=[_transform_node(f"n{i}") for i in range(6)],
        edges=[],
    )
    await sub_runner.run(sub, key_prefix="fan#0")
    assert runner.started == 6
    assert runner.max_active == 2


async def test_subgraph_cancels_remaining_nodes_on_first_failure():
    runner = _CountingRunner(fail_key_suffix="fail")
    sub_runner, _ = _subgraph_runner(runner, max_parallelism=4)
    sub = SubGraph(
        nodes=[_transform_node("fail"), _transform_node("slow1"), _transform_node("slow2")],
        edges=[],
    )
    started = time.monotonic()
    with pytest.raises(PermanentNodeError):
        await sub_runner.run(sub, key_prefix="fan#0")
    assert time.monotonic() - started < 1.5


# ---------------------------------------------------------------- agent tool limits


class _SlowConnector:
    connector_id = "conn-weather"

    def __init__(self) -> None:
        self.active = 0
        self.max_active = 0
        self.calls = 0

    async def invoke(self, **kwargs):
        self.calls += 1
        self.active += 1
        self.max_active = max(self.max_active, self.active)
        try:
            await asyncio.sleep(0.05)
        finally:
            self.active -= 1
        return CommandResult(ok=True, data={"ok": True}, latency_ms=1)


def _agent_executor(provider, connector, *, parallel: int = 4, total: int = 32) -> AgentExecutor:
    return AgentExecutor(
        {"openai-compatible": provider},
        None,
        ConnectorRegistry(lambda _cid: connector),
        memory=None,
        max_parallel_tool_calls=parallel,
        max_total_tool_calls=total,
    )


async def test_agent_caps_parallel_tool_calls_per_step():
    from tests.unit.test_agent_node import _ctx, _make_node, _ScriptedProvider, _tool_call

    provider = _ScriptedProvider(
        [
            (
                "",
                [_tool_call("get_weather", {"city": f"c{i}"}, f"id{i}") for i in range(4)],
            ),
            ("完成", []),
        ]
    )
    connector = _SlowConnector()
    emitted: list[tuple[str, dict]] = []
    result = await _agent_executor(provider, connector, parallel=2).execute(
        _make_node(memory_key=None), _ctx(emitted)
    )
    assert len(result.output["toolCalls"]) == 4
    assert connector.calls == 4
    assert connector.max_active <= 2


async def test_agent_total_tool_call_limit_is_enforced():
    from tests.unit.test_agent_node import _ctx, _make_node, _ScriptedProvider, _tool_call

    provider = _ScriptedProvider(
        [
            (
                "",
                [
                    _tool_call("get_weather", {"city": "a"}, "c1"),
                    _tool_call("get_weather", {"city": "b"}, "c2"),
                ],
            )
        ]
    )
    connector = _SlowConnector()
    with pytest.raises(PermanentNodeError) as exc:
        await _agent_executor(provider, connector, total=1).execute(
            _make_node(memory_key=None), _ctx([])
        )
    assert exc.value.code == "AGENT-TOOL_LIMIT-001"
    assert connector.calls == 0


# ---------------------------------------------------------------- DSL limits


def test_dsl_node_count_limit(settings):
    nodes = [{"key": "start", "type": "start", "config": {}}]
    for i in range(MAX_DSL_NODES - 1):
        nodes.append(
            {
                "key": f"n{i}",
                "type": "transform",
                "config": {"mappings": [{"target": "vars.v", "template": "x"}]},
            }
        )
    nodes.append({"key": "end", "type": "end", "config": {"resultMapping": {"v": "x"}}})
    edges = [{"from": "start", "to": "n0"}]
    edges += [{"from": f"n{i}", "to": f"n{i + 1}"} for i in range(MAX_DSL_NODES - 2)]
    edges.append({"from": f"n{MAX_DSL_NODES - 2}", "to": "end"})
    dsl = {
        "dslVersion": "1.0",
        "variables": {},
        "defaults": {},
        "nodes": nodes,
        "edges": edges,
    }
    result = validate_dsl(dsl, settings)
    assert not result.ok
    assert any("exceeds limit" in e.message and "nodes" in e.message for e in result.errors)


def test_dsl_parallel_branch_limit(settings):
    branches = {}
    for i in range(MAX_DSL_BRANCHES + 1):
        branches[f"b{i}"] = {
            "nodes": [
                {
                    "key": "t",
                    "type": "transform",
                    "config": {"mappings": [{"target": "vars.v", "template": "x"}]},
                },
                {"key": "e", "type": "end", "config": {"resultMapping": {"v": "x"}}},
            ],
            "edges": [{"from": "t", "to": "e"}],
        }
    dsl = {
        "dslVersion": "1.0",
        "variables": {},
        "defaults": {},
        "nodes": [
            {"key": "start", "type": "start", "config": {}},
            {"key": "fan", "type": "parallel", "config": {"branches": branches}},
            {"key": "end", "type": "end", "config": {"resultMapping": {"v": "x"}}},
        ],
        "edges": [{"from": "start", "to": "fan"}, {"from": "fan", "to": "end"}],
    }
    result = validate_dsl(dsl, settings)
    assert not result.ok
    assert any("exceeds limit" in e.message and "branches" in e.message for e in result.errors)


def test_dsl_condition_case_limit(settings):
    cases = [{"name": f"c{i}", "when": "true"} for i in range(MAX_DSL_BRANCHES + 1)]
    dsl = {
        "dslVersion": "1.0",
        "variables": {},
        "defaults": {},
        "nodes": [
            {"key": "start", "type": "start", "config": {}},
            {"key": "gate", "type": "condition", "config": {"cases": cases}},
            {"key": "end", "type": "end", "config": {"resultMapping": {"v": "x"}}},
        ],
        "edges": [{"from": "start", "to": "gate"}, {"from": "gate", "to": "end", "branch": "c0"}],
    }
    result = validate_dsl(dsl, settings)
    assert not result.ok
    assert any("exceeds limit" in e.message and "cases" in e.message for e in result.errors)


# ---------------------------------------------------------------- OutputDelta / checkpoint


def test_output_delta_does_not_trigger_checkpoint_counter():
    state = ExecutionState(execution_id=uuid.uuid4(), seed="s")
    for i in range(50):
        state.apply(
            Event(
                seq=i + 1,
                execution_id=state.execution_id,
                event_type=EventType.OUTPUT_DELTA,
                node_key="draft",
                payload={"callId": "c", "index": i, "text": "x"},
                aggregate_version=i + 1,
                created_at=datetime.now(UTC),
            )
        )
    assert state.events_since_checkpoint == 0
    state.apply(
        Event(
            seq=51,
            execution_id=state.execution_id,
            event_type=EventType.NODE_STARTED,
            node_key="draft",
            payload={"attempt": 1},
            aggregate_version=51,
            created_at=datetime.now(UTC),
        )
    )
    assert state.events_since_checkpoint == 1
