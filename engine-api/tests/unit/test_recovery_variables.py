"""崩溃恢复的初始变量来源：优先事件流，兼容旧事件流回退到执行请求。"""

from __future__ import annotations

import json

from app.engine.replay import rebuild_state_hydrated
from app.engine.requests import ExecuteRequest
from app.events.types import EventType

from .conftest import InMemoryEventStore, make_execute_request, make_stack
from .test_scheduler import wait_terminal


def _vars_dsl() -> dict:
    return {
        "dslVersion": "1.0",
        "variables": {
            "question": {"type": "string", "required": True},
            "answer": {"type": "string", "required": False},
        },
        "defaults": {"timeoutMs": 5000, "maxParallelism": 2},
        "nodes": [
            {"key": "start", "type": "start", "config": {}},
            {
                "key": "prep",
                "type": "transform",
                "config": {
                    "mappings": [{"target": "vars.answer", "template": "{{ vars.question }}-ok"}]
                },
            },
            {
                "key": "end",
                "type": "end",
                "config": {"resultMapping": {"answer": "{{ vars.answer }}"}},
            },
        ],
        "edges": [{"from": "start", "to": "prep"}, {"from": "prep", "to": "end"}],
    }


async def test_recovery_without_checkpoint_restores_initial_variables(
    settings, fake_redis, mem_store
):
    """事件流里没有 checkpoint 时，ExecutionCreated 里的初始变量仍可恢复。"""
    dsl = _vars_dsl()
    req = ExecuteRequest.model_validate(
        make_execute_request(dsl, initialVariables={"question": "from-event"})
    )
    eid = req.execution_id
    await mem_store.put_spec(eid, req.canonical_dump())
    await mem_store.append(
        eid,
        EventType.EXECUTION_CREATED,
        {"executionSeed": "seed-1", "initialVariables": {"question": "from-event"}},
    )
    await mem_store.append(eid, EventType.EXECUTION_STARTED, {"workerId": "dead"})
    assert not any(
        e.event_type == EventType.CHECKPOINT_CREATED for e in await mem_store.read_all(eid)
    )

    dispatcher, _, _ = make_stack(settings, fake_redis, mem_store)
    result = await dispatcher.submit(req)
    assert result["resumed"] is True
    assert await wait_terminal(mem_store, eid) == "SUCCEEDED"
    events = await mem_store.read_all(eid)
    completed = next(e for e in events if e.event_type == EventType.EXECUTION_COMPLETED)
    assert completed.payload["result"] == {"answer": "from-event-ok"}


async def test_legacy_event_stream_without_variables_uses_request_fallback(
    settings, fake_redis, mem_store
):
    """旧事件流的 ExecutionCreated 没有 initialVariables：回退到 req.initial_variables。"""
    dsl = _vars_dsl()
    req = ExecuteRequest.model_validate(
        make_execute_request(dsl, initialVariables={"question": "legacy"})
    )
    eid = req.execution_id
    await mem_store.put_spec(eid, req.canonical_dump())
    await mem_store.append(eid, EventType.EXECUTION_CREATED, {"executionSeed": "seed-old"})
    await mem_store.append(eid, EventType.EXECUTION_STARTED, {"workerId": "dead"})

    events = await mem_store.read_all(eid)
    state = await rebuild_state_hydrated(
        eid, events, mem_store, initial_variables_fallback={"question": "legacy"}
    )
    assert state.variables == {"question": "legacy"}

    dispatcher, _, _ = make_stack(settings, fake_redis, mem_store)
    result = await dispatcher.submit(req)
    assert result["resumed"] is True
    assert await wait_terminal(mem_store, eid) == "SUCCEEDED"
    events = await mem_store.read_all(eid)
    completed = next(e for e in events if e.event_type == EventType.EXECUTION_COMPLETED)
    assert completed.payload["result"] == {"answer": "legacy-ok"}


async def test_execution_created_persists_masked_initial_variables(settings, fake_redis, mem_store):
    """初始变量入事件流前做 pii-v2 脱敏，原始手机号不得出现在事件载荷里。"""
    dsl = _vars_dsl()
    raw_phone = "13812345678"
    req = ExecuteRequest.model_validate(
        make_execute_request(dsl, initialVariables={"question": raw_phone})
    )
    dispatcher, _, _ = make_stack(settings, fake_redis, mem_store)
    await dispatcher.submit(req)
    assert await wait_terminal(mem_store, req.execution_id) == "SUCCEEDED"

    events = await mem_store.read_all(req.execution_id)
    created = next(e for e in events if e.event_type == EventType.EXECUTION_CREATED)
    assert created.payload["initialVariables"] == {"question": "[PHONE]"}
    assert raw_phone not in json.dumps(
        [e.to_dict() for e in events], ensure_ascii=False, default=str
    )
    completed = next(e for e in events if e.event_type == EventType.EXECUTION_COMPLETED)
    assert completed.payload["result"] == {"answer": "[PHONE]-ok"}


async def test_oversized_initial_variables_are_omitted_from_event_payload(
    settings, fake_redis, mem_store
):
    """超过事件大小上限的初始变量不写入事件，当前执行与后续恢复走请求快照兜底。"""
    dsl = _vars_dsl()
    big = "x" * 4000
    small = settings.model_copy(update={"event_payload_max_bytes": 1024})
    mem_store = InMemoryEventStore()
    req = ExecuteRequest.model_validate(
        make_execute_request(dsl, initialVariables={"question": big})
    )
    dispatcher, _, _ = make_stack(small, fake_redis, mem_store)
    await dispatcher.submit(req)
    assert await wait_terminal(mem_store, req.execution_id) == "SUCCEEDED"
    events = await mem_store.read_all(req.execution_id)
    created = next(e for e in events if e.event_type == EventType.EXECUTION_CREATED)
    assert "initialVariables" not in created.payload
    assert created.payload["initialVariablesOmitted"] is True
    completed = next(e for e in events if e.event_type == EventType.EXECUTION_COMPLETED)
    assert completed.payload["result"] == {"answer": big + "-ok"}


async def test_initial_variable_masking_is_idempotent_on_java_masked_output(
    settings, fake_redis, mem_store
):
    """Java 控制面已做过 pii-v2 脱敏的典型输出再次细网脱敏不得被改写。"""
    from app.engine.dispatcher import _mask_variables
    from app.governance.pii import mask_text

    raw = "手机 13812345678 邮箱 user@example.com 卡 4111111111111111"
    once = mask_text(raw).masked
    assert "[PHONE]" in once and "[EMAIL]" in once and "[BANK_CARD]" in once
    assert mask_text(once).masked == once

    # Java PiiMasker 实际输出是类别占位符；另覆盖常见的部分打码形式。
    java_masked = {
        "question": "手机 [PHONE]，邮箱 [EMAIL]，卡 [BANK_CARD]，证件 [ID_CARD]，护照 [PASSPORT]",
        "nested": {"phone": "[PHONE]", "email": "[EMAIL]", "list": ["[PHONE]", "[BANK_CARD]"]},
        "partial": ["138****5678", "u***@example.com"],
    }
    assert _mask_variables(java_masked) == java_masked

    dsl = _vars_dsl()
    req = ExecuteRequest.model_validate(
        make_execute_request(dsl, initialVariables={"question": java_masked["question"]})
    )
    dispatcher, _, _ = make_stack(settings, fake_redis, mem_store)
    await dispatcher.submit(req)
    assert await wait_terminal(mem_store, req.execution_id) == "SUCCEEDED"
    events = await mem_store.read_all(req.execution_id)
    created = next(e for e in events if e.event_type == EventType.EXECUTION_CREATED)
    assert created.payload["initialVariables"]["question"] == java_masked["question"]
