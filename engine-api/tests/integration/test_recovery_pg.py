"""真实 PostgreSQL 上的崩溃恢复：开始节点后、首个检查点前中断。

覆盖 AF3-01：初始变量持久化在 ExecutionCreated 事件流里，恢复不依赖进程内存；
开始节点合并的变量（含默认值）也能从完成事件折叠回来；外部副作用只发生一次。
"""

from __future__ import annotations

import asyncio
import shutil
import subprocess

import fakeredis.aioredis
import pytest

from app.config import Settings
from app.db.migrate import run_migrations
from app.engine.requests import ExecuteRequest
from app.events.store import EventStore
from app.events.types import EventType
from tests.unit.conftest import make_execute_request, make_stack
from tests.unit.test_scheduler import wait_terminal


def _docker_available() -> bool:
    if not shutil.which("docker"):
        return False
    try:
        subprocess.run(  # noqa: S603 —— 固定命令探测本机 docker，非外部输入
            [shutil.which("docker") or "docker", "info"],
            capture_output=True,
            check=True,
            timeout=10,
        )
    except Exception:
        return False
    return True


pytestmark = [
    pytest.mark.integration,
    pytest.mark.skipif(not _docker_available(), reason="docker unavailable"),
]


@pytest.fixture(scope="module")
def pg_dsn():
    from testcontainers.community.postgres import PostgresContainer

    with PostgresContainer("pgvector/pgvector:pg16") as pg:
        url = pg.get_connection_url()
        yield url.replace("postgresql+psycopg2://", "postgresql://")


@pytest.fixture
async def pg_store(pg_dsn):
    store = EventStore(pg_dsn)
    await store.connect()
    await run_migrations(store.pool, Settings().pg_migrations_path)
    async with store.pool.acquire() as conn:
        await conn.execute(
            "TRUNCATE execution_event, execution_tracker, execution_spec, node_io,"
            " side_effect_ledger"
        )
    yield store
    await store.close()


class _Crash(BaseException):
    """模拟进程在开始节点完成后、首个检查点写入前被硬杀。"""


class _CrashBeforeTool:
    node_type = "tool"

    async def execute(self, node, ctx):
        raise _Crash("crash after start, before first checkpoint")


def _recovery_dsl() -> dict:
    return {
        "dslVersion": "1.0",
        "variables": {
            "question": {"type": "string", "required": True},
            "suffix": {"type": "string", "default": "!"},
        },
        "defaults": {"timeoutMs": 5000, "maxParallelism": 2},
        "nodes": [
            {"key": "start", "type": "start", "config": {}},
            {
                "key": "echo",
                "type": "tool",
                "config": {
                    "connectorId": "test.echo",
                    "operation": "echo",
                    "paramsMapping": {"q": "{{ vars.question }}"},
                },
            },
            {
                "key": "format",
                "type": "transform",
                "config": {
                    "mappings": [
                        {
                            "target": "vars.answer",
                            "template": "{{ vars.question }}{{ vars.suffix }}",
                        }
                    ]
                },
            },
            {
                "key": "end",
                "type": "end",
                "config": {
                    "resultMapping": {
                        "answer": "{{ vars.answer }}",
                        "echo": "{{ nodes.echo.output.result.echo.q }}",
                    }
                },
            },
        ],
        "edges": [
            {"from": "start", "to": "echo"},
            {"from": "echo", "to": "format"},
            {"from": "format", "to": "end"},
        ],
    }


async def test_crash_after_start_before_first_checkpoint_recovers_with_side_effect_once(pg_store):
    settings = Settings(
        internal_token="test-token",
        engine_token="test-token",
        checkpoint_interval=100,
    )
    redis = fakeredis.aioredis.FakeRedis(decode_responses=True)
    try:
        req = ExecuteRequest.model_validate(
            make_execute_request(
                _recovery_dsl(),
                initialVariables={"question": "hello"},
            )
        )
        eid = req.execution_id
        first, _, _ = make_stack(settings, redis, pg_store, tool_executor=_CrashBeforeTool())
        await first.submit(req)
        task = first._tasks[eid]
        with pytest.raises(_Crash):
            await task

        events = await pg_store.read_all(eid)
        assert not any(e.event_type == EventType.CHECKPOINT_CREATED for e in events)
        created = next(e for e in events if e.event_type == EventType.EXECUTION_CREATED)
        assert created.payload["initialVariables"] == {"question": "hello"}
        assert any(
            e.event_type == EventType.NODE_COMPLETED and e.node_key == "start" for e in events
        )
        assert not any(
            e.event_type == EventType.NODE_COMPLETED and e.node_key == "echo" for e in events
        )

        # 新 worker 只用事件流 + spec 恢复：初始变量与 start 默认值都在，不能因
        # vars 丢失报 EXPR-EVAL-001；工具副作用只发生一次。
        recovered, _, _ = make_stack(settings, redis, pg_store)
        result = await recovered.submit(req)
        assert result["resumed"] is True
        assert await wait_terminal(pg_store, eid) == "SUCCEEDED"

        events = await pg_store.read_all(eid)
        completed = next(e for e in events if e.event_type == EventType.EXECUTION_COMPLETED)
        assert completed.payload["result"] == {"answer": "hello!", "echo": "hello"}
        count = await redis.get("af:fakecount:test.echo:echo")
        assert int(count) == 1
    finally:
        await redis.aclose()


def _gate_dsl() -> dict:
    return {
        "dslVersion": "1.0",
        "variables": {"answer": {"type": "string"}},
        "defaults": {"timeoutMs": 5000, "maxParallelism": 2},
        "nodes": [
            {"key": "start", "type": "start", "config": {}},
            {
                "key": "gate",
                "type": "human_gate",
                "config": {
                    "approvers": {"type": "ROLE", "role": "ADMIN"},
                    "promptTemplate": "approve?",
                },
            },
            {
                "key": "ok",
                "type": "transform",
                "config": {"mappings": [{"target": "vars.answer", "template": "approved"}]},
            },
            {
                "key": "no",
                "type": "transform",
                "config": {"mappings": [{"target": "vars.answer", "template": "rejected"}]},
            },
            {
                "key": "end",
                "type": "end",
                "config": {"resultMapping": {"answer": "{{ vars.answer }}"}},
            },
        ],
        "edges": [
            {"from": "start", "to": "gate"},
            {"from": "gate", "to": "ok", "branch": "approved"},
            {"from": "gate", "to": "no", "branch": "rejected"},
            {"from": "ok", "to": "end"},
            {"from": "no", "to": "end"},
        ],
    }


async def _wait_gate_event(store: EventStore, execution_id) -> list:
    for _ in range(200):
        events = await store.read_all(execution_id)
        if any(e.event_type == EventType.GATE_SUSPENDED for e in events):
            return events
        await asyncio.sleep(0.02)
    raise AssertionError("gate did not suspend in time")


async def test_restart_while_gate_suspended_past_deadline_recovers_and_completes(pg_store):
    """审批挂起期间重启且超过执行时限：恢复扫描不判超时，审批后续跑成功。"""
    settings = Settings(internal_token="test-token", engine_token="test-token")
    redis = fakeredis.aioredis.FakeRedis(decode_responses=True)
    try:
        req = ExecuteRequest.model_validate(
            make_execute_request(
                _gate_dsl(),
                initialVariables={},
                policy={"tokenBudget": 8000, "maxSteps": 30, "deadlineMs": 300},
            )
        )
        eid = req.execution_id
        first, _, _ = make_stack(settings, redis, pg_store)
        await first.submit(req)
        await _wait_gate_event(pg_store, eid)
        task = first._tasks.get(eid)
        if task is not None:
            await asyncio.wait_for(task, timeout=2.0)
        await asyncio.sleep(0.45)  # 挂起时间超过 300ms 执行时限

        recovered, _, _ = make_stack(settings, redis, pg_store)
        await recovered.recover_on_startup()
        events = await pg_store.read_all(eid)
        assert not any(
            e.event_type
            in (
                EventType.EXECUTION_COMPLETED,
                EventType.EXECUTION_FAILED,
                EventType.EXECUTION_TIMED_OUT,
                EventType.EXECUTION_CANCELLED,
            )
            for e in events
        ), "suspended execution must not be timed out by recovery scan"

        resolved = await recovered.resolve_gate(eid, "gate", "APPROVED", "u-admin", None)
        assert resolved["ok"] and resolved["branch"] == "approved"
        assert await wait_terminal(pg_store, eid) == "SUCCEEDED"
        events = await pg_store.read_all(eid)
        completed = next(e for e in events if e.event_type == EventType.EXECUTION_COMPLETED)
        assert completed.payload["result"] == {"answer": "approved"}
    finally:
        await redis.aclose()
