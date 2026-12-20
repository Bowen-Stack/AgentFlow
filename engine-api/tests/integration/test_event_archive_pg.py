# ruff: noqa: S608 -- SQL 中的表名来自本测试内固定元组，非外部输入
"""V005 归档表 + archive_executions 真 PG 集成测试。

覆盖真实 PG 语义（fake pool 单测覆盖不到的）：
- V005 迁移建出 5 张 *_archive 表且可重复执行；
- 批事务把超期终态执行的 events / side_effect_ledger / node_io / spec / tracker
  一起迁入归档表（含 side_effect_ledger 外键不被旧事件阻塞）；
- 未超期或非终态执行不被搬动；
- 归档后主表读不到、归档表可读、执行不再出现在候选里（幂等）。
"""

from __future__ import annotations

import shutil
import subprocess
import uuid

import pytest

from app.config import Settings
from app.db.archive import archive_executions, archive_retention
from app.db.migrate import run_migrations
from app.events.store import EventStore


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
async def store(pg_dsn):
    s = EventStore(pg_dsn)
    await s.connect()
    await run_migrations(s.pool, Settings().pg_migrations_path)
    async with s.pool.acquire() as conn:
        await conn.execute(
            "TRUNCATE execution_event, execution_tracker, execution_spec, node_io,"
            " side_effect_ledger, event_overflow, execution_event_archive,"
            " side_effect_ledger_archive, node_io_archive, execution_spec_archive,"
            " execution_tracker_archive, event_overflow_archive"
        )
    yield s
    await s.close()


async def _seed_terminal_execution(store: EventStore, *, weeks_ago: int) -> uuid.UUID:
    eid = uuid.uuid4()
    await store.append(eid, "ExecutionCreated", {"traceId": "t"})
    await store.append(
        eid,
        "SideEffectIntended",
        {"operationId": f"{eid}/charge", "fingerprint": "fp-1"},
        node_key="charge",
    )
    await store.append(eid, "NodeStarted", {"i": 1}, node_key="n1")
    await store.put_node_io(eid, "n1", "IN", {"v": 1})
    await store.put_node_io(eid, "n1", "OUT", {"r": 2})
    await store.put_spec(eid, {"nodes": []})
    await store.append(eid, "ExecutionCompleted", {"result": {}})
    async with store.pool.acquire() as conn:
        await conn.execute(
            "UPDATE execution_tracker SET updated_at = now() - make_interval(weeks => $2)"
            " WHERE execution_id = $1",
            eid,
            weeks_ago,
        )
    return eid


async def test_archive_moves_all_tables_for_old_terminal_execution(store: EventStore):
    old_eid = await _seed_terminal_execution(store, weeks_ago=40)
    recent_eid = await _seed_terminal_execution(store, weeks_ago=1)

    report = await archive_executions(store.pool, older_than_months=6, batch_size=50, apply=True)

    assert report["executions"] == 1
    assert report["batches"] == 1
    async with store.pool.acquire() as conn:
        for table in (
            "execution_event",
            "side_effect_ledger",
            "node_io",
            "execution_spec",
            "execution_tracker",
        ):
            # table 来自本测试内的固定元组，非外部输入
            old_left = await conn.fetchval(
                f"SELECT count(*) FROM {table} WHERE execution_id = $1", old_eid
            )
            recent_left = await conn.fetchval(
                f"SELECT count(*) FROM {table} WHERE execution_id = $1", recent_eid
            )
            archived = await conn.fetchval(
                f"SELECT count(*) FROM {table}_archive WHERE execution_id = $1", old_eid
            )
            assert old_left == 0, f"{table} 应已迁空"
            assert archived > 0, f"{table}_archive 应有旧执行数据"
            assert recent_left > 0, f"{table} 不应搬动未超期执行"
    # 主表读不到旧执行的事件，历史从归档表可查
    assert await store.read_all(old_eid) == []
    async with store.pool.acquire() as conn:
        archived_events = await conn.fetchval(
            "SELECT count(*) FROM execution_event_archive WHERE execution_id = $1", old_eid
        )
    assert archived_events == 4  # Created + SideEffectIntended + NodeStarted + Completed
    # 已归档执行不再出现在候选里（幂等）
    again = await archive_executions(store.pool, older_than_months=6, batch_size=50, apply=True)
    assert again["executions"] == 0


async def test_dry_run_reports_without_moving(store: EventStore):
    old_eid = await _seed_terminal_execution(store, weeks_ago=40)

    report = await archive_executions(store.pool, older_than_months=6, batch_size=50, apply=False)

    assert report["executions"] == 1
    assert report["events"] == 4
    assert report["nodeIo"] == 2  # n1 的 IN/OUT 两行
    assert len(await store.read_all(old_eid)) == 4


async def test_event_store_pagination_and_fencing_watermark(store: EventStore):
    """覆盖键集分页（满页续读）、非法 limit 与 max_fencing_token 的空/非空分支."""
    eid = uuid.uuid4()
    for i in range(5):
        await store.append(eid, "NodeStarted", {"i": i}, node_key="n1", fencing_token=3)

    events = await store.read_all(eid, page_size=2)
    assert [e.aggregate_version for e in events] == [1, 2, 3, 4, 5]
    page = await store.read_page(eid, after_version=2, limit=2)
    assert [e.aggregate_version for e in page] == [3, 4]
    with pytest.raises(ValueError, match="limit must be positive"):
        await store.read_page(eid, limit=0)
    assert await store.max_fencing_token(eid) == 3
    assert await store.max_fencing_token(uuid.uuid4()) == 0


async def test_archive_moves_event_overflow_rows(store: EventStore):
    eid = uuid.uuid4()
    await store.append(eid, "ExecutionCreated", {"traceId": "t"})
    await store.append(
        eid,
        "NodeCompleted",
        {"attempt": 1, "output": {"blob": "z" * 300_000}},
        node_key="big",
    )
    await store.append(eid, "ExecutionCompleted", {"result": {}})
    await store.put_spec(eid, {"nodes": []})
    async with store.pool.acquire() as conn:
        await conn.execute(
            "UPDATE execution_tracker SET updated_at = now() - make_interval(weeks => 40)"
            " WHERE execution_id = $1",
            eid,
        )
    big_ev = next(e for e in await store.read_all(eid) if e.node_key == "big")
    assert big_ev.payload["_overflow"] is True

    report = await archive_executions(store.pool, older_than_months=6, batch_size=50, apply=True)
    assert report["executions"] == 1
    async with store.pool.acquire() as conn:
        left = await conn.fetchval(
            "SELECT count(*) FROM event_overflow WHERE execution_id = $1", eid
        )
        archived = await conn.fetchval(
            "SELECT count(*) FROM event_overflow_archive WHERE execution_id = $1", eid
        )
    assert left == 0 and archived == 1


async def _seed_retention_execution(
    store: EventStore, *, days_ago: int, terminal: bool = True
) -> uuid.UUID:
    eid = uuid.uuid4()
    await store.append(eid, "ExecutionCreated", {"traceId": "t"})
    await store.append(
        eid,
        "SideEffectIntended",
        {"operationId": f"{eid}/charge", "fingerprint": "fp-ret"},
        node_key="charge",
    )
    await store.append(eid, "NodeStarted", {"attempt": 1}, node_key="big")
    await store.put_node_io(eid, "big", "IN", {"v": 1})
    await store.append(
        eid,
        "NodeCompleted",
        {"attempt": 1, "output": {"blob": "z" * 300_000}},
        node_key="big",
    )
    await store.put_spec(eid, {"nodes": []})
    if terminal:
        await store.append(eid, "ExecutionCompleted", {"result": {}})
    async with store.pool.acquire() as conn:
        await conn.execute(
            "UPDATE execution_tracker SET updated_at = now() - make_interval(days => $2)"
            " WHERE execution_id = $1",
            eid,
            days_ago,
        )
    return eid


async def test_retention_archives_only_expired_terminal_executions(store: EventStore):
    old_term = await _seed_retention_execution(store, days_ago=10, terminal=True)
    old_open = await _seed_retention_execution(store, days_ago=400, terminal=False)
    recent = await _seed_retention_execution(store, days_ago=1, terminal=True)

    dry = await archive_retention(
        store.pool, event_days=5, node_io_days=30, batch_size=1, apply=False
    )
    assert dry["mode"] == "dry-run"
    assert dry["events"] > 0 and dry["eventOverflow"] == 1 and dry["sideEffectLedger"] == 1
    assert dry["nodeIo"] == 0  # 30 天 node_io 保留期未到
    assert len(await store.read_all(old_term)) > 0  # dry-run 不移动

    report = await archive_retention(
        store.pool, event_days=5, node_io_days=30, batch_size=1, apply=True
    )
    assert report["mode"] == "apply"
    assert report["events"] > 0 and report["eventOverflow"] == 1
    assert report["sideEffectLedger"] == 1 and report["nodeIo"] == 0
    assert report["executions"] == 1

    async with store.pool.acquire() as conn:
        # 事件/溢出/副作用账本已归档
        for table in ("execution_event", "event_overflow", "side_effect_ledger"):
            left = await conn.fetchval(
                f"SELECT count(*) FROM {table} WHERE execution_id = $1", old_term
            )
            archived = await conn.fetchval(
                f"SELECT count(*) FROM {table}_archive WHERE execution_id = $1", old_term
            )
            assert left == 0 and archived > 0, table
        # node_io 保留期 30 天尚未到，仍在主表；tracker 仍在以便下一轮清理
        assert (
            await conn.fetchval("SELECT count(*) FROM node_io WHERE execution_id = $1", old_term)
            > 0
        )
        assert (
            await conn.fetchval(
                "SELECT count(*) FROM execution_tracker WHERE execution_id = $1", old_term
            )
            == 1
        )
        # 未完成执行与未到期执行完全不受影响
        for eid in (old_open, recent):
            assert (
                await conn.fetchval(
                    "SELECT count(*) FROM execution_event WHERE execution_id = $1", eid
                )
                > 0
            )
            assert (
                await conn.fetchval("SELECT count(*) FROM node_io WHERE execution_id = $1", eid) > 0
            )
    assert old_term not in await store.open_executions()

    # 第二轮：node_io 也到期后清理，所有数据清空的终态执行再归档 spec/tracker
    report2 = await archive_retention(
        store.pool, event_days=5, node_io_days=5, batch_size=1, apply=True
    )
    assert report2["nodeIo"] == 2 and report2["specs"] == 1 and report2["trackers"] == 1
    async with store.pool.acquire() as conn:
        for table in ("node_io", "execution_spec", "execution_tracker"):
            left = await conn.fetchval(
                f"SELECT count(*) FROM {table} WHERE execution_id = $1", old_term
            )
            assert left == 0, table
        for table in ("node_io", "execution_spec", "execution_tracker"):
            archived = await conn.fetchval(
                f"SELECT count(*) FROM {table}_archive WHERE execution_id = $1", old_term
            )
            assert archived > 0, table

    # 未完成执行仍可恢复：事件/node_io/spec/tracker 都在，状态可重建
    assert old_open in await store.open_executions()
    open_events = await store.read_all(old_open)
    assert open_events
    from app.engine.replay import rebuild_state_hydrated

    state = await rebuild_state_hydrated(old_open, open_events, store)
    assert state.nodes["big"].status == "SUCCEEDED"
    assert state.nodes["big"].output["blob"].startswith("zzzz")

    # 幂等：再次执行没有可归档数据
    again = await archive_retention(
        store.pool, event_days=5, node_io_days=5, batch_size=1, apply=True
    )
    assert again["events"] == 0 and again["nodeIo"] == 0 and again["executions"] == 0
