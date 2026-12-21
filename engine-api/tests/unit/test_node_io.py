"""节点输出落 node_io(OUT) 回归：普通大小输出也必须可查。

事件溢出（> AF_EVENT_PAYLOAD_MAX_BYTES）原本就会把完整载荷写 node_io(OUT)，
但普通大小的 NodeCompleted 只写事件、不写 node_io，导致执行详情页「输出」恒为空。
"""

from __future__ import annotations

import json
import uuid
from datetime import UTC, datetime

from app.engine.requests import ExecuteRequest
from app.events.store import EventStore
from app.events.types import EventType

from .conftest import make_execute_request, make_stack
from .test_scheduler import wait_terminal


class _RecordingConn:
    """捕获 EventStore.append 的 SQL 与绑定参数（不连真实 PG）。"""

    def __init__(self) -> None:
        self.executed: list[tuple[str, tuple]] = []
        self._seq = 0

    async def __aenter__(self):
        return self

    async def __aexit__(self, *exc):
        return False

    def transaction(self):
        conn = self

        class _Tx:
            async def __aenter__(self):
                return conn

            async def __aexit__(self, *args):
                return False

        return _Tx()

    async def fetchrow(self, sql, *args):
        if "FROM execution_tracker" in sql:
            return None
        if "COALESCE(MAX(aggregate_version)" in sql:
            return {"v": 1, "current_fencing_token": 0}
        if "INSERT INTO execution_event" in sql:
            self._seq += 1
            return {"seq": self._seq, "created_at": datetime.now(UTC)}
        raise AssertionError(f"unexpected fetchrow: {sql}")

    async def execute(self, sql, *args):
        self.executed.append((sql, args))


class _SingleConnPool:
    def __init__(self, conn: _RecordingConn) -> None:
        self._conn = conn

    def acquire(self):
        return self._conn


def _store_with(conn: _RecordingConn, *, max_bytes: int = 256 * 1024) -> EventStore:
    store = EventStore("postgresql://unused", payload_max_bytes=max_bytes)
    store._pool = _SingleConnPool(conn)  # type: ignore[assignment]
    return store


def _node_io_calls(conn: _RecordingConn) -> list[tuple[str, tuple]]:
    return [(sql, args) for sql, args in conn.executed if "INSERT INTO node_io" in sql]


async def test_event_store_writes_node_io_out_for_normal_completed_output():
    conn = _RecordingConn()
    store = _store_with(conn)
    eid = uuid.uuid4()
    payload = {
        "attempt": 1,
        "output": {"text": "普通大小的输出"},
        "outputDigest": "digest",
        "tokenUsed": 3,
        "latencyMs": 12,
    }

    event = await store.append(eid, "NodeCompleted", payload, node_key="draft")

    assert event.payload == payload
    assert not event.payload.get("_overflow")
    calls = _node_io_calls(conn)
    assert len(calls) == 1
    sql, args = calls[0]
    assert "ON CONFLICT (execution_id, node_key, direction)" in sql
    assert args[:3] == (eid, "draft", "OUT")
    stored = json.loads(args[3])
    assert stored == payload
    assert stored["output"]["text"] == "普通大小的输出"
    assert args[4]  # content_hash


async def test_event_store_overflow_still_writes_full_payload_to_node_io_out():
    conn = _RecordingConn()
    store = _store_with(conn, max_bytes=64)
    eid = uuid.uuid4()
    big = "x" * 500
    payload = {"attempt": 1, "output": {"text": big}, "tokenUsed": 1, "latencyMs": 1}

    event = await store.append(eid, "NodeCompleted", payload, node_key="draft")

    assert event.payload["_overflow"] is True
    calls = _node_io_calls(conn)
    assert len(calls) == 1
    _, args = calls[0]
    assert args[:3] == (eid, "draft", "OUT")
    assert json.loads(args[3])["output"]["text"] == big


async def test_event_store_does_not_write_node_io_for_other_events():
    conn = _RecordingConn()
    store = _store_with(conn)
    eid = uuid.uuid4()

    await store.append(eid, "NodeStarted", {"attempt": 1}, node_key="draft")
    await store.append(
        eid,
        "NodeFailed",
        {"attempt": 1, "errorCode": "NODE-TIMEOUT"},
        node_key="draft",
    )

    assert _node_io_calls(conn) == []


async def test_completed_node_output_queryable_via_node_io(
    settings, fake_redis, mem_store, demo_dsl
):
    dispatcher, _, _ = make_stack(settings, fake_redis, mem_store)
    req = ExecuteRequest.model_validate(make_execute_request(demo_dsl))
    await dispatcher.submit(req)
    assert await wait_terminal(mem_store, req.execution_id) == "SUCCEEDED"

    events = await mem_store.read_all(req.execution_id)
    completed = next(
        e for e in events if e.event_type == EventType.NODE_COMPLETED and e.node_key == "draft"
    )
    assert "_overflow" not in completed.payload

    io = await mem_store.get_node_io(req.execution_id, "draft")
    assert io["in"] is not None
    assert io["out"] is not None
    assert io["out"]["payload"] == completed.payload
    assert io["out"]["payload"]["output"]["text"] == completed.payload["output"]["text"]
