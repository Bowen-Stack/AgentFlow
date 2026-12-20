"""事件库集成测试：真实 PostgreSQL（testcontainers 临时实例）。

覆盖：乐观并发冲突（事件版本冲突）、tail 游标、node_io upsert、
payload 溢出、spec 存取、tracker 终态、迁移漂移拒绝。
"""

from __future__ import annotations

import asyncio
import shutil
import subprocess
import uuid

import pytest

from app.config import Settings
from app.db.migrate import run_migrations
from app.events.store import EventStore
from app.events.types import EventType

pytestmark = pytest.mark.integration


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


if not _docker_available():
    pytest.skip("docker unavailable", allow_module_level=True)


@pytest.fixture(scope="module")
def pg_dsn():
    from testcontainers.community.postgres import PostgresContainer

    with PostgresContainer("pgvector/pgvector:pg16") as pg:
        url = pg.get_connection_url()
        yield url.replace("postgresql+psycopg2://", "postgresql://")


@pytest.fixture
async def store(pg_dsn):
    s = EventStore(pg_dsn, payload_max_bytes=1024)  # 小阈值便于测溢出
    await s.connect()
    settings = Settings()
    await run_migrations(s.pool, settings.pg_migrations_path)
    async with s.pool.acquire() as conn:  # 测试间隔离
        # side_effect_ledger 外键引用 execution_event(seq)，必须同批 TRUNCATE
        await conn.execute(
            "TRUNCATE execution_event, execution_tracker, execution_spec, node_io,"
            " side_effect_ledger, event_overflow"
        )
    yield s
    await s.close()


async def test_append_and_read_order(store):
    eid = uuid.uuid4()
    for i in range(5):
        await store.append(eid, "NodeStarted", {"i": i}, node_key="n1")
    events = await store.read_all(eid)
    assert [e.aggregate_version for e in events] == [1, 2, 3, 4, 5]
    assert all(e.event_type == EventType.NODE_STARTED for e in events)


async def test_concurrent_appends_have_no_version_gap(store):
    eid = uuid.uuid4()

    async def worker(i: int) -> None:
        await store.append(eid, "NodeStarted", {"i": i}, node_key=f"n{i}")

    await asyncio.gather(*[worker(i) for i in range(20)])
    events = await store.read_all(eid)
    versions = sorted(e.aggregate_version for e in events)
    assert versions == list(range(1, 21))  # 无缺口无重复（事件版本冲突）


async def test_terminal_event_marks_tracker(store):
    eid = uuid.uuid4()
    assert eid not in await store.open_executions()
    await store.append(eid, "ExecutionCreated", {"traceId": "t"})
    assert eid in await store.open_executions()
    await store.append(eid, "ExecutionCompleted", {"result": {}})
    assert eid not in await store.open_executions()


async def test_terminal_tracker_is_irreversible(store):
    """终态优先 + 终态后拒绝非终态事件（真实 PG 语义）。

    迟到/乱序事件不得把 tracker 回写成 OPEN，否则恢复扫描会把已完成执行
    重新捞出去续跑（真实模型重复调用、重复计费）。
    """
    from app.errors import EventTerminalError

    eid = uuid.uuid4()
    await store.append(eid, "ExecutionCreated", {"traceId": "t"})
    assert eid in await store.open_executions()
    await store.append(eid, "ExecutionCompleted", {"result": {}})
    assert eid not in await store.open_executions()

    with pytest.raises(EventTerminalError):
        await store.append(eid, "NodeStarted", {"i": 1}, node_key="late")
    # 第二个终态同样拒绝：成功不能被迟到的失败覆盖（终态唯一不变量）。
    with pytest.raises(EventTerminalError):
        await store.append(eid, "ExecutionFailed", {"errorCode": "LATE"})
    assert eid not in await store.open_executions()
    events = await store.read_all(eid)
    assert all(e.event_type != EventType.NODE_STARTED for e in events)
    assert all(e.event_type != EventType.EXECUTION_FAILED for e in events)


async def test_stale_fencing_token_is_rejected_by_real_pg(store):
    """旧 epoch 的迟到 writer 必须被事件库拒绝；同 epoch 可连续追加。"""
    from app.errors import EventConcurrencyError

    eid = uuid.uuid4()
    await store.append(eid, "ExecutionCreated", {}, fencing_token=2)
    with pytest.raises(EventConcurrencyError, match="stale fencing token"):
        await store.append(eid, "NodeStarted", {}, node_key="old-writer", fencing_token=1)
    # 无 token（0）的系统补写在已有 epoch 之后同样被拒绝
    with pytest.raises(EventConcurrencyError):
        await store.append(eid, "NodeStarted", {}, node_key="no-token")
    await store.append(eid, "NodeStarted", {}, node_key="current", fencing_token=2)
    await store.append(eid, "NodeCompleted", {}, node_key="current", fencing_token=2)
    events = await store.read_all(eid)
    assert [e.node_key for e in events if e.node_key] == ["current", "current"]
    assert all(e.fencing_token == 2 for e in events)


async def test_side_effect_ledger_keeps_first_intent_identity(store):
    """(operation_id, fingerprint) 唯一：重试重复 INTENDED 只登记首次。"""
    eid = uuid.uuid4()
    meta = {"operationId": f"{eid}/charge", "fingerprint": "fp-1"}
    first = await store.append(eid, "SideEffectIntended", meta, node_key="charge")
    await store.append(eid, "SideEffectIntended", meta, node_key="charge")
    async with store.pool.acquire() as conn:
        rows = await conn.fetch(
            "SELECT operation_id, fingerprint, first_event_seq FROM side_effect_ledger"
            " WHERE execution_id = $1",
            eid,
        )
    assert len(rows) == 1
    assert rows[0]["first_event_seq"] == first.seq


async def test_tail_cursor(store):
    eid = uuid.uuid4()
    seqs = []
    for i in range(7):
        ev = await store.append(eid, "NodeStarted", {"i": i})
        seqs.append(ev.seq)
    first_page = await store.tail(seqs[0] - 1, 3)
    assert len(first_page) == 3
    second_page = await store.tail(first_page[-1].seq, 10)
    assert [e.seq for e in first_page + second_page] == seqs


async def test_node_io_upsert_and_read(store):
    eid = uuid.uuid4()
    await store.put_node_io(eid, "n1", "IN", {"v": 1})
    await store.put_node_io(eid, "n1", "IN", {"v": 2})  # upsert 覆盖
    await store.put_node_io(eid, "n1", "OUT", {"r": 3})
    io = await store.get_node_io(eid, "n1")
    assert io["in"]["payload"] == {"v": 2}
    assert io["out"]["payload"] == {"r": 3}
    assert io["in"]["contentHash"]


async def test_overflow_spills_to_node_io(store):
    eid = uuid.uuid4()
    big = "x" * 5000  # 超过测试阈值的 1024B
    ev = await store.append(eid, "NodeCompleted", {"output": {"text": big}}, node_key="n1")
    assert ev.payload["_overflow"] is True
    io = await store.get_node_io(eid, "n1")
    assert io["out"]["payload"]["output"]["text"] == big  # 完整内容在 node_io


async def test_overflow_events_are_stored_per_seq_and_isolated_by_type(store):
    eid = uuid.uuid4()
    big_output = "B" * 5000
    big_result = "A" * 5000
    nc = await store.append(
        eid,
        "NodeCompleted",
        {"attempt": 1, "output": {"blob": big_output}, "tokenUsed": 3},
        node_key="charge",
    )
    se = await store.append(
        eid,
        "SideEffectCompleted",
        {
            "operationId": f"{eid}/charge",
            "fingerprint": "fp",
            "status": "COMPLETED",
            "result": {"blob": big_result},
        },
        node_key="charge",
    )
    assert nc.payload["_overflow"] is True and se.payload["_overflow"] is True
    payloads = await store.get_overflow_payloads(eid, [nc.seq, se.seq])
    assert payloads[nc.seq]["output"]["blob"] == big_output
    assert payloads[se.seq]["result"]["blob"] == big_result
    assert (await store.get_overflow_payload(eid, nc.seq))["output"]["blob"] == big_output
    # SideEffectCompleted 不得覆盖同节点 NodeCompleted 的 node_io(OUT)
    io = await store.get_node_io(eid, "charge")
    assert io["out"]["payload"]["output"]["blob"] == big_output


async def test_overflow_gate_suspended_keeps_fields_and_suspended_gates_hydrates(store):
    eid = uuid.uuid4()
    big_prompt = "p" * 5000
    await store.append(
        eid,
        "GateSuspended",
        {
            "approversRule": {"type": "ROLE", "role": "ADMIN"},
            "prompt": big_prompt,
            "timeoutMs": 60000,
            "timeoutAt": "2026-12-20T00:00:00+00:00",
            "onTimeout": "DEFAULT_BRANCH",
            "defaultBranch": "approved",
        },
        node_key="gate",
    )
    events = await store.read_all(eid)
    gate_event = next(e for e in events if e.event_type == EventType.GATE_SUSPENDED)
    assert gate_event.payload["_overflow"] is True
    assert gate_event.payload["timeoutAt"] == "2026-12-20T00:00:00+00:00"
    assert gate_event.payload["onTimeout"] == "DEFAULT_BRANCH"
    assert gate_event.payload["defaultBranch"] == "approved"
    assert gate_event.payload["approversRule"] == {"type": "ROLE", "role": "ADMIN"}

    gates = await store.suspended_gates()
    gate = next(g for g in gates if g[0] == eid)
    assert gate[2]["prompt"] == big_prompt
    assert gate[2]["timeoutAt"] == "2026-12-20T00:00:00+00:00"


async def test_spec_roundtrip(store):
    eid = uuid.uuid4()
    await store.put_spec(eid, {"a": 1})
    await store.put_spec(eid, {"a": 2})  # ON CONFLICT DO NOTHING
    assert await store.get_spec(eid) == {"a": 1}
    assert await store.get_spec(uuid.uuid4()) is None


async def test_migration_drift_rejected(store, tmp_path):
    import pathlib

    src = pathlib.Path(Settings().pg_migrations_path)
    dst = tmp_path / "migrations"
    dst.mkdir()
    content = (src / "V001__event_log.sql").read_text(encoding="utf-8")
    (dst / "V001__event_log.sql").write_text(content + "\n-- tampered\n", encoding="utf-8")
    with pytest.raises(RuntimeError, match="forbidden"):
        await run_migrations(store.pool, str(dst))
