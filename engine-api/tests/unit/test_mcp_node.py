"""mcp 节点：定位参数渲染、mcpMethod 下发、授权拒绝、错误分类与配置互斥校验。"""

from __future__ import annotations

import json
import uuid
from typing import Any

import httpx
import pytest
from pydantic import ValidationError

from app.commands.base import CommandResult
from app.commands.providers.http_tool import HttpToolConnector
from app.dsl.models import McpConfig, McpNode
from app.errors import PermanentNodeError, TransientNodeError
from app.events.types import EventType
from app.nodes.base import NodeContext, Policy
from app.nodes.mcp import McpExecutor
from app.nodes.tool import ConnectorRegistry


class FakeMcp:
    def __init__(self, result: CommandResult | None = None):
        self.connector_id = "test.mcp"
        self.calls: list[dict[str, Any]] = []
        self.result = result or CommandResult(ok=True, data={"text": "hello", "contents": []})

    async def invoke(self, **kwargs: Any) -> CommandResult:
        self.calls.append(kwargs)
        return self.result


def _node(capability: str = "resource", **config: Any) -> McpNode:
    base: dict[str, Any] = {"connector_id": "test.mcp", "capability": capability}
    if capability == "resource":
        base["uri"] = config.pop("uri", "{{ vars.doc }}")
    else:
        base["prompt_name"] = config.pop("prompt_name", "greet")
        base["arguments_mapping"] = config.pop("arguments_mapping", {"who": "{{ vars.who }}"})
    base.update(config)
    return McpNode(key="fetch", type="mcp", config=McpConfig(**base))


def _ctx() -> tuple[NodeContext, list[tuple[Any, dict[str, Any]]]]:
    events: list[tuple[Any, dict[str, Any]]] = []

    async def emit(event_type: Any, payload: dict[str, Any], *, node_key: str | None = None):
        events.append((event_type, payload))

    ctx = NodeContext(
        execution_id=uuid.uuid4(),
        node_key="fetch",
        attempt=1,
        seed="seed",
        trace_id="trace-1",
        variables={"doc": "test://doc", "who": "acme"},
        variables_spec={},
        outputs={},
        node_statuses={},
        policy=Policy(),
        budget=None,
        emit=emit,
        authorized_connector_ids=frozenset({"test.mcp"}),
        space_id="space-1",
    )
    return ctx, events


@pytest.mark.asyncio
async def test_resource_renders_uri_and_declares_method():
    fake = FakeMcp()
    ctx, events = _ctx()
    result = await McpExecutor(ConnectorRegistry(lambda cid: fake)).execute(_node(), ctx)
    assert fake.calls[0]["mcp_method"] == "resources/read"
    assert fake.calls[0]["params"] == {"uri": "test://doc"}
    assert result.output["result"]["text"] == "hello"
    assert [e[0] for e in events] == [
        EventType.SIDE_EFFECT_INTENDED,
        EventType.COMMAND_ISSUED,
        EventType.SIDE_EFFECT_COMPLETED,
        EventType.COMMAND_COMPLETED,
    ]
    # 发给连接器的 callId 是稳定幂等键，不含 attempt
    assert fake.calls[0]["call_id"] == result.output["idempotencyKey"]
    assert "/1" not in fake.calls[0]["call_id"]


@pytest.mark.asyncio
async def test_prompt_renders_arguments_and_declares_method():
    fake = FakeMcp()
    ctx, _ = _ctx()
    await McpExecutor(ConnectorRegistry(lambda cid: fake)).execute(_node("prompt"), ctx)
    assert fake.calls[0]["mcp_method"] == "prompts/get"
    assert fake.calls[0]["params"] == {"name": "greet", "arguments": {"who": "acme"}}


@pytest.mark.asyncio
async def test_unauthorized_connector_is_permanent():
    ctx, _ = _ctx()
    ctx.authorized_connector_ids = frozenset()
    with pytest.raises(PermanentNodeError) as exc:
        await McpExecutor(ConnectorRegistry(lambda cid: FakeMcp())).execute(_node(), ctx)
    assert exc.value.code == "CONN-FORBIDDEN-001"


@pytest.mark.asyncio
async def test_transient_and_permanent_classification():
    ctx, _ = _ctx()
    transient = FakeMcp(CommandResult(ok=False, error_code="CONN-TIMEOUT", transient=True))
    with pytest.raises(TransientNodeError):
        await McpExecutor(ConnectorRegistry(lambda cid: transient)).execute(_node(), ctx)
    permanent = FakeMcp(CommandResult(ok=False, error_code="CONN-MCP-001", transient=False))
    with pytest.raises(PermanentNodeError):
        await McpExecutor(ConnectorRegistry(lambda cid: permanent)).execute(_node(), ctx)


def test_config_locator_mutually_exclusive():
    with pytest.raises(ValidationError):
        McpConfig(connector_id="c", capability="resource")
    with pytest.raises(ValidationError):
        McpConfig(connector_id="c", capability="resource", uri="u", prompt_name="p")
    with pytest.raises(ValidationError):
        McpConfig(connector_id="c", capability="prompt")
    with pytest.raises(ValidationError):
        McpConfig(connector_id="c", capability="prompt", prompt_name="p", uri="u")


@pytest.mark.asyncio
async def test_http_tool_sends_mcp_method_only_when_set():
    seen: list[dict[str, Any]] = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen.append(json.loads(request.content))
        return httpx.Response(200, json={"ok": True, "data": {}, "latencyMs": 1})

    connector = HttpToolConnector(
        "http://gw", "tok", "test.mcp", transport=httpx.MockTransport(handler)
    )
    await connector.invoke(
        call_id="c1",
        operation="op",
        params={},
        timeout_ms=1000,
        trace_id="t",
        mcp_method="resources/read",
    )
    await connector.invoke(call_id="c2", operation="op", params={}, timeout_ms=1000, trace_id="t")
    assert seen[0]["mcpMethod"] == "resources/read"
    assert "mcpMethod" not in seen[1]
    await connector.aclose()


@pytest.mark.asyncio
async def test_retry_attempt_uses_same_stable_call_id():
    fake = FakeMcp()
    ctx1, _ = _ctx()
    await McpExecutor(ConnectorRegistry(lambda cid: fake)).execute(_node(), ctx1)
    ctx2, _ = _ctx()
    ctx2.execution_id = ctx1.execution_id
    ctx2.attempt = 2
    await McpExecutor(ConnectorRegistry(lambda cid: fake)).execute(_node(), ctx2)
    assert fake.calls[0]["call_id"] == fake.calls[1]["call_id"]


@pytest.mark.asyncio
async def test_sampling_metadata_counts_into_node_and_command_tokens():
    sampling = {
        "text": "hello",
        "contents": [],
        "sampling": {"requests": 2, "promptTokens": 10, "completionTokens": 5},
    }
    fake = FakeMcp(CommandResult(ok=True, data=sampling, latency_ms=3))
    ctx, events = _ctx()
    result = await McpExecutor(ConnectorRegistry(lambda cid: fake)).execute(_node(), ctx)
    assert result.token_used == 15
    assert result.output["tokenUsage"] == {"prompt": 10, "completion": 5, "total": 15}
    completed = next(p for e, p in events if e == EventType.COMMAND_COMPLETED)
    assert completed["tokenUsed"] == 15
    assert completed["samplingRequests"] == 2


@pytest.mark.asyncio
async def test_mcp_without_sampling_reports_zero_tokens():
    fake = FakeMcp(CommandResult(ok=True, data={"text": "hello", "contents": []}))
    ctx, events = _ctx()
    result = await McpExecutor(ConnectorRegistry(lambda cid: fake)).execute(_node(), ctx)
    assert result.token_used == 0
    assert result.sampling_token_used == 0
    assert result.output["tokenUsage"] == {"prompt": 0, "completion": 0, "total": 0}
    completed = next(p for e, p in events if e == EventType.COMMAND_COMPLETED)
    assert completed["tokenUsed"] == 0
    assert "samplingRequests" not in completed


@pytest.mark.asyncio
async def test_mcp_reused_result_preserves_sampling_token_usage():
    from app.commands.base import (
        idempotency_key,
        make_fingerprint,
        make_operation_id,
    )
    from app.commands.idempotency import IdempotencyLedger
    from app.events.types import Event

    ctx, _ = _ctx()
    sdata = {
        "text": "cached",
        "contents": [],
        "sampling": {"requests": 1, "promptTokens": 7, "completionTokens": 3},
    }
    params = {"uri": "test://doc"}
    fp = make_fingerprint("test.mcp", "mcp:resources/read:test://doc", params)
    op = make_operation_id(ctx.execution_id, "fetch")
    key = idempotency_key(ctx.execution_id, "fetch", fp)
    ledger = IdempotencyLedger()
    ledger.apply_payload(
        EventType.SIDE_EFFECT_INTENDED,
        {
            "operationId": op,
            "fingerprint": fp,
            "idempotencyKey": key,
            "attempt": 1,
        },
    )
    ledger.apply(
        Event(
            seq=1,
            execution_id=ctx.execution_id,
            event_type=EventType.SIDE_EFFECT_COMPLETED,
            node_key="fetch",
            payload={
                "operationId": op,
                "fingerprint": fp,
                "idempotencyKey": key,
                "status": "COMPLETED",
                "result": sdata,
            },
            aggregate_version=1,
            created_at=__import__("datetime").datetime.now(__import__("datetime").UTC),
        )
    )
    ctx.idempotency_ledger = ledger
    ctx.attempt = 2
    fake = FakeMcp()
    result = await McpExecutor(ConnectorRegistry(lambda cid: fake)).execute(_node(), ctx)
    assert result.output["replayed"] is True
    assert result.token_used == 10
    assert result.sampling_token_used == 10
    assert result.output["tokenUsage"]["total"] == 10
    assert fake.calls == []


@pytest.mark.asyncio
async def test_mcp_sampling_tokens_flow_into_execution_and_budget(settings, fake_redis):
    from app.engine.requests import ExecuteRequest
    from app.events.types import EventType
    from tests.unit.conftest import (
        InMemoryEventStore,
        make_execute_request,
        make_stack,
    )
    from tests.unit.test_scheduler import wait_terminal

    class _SamplingMcp(FakeMcp):
        async def invoke(self, **kwargs):
            self.calls.append(kwargs)
            return CommandResult(
                ok=True,
                data={
                    "text": "hello",
                    "contents": [],
                    "sampling": {"requests": 2, "promptTokens": 10, "completionTokens": 5},
                },
                latency_ms=3,
            )

    dsl = {
        "dslVersion": "1.0",
        "variables": {},
        "defaults": {"timeoutMs": 5000, "maxParallelism": 2},
        "nodes": [
            {"key": "start", "type": "start", "config": {}},
            {
                "key": "fetch",
                "type": "mcp",
                "config": {
                    "connectorId": "test.mcp",
                    "capability": "resource",
                    "uri": "test://doc",
                },
            },
            {
                "key": "end",
                "type": "end",
                "config": {"resultMapping": {"text": "{{ nodes.fetch.output.result.text }}"}},
            },
        ],
        "edges": [{"from": "start", "to": "fetch"}, {"from": "fetch", "to": "end"}],
    }
    store = InMemoryEventStore()
    dispatcher, _, budget = make_stack(settings, fake_redis, store)
    dispatcher._scheduler._runner._executors["mcp"] = McpExecutor(
        ConnectorRegistry(lambda cid: _SamplingMcp())
    )
    req = ExecuteRequest.model_validate(
        make_execute_request(
            dsl,
            initialVariables={},
            authorizedConnectorIds=["test.mcp"],
            policy={"tokenBudget": 8000, "maxSteps": 30, "deadlineMs": 60000},
        )
    )
    await dispatcher.submit(req)
    assert await wait_terminal(store, req.execution_id) == "SUCCEEDED"
    events = await store.read_all(req.execution_id)
    node_done = next(
        e for e in events if e.event_type == EventType.NODE_COMPLETED and e.node_key == "fetch"
    )
    assert node_done.payload["tokenUsed"] == 15
    assert node_done.payload["samplingTokenUsed"] == 15
    command_done = next(e for e in events if e.event_type == EventType.COMMAND_COMPLETED)
    assert command_done.payload["tokenUsed"] == 15
    assert node_done.payload["output"]["tokenUsage"]["total"] == 15
    assert (
        node_done.payload["samplingTokenUsed"]
        == command_done.payload["tokenUsed"]
        == node_done.payload["output"]["tokenUsage"]["total"]
        == 15
    )
    terminal = next(e for e in events if e.event_type == EventType.EXECUTION_COMPLETED)
    assert terminal.payload["tokenUsed"] == 15
    assert await budget.used(req.execution_id) == 15


def _mcp_execution_dsl() -> dict:
    return {
        "dslVersion": "1.0",
        "variables": {},
        "defaults": {"timeoutMs": 5000, "maxParallelism": 2},
        "nodes": [
            {"key": "start", "type": "start", "config": {}},
            {
                "key": "fetch",
                "type": "mcp",
                "config": {
                    "connectorId": "test.mcp",
                    "capability": "resource",
                    "uri": "test://doc",
                },
            },
            {
                "key": "end",
                "type": "end",
                "config": {"resultMapping": {"text": "{{ nodes.fetch.output.result.text }}"}},
            },
        ],
        "edges": [{"from": "start", "to": "fetch"}, {"from": "fetch", "to": "end"}],
    }


async def test_mcp_without_sampling_node_completed_reports_zero_sampling_tokens(
    settings, fake_redis
):
    from app.engine.requests import ExecuteRequest
    from app.events.types import EventType
    from tests.unit.conftest import (
        InMemoryEventStore,
        make_execute_request,
        make_stack,
    )
    from tests.unit.test_scheduler import wait_terminal

    store = InMemoryEventStore()
    dispatcher, _, _ = make_stack(settings, fake_redis, store)
    dispatcher._scheduler._runner._executors["mcp"] = McpExecutor(
        ConnectorRegistry(
            lambda cid: FakeMcp(CommandResult(ok=True, data={"text": "hello", "contents": []}))
        )
    )
    req = ExecuteRequest.model_validate(
        make_execute_request(
            _mcp_execution_dsl(),
            initialVariables={},
            authorizedConnectorIds=["test.mcp"],
        )
    )
    await dispatcher.submit(req)
    assert await wait_terminal(store, req.execution_id) == "SUCCEEDED"
    events = await store.read_all(req.execution_id)
    node_done = next(
        e for e in events if e.event_type == EventType.NODE_COMPLETED and e.node_key == "fetch"
    )
    command_done = next(e for e in events if e.event_type == EventType.COMMAND_COMPLETED)
    assert node_done.payload["tokenUsed"] == 0
    assert node_done.payload["samplingTokenUsed"] == 0
    assert command_done.payload["tokenUsed"] == 0
    assert node_done.payload["output"]["tokenUsage"]["total"] == 0


async def test_mcp_recovery_reuse_carries_sampling_token_used_and_usage(settings, fake_redis):
    import uuid

    from app.commands.base import (
        idempotency_key,
        make_fingerprint,
        make_operation_id,
    )
    from app.engine.requests import ExecuteRequest
    from app.events.types import EventType
    from tests.unit.conftest import (
        InMemoryEventStore,
        make_execute_request,
        make_stack,
    )
    from tests.unit.test_scheduler import wait_terminal

    class _ForbiddenMcp(FakeMcp):
        async def invoke(self, **kwargs):
            self.calls.append(kwargs)
            raise AssertionError("已完成缓存的 MCP sampling 结果不应重放")

    store = InMemoryEventStore()
    eid = uuid.uuid4()
    req = ExecuteRequest.model_validate(
        make_execute_request(
            _mcp_execution_dsl(),
            executionId=str(eid),
            initialVariables={},
            authorizedConnectorIds=["test.mcp"],
            policy={"tokenBudget": 8000, "maxSteps": 30, "deadlineMs": 60000},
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
    params = {"uri": "test://doc"}
    op = make_operation_id(eid, "fetch")
    fp = make_fingerprint("test.mcp", "mcp:resources/read:test://doc", params)
    key = idempotency_key(eid, "fetch", fp)
    await store.append(eid, EventType.NODE_SCHEDULED, {"attempt": 1}, node_key="fetch")
    await store.append(eid, EventType.NODE_STARTED, {"attempt": 1}, node_key="fetch")
    await store.append(
        eid,
        EventType.SIDE_EFFECT_INTENDED,
        {"operationId": op, "fingerprint": fp, "idempotencyKey": key, "attempt": 1},
        node_key="fetch",
    )
    await store.append(
        eid,
        EventType.SIDE_EFFECT_COMPLETED,
        {
            "operationId": op,
            "fingerprint": fp,
            "idempotencyKey": key,
            "status": "COMPLETED",
            "result": {
                "text": "cached",
                "contents": [],
                "sampling": {"requests": 1, "promptTokens": 7, "completionTokens": 3},
            },
            "attempt": 1,
        },
        node_key="fetch",
    )
    forbidden = _ForbiddenMcp()
    dispatcher, _, _ = make_stack(settings, fake_redis, store)
    dispatcher._scheduler._runner._executors["mcp"] = McpExecutor(
        ConnectorRegistry(lambda cid: forbidden)
    )
    await dispatcher._recover_one(eid, attempts=1)
    assert await wait_terminal(store, eid) == "SUCCEEDED"
    assert forbidden.calls == []
    events = await store.read_all(eid)
    node_done = next(
        e for e in events if e.event_type == EventType.NODE_COMPLETED and e.node_key == "fetch"
    )
    assert node_done.payload["tokenUsed"] == 10
    assert node_done.payload["samplingTokenUsed"] == 10
    assert node_done.payload["output"]["tokenUsage"] == {
        "prompt": 7,
        "completion": 3,
        "total": 10,
    }
    terminal = next(e for e in events if e.event_type == EventType.EXECUTION_COMPLETED)
    assert terminal.payload["tokenUsed"] == 10
