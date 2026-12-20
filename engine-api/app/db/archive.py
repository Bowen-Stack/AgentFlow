"""按月归档 AgentFlow 事件库（）。

用法（默认只统计、不移动数据）::

    python -m app.db.archive --months 6            # dry-run：只统计候选执行数与事件数
    python -m app.db.archive --months 6 --apply    # 真正搬迁归档

归档范围：``execution_tracker.status = 'TERMINAL'`` 且 ``updated_at`` 早于保留期的
执行。每个批次在**单事务**内把该批执行从主表迁往 ``*_archive`` 表：
side_effect_ledger → event_overflow → execution_event → node_io → execution_spec →
execution_tracker。
归档是幂等的：已归档执行不再出现在候选查询里；失败批次整体回滚，不影响主表。
"""

from __future__ import annotations

import argparse
import asyncio
import json
import uuid
from typing import Any

import asyncpg

_CANDIDATES_SQL = (
    "SELECT execution_id FROM execution_tracker"
    " WHERE status = 'TERMINAL' AND updated_at < now() - make_interval(months => $1)"
    " ORDER BY updated_at"
)
_COUNTS_SQL = (
    "SELECT"
    " (SELECT count(*) FROM execution_event WHERE execution_id = ANY($1::uuid[])) AS events,"
    " (SELECT count(*) FROM node_io WHERE execution_id = ANY($1::uuid[])) AS node_io,"
    " (SELECT count(*) FROM event_overflow WHERE execution_id = ANY($1::uuid[])) AS overflow"
)
_MOVE_SIDE_EFFECTS_SQL = (
    "WITH moved AS (DELETE FROM side_effect_ledger"
    " WHERE execution_id = ANY($1::uuid[]) RETURNING *)"
    " INSERT INTO side_effect_ledger_archive"
    " (operation_id, fingerprint, execution_id, first_event_seq, created_at)"
    " SELECT operation_id, fingerprint, execution_id, first_event_seq, created_at FROM moved"
)
_MOVE_OVERFLOW_SQL = (
    "WITH moved AS (DELETE FROM event_overflow WHERE execution_id = ANY($1::uuid[]) RETURNING *)"
    " INSERT INTO event_overflow_archive"
    " (execution_id, event_seq, payload, content_hash, created_at)"
    " SELECT execution_id, event_seq, payload, content_hash, created_at FROM moved"
)
_MOVE_EVENTS_SQL = (
    "WITH moved AS (DELETE FROM execution_event WHERE execution_id = ANY($1::uuid[]) RETURNING *)"
    " INSERT INTO execution_event_archive"
    " (seq, execution_id, event_type, node_key, payload, aggregate_version,"
    " created_at, fencing_token)"
    " SELECT seq, execution_id, event_type, node_key, payload, aggregate_version, created_at,"
    " fencing_token FROM moved"
)
_MOVE_NODE_IO_SQL = (
    "WITH moved AS (DELETE FROM node_io WHERE execution_id = ANY($1::uuid[]) RETURNING *)"
    " INSERT INTO node_io_archive"
    " (execution_id, node_key, direction, payload, content_hash, created_at)"
    " SELECT execution_id, node_key, direction, payload, content_hash, created_at FROM moved"
)
_MOVE_SPECS_SQL = (
    "WITH moved AS (DELETE FROM execution_spec WHERE execution_id = ANY($1::uuid[]) RETURNING *)"
    " INSERT INTO execution_spec_archive (execution_id, spec, created_at)"
    " SELECT execution_id, spec, created_at FROM moved"
)
_MOVE_TRACKERS_SQL = (
    "WITH moved AS (DELETE FROM execution_tracker WHERE execution_id = ANY($1::uuid[]) RETURNING *)"
    " INSERT INTO execution_tracker_archive (execution_id, status, last_seq, updated_at)"
    " SELECT execution_id, status, last_seq, updated_at FROM moved"
)


async def archive_executions(
    pool: asyncpg.Pool,
    *,
    older_than_months: int = 6,
    batch_size: int = 200,
    apply: bool = False,
) -> dict[str, Any]:
    """把超期的终态执行批量迁入归档表；返回统计信息。"""
    if older_than_months < 1:
        raise ValueError("older_than_months must be >= 1")
    if batch_size < 1:
        raise ValueError("batch_size must be positive")
    candidates = [
        uuid.UUID(str(row["execution_id"]))
        for row in await pool.fetch(_CANDIDATES_SQL, older_than_months)
    ]
    report: dict[str, Any] = {
        "mode": "apply" if apply else "dry-run",
        "olderThanMonths": older_than_months,
        "batches": 0,
        "executions": 0,
        "events": 0,
        "nodeIo": 0,
        "eventOverflow": 0,
    }
    for offset in range(0, len(candidates), batch_size):
        batch = candidates[offset : offset + batch_size]
        counts = await pool.fetchrow(_COUNTS_SQL, batch)
        report["events"] += int(counts["events"])
        report["nodeIo"] += int(counts["node_io"])
        report["eventOverflow"] += int(counts["overflow"])
        report["executions"] += len(batch)
        report["batches"] += 1
        if not apply:
            continue
        async with pool.acquire() as conn, conn.transaction():
            await conn.execute(_MOVE_SIDE_EFFECTS_SQL, batch)
            await conn.execute(_MOVE_OVERFLOW_SQL, batch)
            await conn.execute(_MOVE_EVENTS_SQL, batch)
            await conn.execute(_MOVE_NODE_IO_SQL, batch)
            await conn.execute(_MOVE_SPECS_SQL, batch)
            await conn.execute(_MOVE_TRACKERS_SQL, batch)
    return report


def _parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Archive terminal executions older than N months")
    parser.add_argument("--months", type=int, default=6, help="retention window in months")
    parser.add_argument("--batch-size", type=int, default=200, help="executions per batch")
    parser.add_argument("--apply", action="store_true", help="actually move rows (default dry-run)")
    parser.add_argument("--dsn", default="", help="override AF_PG_DSN / default DSN")
    return parser.parse_args(argv)


async def _main(args: argparse.Namespace) -> dict[str, Any]:
    from ..config import get_settings

    dsn = args.dsn or get_settings().pg_dsn
    pool = await asyncpg.create_pool(dsn, min_size=1, max_size=2)
    try:
        return await archive_executions(
            pool,
            older_than_months=args.months,
            batch_size=args.batch_size,
            apply=args.apply,
        )
    finally:
        await pool.close()


def main(argv: list[str] | None = None) -> int:
    args = _parse_args(argv)
    report = asyncio.run(_main(args))
    print(json.dumps(report, ensure_ascii=False))
    return 0


if __name__ == "__main__":  # pragma: no cover - CLI entry
    raise SystemExit(main())
