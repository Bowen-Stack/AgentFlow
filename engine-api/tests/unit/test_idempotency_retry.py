"""重试判定以 idempotency 枚举为准，且同进程重试能看到已落库的副作用意图。"""

from __future__ import annotations

import pytest

from app.commands.base import (
    idempotency_key,
    make_fingerprint,
    make_operation_id,
)
from app.dsl.models import McpConfig, ToolConfig
from app.engine.requests import ExecuteRequest
from app.errors import TransientNodeError
from app.events.types import EventType
from app.nodes.base import NodeResult

from .conftest import make_execute_request, make_stack
from .test_scheduler import wait_terminal


def _flaky_dsl(*, capability: str | None = None, legacy_false: bool = False) -> dict:
    config: dict = {"connectorId": "test.flaky", "operation": "flaky"}
    if legacy_false:
        config["idempotent"] = False
    elif capability is not None:
        config["idempotency"] = capability
    return {
        "dslVersion": "1.0",
        "variables": {},
        "defaults": {
            "timeoutMs": 5000,
            "maxParallelism": 2,
            "retry": {"maxAttempts": 3, "backoffMs": 100, "backoffMultiplier": 2},
        },
        "nodes": [
            {"key": "start", "type": "start", "config": {}},
            {"key": "call", "type": "tool", "config": config},
            {"key": "end", "type": "end", "config": {"resultMapping": {"ok": "1"}}},
        ],
        "edges": [{"from": "start", "to": "call"}, {"from": "call", "to": "end"}],
    }


def test_legacy_idempotent_boolean_maps_to_idempotency_enum() -> None:
    assert ToolConfig(connector_id="c", operation="op").idempotency == "KEY_BASED"
    assert ToolConfig(connector_id="c", operation="op", idempotent=True).idempotency == "KEY_BASED"
    assert ToolConfig(connector_id="c", operation="op", idempotent=False).idempotency == "NONE"
    assert (
        ToolConfig(
            connector_id="c", operation="op", idempotent=True, idempotency="QUERYABLE"
        ).idempotency
        == "QUERYABLE"
    )
    assert (
        McpConfig(connector_id="c", capability="resource", uri="u", idempotent=False).idempotency
        == "NONE"
    )
    assert McpConfig(connector_id="c", capability="resource", uri="u").idempotency == "KEY_BASED"


@pytest.mark.parametrize(
    ("capability", "legacy_false"),
    [
        ("NONE", False),
        ("QUERYABLE", False),
        (None, True),
    ],
)
async def test_non_replayable_tool_does_not_auto_retry(
    settings, fake_redis, mem_store, capability, legacy_false
):
    dispatcher, _, _ = make_stack(settings, fake_redis, mem_store)
    req = ExecuteRequest.model_validate(
        make_execute_request(
            _flaky_dsl(capability=capability, legacy_false=legacy_false),
            initialVariables={},
        )
    )
    await dispatcher.submit(req)
    assert await wait_terminal(mem_store, req.execution_id) == "FAILED"

    events = await mem_store.read_all(req.execution_id)
    assert (
        len([e for e in events if e.event_type == EventType.NODE_STARTED and e.node_key == "call"])
        == 1
    )
    failed_events = [
        e for e in events if e.event_type == EventType.NODE_FAILED and e.node_key == "call"
    ]
    assert len(failed_events) == 1
    assert not any(e.event_type == EventType.NODE_RETRY_SCHEDULED for e in events)
    failed = failed_events[0]
    assert failed.payload["retryable"] is False


async def test_key_based_tool_still_retries(settings, fake_redis, mem_store):
    dispatcher, _, _ = make_stack(settings, fake_redis, mem_store)
    req = ExecuteRequest.model_validate(
        make_execute_request(_flaky_dsl(capability="KEY_BASED"), initialVariables={})
    )
    await dispatcher.submit(req)
    assert await wait_terminal(mem_store, req.execution_id) == "FAILED"

    events = await mem_store.read_all(req.execution_id)
    assert (
        len([e for e in events if e.event_type == EventType.NODE_STARTED and e.node_key == "call"])
        == 3
    )
    assert len([e for e in events if e.event_type == EventType.NODE_RETRY_SCHEDULED]) == 2
    failed = [e for e in events if e.event_type == EventType.NODE_FAILED and e.node_key == "call"]
    assert [e.payload["retryable"] for e in failed] == [True, True, False]


class _LedgerProbeExecutor:
    """第一次尝试落意图+未知后失败；第二次尝试运行时检查账本是否已同步。"""

    node_type = "tool"

    def __init__(self) -> None:
        self.seen: list[str | None] = []

    async def execute(self, node, ctx):
        operation_id = make_operation_id(ctx.execution_id, ctx.node_key)
        fingerprint = make_fingerprint("test.echo", "echo", {})
        key = idempotency_key(ctx.execution_id, ctx.node_key, fingerprint)
        record = ctx.idempotency_ledger.lookup(key) if ctx.idempotency_ledger else None
        self.seen.append(record.status if record else None)
        meta = {
            "operationId": operation_id,
            "fingerprint": fingerprint,
            "idempotencyKey": key,
            "attempt": ctx.attempt,
        }
        if ctx.attempt == 1:
            await ctx.emit_side_effect(
                EventType.SIDE_EFFECT_INTENDED, {**meta, "status": "INTENDED"}
            )
            await ctx.emit_side_effect(
                EventType.SIDE_EFFECT_UNKNOWN, {**meta, "reason": "TOOL-FLAKY"}
            )
            raise TransientNodeError("TOOL-FLAKY", "boom")
        return NodeResult(output={"result": {"ok": True}}, token_used=0)


async def test_same_process_retry_sees_side_effect_intent_in_ledger(
    settings, fake_redis, mem_store
):
    dsl = {
        "dslVersion": "1.0",
        "variables": {},
        "defaults": {
            "timeoutMs": 5000,
            "maxParallelism": 2,
            "retry": {"maxAttempts": 3, "backoffMs": 100, "backoffMultiplier": 2},
        },
        "nodes": [
            {"key": "start", "type": "start", "config": {}},
            {
                "key": "call",
                "type": "tool",
                "config": {
                    "connectorId": "test.echo",
                    "operation": "echo",
                    "idempotency": "KEY_BASED",
                },
            },
            {"key": "end", "type": "end", "config": {"resultMapping": {"ok": "1"}}},
        ],
        "edges": [{"from": "start", "to": "call"}, {"from": "call", "to": "end"}],
    }
    probe = _LedgerProbeExecutor()
    dispatcher, _, _ = make_stack(settings, fake_redis, mem_store, tool_executor=probe)
    req = ExecuteRequest.model_validate(make_execute_request(dsl, initialVariables={}))
    await dispatcher.submit(req)
    assert await wait_terminal(mem_store, req.execution_id) == "SUCCEEDED"
    assert probe.seen == [None, "UNKNOWN"]
    events = await mem_store.read_all(req.execution_id)
    assert (
        len(
            [e for e in events if e.event_type == EventType.NODE_COMPLETED and e.node_key == "call"]
        )
        == 1
    )
