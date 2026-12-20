"""事件归档脚本的纯逻辑（不依赖真实 PG）。"""

from __future__ import annotations

import uuid

import pytest

from app.db.archive import archive_executions


class _FakeConn:
    def __init__(self, executed: list[tuple]) -> None:
        self.executed = executed

    def transaction(self):
        conn = self

        class _Tx:
            async def __aenter__(self):
                return conn

            async def __aexit__(self, *args):
                return False

        return _Tx()

    async def execute(self, sql, args):
        self.executed.append((sql, args))


class _Acquire:
    def __init__(self, conn: _FakeConn) -> None:
        self._conn = conn

    async def __aenter__(self):
        return self._conn

    async def __aexit__(self, *args):
        return False


class _FakePool:
    def __init__(self, ids: list[uuid.UUID]) -> None:
        self.ids = ids
        self.executed: list[tuple] = []

    async def fetch(self, sql, *args):
        return [{"execution_id": str(i)} for i in self.ids]

    async def fetchrow(self, sql, ids):
        return {"events": len(ids) * 3, "node_io": len(ids), "overflow": 0}

    def acquire(self):
        return _Acquire(_FakeConn(self.executed))


async def test_dry_run_counts_without_executing_moves() -> None:
    pool = _FakePool([uuid.uuid4(), uuid.uuid4()])
    report = await archive_executions(pool, older_than_months=6, batch_size=10, apply=False)
    assert report == {
        "mode": "dry-run",
        "olderThanMonths": 6,
        "batches": 1,
        "executions": 2,
        "events": 6,
        "nodeIo": 2,
        "eventOverflow": 0,
    }
    assert pool.executed == []


async def test_apply_moves_all_tables_in_one_transaction_per_batch() -> None:
    pool = _FakePool([uuid.uuid4(), uuid.uuid4(), uuid.uuid4()])
    report = await archive_executions(pool, older_than_months=3, batch_size=2, apply=True)
    assert report["executions"] == 3
    assert report["batches"] == 2  # 2 + 1
    assert len(pool.executed) == 12
    joined = "\n".join(sql for sql, _ in pool.executed)
    for table in (
        "side_effect_ledger_archive",
        "event_overflow_archive",
        "execution_event_archive",
        "node_io_archive",
        "execution_spec_archive",
        "execution_tracker_archive",
    ):
        assert table in joined
    # 第一批 2 个执行，第二批 1 个
    assert [len(args) for _, args in pool.executed][:6] == [2, 2, 2, 2, 2, 2]
    assert [len(args) for _, args in pool.executed][6:] == [1, 1, 1, 1, 1, 1]


async def test_rejects_invalid_arguments() -> None:
    pool = _FakePool([])
    with pytest.raises(ValueError):
        await archive_executions(pool, older_than_months=0)
    with pytest.raises(ValueError):
        await archive_executions(pool, batch_size=0)
