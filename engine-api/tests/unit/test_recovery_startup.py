"""启动恢复的非阻塞调度：未过期租约不阻塞启动，按到期时间重试且可取消。"""

from __future__ import annotations

import asyncio
import time

from app.engine.lease import Lease
from app.engine.requests import ExecuteRequest
from app.events.types import EventType

from .conftest import make_execute_request, make_stack
from .test_scheduler import wait_terminal


def _simple_dsl() -> dict:
    return {
        "dslVersion": "1.0",
        "variables": {},
        "defaults": {"timeoutMs": 5000, "maxParallelism": 2},
        "nodes": [
            {"key": "start", "type": "start", "config": {}},
            {"key": "end", "type": "end", "config": {"resultMapping": {"ok": "1"}}},
        ],
        "edges": [{"from": "start", "to": "end"}],
    }


async def _seed_open_execution(mem_store, req):
    eid = req.execution_id
    await mem_store.put_spec(eid, req.canonical_dump())
    await mem_store.append(
        eid, EventType.EXECUTION_CREATED, {"executionSeed": "s", "initialVariables": {}}
    )
    return eid


async def test_startup_recovery_returns_immediately_for_unexpired_lease_and_retries_later(
    settings, fake_redis, mem_store
):
    req = ExecuteRequest.model_validate(make_execute_request(_simple_dsl(), initialVariables={}))
    eid = await _seed_open_execution(mem_store, req)
    holder = Lease(fake_redis, f"af:lease:{eid}", ttl_ms=1000, owner="other-worker")
    assert await holder.acquire()
    settings = settings.model_copy(update={"lease_ttl_ms": 1000})
    dispatcher, _, _ = make_stack(settings, fake_redis, mem_store)
    try:
        started = time.monotonic()
        await asyncio.wait_for(dispatcher.recover_on_startup(), timeout=0.8)
        elapsed = time.monotonic() - started
        assert elapsed < 0.5, f"startup recovery blocked {elapsed:.2f}s on unexpired lease"
        assert eid in dispatcher._recovery_pending
        assert not any(
            e.event_type == EventType.EXECUTION_COMPLETED for e in await mem_store.read_all(eid)
        )

        # 租约释放后，后台任务按到期时间重试并完成恢复。
        await fake_redis.delete(f"af:lease:{eid}")
        assert await wait_terminal(mem_store, eid, timeout_s=3.0) == "SUCCEEDED"
        assert not dispatcher._recovery_pending
    finally:
        await dispatcher.shutdown()


async def test_shutdown_cancels_pending_recovery_task_without_dangling(
    settings, fake_redis, mem_store
):
    req = ExecuteRequest.model_validate(make_execute_request(_simple_dsl(), initialVariables={}))
    eid = await _seed_open_execution(mem_store, req)
    holder = Lease(fake_redis, f"af:lease:{eid}", ttl_ms=10_000, owner="other-worker")
    assert await holder.acquire()
    settings = settings.model_copy(update={"lease_ttl_ms": 10_000})
    dispatcher, _, _ = make_stack(settings, fake_redis, mem_store)
    await dispatcher.recover_on_startup()
    task = dispatcher._recovery_task
    assert task is not None and not task.done()

    await dispatcher.shutdown()

    assert task.done()
    assert dispatcher._recovery_task is None
    assert dispatcher._recovery_pending == {}


async def test_expired_executions_are_recovered_before_lease_held_ones(
    settings, fake_redis, mem_store, monkeypatch
):
    expired_req = ExecuteRequest.model_validate(
        make_execute_request(_simple_dsl(), initialVariables={})
    )
    leased_req = ExecuteRequest.model_validate(
        make_execute_request(_simple_dsl(), initialVariables={})
    )
    expired_eid = await _seed_open_execution(mem_store, expired_req)
    leased_eid = await _seed_open_execution(mem_store, leased_req)
    holder = Lease(fake_redis, f"af:lease:{leased_eid}", ttl_ms=5000, owner="other-worker")
    assert await holder.acquire()

    seen: list[str] = []

    async def fake_submit(body: ExecuteRequest):
        seen.append(str(body.execution_id))
        return {"executionId": str(body.execution_id), "status": "RUNNING", "resumed": True}

    dispatcher, _, _ = make_stack(settings, fake_redis, mem_store)
    monkeypatch.setattr(dispatcher, "submit", fake_submit)
    try:
        await dispatcher.recover_on_startup()
        assert seen == [str(expired_eid)]
        assert leased_eid in dispatcher._recovery_pending
    finally:
        await dispatcher.shutdown()


async def test_last_recovery_attempt_does_not_sleep_or_reschedule(
    settings, fake_redis, mem_store, monkeypatch
):
    req = ExecuteRequest.model_validate(make_execute_request(_simple_dsl(), initialVariables={}))
    eid = await _seed_open_execution(mem_store, req)
    holder = Lease(fake_redis, f"af:lease:{eid}", ttl_ms=5000, owner="other-worker")
    assert await holder.acquire()
    dispatcher, _, _ = make_stack(settings, fake_redis, mem_store)

    async def fake_submit(body: ExecuteRequest):
        return {
            "executionId": str(body.execution_id),
            "status": "RUNNING",
            "resumed": False,
            "note": "lease held by another worker",
        }

    async def forbidden_sleep(*_args, **_kwargs):
        raise AssertionError("recovery must not sleep in place")

    monkeypatch.setattr(dispatcher, "submit", fake_submit)
    monkeypatch.setattr(asyncio, "sleep", forbidden_sleep)
    result = await dispatcher._recover_one(eid, attempts=1)
    assert result == "DEFERRED"
    assert dispatcher._recovery_pending == {}
    await dispatcher.shutdown()


async def test_start_recovery_runs_scan_in_background(settings, fake_redis, mem_store, monkeypatch):
    dispatcher, _, _ = make_stack(settings, fake_redis, mem_store)
    gate = asyncio.Event()

    async def blocking_scan():
        await gate.wait()

    monkeypatch.setattr(dispatcher, "_recover_startup_once", blocking_scan)
    started = time.monotonic()
    dispatcher.start_recovery()
    assert time.monotonic() - started < 0.05
    task = dispatcher._recovery_task
    assert task is not None and not task.done()
    await asyncio.sleep(0)
    assert not task.done()
    gate.set()
    await asyncio.wait_for(task, timeout=1.0)
    await dispatcher.shutdown()
