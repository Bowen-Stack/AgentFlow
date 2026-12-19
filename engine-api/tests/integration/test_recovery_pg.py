"""真实 PostgreSQL 上的崩溃恢复：开始节点后、首个检查点前中断。

覆盖 AF3-01：初始变量持久化在 ExecutionCreated 事件流里，恢复不依赖进程内存；
开始节点合并的变量（含默认值）也能从完成事件折叠回来；外部副作用只发生一次。
"""

from __future__ import annotations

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
